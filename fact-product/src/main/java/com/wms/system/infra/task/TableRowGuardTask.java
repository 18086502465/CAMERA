package com.wms.system.infra.task;

import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import com.wms.system.infra.repository.TableRowGuardRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 表行数红线守卫任务（2026-12-11 新增）。
 *
 * <p><b>需求（2026-12-11 用户拍板）</b>：各表数据<b>尽量</b>不超过 100 万行（软上限，只告警不删），
 * <b>不能</b>超过 200 万行（硬上限，超限先备份再裁剪最旧）；明细表保留期维持 <b>31 天</b>不变。
 *
 * <p><b>现场实测（2026-12-11，wms-new 只读）暴露的三个问题</b>：
 * <ol>
 *   <li>{@code fact_camera_heartbeat} <b>391,555 行且没有任何清理任务</b>，
 *       峰值日增 24,663 行 → 保留 31 天约 76 万行（低于软上限）。这是当前最紧急的隐患，
 *       且它还是「检测总数」指标的唯一数据源。</li>
 *   <li>{@code defect_image_upload_log} 峰值日增 <b>166,192 行</b>（12-10），
 *       7 天保留按峰值约 116 万行 —— 越过软上限告警，低于硬上限不裁剪。</li>
 *   <li>日增量波动达 <b>33 倍</b>（12-10 36,569 行 vs 12-01 1,103 行），
 *       纯按天数保留无法保证行数上限 —— 必须「天数 + 行数」双阈值。</li>
 * </ol>
 *
 * <p><b>裁剪纪律（顺序不可颠倒）</b>：
 * <ol>
 *   <li>先按 {@code retain_days} 删超期行 —— 备份后删；</li>
 *   <li>若仍超 {@code hard_limit}，按时间列删<b>最旧</b>的行直到回到上限以下 ——
 *       删最旧而不是删最多，避免把高价值新数据裁掉；</li>
 *   <li>每步都是「先备份到 {@code bak_<表>_<yyyyMMddHHmm>}，再 DELETE」，
 *       且备份与删除在<b>同一事务</b>里 —— 备份成功但删除失败会留下重复数据，
 *       删除成功但备份失败就是数据丢失，两者都必须原子。</li>
 * </ol>
 *
 * <p><b>行数从哪来（2026-12-22 改）</b>：日常巡检用 {@code information_schema.TABLES.TABLE_ROWS}
 * <b>估算</b>（不扫表）。原实现每张表每天前后各做一次 {@code COUNT(1)}，现场 12-22 03:10 在
 * {@code defect_image_box}（148 万行）/ {@code camera_images}（144 万行）上全表扫与凌晨灌图争 IO，
 * 直接超时失败。现在：① 估算 &lt; 硬上限（200 万）→ 直接采用估算值，不扫表；
 * ② 估算 &gt; 硬上限 → 先精确 {@code COUNT(1)} 复核，确认超限才备份裁剪（估算偏高不会误删）；
 * ③ 本轮真的删了数据 → 结果按「before - 删除行数」推算，不额外再扫一遍全表。
 * 软上限（100 万）仍只告警不删，只是告警里用的是估算值。
 *
 * <p><b>软上限只告警不删</b>：{@code soft_limit}（默认 100 万）触发
 * {@code TABLE_ROW_SOFT_LIMIT} 事件，给运维留出处理窗口；只有 {@code hard_limit}
 * （默认 200 万）才真正裁剪。裁剪后自动解除告警。
 * <p>★ 用户明确接受「图片表保留 31 天按峰值约 113 万行」—— 会持续触发软上限告警，
 * 这是预期行为，不是故障。
 */
@Component
public class TableRowGuardTask {

    private static final Logger log = LoggerFactory.getLogger(TableRowGuardTask.class);

    /** 任务心跳键 */
    public static final String TASK_KEY = "system.table-row-guard";

    /** 软上限告警类型 */
    public static final String EVENT_SOFT = "TABLE_ROW_SOFT_LIMIT";

    /** 硬上限裁剪告警类型 */
    public static final String EVENT_HARD = "TABLE_ROW_HARD_LIMIT_TRIMMED";

