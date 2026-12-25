package com.wms.analytics.infra.task;

import com.wms.analytics.infra.repository.AnomalyAlertRepository;
import com.wms.analytics.infra.repository.StatsRollupRepository;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统计对比预聚合任务（2026-12-11 新增）。
 *
 * <p><b>调度时间 02:45</b>（用户拍板）：错开 01:00 数据库全量备份 / 02:00 DataCleanupTask
 * / 02:30 图片归档 / 02:40 上传流水清理。它必须排在图片归档<b>之后</b> ——
 * 归档会把 31 天前的明细搬进月表，聚合若跑在归档前，读到的明细窗口与归档后不一致。
 *
 * <p><b>处理范围</b>：T-1 全天 + 滚动重算近 {@code lookback-days}（默认 3）天。
 * 滚动重算是必须的：心跳累计计数的差分依赖「上一条心跳」，相机补传或计数器修正会让
 * 昨天已算过的桶变化；只算 T-1 会留下永久性偏差。
 *
 * <p><b>成功判定（血泪教训）</b>：现有 {@code analytics_aggregation_job} 每天 02:00
 * 状态 SUCCESS 却产出 0 行（源表无人写入），任务"成功"但完全没干活 ——
 * 这是最危险的失败模式。本任务<b>产出行数为 0 一律记 FAILED</b> 并落运维告警，
 * 同时在 {@code stats_rollup_job.zero_rows_flag} 打标。
 * （2026-12-22 补充：先查区间源明细是否有数据 —— 源表本来就没数据时记 SKIPPED 不告警，
 * 见 {@code runRollup} 第 ③ 步；只有「源表有数据却聚合出 0 行」才算 FAILED。）
 *
 * <p><b>周 / 月表由日表上卷</b>，不重扫明细 —— 日表已是相机×班次粒度，上卷成本极低。
 * 季度不建表，由月表在查询侧 GROUP BY。
 *
 * <p><b>心跳小时表 {@code agg_heartbeat_hour}（2026-12-11 新增）</b>：与八张
 * {@code agg_stats_*} 同一个任务产出，但它<b>不可由明细重建</b> ——
 * 心跳明细 31 天后被守卫裁剪且<b>没有归档月表</b>，漏跑的那几天一旦明细被裁掉就永久丢失。
 * 因此定时任务在常规滚动重算之外，额外跑一次 {@link #catchUpHeartbeatHour()} 补漏；
 * 水位落后超过 31 天时<b>必须告警</b>，不能静默跳过。
 */
@Component
public class StatsRollupTask {

    private static final Logger log = LoggerFactory.getLogger(StatsRollupTask.class);

    /** 任务心跳键 */
    public static final String TASK_KEY = "analytics.stats-rollup";

    /** 失败告警类型（与 DAILY_REPORT_FAILED 同一套纪律） */
    public static final String ALERT_TYPE = "STATS_ROLLUP_FAILED";

    private final StatsRollupRepository rollupRepository;
    private final AnomalyAlertRepository anomalyAlertRepository;
    private final TransactionTemplate transactionTemplate;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /** 滚动重算天数（含 T-1） */
    @Value("${app.stats.rollup.lookback-days:3}")
    private int lookbackDays;

    /**
     * 心跳明细保留天数（与 {@code sys_table_row_guard} 里
     * {@code fact_camera_heartbeat} 的 {@code retain_days} 必须一致）。
     *
     * <p>用于判断「心跳小时表水位落后是否已经越过明细保留期」—— 越过即意味着
     * 那段历史已被守卫裁掉、永久补不回来，必须告警。
     */
    @Value("${app.stats.rollup.heartbeat-detail-retain-days:31}")
    private int heartbeatDetailRetainDays;

    public StatsRollupTask(StatsRollupRepository rollupRepository,
                           AnomalyAlertRepository anomalyAlertRepository,
                           PlatformTransactionManager transactionManager) {
        this.rollupRepository = rollupRepository;
        this.anomalyAlertRepository = anomalyAlertRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 每日 02:45（错开 01:00 备份 / 02:00 清理 / 02:30 归档 / 02:40 上传流水） */
    @Scheduled(cron = "${app.stats.rollup.cron:0 45 2 * * ?}")
    public void scheduledRollup() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch(TASK_KEY);
        }
        LocalDate endDate = LocalDate.now().minusDays(1);
        LocalDate startDate = endDate.minusDays(Math.max(0, lookbackDays - 1));
        Map<String, Object> stat = runRollup(startDate, endDate, "SCHEDULE");
        // 心跳小时表是唯一「不可由明细重建」的产物，必须单独补漏（见 catchUpHeartbeatHour）
        stat.put("heartbeatCatchUp", catchUpHeartbeatHour());
        log.info("[统计聚合] 完成: {}", stat);
    }

    /**
     * 心跳小时表补漏（2026-12-11 新增）。
     *
     * <p><b>为什么只有它需要补漏</b>：八张 {@code agg_stats_*} 都能由明细重建
     * （{@link #backfill}），漏跑几天只需重跑；<b>但心跳明细 31 天后会被守卫裁剪、
     * 且心跳没有归档月表</b> —— {@code agg_heartbeat_hour} 漏跑的那几天，
     * 一旦明细被裁掉就<b>永久补不回来</b>。
     *
     * <p><b>做法</b>：从本表水位（最大 {@code hour_bucket}）的下一小时起，逐日补到 T-1。
     * 起点再与「明细最早时间」取较晚者 —— 明细已被裁掉的日子补不了，
     * 硬跑只会扫空表。水位落后超过 31 天时，超出部分同样补不回来，
     * 这时<b>必须告警</b>而不是静默跳过。
     *
     * @return 补漏统计；无需补漏时 {@code status=SKIPPED}
     */
    public Map<String, Object> catchUpHeartbeatHour() {
        Map<String, Object> stat = new LinkedHashMap<>();
        try {
            LocalDateTime watermark = rollupRepository.latestHeartbeatHour();
            LocalDateTime to = LocalDate.now().atStartOfDay();
            LocalDateTime from = watermark == null ? null : watermark.plusHours(1);

            LocalDateTime earliest = rollupRepository.earliestHeartbeatTime();
            if (earliest != null) {
                // 明细最早时间对齐到整点，且不早于它 —— 再早的已经被裁掉了
                LocalDateTime earliestHour = earliest.withMinute(0).withSecond(0).withNano(0);
                from = (from == null || from.isBefore(earliestHour)) ? earliestHour : from;
            }

            if (from == null || !from.isBefore(to)) {
                stat.put("status", "SKIPPED");
                stat.put("message", "心跳小时表无缺口");
                return stat;
            }

            // 缺口超过明细保留期 → 超出部分永久丢失，必须让人知道
            LocalDateTime retentionFloor = LocalDateTime.now().minusDays(heartbeatDetailRetainDays);
            if (from.isBefore(retentionFloor)) {
                String msg = String.format(
                        "心跳小时表水位落后到 %s，已早于明细保留期（%d 天）—— %s 之前的心跳历史"
                                + "已被守卫裁剪且无归档月表，**永久无法回补**。请核查聚合任务此前是否长期失败",
                        from, heartbeatDetailRetainDays, retentionFloor.toLocalDate());
                log.error("[统计聚合] {}", msg);
                raiseFailureAlert(from.toLocalDate(), LocalDate.now().minusDays(1), msg);
                stat.put("lostBefore", retentionFloor.toString());
                from = retentionFloor;
            }

            int days = 0;
            int rows = 0;
            LocalDateTime cursor = from;
            while (cursor.isBefore(to)) {
                LocalDateTime next = cursor.plusDays(1);
                if (next.isAfter(to)) {
                    next = to;
                }
                rows += rollupRepository.rebuildHeartbeatHour(cursor, next);
                days++;
                cursor = next;
            }
            stat.put("status", "SUCCESS");
            stat.put("days", days);
            stat.put("rows", rows);
            stat.put("from", from.toString());
            stat.put("to", to.toString());
            return stat;
        } catch (Exception e) {
            // 补漏失败不能连累主流程（主流程已完成并记录），但必须留下痕迹
            stat.put("status", "FAILED");
            stat.put("error", e.getMessage());
            log.error("[统计聚合] 心跳小时表补漏失败: {}", e.getMessage(), e);
            return stat;
        }
    }

    /**
     * 执行一轮聚合（定时与手动共用）。
     *
     * @param startDate     起始日（含）
     * @param endDate       结束日（含）
     * @param triggerSource SCHEDULE / MANUAL / BACKFILL
     * @return 执行统计
     */
    public Map<String, Object> runRollup(LocalDate startDate, LocalDate endDate, String triggerSource) {
        Map<String, Object> stat = new LinkedHashMap<>();
        stat.put("startDate", startDate.toString());
        stat.put("endDate", endDate.toString());
        stat.put("triggerSource", triggerSource);

        // 表不齐备直接失败：宁可报错也不要写半截数据
        if (!rollupRepository.allRollupTablesReady()) {
            String msg = "agg_stats_* 八张聚合表 + agg_heartbeat_hour 未齐备，"
                    + "请先执行 16_stats_rollup.sql 与 17_heartbeat_hour.sql";
            stat.put("status", "FAILED");
            stat.put("message", msg);
            raiseFailureAlert(startDate, endDate, msg);
            log.error("[统计聚合] {}", msg);
            return stat;
        }

        Long jobId = null;
        try {
            jobId = transactionTemplate.execute(status ->
                    rollupRepository.createJob("ROLLUP_30M", startDate, endDate, triggerSource));

            // ① 30 分钟层 + ①b 心跳小时层：都扫明细，**按日分块**执行。
            //    ★ 2026-12-11 现场实测修正：原来整段区间一条 SQL 跑完，backfill 传整月时
            //      单条 INSERT...SELECT 要 13.7 秒，超过连接 10 秒无响应即被断开的阈值
            //      （Communications link failure / last packet 10,040 ms ago）——
            //      整轮聚合失败，且心跳小时表会留下「删了一部分、写了一半」的残缺数据。
            //      按日分块后单条 SQL 实测 1.23 秒，7 天是 11 秒（同样会断），
            //      所以粒度必须是**单日**，不能是「几天一批」。
            //    代价：每块多读 1 天算差分基准（读窗口向前多读 1 天），
            //      30 天约多扫 30 天心跳 —— 实测单日 1.2 秒，可接受。
            int q30 = 0;
            int d30 = 0;
            int hb = 0;
            int chunks = 0;
            LocalDate cursor = startDate;
            while (!cursor.isAfter(endDate)) {
                LocalDateTime chunkFrom = cursor.atStartOfDay();
                LocalDateTime chunkTo = cursor.plusDays(1).atStartOfDay();
                q30 += rollupRepository.rebuildQuality30m(chunkFrom, chunkTo);
                d30 += rollupRepository.rebuildDefect30m(chunkFrom, chunkTo);
                hb += rollupRepository.rebuildHeartbeatHour(chunkFrom, chunkTo);
                chunks++;
                cursor = cursor.plusDays(1);
            }
            stat.put("chunks", chunks);

            // ② 日 / 周 / 月：逐级上卷，不再碰明细
            int qDay = rollupRepository.rollupQualityDay(startDate, endDate);
            int dDay = rollupRepository.rollupDefectDay(startDate, endDate);
            int qWeek = rollupRepository.rollupQualityWeek(startDate, endDate);
            int dWeek = rollupRepository.rollupDefectWeek(startDate, endDate);
            int qMonth = rollupRepository.rollupQualityMonth(startDate, endDate);
            int dMonth = rollupRepository.rollupDefectMonth(startDate, endDate);

            stat.put("quality30m", q30);
            stat.put("defect30m", d30);
            stat.put("heartbeatHour", hb);
            stat.put("qualityDay", qDay);
            stat.put("defectDay", dDay);
            stat.put("qualityWeek", qWeek);
            stat.put("defectWeek", dWeek);
            stat.put("qualityMonth", qMonth);
            stat.put("defectMonth", dMonth);

            // ③ 成功判定：三层明细聚合全为 0 才算失败。
            //    ★ 只看 q30/d30 会漏掉「心跳小时表悄悄不更新」—— 而它恰恰是唯一
            //    不可重建的产物，漏更新等于永久丢历史。
            boolean zeroRows = (q30 == 0 && d30 == 0 && hb == 0);
            stat.put("zeroRows", zeroRows);

            if (zeroRows) {
                // ★ 2026-12-22：0 行不等于失败 —— 先看源明细在这段区间是否本来就没数据。
                //   188 演示机整库只有 2 条心跳（12-14）与 1 张图（12-15），每天 02:45 扫
                //   T-1~T-3 恒为 0 行，却每天报 HIGH「统计对比数据汇总失败」。
                //   源表没数据 → 记 SKIPPED（zero_rows_flag=0）+ 恢复历史告警，不打扰现场；
                //   源表有数据却聚合出 0 行 → 仍是 FAILED + HIGH（真故障，如聚合 SQL 写错/表缺列）。
                LocalDateTime rangeFrom = startDate.atStartOfDay();
                LocalDateTime rangeTo = endDate.plusDays(1).atStartOfDay();
                if (!rollupRepository.hasSourceDetail(rangeFrom, rangeTo)) {
                    String skipMsg = String.format(
                            "区间 %s ~ %s 源明细（心跳/图片）无任何数据，本轮跳过（非故障）",
                            startDate, endDate);
                    stat.put("status", "SKIPPED");
                    stat.put("message", skipMsg);
                    finish(jobId, "SKIPPED", 0, 0, 0, false, skipMsg, null);
                    resolveFailureAlert();
                    log.info("[统计聚合] {}", skipMsg);
                    return stat;
                }
                String msg = String.format(
                        "区间 %s ~ %s 产出 0 行（30m 质量 %d / 缺陷 %d / 心跳小时 %d），但源明细有数据。"
                                + "请检查 fact_camera_heartbeat 与 defect_image_file 在该区间的数据是否被中间步骤过滤掉了",
                        startDate, endDate, q30, d30, hb);
                stat.put("status", "FAILED");
                stat.put("message", msg);
                finish(jobId, "FAILED", q30, d30, hb, true, msg, null);
                raiseFailureAlert(startDate, endDate, msg);
                log.error("[统计聚合] {}", msg);
                return stat;
            }

            String msg = String.format("30m 质量 %d / 缺陷 %d / 心跳小时 %d；日 %d/%d；周 %d/%d；月 %d/%d",
                    q30, d30, hb, qDay, dDay, qWeek, dWeek, qMonth, dMonth);
            stat.put("status", "SUCCESS");
            stat.put("message", msg);
            finish(jobId, "SUCCESS", q30, d30, hb, false, msg, null);
            resolveFailureAlert();
            log.info("[统计聚合] {} ~ {} 完成：{}", startDate, endDate, msg);
            return stat;

        } catch (Exception e) {
            String msg = String.format("区间 %s ~ %s 聚合异常：%s", startDate, endDate, e.getMessage());
            stat.put("status", "FAILED");
            stat.put("message", msg);
            if (jobId != null) {
                finish(jobId, "FAILED", 0, 0, 0, false, msg, stackOf(e));
            }
            raiseFailureAlert(startDate, endDate, msg);
            log.error("[统计聚合] {}", msg, e);
            return stat;
        }
    }

    /**
     * 一次性回补历史（首次上线用，<b>必须手动触发</b>）。
     *
     * <p>从明细最早时间起逐月回补 —— 不能一次跑全区间：心跳差分要扫全表，
     * 跨年单条 SQL 会拖死数据库。按月切分后每段独立事务，失败只影响该月。
     *
     * <p><b>两步顺序不可颠倒</b>：
     * <ol>
     *   <li>先跑主表区间（{@link #runRollup}）—— 它按自然日整段 DELETE 再重建；</li>
     *   <li>再逐月跑归档月表（{@link StatsRollupRepository#rebuildQuality30mFromArchive}）——
     *       归档月只按<b>实际覆盖的桶范围</b>合并，不会覆盖主表已算好的心跳差分。</li>
     * </ol>
     * 反过来先跑归档月，会被主表那一轮的整段 DELETE 抹掉。
     *
     * <p>★ <b>归档月的口径边界</b>：{@code fact_camera_heartbeat} <b>没有归档月表</b>，
     * 所以 31 天前的历史只有「缺陷数」「缺陷类型」两个报表有数据，
     * 「检测总数」「NG率」补不回来（心跳明细已被守卫按 31 天裁剪）。
     *
     * <p>★ <b>心跳小时表同样只能回补明细现存窗口</b>（现场实测明细起于 2026-11-21）——
     * 更早的心跳已被裁剪且无归档，{@code agg_heartbeat_hour} 从部署之日起向后积累，
     * <b>过去的空白补不回来</b>。所以部署后必须<b>立即</b>跑一次 backfill，
     * 否则等 03:10 守卫裁剪时，尚未聚合的那批明细会被删掉。
     *
     * @param triggerSource MANUAL / BACKFILL
     * @return 执行统计（含归档月回补结果）
     */
    public Map<String, Object> backfill(String triggerSource) {
        Map<String, Object> stat = new LinkedHashMap<>();
        LocalDateTime earliest = rollupRepository.earliestDetailTime();
        if (earliest == null) {
            stat.put("status", "SKIPPED");
            stat.put("message", "明细表与归档月表均为空，无需回补");
            return stat;
        }

        // ① 主表区间逐月回补
        LocalDate cursor = earliest.toLocalDate();
        LocalDate last = LocalDate.now().minusDays(1);
        int months = 0;
        int failed = 0;
        while (!cursor.isAfter(last)) {
            LocalDate monthEnd = cursor.withDayOfMonth(cursor.lengthOfMonth());
            if (monthEnd.isAfter(last)) {
                monthEnd = last;
            }
            Map<String, Object> r = runRollup(cursor, monthEnd, triggerSource);
            if ("SUCCESS".equals(r.get("status"))) {
                months++;
            } else {
                failed++;
            }
            cursor = monthEnd.plusDays(1);
        }

        // ② 归档月表逐月回补（必须排在主表之后，否则会被整段 DELETE 抹掉）
        List<String> archiveMonths = rollupRepository.listArchiveMonths();
        int archiveOk = 0;
        int archiveFailed = 0;
        List<Map<String, Object>> archiveDetails = new ArrayList<>();
        for (String month : archiveMonths) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("month", month);
            try {
                int q = rollupRepository.rebuildQuality30mFromArchive(month);
                int b = rollupRepository.rebuildDefect30mFromArchive(month);
                d.put("qualityRows", q);
                d.put("defectRows", b);
                d.put("status", (q + b) > 0 ? "SUCCESS" : "SKIPPED");
                if ((q + b) > 0) {
                    archiveOk++;
                }
            } catch (Exception e) {
                archiveFailed++;
                d.put("status", "FAILED");
                d.put("error", e.getMessage());
                log.error("[统计聚合] 归档月 {} 回补失败（其余月份继续）: {}", month, e.getMessage(), e);
            }
            archiveDetails.add(d);
        }
        stat.put("archiveMonths", archiveMonths.size());
        stat.put("archiveOk", archiveOk);
        stat.put("archiveFailed", archiveFailed);
        stat.put("archiveDetails", archiveDetails);

        stat.put("status", (failed == 0 && archiveFailed == 0) ? "SUCCESS" : "PARTIAL");
        stat.put("months", months);
        stat.put("failedMonths", failed);
        stat.put("from", earliest.toLocalDate().toString());
        stat.put("to", last.toString());
        if (!archiveMonths.isEmpty()) {
            stat.put("archiveNote", "归档月无心跳数据：检测总数/OK/NG 补不回来，"
                    + "历史月份只有缺陷数与缺陷类型可用");
        }
        stat.put("heartbeatNote", "心跳小时表 agg_heartbeat_hour 只能回补心跳明细现存窗口"
                + "（明细保留 31 天且无归档月表）——更早的小时历史补不回来，从本次部署起向后积累");
        return stat;
    }

    private void finish(Long jobId, String status, int qualityRows, int defectRows, int heartbeatRows,
                        boolean zeroRows, String message, String errorDetail) {
        if (jobId == null) {
            return;
        }
        try {
            rollupRepository.finishJob(jobId, status, qualityRows, defectRows, heartbeatRows,
                    zeroRows, message, errorDetail);
        } catch (Exception e) {
            // 结任务失败不能掩盖主流程结果
            log.warn("[统计聚合] 写任务记录失败（不影响聚合结果）: {}", e.getMessage());
        }
    }

    /** 成功后自动恢复历史失败告警（同 (0,0,type) 行内更新） */
    private void resolveFailureAlert() {
        try {
            Long alertId = anomalyAlertRepository.findUnresolvedAlertId(0, 0, ALERT_TYPE);
            if (alertId != null) {
                anomalyAlertRepository.resolveCameraAlert(alertId, "AUTO_RECOVER");
            }
        } catch (Exception e) {
            log.warn("[统计聚合] 恢复 {} 告警失败（不影响聚合）: {}", ALERT_TYPE, e.getMessage());
        }
    }

    private void raiseFailureAlert(LocalDate startDate, LocalDate endDate, String reason) {
        try {
            // ★ 2026-12-25：失败原因（如 JDBC 断链）可能夹带整条 SQL 全文，
            //   关键信息（错误类型 + 失败区间）必须落在前 500 字，尾部冗余长文本裁掉。
            String body = "汇总 " + startDate + " 到 " + endDate + " 的统计对比数据时出错：" + reason
                    + "。统计对比页面会改为临时计算、打开变慢；可以在「系统配置」里手动重新汇总，重跑不会产生重复数据。";
            anomalyAlertRepository.insertCameraAlert(0, 0, ALERT_TYPE, "HIGH",
                    "统计对比数据汇总失败：" + startDate + " ~ " + endDate, clip(body, 500));
        } catch (Exception e) {
            log.error("[统计聚合] 写入 {} 告警失败: {}", ALERT_TYPE, e.getMessage());
        }
    }

    /** 告警正文截断（关键信息前置，超长尾部丢弃） */
    static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String stackOf(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        String s = sw.toString();
        return s.length() <= 4000 ? s : s.substring(0, 4000);
    }
}
