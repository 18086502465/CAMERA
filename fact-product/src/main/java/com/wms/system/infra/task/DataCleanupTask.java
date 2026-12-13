package com.wms.system.infra.task;

import com.wms.analytics.domain.model.FactProduction30min;
import com.wms.analytics.domain.model.FactProduction30minArchive;
import com.wms.device.domain.model.CameraImage;
import com.wms.iam.domain.model.SysOperationLog;
import com.wms.analytics.infra.mapper.FactProduction30minArchiveMapper;
import com.wms.analytics.infra.mapper.FactProduction30minMapper;
import com.wms.device.infra.mapper.CameraImageMapper;
import com.wms.iam.infra.mapper.SysOperationLogMapper;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 数据清理定时任务。
 *
 * <p><b>2026-11-07 重构（P0-3，评审见 docs/archive/备份与清理链路评审与优化方案-20261107.md）</b>：
 * <ul>
 *   <li><b>三步拆成三个独立事务</b>：原实现整体 {@code @Transactional}，任何一步抛异常
 *       全部回滚（"操作日志清理失败"连累"图片清理"），故障面被放大。各步现在独立提交、
 *       独立 try/catch，失败只跳过该步并留 ERROR 日志，下一轮自动补齐（三步均幂等）。</li>
 *   <li><b>图片清理分批</b>：原实现一次 {@code selectList} 全量载入内存再逐个删，
 *       表大时 OOM / 长事务；现在按 {@value #IMAGE_BATCH_SIZE} 行/批循环。</li>
 * </ul>
 *
 * <p><b>2026-11-07 v3 修复（裂图，见 docs/archive/备份与清理链路评审与优化方案-v3-20261107.md）</b>：
 * 原实现在删行后还会 {@code file.delete()} 删掉物理文件。实测 {@code camera_images} 与
 * {@code defect_image_file} 的 {@code image_path} 是 100% 重叠（现场 9696/9696）——
 * 同一个 jpg 被两张表引用。而 {@code defect_image_file} 的记录要留 730 天
 * （归档任务搬进月表，月表 730 天 DROP），{@code camera_images} 只留 30 天。
 * 于是 T+30 天就把文件删了、记录却要留到 T+730 天，30~730 天之间的历史全部裂图。
 *
 * <p>现在磁盘文件的生命周期只有一个 owner：{@code cleanup-defect-images.sh} 按
 * {@code {yyyyMMdd}} 日期目录整目录删除（730 天，与月表 retain-days 同口径）。
 * 本类只负责让兼容表保持在「近 30 天」，不再碰磁盘。
 */
@Component
public class DataCleanupTask {

    private static final Logger log = LoggerFactory.getLogger(DataCleanupTask.class);

    /** 图片清理每批行数 */
    private static final int IMAGE_BATCH_SIZE = 1000;

    /** 操作日志清理每批行数（一次删 26 万行是长事务，会占住 undo 与行锁） */
    private static final int OPLOG_BATCH_SIZE = 5000;

    @Autowired
    private CameraImageMapper cameraImageMapper;

    @Autowired
    private FactProduction30minMapper factProduction30minMapper;

    @Autowired
    private FactProduction30minArchiveMapper factProduction30minArchiveMapper;

    @Autowired
    private SysOperationLogMapper sysOperationLogMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /**
     * 操作日志保留条数（2026-12-08）。
     *
     * <p>配置项 {@code app.cleanup.operation-log-keep-rows}，默认 50000。
     * 改成 0 或负数视为「本轮不清理」，避免误配把日志清空。
     */
    @org.springframework.beans.factory.annotation.Value("${app.cleanup.operation-log-keep-rows:50000}")
    private int keepOperationLogRows;

    /**
     * 数据清理定时任务。
     *
     * <p>cron 表达式走配置占位符 {@code ${app.cleanup.cron:0 0 2 * * ?}}，
     * 默认仍是每天 02:00。这样做的好处：
     * <ul>
     *   <li>运维可在 application.yml 或环境变量里调整执行时间，**无需重新打包**；</li>
     *   <li>排查问题时可临时改成高频（如 {@code 0 * * * * ?} 每分钟）快速验证清理链路，
     *       验证完再改回 —— 这正是 2026-10-27 定位
     *       {@code Unknown column 'image_id'} 那类问题时最需要的能力。</li>
     * </ul>
     */
    @Scheduled(cron = "${app.cleanup.cron:0 0 2 * * ?}")
    public void cleanupExpiredData() {
        // 心跳放在三个 runStep 之前：单步失败已被 runStep 吞掉，若把 touch 放最后，
        // 「第一步就抛异常」会导致心跳不写 → 巡检报失联，而实际调度正常。
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("system.data-cleanup");
        }
        LocalDate now = LocalDate.now();
        runStep("camera_images 清理", () -> cleanupExpiredImages(now.minusDays(30)));
        runStep("30min聚合归档", () -> archiveAndCleanupProductionData(now.minusMonths(3)));
        runStep("操作日志清理", () -> cleanupOperationLogs(keepOperationLogRows));
    }

    /** 单步执行包装：任何一步失败只跳过该步并留 ERROR 痕迹，不连累其余步骤 */
    private void runStep(String name, Runnable step) {
        try {
            step.run();
        } catch (Exception e) {
            log.error("[数据清理] {} 失败（本轮跳过，下一轮自动重试）: {}", name, e.getMessage(), e);
        }
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }

    /**
     * camera_images 兼容表清理：**只删行，不碰磁盘**（2026-11-07 v3 裂图修复）。
     *
     * <p>物理文件由 {@code cleanup-defect-images.sh} 按 730 天日期目录统一回收；
     * 这里若也删文件，会因为两张表共用同一 {@code image_path} 而让 30~730 天的
     * 历史记录变成「有记录无文件」。
     */
    private void cleanupExpiredImages(LocalDate deadline) {
        LocalDateTime deadlineTime = deadline.atTime(LocalTime.MAX);
        int totalRows = 0;
        while (true) {
            // 分批取（只取主键）：一次全量 selectList 在表大时会占满内存
            LambdaQueryWrapper<CameraImage> wrapper = new LambdaQueryWrapper<>();
            wrapper.select(CameraImage::getImageId)
                   .le(CameraImage::getCaptureTime, deadlineTime)
                   .last("LIMIT " + IMAGE_BATCH_SIZE);
            List<CameraImage> batch = cameraImageMapper.selectList(wrapper);
            if (batch.isEmpty()) {
                break;
            }
            List<Long> ids = batch.stream().map(CameraImage::getImageId).collect(Collectors.toList());
            Integer deleted = tx().execute(status -> cameraImageMapper.deleteBatchIds(ids));
            if (deleted == null || deleted == 0) {
                // 同一批行删不动还继续循环就是死循环：中止本轮，交给下一轮
                log.error("[数据清理] camera_images 批次删除 0 行（{} 行候选），中止本轮", ids.size());
                break;
            }
            totalRows += deleted;
            if (batch.size() < IMAGE_BATCH_SIZE) {
                break;
            }
        }
        log.info("[数据清理] camera_images 清理完成: 删除 {} 行（磁盘文件由 730 天清理脚本负责）", totalRows);
    }

    /** 30min 聚合数据归档（>3 个月搬入 archive 表后删源）。量级小（48 行/天/工位），单事务整搬 */
    private void archiveAndCleanupProductionData(LocalDate deadline) {
        tx().executeWithoutResult(status -> {
            LambdaQueryWrapper<FactProduction30min> wrapper = new LambdaQueryWrapper<>();
            wrapper.le(FactProduction30min::getBucketDate, deadline);
            List<FactProduction30min> expiredData = factProduction30minMapper.selectList(wrapper);
            if (expiredData.isEmpty()) {
                return;
            }
            for (FactProduction30min data : expiredData) {
                FactProduction30minArchive archive = new FactProduction30minArchive();
                archive.setLineId(data.getLineId());
                archive.setWorkstationId(data.getWorkstationId());
                archive.setBucketDate(Date.from(data.getBucketDate().atStartOfDay(ZoneId.systemDefault()).toInstant()));
                archive.setBucketIndex(data.getBucketIndex());
                String startTimeStr = data.getBucketDate().toString() + " " +
                        String.format("%02d", data.getBucketIndex() * 30 / 60) + ":" +
                        String.format("%02d", data.getBucketIndex() * 30 % 60) + ":00";
                archive.setStartTime(startTimeStr);
                archive.setEndTime(calculateEndTime(data.getBucketDate(), data.getBucketIndex()));
                archive.setTotalCount(data.getTotalCount());
                archive.setOkCount(data.getOkCount());
                archive.setNgCount(data.getNgCount());
                double yield = (data.getTotalCount() == null || data.getTotalCount() == 0) ? 0.0 :
                        (double) data.getOkCount() / data.getTotalCount();
                archive.setYieldRate(yield);
                archive.setArchiveTime(new Date());
                factProduction30minArchiveMapper.insert(archive);
            }
            factProduction30minMapper.delete(wrapper);
            log.info("[数据清理] 30min聚合归档完成: {} 行", expiredData.size());
        });
    }

    /**
     * 操作日志清理：<b>保留最近 N 条</b>（默认 50000），按条数而不是按时间。
     *
     * <p>★ 2026-12-08 改为按条数保留。原实现是「删掉 6 个月前的」，看起来没问题，
     * 但现场实测 <b>31.7 万行只覆盖 2026-11-07 ~ 12-08 共 32 天</b>（11 月 22.8 万行、
     * 12 月 8.9 万行）—— 一个月就写 22 万行，6 个月的门槛<b>永远等不到</b>，
     * 清理任务每天 02:00 跑一次却一行都没删掉，表只会无限膨胀（44.6MB 且在涨）。
     *
     * <p>按条数保留的好处是<b>容量可预期</b>：不管日志写多快，库里的量恒定在 5 万行左右，
     * 与写入速率解耦。代价是高频时期覆盖的时间窗会变短 —— 这正是「保留最近 5 万条」
     * 的字面含义，需要更长的历史时应该走归档而不是让主表撑着。
     *
     * <p>实现要点：
     * <ul>
     *   <li>先按主键倒序取第 N 条的 {@code log_id} 作为水位线，再删「小于水位线」的行 ——
     *       不要用 {@code NOT IN (SELECT ... LIMIT)}，MySQL 不支持在子查询里用 LIMIT
     *       直接这么写会报错，且全表扫描成本高。</li>
     *   <li>分批删除（{@value #OPLOG_BATCH_SIZE} 行/批）：一次删 26 万行是长事务，
     *       会长时间占着 undo 与行锁，影响白天业务。</li>
     *   <li>用 {@code log_id} 而不是 {@code operation_time} 做水位：主键有序、索引天然可用，
     *       避免「同一秒多行」造成的边界误差。</li>
     * </ul>
     */
    private void cleanupOperationLogs(int keepRows) {
        if (keepRows <= 0) {
            // 显式配 0/负数 = 本轮不清理。绝不能把它当成「保留 0 条」把日志清空。
            log.info("[数据清理] app.cleanup.operation-log-keep-rows={} 非正数，本轮跳过操作日志清理", keepRows);
            return;
        }
        int keep = keepRows;

        // 1) 取第 keep 条的 log_id 作为水位线（按主键倒序，命中 PRIMARY）
        LambdaQueryWrapper<SysOperationLog> boundaryQuery = new LambdaQueryWrapper<>();
        boundaryQuery.select(SysOperationLog::getLogId)
                     .orderByDesc(SysOperationLog::getLogId)
                     .last("LIMIT 1 OFFSET " + (keep - 1));
        List<SysOperationLog> boundary = sysOperationLogMapper.selectList(boundaryQuery);
        if (boundary.isEmpty()) {
            log.info("[数据清理] 操作日志 {} 行以内，无需清理（保留最近 {} 条）", keep, keep);
            return;
        }
        Long watermark = boundary.get(0).getLogId();

        // 2) 分批删除水位线以下的行
        int totalRows = 0;
        while (true) {
            LambdaQueryWrapper<SysOperationLog> delQuery = new LambdaQueryWrapper<>();
            delQuery.select(SysOperationLog::getLogId)
                    .lt(SysOperationLog::getLogId, watermark)
                    .last("LIMIT " + OPLOG_BATCH_SIZE);
            List<SysOperationLog> batch = sysOperationLogMapper.selectList(delQuery);
            if (batch.isEmpty()) {
                break;
            }
            List<Long> ids = batch.stream().map(SysOperationLog::getLogId).collect(Collectors.toList());
            Integer deleted = tx().execute(status -> sysOperationLogMapper.deleteBatchIds(ids));
            if (deleted == null || deleted == 0) {
                // 同一批删不动还继续循环就是死循环：中止本轮，交给下一轮
                log.error("[数据清理] 操作日志批次删除 0 行（{} 行候选），中止本轮", ids.size());
                break;
            }
            totalRows += deleted;
            if (batch.size() < OPLOG_BATCH_SIZE) {
                break;
            }
        }
        log.info("[数据清理] 操作日志清理完成: 删除 {} 行，保留最近 {} 条（水位 log_id={}）",
                totalRows, keep, watermark);
    }

    private String calculateEndTime(LocalDate bucketDate, Integer bucketIndex) {
        int hour = bucketIndex * 30 / 60;
        int min  = bucketIndex * 30 % 60;
        return String.format("%s %02d:%02d:00", bucketDate.toString(), hour, min);
    }
}