    private final TableRowGuardRepository guardRepository;
    private final TransactionTemplate transactionTemplate;

    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    /** 单表单轮最多裁剪的行数（防止一次删太多把库拖死，剩余留给下一轮） */
    @Value("${app.guard.row-limit.max-trim-per-run:200000}")
    private int maxTrimPerRun;

    public TableRowGuardTask(TableRowGuardRepository guardRepository,
                             PlatformTransactionManager transactionManager) {
        this.guardRepository = guardRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 每日 03:10（错开 02:45 统计聚合，确保聚合已读到完整明细） */
    @Scheduled(cron = "${app.guard.row-limit.cron:0 10 3 * * ?}")
    public void scheduledCheck() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch(TASK_KEY);
        }
        Map<String, Object> stat = runOnce();
        log.info("[行数守卫] 完成: {}", stat);
    }

    /** 执行一轮巡检（定时与手动共用） */
    public Map<String, Object> runOnce() {
        Map<String, Object> stat = TableRowGuardRepository.newStat();
        List<Map<String, Object>> guards = guardRepository.listGuards();
        List<Map<String, Object>> details = new ArrayList<>();
        int softHits = 0;
        int hardHits = 0;
        int trimmedTotal = 0;

        for (Map<String, Object> g : guards) {
            String table = String.valueOf(g.get("tableName"));
            String timeCol = String.valueOf(g.get("timeColumn"));
            long softLimit = toLong(g.get("softLimit"), 1000000L);
            long hardLimit = toLong(g.get("hardLimit"), 2000000L);
            int retainDays = (int) toLong(g.get("retainDays"), 0L);
            int backupRetainDays = (int) toLong(g.get("backupRetainDays"), 90L);
            boolean backupEnabled = toLong(g.get("backupEnabled"), 1L) == 1L;
            long guardId = toLong(g.get("guardId"), 0L);

            Map<String, Object> d = new LinkedHashMap<>();
            d.put("table", table);
            try {
                if (!guardRepository.tableExists(table)) {
                    d.put("status", "SKIPPED");
                    d.put("reason", "表不存在");
                    details.add(d);
                    continue;
                }

                // 2026-12-22：先取估算值（不扫表）；估算超过硬上限才精确 COUNT 复核。
                long est = guardRepository.estimateRows(table);
                long before;
                boolean exactCounted;
                if (est < 0 || est > hardLimit) {
                    before = guardRepository.countRows(table);
                    exactCounted = true;
                } else {
                    before = est;
                    exactCounted = false;
                }
                d.put("rowsBefore", before);
                d.put("rowsExact", exactCounted);
                long deleted = 0L;

                // ① 按天数裁剪（retain_days > 0 才做）
                if (retainDays > 0) {
                    LocalDateTime cutoff = LocalDateTime.now().minusDays(retainDays);
                    int n = backupThenDelete(table, timeCol,
                            timeCol + " < ?", Collections.singletonList(Timestamp.valueOf(cutoff)),
                            backupEnabled, "超保留期 " + retainDays + " 天");
                    deleted += n;
                    d.put("deletedByAge", n);
                }

                // ② 按行数兜底裁剪：删最旧，直到回到 hardLimit 以下
                long afterAge = before - deleted;
                if (afterAge > hardLimit) {
                    long keep = Math.max(1L, hardLimit - 1);
                    int n = trimOldest(table, timeCol, keep, backupEnabled,
                            "超硬上限 " + hardLimit + " 行");
                    deleted += n;
                    d.put("deletedByLimit", n);
                }

                // 有删除时按「before - 删除行数」推算即可（不再扫全表；before 为估算时结果同为估算口径）。
                // 无删除时直接沿用 before，等于把「删前」的估算值沿用到告警判定。
                long after = deleted > 0 ? Math.max(0L, before - deleted) : before;
                d.put("rowsAfter", after);
                d.put("deleted", deleted);
                trimmedTotal += deleted;

                // ③ 告警：软上限只报不删；裁剪后自动解除
                if (after > softLimit) {
                    softHits++;
                    d.put("status", after > hardLimit ? "OVER_HARD" : "OVER_SOFT");
                    reportSoft(table, after, softLimit, hardLimit);
                } else {
                    d.put("status", "OK");
                    markRecovered(table);
                }
                if (deleted > 0) {
                    hardHits++;
                    reportTrimmed(table, before, after, deleted);
                }

                // ④ 清理超期备份表
                List<String> dropped = dropExpiredBackups(table, backupRetainDays);
                if (!dropped.isEmpty()) {
                    d.put("droppedBackups", dropped);
                }

                if (guardId > 0) {
                    guardRepository.updateCheckResult(guardId, after);
                }
            } catch (Exception e) {
                // 单表失败不连累其余表（与 DataCleanupTask 同纪律）
                d.put("status", "FAILED");
                d.put("error", e.getMessage());
                log.error("[行数守卫] {} 处理失败（其余表继续）: {}", table, e.getMessage(), e);
            }
            details.add(d);
        }

        stat.put("checked", guards.size());
        stat.put("softHits", softHits);
        stat.put("hardHits", hardHits);
        stat.put("trimmedTotal", trimmedTotal);
        stat.put("details", details);
        return stat;
    }

    // ==================== 备份 + 删除（同一事务） ====================

    /**
     * 备份后删除，<b>同一事务</b>。
     *
     * <p>原子性是硬要求：备份成功但删除失败 → 数据重复（可接受，下轮重试）；
     * 删除成功但备份失败 → <b>数据永久丢失</b>（不可接受）。
     * 所以备份失败必须让整个事务回滚。
     */
    private int backupThenDelete(String table, String timeCol, String where,
                                 List<Object> params, boolean backupEnabled, String reason) {
        return transactionTemplate.execute(status -> {
            // ★ 2026-12-14：先判「有没有东西要删」，0 行直接返回。
            //   原因：ensureBackupTable 是 DDL（CREATE TABLE，隐式提交、不可回滚），
            //   在没有超期数据的日子里也会建出一张 0 行 bak_* 表，且 backup_retain_days
            //   （90/180 天）之前不会被清理 —— 实测现场每天 3 张、上线 4 天已积累 9 张空表。
            //   空表既没有恢复价值，又让「备份表数量」这个观测指标失真。
            long pending = guardRepository.countWhere(table, where, params);
            if (pending <= 0) {
                log.info("[行数守卫] {} 无需处理：待删 0 行（原因：{}）", table, reason);
                return 0;
            }
            if (backupEnabled) {
                String backup = guardRepository.ensureBackupTable(table, LocalDateTime.now());
                int backed = guardRepository.backupRows(table, backup, where, params, reason);
                if (backed != pending) {
                    // 两次查询之间可能有并发写入；备份与删除用同一个 WHERE，不会漏删，
                    // 只是「备份行数」与「删除行数」可能差几行，记下来便于对账。
                    log.warn("[行数守卫] {} 备份 {} 行与待删 {} 行不一致（并发写入），以实际备份为准",
                            table, backed, pending);
                }
                log.info("[行数守卫] {} 备份 {} 行到 {}（原因：{}）", table, backed, backup, reason);
            }
            int deleted = guardRepository.deleteRows(table, where, params);
            log.info("[行数守卫] {} 删除 {} 行（原因：{}）", table, deleted, reason);
            return deleted;
        });
    }

    /**
     * 按行数裁剪最旧的行。
     *
     * <p>先查出「保留 keepRows 行」对应的时间水位，再用
     * {@code WHERE time_col < 水位} 备份并删除。
     *
     * <p>★ 不能把「子查询取水位」直接写进 DELETE —— MySQL 不允许
     * 「删除的表同时出现在子查询里」（ERROR 1093），必须先查再删。
     *
     * <p>单轮最多删 {@code maxTrimPerRun} 行 —— 一次删几十万行会长时间占住 undo
     * 与行锁，影响白天业务；剩余留给下一轮（任务每天跑，几天内自然收敛）。
     * 实现上把水位按「保留 hardLimit + maxTrimPerRun 行」取，一次删不超过上限。
     */
    private int trimOldest(String table, String timeCol, long keepRows,
                           boolean backupEnabled, String reason) {
        // 水位按「保留 keepRows + maxTrimPerRun」取，保证单轮删除量有界
        long offset = Math.max(0L, keepRows - 1 + maxTrimPerRun);
        Object watermark = guardRepository.watermarkAtOffset(table, timeCol, offset);
        if (watermark == null) {
            // 表行数不足 offset+1：说明即使全删也超不了多少，交给下一轮
            return 0;
        }
        List<Object> params = new ArrayList<>();
        params.add(watermark);
        return backupThenDelete(table, timeCol, timeCol + " < ?", params, backupEnabled, reason);
    }

    /** DROP 超期备份表 */
    private List<String> dropExpiredBackups(String table, int backupRetainDays) {
        List<String> dropped = new ArrayList<>();
        if (backupRetainDays <= 0) {
            return dropped;
        }
        LocalDateTime cutoff = LocalDateTime.now().minusDays(backupRetainDays);
        for (String backup : guardRepository.listBackupTables(table)) {
            LocalDateTime stamp = guardRepository.parseBackupStamp(backup);
            // 解析失败一律跳过 —— 宁可多留几张备份表，也绝不误删
            if (stamp == null || !stamp.isBefore(cutoff)) {
                continue;
            }
            try {
                guardRepository.dropBackupTable(backup);
                dropped.add(backup);
                log.info("[行数守卫] 超期备份表已删除: {}", backup);
            } catch (Exception e) {
                log.error("[行数守卫] 删除备份表 {} 失败: {}", backup, e.getMessage());
            }
        }
        return dropped;
    }

    // ==================== 告警 ====================

    private void reportSoft(String table, long rows, long softLimit, long hardLimit) {
        if (exceptionEventPort == null) {
            return;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("table", table);
        detail.put("rows", rows);
        detail.put("softLimit", softLimit);
        detail.put("hardLimit", hardLimit);
        String msg = "表 " + table + " 现在有 " + rows + " 行，已超过软上限 " + softLimit
                + " 行（硬上限 " + hardLimit + " 行）。再涨到硬上限时会自动备份并删掉最旧的数据，"
                + "请确认保留天数是不是设得太大了。";
        exceptionEventPort.report(
                ExceptionCategory.SERVER,
                EVENT_SOFT,
                rows > hardLimit ? ExceptionSeverity.HIGH : ExceptionSeverity.WARNING,
                "table:" + table,
                "表数据太多：" + table,
                msg,
                detail,
                "在行数守卫配置里检查这张表的保留天数；需要留更久的历史请走归档，别让主表一直涨。",
                null, null);
    }

    private void reportTrimmed(String table, long before, long after, long deleted) {
        if (exceptionEventPort == null) {
            return;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("table", table);
        detail.put("rowsBefore", before);
        detail.put("rowsAfter", after);
        detail.put("deleted", deleted);
        String msg = "表 " + table + " 已自动清理旧数据：" + before + " → " + after + " 行（删除 " + deleted
                + " 行）。删之前已备份到 bak_" + table + "_<时间>，备份表到期后会自动删除。";
        exceptionEventPort.report(
                ExceptionCategory.SERVER,
                EVENT_HARD,
                ExceptionSeverity.WARNING,
                "table-trim:" + table,
                "表数据已自动清理：" + table,
                msg,
                detail,
                "确认清理的数据是否符合预期；需要恢复的话从备份表导回去。",
                null, null);
    }

    private void markRecovered(String table) {
        if (exceptionEventPort == null) {
            return;
        }
        try {
            int n = exceptionEventPort.markRecovered("table:" + table, EVENT_SOFT);
            if (n > 0) {
                log.info("[行数守卫] {} 行数回落到软上限以下，自动解除告警", table);
            }
        } catch (Exception e) {
            log.warn("[行数守卫] 解除 {} 告警失败: {}", table, e.getMessage());
        }
    }

    private static long toLong(Object v, long fallback) {
        if (v == null) {
            return fallback;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}
