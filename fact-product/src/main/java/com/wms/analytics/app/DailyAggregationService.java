package com.wms.analytics.app;

import com.wms.analytics.infra.repository.AnalyticsAggregationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 日聚合应用服务（2026-12-12 从 {@code LineAnalyticsController} 迁出）。
 *
 * <p><b>为什么单独成类</b>：这段逻辑原来是 Controller 内的 11 个私有方法 + 7 个并发状态字段，
 * 与「查询 / 看板 CRUD / Excel 导出」混在一个 2354 行的类里。它的关注点与 HTTP 协议无关：</p>
 * <ul>
 *   <li>调度判定（到点了没 / 今天跑过没 / 失败要不要重试）</li>
 *   <li>异步执行编排（提交到单线程执行器、任务状态落库、成功后回写水位）</li>
 *   <li>事务原子性（两张日聚合表的 DELETE+INSERT 必须在一个短事务里）</li>
 *   <li>限流保护（陈旧触发 10 分钟、孤儿清理 1 小时、失败重试 10 分钟）</li>
 * </ul>
 *
 * <p><b>迁移原则：逻辑一字未改。</b>方法体、注释、并发保护、节流阈值全部原样搬移，
 * 只改了「who」—— 从 Controller 私有方法变成 app 服务的公开方法。这样回归面积
 * 收敛到「调用关系」而不是「业务行为」，{@code compare_structure.py} 可证明
 * 响应结构零差异。</p>
 *
 * <p><b>依赖方向</b>：{@code api → app → infra/repository}，符合规范 N1 §2。
 * 本类不依赖任何 HTTP 类型（无 {@code HttpServletRequest}、不返回 {@code ResultVO}）。</p>
 *
 * <p><b>并发状态为什么留在服务里</b>：这些 {@code AtomicLong} 是「同一进程内允许多久跑一次」
 * 的节流记忆，属于应用服务的执行策略，不属于数据访问层。服务是单例，
 * 与原 Controller 单例的生命周期完全一致，行为无变化。</p>
 */
@Service
public class DailyAggregationService {

    private static final Logger log = LoggerFactory.getLogger(DailyAggregationService.class);

    /** 跨度 ≥ 3 天走日聚合表（与查询侧 {@code shouldUseDailyAggregation} 同口径） */
    public static final int DAILY_AGGREGATION_THRESHOLD_DAYS = 3;

    /** 近期窗口自动刷新天数：必须覆盖「日聚合阈值」，否则 3 天窗查询会落到未物化的日期上 */
    public static final int RECENT_REFRESH_WINDOW_DAYS = DAILY_AGGREGATION_THRESHOLD_DAYS;

    /** 近期窗口刷新间隔（与 {@code @Scheduled} 的 fixedDelay 保持一致，仅用于日志/说明） */
    public static final long RECENT_REFRESH_INTERVAL_MS = 5 * 60 * 1000L;

    /** 查询侧发现聚合落后时，触发后台补齐的最小间隔（防止高频轮询把重建打成风暴） */
    private static final long STALE_TRIGGER_MIN_INTERVAL_MS = 10 * 60 * 1000L;

    /** 孤儿聚合行清理的最小间隔（全表 DELETE + JOIN，很重，不能跟着查询跑） */
    private static final long ORPHAN_PURGE_MIN_INTERVAL_MS = 60 * 60 * 1000L;

    /**
     * 日聚合「失败重试」的最小间隔（NEW-01，2026-11-06）。
     * 成功时靠 {@code lastRunDate} 拦住当天重复执行；这个节流只对「还没成功」生效，
     * 防止一个持续失败的任务每分钟都把单线程执行器占满。
     */
    private static final long SCHEDULED_RETRY_INTERVAL_MS = 10 * 60 * 1000L;

    private final AnalyticsAggregationRepository aggregationRepository;
    private final ExecutorService aggregationExecutor;
    private final TransactionTemplate txTemplate;

    /** 近期窗口刷新是否在跑（单线程执行器排队时不再重复提交） */
    private final AtomicBoolean recentRefreshInFlight = new AtomicBoolean(false);
    /** 上次「查询发现落后 → 触发后台补齐」的时间戳 */
    private final AtomicLong lastStaleTriggerAt = new AtomicLong(0L);
    /** 上次孤儿聚合行清理时间戳 */
    private final AtomicLong lastOrphanPurgeAt = new AtomicLong(0L);
    /** 上次「每日聚合」提交时间戳（NEW-01：失败重试节流） */
    private final AtomicLong lastScheduledSubmitAt = new AtomicLong(0L);
    /** 上次近期窗口刷新完成时间（供 /aggregation/schedule 暴露给运维） */
    private volatile long lastRecentRefreshAt = 0L;
    /** 「源表为空 → 跳过日聚合」只在本次进程内提示一次，避免 5 分钟一条刷屏 */
    private final AtomicBoolean emptySourceNoticeLogged = new AtomicBoolean(false);

    public DailyAggregationService(
            AnalyticsAggregationRepository aggregationRepository,
            @Qualifier("analyticsAggregationExecutor") ExecutorService aggregationExecutor,
            PlatformTransactionManager transactionManager) {
        this.aggregationRepository = aggregationRepository;
        this.aggregationExecutor = aggregationExecutor;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    // ==================== 对外能力 ====================

    /**
     * 每日聚合调度检查（每分钟看一眼是否到点）。由 {@code DailyAggregationTask} 调用。
     *
     * <p><b>NEW-01（2026-11-06 v5 评审）：{@code lastRunDate} 不再在提交后立即写。</b>
     * 改造前是「submit（异步）→ 立刻 updateLastRun(today)」，
     * 任务在后台 FAILED 时 lastRunDate 已经是今天 → <b>当天不会再重试</b>，
     * 而 H-1 已拆掉「查询时同步重建」这条自愈通道，一次瞬时故障就是当天数据永久缺口。
     *
     * <p>现在：由 {@link #submitDailyAggregation} 在任务<b>成功后</b>回写 lastRunDate；
     * 失败则保持为空，下一分钟自然重试 —— 但加 10 分钟节流，
     * 避免一个持续失败的任务每分钟都把整条单线程执行器占住。</p>
     */
    public void runScheduledIfNeeded() {
        try {
            aggregationRepository.ensureAggregationScheduleTable();
            Map<String, Object> cfg = findAggregationSchedule();
            if (!boolVal(cfg.get("enabled"), true)) {
                return;
            }
            LocalTime scheduleTime = parseScheduleTime(strOrNull(cfg.get("scheduleTime")));
            LocalDate today = LocalDate.now();
            String lastRunDate = strOrNull(cfg.get("lastRunDate"));
            if (LocalTime.now().isBefore(scheduleTime) || today.toString().equals(lastRunDate)) {
                return;
            }
            // 失败重试节流：成功后 lastRunDate 已写入，此处只对「还没成功」的情况生效
            long now = System.currentTimeMillis();
            long lastSubmit = lastScheduledSubmitAt.get();
            if (now - lastSubmit < SCHEDULED_RETRY_INTERVAL_MS) {
                return;
            }
            if (!lastScheduledSubmitAt.compareAndSet(lastSubmit, now)) {
                return;
            }
            int lookbackDays = Math.max(1, Math.min(365, intVal(cfg.get("lookbackDays"), 7)));
            LocalDate startDate = today.minusDays(lookbackDays - 1L);
            submitDailyAggregation(startDate, today, longOrNull(cfg.get("factoryId")),
                    longOrNull(cfg.get("lineId")), "SCHEDULE", null);
        } catch (Exception e) {
            // 定时检查本身不影响主服务，但必须留痕：这是当日数据缺口的唯一线索
            log.error("日聚合调度检查失败（今日可能没有聚合数据）: {}", e.getMessage(), e);
        }
    }

    /**
     * 近期窗口自动刷新（PERF-02 / v3 H-1，2026-11-06）。由 {@code DailyAggregationTask} 调用。
     *
     * <p><b>为什么必须有它</b>：H-1 把「查询时同步重建」拿掉之后，日聚合表的新鲜度
     * 就只能由任务保证。原有 02:00 的日任务只跑一次，白天查询的「今天」全是空档 ——
     * 因此这里补一个 5 分钟粒度的近期窗口刷新。</p>
     *
     * <p><b>为什么只刷近 3 天</b>：{@code shouldUseDailyAggregation} 的阈值是 3 天，
     * 刷这 3 天已能覆盖「今天/昨天/近三天」这类高频看板查询；更早的历史区间属于
     * 回溯分析，走显式管理端点 {@code POST /aggregation/daily/run}（可指定任意区间），
     * 不能让一个定时任务每天去重建几个月的数据。</p>
     *
     * <p><b>为什么不在任务表里留记录</b>：5 分钟一次 = 288 条/天，会把
     * {@code analytics_aggregation_job} 变成日志表，运维真正要找的手工/失败任务
     * 被淹没。这里只写应用日志；手工/失败任务仍然完整留痕。</p>
     */
    public void refreshRecentWindow() {
        if (recentRefreshInFlight.get()) {
            return;
        }
        final LocalDate today = LocalDate.now();
        final LocalDate startDate = today.minusDays(RECENT_REFRESH_WINDOW_DAYS - 1L);
        if (!recentRefreshInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            aggregationRepository.ensureDailyAggregationTables();
        } catch (Exception e) {
            recentRefreshInFlight.set(false);
            log.warn("日聚合近期刷新前置检查失败: {}", e.getMessage());
            return;
        }
        aggregationExecutor.submit(() -> {
            long begin = System.currentTimeMillis();
            try {
                // ★ 2026-11-15 P0-2：源表常空时不要每 5 分钟空转一次重建。
                //   空表上的 DELETE+INSERT 一行不写，但仍是写事务（binlog / 行锁 / redo 全都有），
                //   288 次/天纯属自伤。源表空 → 直接跳过，只更新「最近刷新时间」。
                if (aggregationRepository.countQualitySourceBetween(
                        startDate.atStartOfDay(), today.plusDays(1).atStartOfDay()) == 0) {
                    lastRecentRefreshAt = System.currentTimeMillis();
                    if (emptySourceNoticeLogged.compareAndSet(false, true)) {
                        log.info("日聚合近期刷新跳过：agg_quality_30m 在 {} ~ {} 无数据（现场走缺陷图片通道），后续不再重复告警",
                                startDate, today);
                    }
                    return;
                }
                int rows = rebuildDailyAtomically(startDate, today, null, null);
                purgeOrphanAggregationRowsIfDue();
                lastRecentRefreshAt = System.currentTimeMillis();
                log.info("日聚合近期窗口刷新完成: {} ~ {}，写入 {} 行，耗时 {} ms",
                        startDate, today, rows, System.currentTimeMillis() - begin);
            } catch (Exception e) {
                log.warn("日聚合近期窗口刷新失败: {} ~ {}，{}", startDate, today, e.getMessage());
            } finally {
                recentRefreshInFlight.set(false);
            }
        });
    }

    /**
     * 查询侧发现聚合落后 → 异步补齐（10 分钟节流）。
     *
     * <p>只提交、不等待：本次请求立刻返回已物化结果 + {@code aggregationStale=true}，
     * 前端据此提示「数据补齐中」。相比改造前每次查询都同步重建，代价从
     * 「每请求一次全范围写」降到「每 10 分钟最多一次」。</p>
     *
     * @return true = 本次真的提交了补齐任务；false = 被节流或提交失败
     */
    public boolean requestAsyncAggregation(LocalDate startDate, LocalDate endDate,
                                           Long factoryId, Long lineId) {
        long now = System.currentTimeMillis();
        long last = lastStaleTriggerAt.get();
        if (now - last < STALE_TRIGGER_MIN_INTERVAL_MS) {
            return false;
        }
        if (!lastStaleTriggerAt.compareAndSet(last, now)) {
            return false;
        }
        try {
            submitDailyAggregation(startDate, endDate, factoryId, lineId, "AUTO_STALE", null);
            log.info("检测到日聚合落后（水位不足），已提交后台补齐任务: {} ~ {}", startDate, endDate);
            return true;
        } catch (Exception e) {
            log.warn("提交日聚合补齐任务失败（不影响本次查询）: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 提交一次日聚合任务（手工 / 调度 / 重试 / 陈旧补齐四条入口共用）。
     *
     * <p><b>★ 必须先确保两张日聚合表存在。</b>之前只有 runDailyAggregation / retryAggregationJob
     * 两条入口做了 ensure，而 {@code @Scheduled} 定时任务走的正是这个方法、直接就 DELETE，
     * 线上实测报 "Table 'wms-new.agg_quality_day' doesn't exist" → 任务 FAILED。</p>
     *
     * @return 刚创建的任务行（供接口返回给调用方）
     */
    public Map<String, Object> submitDailyAggregation(LocalDate startDate, LocalDate endDate,
                                                      Long factoryId, Long lineId,
                                                      String triggerSource, Long retryFromJobId) {
        aggregationRepository.ensureDailyAggregationTables();
        aggregationRepository.ensureAggregationJobTable();
        Long jobId = aggregationRepository.createAggregationJob(
                startDate, endDate, factoryId, lineId, triggerSource, retryFromJobId);
        Map<String, Object> job = aggregationRepository.findAggregationJob(jobId);
        aggregationExecutor.submit(() -> {
            try {
                // ★ 2026-11-15 P0-2：源表为空就没有「物化」可言 —— 记 SKIPPED，不记 SUCCESS。
                //   缺口 #4 的真相：现场只写 defect_image_*，agg_quality_30m 恒空，
                //   旧实现每次 DELETE+INSERT 产出 0 行却记 SUCCESS，运维在任务列表里
                //   看到一串绿色成功，误以为「加速已生效」。
                long sourceRows = aggregationRepository.countQualitySourceBetween(
                        startDate.atStartOfDay(), endDate.plusDays(1).atStartOfDay());
                if (sourceRows == 0) {
                    String msg = "源表 agg_quality_30m 在 " + startDate + " ~ " + endDate
                            + " 无数据（现场设备走缺陷图片通道，不写 30 分钟聚合表）→ 本次跳过，未物化任何行";
                    updateAggregationJob(jobId, "SKIPPED", 0, 0, msg, null);
                    log.info("日聚合跳过: jobId={}, {} ~ {}, trigger={}（源表空）", jobId, startDate, endDate, triggerSource);
                    if ("SCHEDULE".equals(triggerSource)) {
                        // 跳过也要回写 lastRunDate：否则每分钟都会重新提交一次注定空跑的任务
                        updateLastRunQuietly(endDate, jobId);
                    }
                    return;
                }
                // ★ H2（2026-11-24 深度评审）：原实现连续调用 rebuildQualityDaily +
                //   rebuildDefectDaily —— 两条独立的「DELETE + INSERT」自动提交语句，
                //   绕过了已有的 rebuildDailyAtomically 原子封装。中间窗口并发查询
                //   会读到「今天数据已删未插」的 0 值；中途失败则留下两表不一致且无法回滚。
                //   统一改走 rebuildDailyAtomically（单短事务，MVCC 下并发查询无空窗）。
                int rows = rebuildDailyAtomically(startDate, endDate, factoryId, lineId);
                int qualityRows = rows; // 原子封装返回两表合计，任务记录沿用该值
                updateAggregationJob(jobId, "SUCCESS", qualityRows, 0, "日聚合完成", null);
                // NEW-01：只有【定时任务】且【真正成功】才把「今天跑过了」写进调度表。
                // 写在提交之后（改造前的做法）会把失败也记成已完成，导致当天不再重试。
                if ("SCHEDULE".equals(triggerSource)) {
                    updateLastRunQuietly(endDate, jobId);
                }
            } catch (Exception e) {
                String detail = stackTraceText(e);
                updateAggregationJob(jobId, "FAILED", 0, 0, clip(e.getMessage(), 500), detail);
                // NEW-01：失败必须留 ERROR 痕，否则「今天数据没了」在日志里查不到原因
                log.error("日聚合任务失败: jobId={}, {} ~ {}, trigger={}, 原因: {}",
                        jobId, startDate, endDate, triggerSource, e.getMessage(), e);
            }
        });
        return job;
    }

    // ==================== 调度配置与任务查询（供 Controller 端点透传） ====================

    /** 读调度配置（enabled 归一化为布尔，其余原样透出） */
    public Map<String, Object> findAggregationSchedule() {
        aggregationRepository.ensureAggregationScheduleTable();
        Map<String, Object> row = aggregationRepository.findAggregationSchedule();
        row.put("enabled", boolVal(row.get("enabled"), true));
        return row;
    }

    /** 写调度配置 */
    public void updateAggregationSchedule(int enabled, String scheduleTime, int lookbackDays,
                                          Long factoryId, Long lineId) {
        aggregationRepository.ensureAggregationScheduleTable();
        aggregationRepository.updateAggregationSchedule(enabled, scheduleTime, lookbackDays, factoryId, lineId);
    }

    /** 分页查任务 */
    public Map<String, Object> queryAggregationJobs(String status, int page, int size) {
        aggregationRepository.ensureAggregationJobTable();
        return aggregationRepository.queryAggregationJobs(status, page, size);
    }

    /** 查单个任务（不存在返回空 Map，由 Controller 决定报错文案） */
    public Map<String, Object> findAggregationJob(Long jobId) {
        aggregationRepository.ensureAggregationJobTable();
        return aggregationRepository.findAggregationJob(jobId);
    }

    /** 查最近任务列表 */
    public List<Map<String, Object>> queryRecentAggregationJobs() {
        aggregationRepository.ensureAggregationJobTable();
        return aggregationRepository.queryRecentAggregationJobs();
    }

    /** 最近一次近期窗口刷新完成时刻（epoch millis，0 = 从未） */
    public long getLastRecentRefreshAt() {
        return lastRecentRefreshAt;
    }

    // ==================== 内部实现（原样搬移） ====================

    /**
     * 把「质量 + 缺陷类型」两张日聚合表的重建放进**一个短事务**。
     *
     * <p>原实现 DELETE 与 INSERT 是两条独立语句、各自自动提交 —— 中间窗口内查询会看到
     * 「今天的数据被删了还没插回来」（表现为看板数字突然掉 0）。放进同一事务后，
     * InnoDB 的 MVCC 让并发查询要么看到旧版本、要么看到新版本，不会看到空窗。</p>
     *
     * <p>注意：事务里只有两条 SQL（INSERT ... SELECT 由 MySQL 内部完成），
     * 不涉及任何文件 IO / 解码，符合「短事务」要求。</p>
     */
    private int rebuildDailyAtomically(LocalDate startDate, LocalDate endDate,
                                       Long factoryId, Long lineId) {
        Integer rows = txTemplate.execute(status -> {
            int quality = rebuildQualityDaily(startDate, endDate, factoryId, lineId);
            int defect = rebuildDefectDaily(startDate, endDate, factoryId, lineId);
            return quality + defect;
        });
        return rows == null ? 0 : rows;
    }

    /**
     * 孤儿聚合行清理（产线/工厂已删除但聚合表残留）—— 每小时最多一次。
     *
     * <p>改造前这一步跟着每次报表查询跑：4 张表全表 DELETE + LEFT JOIN，
     * 是最重的写操作之一，却挂在读路径上。现在只有「近期刷新任务」会触发它，
     * 且 1 小时节流 —— 产线删除是低频人工操作，1 小时延迟完全可接受。</p>
     */
    private void purgeOrphanAggregationRowsIfDue() {
        long now = System.currentTimeMillis();
        long last = lastOrphanPurgeAt.get();
        if (now - last < ORPHAN_PURGE_MIN_INTERVAL_MS) {
            return;
        }
        if (!lastOrphanPurgeAt.compareAndSet(last, now)) {
            return;
        }
        try {
            int purged = aggregationRepository.purgeOrphanAggregationRows();
            if (purged > 0) {
                log.info("已清理孤儿聚合行 {} 条（产线已删除但聚合表残留）", purged);
            }
        } catch (Exception e) {
            log.warn("清理孤儿聚合行失败（不影响统计结果）: {}", e.getMessage());
        }
    }

    /**
     * 回写 lastRunDate。失败只 WARN —— 只影响「是否会重复跑一次」，不影响数据本身。
     */
    private void updateLastRunQuietly(LocalDate endDate, Long jobId) {
        try {
            aggregationRepository.updateLastRun(endDate, jobId);
        } catch (Exception e) {
            log.warn("回写日聚合 lastRunDate 失败: jobId={}, {}", jobId, e.getMessage());
        }
    }

    /**
     * 更新任务状态。不向外抛（聚合线程里抛出去也没人接），但必须留痕：
     * 这里写失败意味着任务状态永远停在 RUNNING，DELETE 掉这条日志等于放弃现场唯一线索。
     */
    private void updateAggregationJob(Long jobId, String status, int qualityRows,
                                      int defectRows, String message, String errorDetail) {
        try {
            aggregationRepository.ensureAggregationJobTable();
            aggregationRepository.updateAggregationJob(jobId, status, qualityRows, defectRows, message, errorDetail);
        } catch (Exception e) {
            log.error("更新聚合任务状态失败: jobId={}, status={}, {}", jobId, status, e.getMessage(), e);
        }
    }

    private int rebuildQualityDaily(LocalDate startDate, LocalDate endDate, Long factoryId, Long lineId) {
        List<Object> deleteParams = new ArrayList<>();
        String deleteWhere = buildDailyDeleteWhere("date_bucket", startDate, endDate, factoryId, lineId, deleteParams);
        List<Object> insertParams = new ArrayList<>();
        String sourceWhere = buildDailySourceWhere("time_bucket", startDate, endDate, factoryId, lineId, insertParams);
        return aggregationRepository.rebuildQualityDaily(deleteWhere, deleteParams, sourceWhere, insertParams);
    }

    private int rebuildDefectDaily(LocalDate startDate, LocalDate endDate, Long factoryId, Long lineId) {
        List<Object> deleteParams = new ArrayList<>();
        String deleteWhere = buildDailyDeleteWhere("date_bucket", startDate, endDate, factoryId, lineId, deleteParams);
        List<Object> insertParams = new ArrayList<>();
        String sourceWhere = buildDailySourceWhere("time_bucket", startDate, endDate, factoryId, lineId, insertParams);
        return aggregationRepository.rebuildDefectDaily(deleteWhere, deleteParams, sourceWhere, insertParams);
    }

    private String buildDailyDeleteWhere(String column, LocalDate startDate, LocalDate endDate,
                                         Long factoryId, Long lineId, List<Object> params) {
        StringBuilder where = new StringBuilder(" WHERE " + column + " BETWEEN ? AND ? ");
        params.add(java.sql.Date.valueOf(startDate));
        params.add(java.sql.Date.valueOf(endDate));
        appendEq(where, params, "factory_id", factoryId);
        appendEq(where, params, "line_id", lineId);
        return where.toString();
    }

    private String buildDailySourceWhere(String column, LocalDate startDate, LocalDate endDate,
                                         Long factoryId, Long lineId, List<Object> params) {
        StringBuilder where = new StringBuilder(" WHERE " + column + " >= ? AND " + column + " < ? ");
        params.add(Timestamp.valueOf(startDate.atStartOfDay()));
        params.add(Timestamp.valueOf(endDate.plusDays(1).atStartOfDay()));
        appendEq(where, params, "factory_id", factoryId);
        appendEq(where, params, "line_id", lineId);
        return where.toString();
    }

    // ==================== 参数解析（纯函数，与原 Controller 同一语义） ====================

    private static void appendEq(StringBuilder where, List<Object> params, String column, Long value) {
        if (value != null) {
            where.append(" AND ").append(column).append(" = ? ");
            params.add(value);
        }
    }

    private static LocalTime parseScheduleTime(String value) {
        String text = firstNonBlank(value, "02:00").trim();
        try {
            if (text.length() == 5) {
                text = text + ":00";
            }
            return LocalTime.parse(text);
        } catch (Exception e) {
            return LocalTime.of(2, 0);
        }
    }

    private static String stackTraceText(Exception e) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.getClass().getName()).append(": ").append(e.getMessage() == null ? "" : e.getMessage());
        for (StackTraceElement element : e.getStackTrace()) {
            sb.append("\n  at ").append(element.toString());
        }
        return sb.length() > 2000 ? sb.substring(0, 2000) : sb.toString();
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String firstNonBlank(String a, String b) {
        return a == null || a.trim().isEmpty() ? b : a.trim();
    }

    private static int intVal(Object o, int defaultValue) {
        if (o == null) {
            return defaultValue;
        }
        if (o instanceof Number) {
            return ((Number) o).intValue();
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? defaultValue : Integer.parseInt(s);
    }

    private static boolean boolVal(Object o, boolean defaultValue) {
        if (o == null) {
            return defaultValue;
        }
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        if (o instanceof Number) {
            return ((Number) o).intValue() != 0;
        }
        String s = String.valueOf(o).trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return defaultValue;
        }
        return "1".equals(s) || "true".equals(s) || "yes".equals(s) || "on".equals(s);
    }

    private static String strOrNull(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long longOrNull(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }
}
