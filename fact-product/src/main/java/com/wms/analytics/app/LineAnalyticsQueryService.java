package com.wms.analytics.app;

import com.wms.analytics.infra.repository.AnalyticsAggregationRepository;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository;
import com.wms.analytics.infra.repository.LineAnalyticsRepository;
import com.wms.analytics.infra.repository.PreAggSummaryRepository;
import com.wms.shared.common.TtlCache;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 产线统计查询服务（2026-12-12 从 {@code LineAnalyticsController} 迁出）。
 *
 * <p><b>为什么单独成类</b>（规范 N1 §2 / §5.2）：查询引擎约 900 行 ——
 * 数据源路由（聚合表 vs 缺陷图片事实表）、12 个数据块的内存聚合、
 * 维度拆分、班次窗、WHERE 拼装、短缓存与预热。它与 HTTP 协议无关，
 * 留在 Controller 里导致：</p>
 * <ul>
 *   <li>Controller 2354 行，改看板 CRUD / Excel 导出 / 聚合调度的人必须通读全部查询逻辑；</li>
 *   <li>{@code @Scheduled} 缓存预热挂在接口类上，命中 ArchUnit 铁律④；</li>
 *   <li>查询口径无法脱离 MockMvc 单独测试。</li>
 * </ul>
 *
 * <p><b>迁移原则：逻辑一字未改。</b>方法体、注释、缓存键构造、数据源兜底判定全部原样，
 * 只改了可见性与归属类。因此响应的键集与取值路径完全不变，
 * {@code compare_structure.py} 可验证零差异。</p>
 *
 * <p><b>刻意保留的工具方法副本</b>：{@code add} / {@code longVal} / {@code map} /
 * {@code listMap} / {@code parseTime} 等在 Controller 里也有一份（看板 CRUD 与导出仍在用）。
 * 这不是遗漏，是有意的：把它们抽成公共类会同时改动两个调用方，收益不抵风险。
 * 待看板 CRUD 也下沉后再统一收敛。</p>
 */
@Service
public class LineAnalyticsQueryService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LineAnalyticsQueryService.class);

    /** 趋势分桶表达式（常量白名单，绝不拼接用户输入）。 */
    private static final String TREND_HOUR_BUCKET = "DATE_FORMAT(f.capture_time,'%Y-%m-%d %H:00:00')";
    private static final String TREND_DAY_BUCKET = "DATE_FORMAT(f.capture_time,'%Y-%m-%d')";
    private static final int TREND_DAILY_BUCKET_THRESHOLD_DAYS = 3;
    private static final int DAILY_AGGREGATION_THRESHOLD_DAYS = 3;
    /** 缓存键的时间分桶宽度：end 归一化到「5 分钟桶」（2026-12-21 第 0 层纠错）。
     *  ★ 旧实现按「分钟」分桶 → 每分钟一个新键、冷查每分钟一次。改为 5 分钟桶后冷查频次
     *  降 5 倍；SQL 仍使用原始秒级 end，统计口径不变，仅缓存键变粗（数据新鲜度 5min，现场已确认）。 */
    private static final int SUMMARY_CACHE_BUCKET_MINUTES = 5;
    /** line-summary 响应短缓存：TTL 6min = 5min 桶 + 1min 余量（2026-12-21 纠错）。
     *  ★ 为什么不是恰好 5min：TtlCache 按「写入时刻 + TTL」过期且命中不续期；「下一桶键」
     *  在桶切换前最多 60s 写入，TTL 必须 > 桶长(300s) 才能覆盖整桶末尾，否则出现空窗冷查。
     *  TTL 只影响内存留存，不影响新鲜度——新鲜度由 5min 桶决定。 */
    private static final long SUMMARY_CACHE_TTL_MS = 6 * 60 * 1000L;
    private static final int SUMMARY_CACHE_MAX_ENTRIES = 64;
    /** 默认视图预热间隔（与 warmup task 的 fixedDelay 一致）。
     *  ★ 2026-12-21 纠错：285s → 55s。键已改为 5 分钟桶，桶内多次预热「命中即返回」
     *  （O(1)、不重算），高频预热只为覆盖桶切换，不再产生 285s 时期的漏桶空窗。 */
    private static final long SUMMARY_WARMUP_INTERVAL_MS = 55_000L;
    /** 桶的最后 1 分钟（minute % 5 == 4）起预热「下一 5 分钟桶键」；
     *  60s 触发窗口 > 55s 预热周期，保证每个桶切换必被覆盖一次。 */
    private static final int SUMMARY_WARMUP_NEXT_BUCKET_MINUTE = 4;

    /** 日历块 JOIN 条件（2026-12-23 提取为单一真源，避免 fast / SQL 两处拷贝漂移） */
    private static final String CALENDAR_JOIN_CAM =
            " LEFT JOIN dim_camera c ON c.camera_code = f.camera_id AND IFNULL(c.is_deleted, 0) = 0 ";

    private static final DateTimeFormatter DT = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    private final LineAnalyticsRepository lineAnalyticsRepository;
    private final LineAnalyticsQueryRepository queryRepository;
    private final AnalyticsAggregationRepository aggregationRepository;
    private final DefectImageSummaryFastAggregator defectImageSummaryFastAggregator;
    /**
     * 日聚合服务：查询侧只做两件与聚合相关的事 ——
     * ① 读水位 {@code latestQualityDay()} 判断本次结果是否可能不完整；
     * ② 水位落后时提交一次异步补齐（10 分钟节流，不阻塞本次请求）。
     * 写路径全部在 {@code DailyAggregationService}，这里只调不写。
     */
    private final DailyAggregationService dailyAggregationService;

    /**
     * line-summary 层 2（长窗口走预聚合，2026-12-22 新增）。
     * 特性开关默认关闭：只有人工开启 {@code analytics.line-summary-tier2=true} 且口径条件全部满足
     * 才走预聚合分支，否则一律走原明细路径（零行为变化即回滚）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PreAggSummaryBuilder preAggSummaryBuilder;

    /** 日历预聚合取数仓储（2026-12-23 H-2：近 30 天日历历史段走 30m 预聚合） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PreAggSummaryRepository preAggSummaryRepository;

    @org.springframework.beans.factory.annotation.Value("${analytics.line-summary-tier2:false}")
    private boolean tier2Enabled;

    /** 层 2 生效的最小窗口天数（方案阈值 7 天：短窗明细已经够快，长窗才值得走预聚合） */
    @org.springframework.beans.factory.annotation.Value("${analytics.line-summary-tier2.min-days:7}")
    private int tier2MinDays;

    /**
     * 图片统计「单遍内存聚合」开关（性能优化 2026-11-21）。
     *
     * <p>开（默认）：一次响应只跑 1 条窗口取数 SQL + 3 条小维表 SQL，其余 12 个数据块
     * 全部内存聚合（原路径是 12+ 条全表扫描 SQL，冷查 ~3.9s）。主窗口无数据或聚合异常
     * 时自动回退原 SQL 路径；配置关闭即完全回退。</p>
     */
    private final boolean imageSummaryFastEnabled;

    /**
     * line-summary 短缓存（v3 H-2 / PERF-03）。
     *
     * <p>一次 {@code /line-summary} 要打 69 次 Repository 聚合查询，页面 30s 轮询时
     * 完全相同的筛选条件会被反复重算。这里按「全部筛选参数 + 5min 时间桶」做键，
     * 桶内直接复用上一次的响应。</p>
     *
     * <p><b>为什么桶宽 5min</b>：现场已确认看板新鲜度 5min 可接受；桶宽直接决定冷查频次。
     * <p><b>为什么不用 Spring Cache</b>：现场离线部署，少一个三方依赖少一条发版链。</p>
     */
    private final TtlCache<String, Map<String, Object>> summaryCache =
            new TtlCache<>(SUMMARY_CACHE_TTL_MS, SUMMARY_CACHE_MAX_ENTRIES);

    public LineAnalyticsQueryService(
            LineAnalyticsRepository lineAnalyticsRepository,
            LineAnalyticsQueryRepository queryRepository,
            AnalyticsAggregationRepository aggregationRepository,
            DefectImageSummaryFastAggregator defectImageSummaryFastAggregator,
            DailyAggregationService dailyAggregationService,
            @Value("${analytics.image-summary-fast:true}") boolean imageSummaryFastEnabled) {
        this.lineAnalyticsRepository = lineAnalyticsRepository;
        this.queryRepository = queryRepository;
        this.aggregationRepository = aggregationRepository;
        this.defectImageSummaryFastAggregator = defectImageSummaryFastAggregator;
        this.dailyAggregationService = dailyAggregationService;
        this.imageSummaryFastEnabled = imageSummaryFastEnabled;
    }

    /** 缓存规模（供运维观察，等价于原 Controller 的 summaryCache.size()） */
    public int cacheSize() {
        return summaryCache.size();
    }
    private static String joinIds(List<Long> lineIds) {
        if (lineIds == null || lineIds.isEmpty()) return "";
        StringJoiner j = new StringJoiner(",");
        for (Long id : lineIds) j.add(String.valueOf(id));
        return j.toString();
    }

    /**
     * 带短缓存的汇总入口（v3 H-2 / PERF-03）。
     *
     * <p>键 = 全部筛选参数 + 时间窗。缓存值<b>只读</b>（本方法返回后只经 Jackson 序列化，
     * 没有任何调用方原地修改），因此可以直接复用 Map 实例。
     */
    public Map<String, Object> query(LocalDateTime start, LocalDateTime end,
                                                  Long factoryId, Long lineId, List<Long> lineIds,
                                                  Long workstationId, List<Long> workstationIds, Long cameraId,
                                                  Long productId, Long shiftId, Long defectTypeId, String severity,
                                                  String defectType, String dim) {
        String cacheKey = summaryCacheKey(start, end, factoryId, lineId, lineIds, workstationId, workstationIds,
                cameraId, productId, shiftId, defectTypeId, severity, defectType, dim);
        Map<String, Object> cached = summaryCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Map<String, Object> built = buildSummary(start, end, factoryId, lineId, lineIds, workstationId,
                workstationIds, cameraId, productId, shiftId, defectTypeId, severity, defectType, dim);
        summaryCache.put(cacheKey, built);
        return built;
    }

    /**
     * 默认视图缓存预热（页面打开效率优化 2026-11-22；2026-11-25 诊断 O-2 增强）。
     *
     * <p>缓存键的 end 归一化到「5 分钟桶」+ TTL 6min：每桶第一个打开统计页的用户
     * 会 miss，独自承担整次重算。本预热用与前端默认
     * 落地视图<b>完全相同的参数</b>（今天 00:00 → 当前时刻、无任何筛选、
     * dim=null 与 dim=line 两条——内置看板「产线缺陷排行 / 缺陷量趋势(按产线)」
     * 走 dim=line 独立请求）重算并写缓存，用户打开页面即命中热缓存。
     *
     * <p><b>O-2 关键改动</b>：桶最后 1 分钟（minute%5==4）起额外把结果写到
     * 「下一桶」的缓存键。这样桶切换后的首批请求直接命中，不必自己冷查。
     *
     * <p><b>2026-12-12 性能评审 P0-1</b>：{@link #buildSummaryCachedForWarmup}
     * <b>先查缓存、命中即返回</b>，同一桶内只会真正重算一次。
     * <b>2026-12-21 第 0 层纠错</b>：分钟桶 → 5 分钟桶（冷查频次降 5 倍）、预热间隔
     * 285s → 55s（修复漏桶）、TTL 300s → 6min（覆盖桶末尾空窗）；数据延迟上限 5min（现场已确认）。
     *
     * <p>口径说明：SQL 的 end 始终是<b>预热当时的真实时间</b>（绝不查未来数据），
     * 只是把结果提前挂到下一桶的键上；按「5min 桶归一化 + TTL」约定，
     * 数据最大延迟由桶粒度约束（5min），超时后缓存自然失效触发重算。
     * 任何异常只记 WARN —— 预热是增强，绝不能影响主流程。
     */
    public void warmUpDefaultSummaryCache() {
        long begin = System.currentTimeMillis();
        int warmed = 0;
        try {
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime todayStart = now.toLocalDate().atStartOfDay();
            // ① 当前桶键：以桶起点作 keyEnd（与 summaryCacheKey 的归一化一致，否则预热写错桶）
            LocalDateTime bucketEnd = bucketStart(now);
            warmed += warmUpWindow(todayStart, now, bucketEnd);
            // ② 桶切换前的过渡键：数据仍截止 now，但挂到下一桶的键上。
            //   桶最后 1 分钟（minute%5==4）触发，60s 窗口 > 55s 预热周期，保证每桶必覆盖一次。
            //   23:55~23:59 的下一桶是次日 00:00，start 会变成明天而 sqlEnd 是今天
            //   → buildSummary 抛「结束早于开始」。跨天桶直接跳过，无业务影响（次日 00:00 桶由当日预热兜住）。
            if (now.getMinute() % SUMMARY_CACHE_BUCKET_MINUTES == SUMMARY_WARMUP_NEXT_BUCKET_MINUTE
                    && !(now.getHour() == 23 && now.getMinute() >= 55)) {
                LocalDateTime nextBucket = bucketEnd.plusMinutes(SUMMARY_CACHE_BUCKET_MINUTES);
                warmed += warmUpWindow(nextBucket.toLocalDate().atStartOfDay(), now, nextBucket);
            }
        } catch (Exception ex) {
            log.warn("默认视图统计缓存预热失败（不影响线上服务）：{}", ex.getMessage());
        } finally {
            log.debug("默认视图统计缓存预热完成: windows={} cost={}ms cacheSize={}",
                    warmed, System.currentTimeMillis() - begin, summaryCache.size());
        }
    }

    /**
     * 预热一个时间窗的两条默认视图（dim=null / dim=line）。
     *
     * @param sqlEnd SQL 查询的真实截止时刻（不查未来数据）
     * @param keyEnd 缓存键使用的分钟（允许是下一分钟，用于消掉分钟切换冷查）
     */
    private int warmUpWindow(LocalDateTime start, LocalDateTime sqlEnd, LocalDateTime keyEnd) {
        buildSummaryCachedForWarmup(start, sqlEnd, keyEnd, null);
        buildSummaryCachedForWarmup(start, sqlEnd, keyEnd, "line");
        return 2;
    }

    private void buildSummaryCachedForWarmup(LocalDateTime start, LocalDateTime sqlEnd,
                                             LocalDateTime keyEnd, String dim) {
        String key = summaryCacheKey(start, keyEnd, null, null, null, null, null, null,
                null, null, null, null, null, dim);
        // ★ 2026-12-12 性能评审 P0-1：先查缓存，命中且未过期就直接返回，不再无条件重算。
        //
        //   真正浪费的是每次都完整重算：线上实测 60.1 小时执行 15,839 次 × 2,019ms
        //   = 31,980 秒（占全部 DB 时间 52.2%），而 25s 的重算间隔比它要保护的缓存还密 2.4 倍。
        //
        // ★ 2026-12-21 第 0 层纠错：缓存键 end 归一化到 5 分钟桶、TTL 6min。
        //   命中即返回后，同一桶内只会有一次真实计算；数据最大延迟由 5min 桶约束（现场已确认），
        //   口径不变（SQL 仍用原始秒级 end）。
        if (summaryCache.get(key) != null) {
            return;
        }
        Map<String, Object> built = buildSummary(start, sqlEnd, null, null, null, null, null, null,
                null, null, null, null, null, dim);
        summaryCache.put(key, built);
    }

    /** 把时刻归一化到 5 分钟桶起点（如 09:07:38 → 09:05:00）；缓存键与预热共用，保证同桶同键。 */
    private static LocalDateTime bucketStart(LocalDateTime t) {
        int bucket = (t.getMinute() / SUMMARY_CACHE_BUCKET_MINUTES) * SUMMARY_CACHE_BUCKET_MINUTES;
        return t.withMinute(bucket).withSecond(0).withNano(0);
    }

    private String summaryCacheKey(LocalDateTime start, LocalDateTime end,
                                   Long factoryId, Long lineId, List<Long> lineIds, Long workstationId,
                                   List<Long> workstationIds, Long cameraId,
                                   Long productId, Long shiftId, Long defectTypeId, String severity,
                                   String defectType, String dim) {
        StringBuilder key = new StringBuilder(96);
        // ★ 2026-11-21 性能 P0-1：缓存键的 end 归一化到「分钟」，秒级键导致每次刷新都是新 key。
        // ★ 2026-12-21 第 0 层纠错：分钟桶 → 5 分钟桶，冷查频次再降 5 倍（新鲜度 5min 已确认）。
        //   前端默认时间范围的 end 取当前秒（formatDate(now)），归一到桶起点后同桶内所有刷新
        //   共享同一 key；TTL(6min) 略大于桶长(5min)，避免桶末尾缓存空窗。
        //   **SQL 仍使用原始秒级 end，统计口径不变**（仅缓存键变粗）。
        key.append(start.format(DT)).append('~')
                .append(bucketStart(end).format(DT));
        key.append('|').append(factoryId).append('|').append(lineId)
                .append('|').append(joinIds(lineIds))
                .append('|').append(workstationId)
                .append('|').append(joinIds(workstationIds))
                .append('|').append(cameraId).append('|').append(productId).append('|').append(shiftId)
                .append('|').append(defectTypeId)
                .append('|').append(severity == null ? "" : severity.trim().toUpperCase(Locale.ROOT))
                .append('|').append(defectType == null ? "" : defectType.trim())
                .append('|').append(dim == null ? "" : dim.trim());
        return key.toString();
    }

    public Map<String, Object> buildSummary(LocalDateTime start, LocalDateTime end,
                                             Long factoryId, Long lineId, List<Long> lineIds,
                                             Long workstationId, List<Long> workstationIds,
                                             Long cameraId,
                                             Long productId, Long shiftId, Long defectTypeId, String severity,
                                             String defectType, String dim) {
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("结束时间不能早于开始时间");
        }
        // 聚合表兜底路径仍按单产线/单工位过滤（现场实际走图片通道；兜底分支取第一条仅为口径不漂移）
        Long aggLineId = (lineId != null) ? lineId
                : (lineIds != null && !lineIds.isEmpty() ? lineIds.get(0) : null);
        Long aggWorkstationId = (workstationId != null) ? workstationId
                : (workstationIds != null && !workstationIds.isEmpty() ? workstationIds.get(0) : null);
        boolean daily = shouldUseDailyAggregation(start, end);
        if (daily) {
            // ================================================================
            // v3 H-1（PERF-02，2026-11-06）：**读路径不再写库**
            // ================================================================
            // 原实现（勿回退到该版本）：
            //   aggregationRepository.ensureDailyAggregationTables();
            //   rebuildQualityDaily(start, end, ...);   // DELETE + INSERT 全范围
            //   rebuildDefectDaily(start, end, ...);    // DELETE + INSERT 全范围
            //   purgeOrphanAggregationRows();           // 4 张表全表 DELETE + JOIN
            // 前端 30s 轮询 = 每 30s 一次全范围重建：
            //   ① 多用户并发互相覆盖中间态（DELETE 已提交、INSERT 未完成时别人查到的就是空）；
            //   ② binlog / redo 写放大，磁盘 IO 与主从延迟全被报表吃掉；
            //   ③ 一个"查询接口"在 DB 侧实际是写事务，锁等待反过来拖慢上传主链路。
            //
            // 现在：查询只读物化表；新鲜度由下面两个任务保证 ——
            //   ① @Scheduled refreshRecentDailyAggregation()：每 5 分钟刷新近 3 天窗口；
            //   ② 查询发现聚合落后时，异步提交一次补齐（10 分钟节流，不阻塞本次请求）；
            // 表结构自检保留（INFORMATION_SCHEMA 幂等查询，不执行 DDL），
            // 防止运行期表被删后直接 500。
            aggregationRepository.ensureDailyAggregationTables();
        }

        // ★ 2026-11-05 数据源优先级修正（详见 buildSummary 的完整说明）
        //   现场设备走 defect-images/upload 通道，只写 defect_image_*，**不写** agg_*；
        //   agg_quality_30m 的唯一写入来源是 batch-upload（冻结契约）+ 日聚合重建。
        //   现场实测 agg_quality_30m 只剩 5 条**孤儿行**（line_id 指向早已删除的产线）。
        //   旧判定「聚合表完全无数据才兜底」会被这些孤儿行骗过 →
        //   不筛选产线时显示聚合表的 4 条，筛选产线时触发兜底显示图片表的 3041 条
        //   → **子集比全集还大**，用户完全无法理解。
        //   改为：**图片事实表优先**（它是现场真正在用的通道），聚合表仅在图片表无数据时兜底。
        // ★ 性能优化（2026-11-21）：优先走「单遍内存聚合」（1 条窗口取数 + 3 条小维表
        //   SQL，其余 12 个数据块内存聚合；原路径 12+ 条全表扫描冷查 ~3.9s）。
        //   返回 null（主窗口无图片）或异常时回退原 SQL 路径 —— 无数据时 SQL 路径
        //   会走聚合表兜底分支，行为不同，必须让位；异常回退保证可用性优先。
        Map<String, Object> imageData = null;
        if (imageSummaryFastEnabled) {
            try {
                imageData = buildDefectImageSummaryFast(start, end, factoryId, lineId, lineIds,
                        workstationId, workstationIds, cameraId, productId, severity, defectType,
                        shiftId, defectTypeId, dim);
            } catch (Exception ex) {
                log.warn("图片统计单遍快速聚合失败，回退 SQL 路径：{}", ex.getMessage(), ex);
            }
        }
        if (imageData == null) {
            imageData = buildDefectImageSummary(
                start, end, factoryId, lineId, lineIds, workstationId, workstationIds, cameraId, productId, severity, defectType, shiftId, defectTypeId, dim);
        }
        if (longVal(map(imageData.get("kpi")).get("totalCount")) > 0) {
            Map<String, Object> data = new LinkedHashMap<>(imageData);
            data.put("aggregationLevel", daily ? "DAY" : "30M");
            data.put("aggregationMessage", daily ? "当前时间范围较大，已自动使用日聚合表查询。" : "当前使用30分钟聚合表查询。");
            data.put("aggregationThresholdDays", DAILY_AGGREGATION_THRESHOLD_DAYS);
            data.put("dataSource", "DEFECT_IMAGE");
            data.put("dataSourceMessage", "当前使用缺陷图片事实表统计（现场设备实际上报通道）；该通道只上报缺陷图，良率不可计算。");
            // NEW-06（2026-11-06 v5 评审）：两条数据源分支的响应键必须一致。
            //   改造前「聚合新鲜度」三个键只挂在聚合表分支上，而现场 99% 的请求走这条
            //   图片事实表分支 → 前端读 aggregationStale 恒为 undefined，判断逻辑静默失效。
            //   这里补成明确值：图片事实表是**实时读**，不存在"聚合陈旧"概念。
            data.put("dataFreshness", "REALTIME");
            data.put("aggregationStale", Boolean.FALSE);
            data.put("aggregationWatermark", null);
            data.put("aggregationMessage", "数据实时取自缺陷图片事实表，不依赖聚合表。");
            // ★ 映射异常与数据源无关（独立指标），但必须补上 ——
            //   否则图片表路径的响应会少这个键，与聚合表路径结构不一致。
            data.put("mappingExceptions", queryRepository.queryOpenMappingExceptions());
            data.put("severityDistribution", data.get("severityDistribution"));
            // 缺陷透视统一在响应出口截断 TOP30（层 2 合并前后都要保留全量类型，否则会漏计数）
            Object pivotObj = data.get("defectPivot");
            if (pivotObj instanceof List) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> pivotAll = (List<Map<String, Object>>) pivotObj;
                if (pivotAll.size() > 30) {
                    data.put("defectPivot", new ArrayList<>(pivotAll.subList(0, 30)));
                }
            }
            data.put("defectPareto", buildPareto(data.get("defectRanking")));
            data.put("plantOverview", buildPlantOverview(data));
            data.put("defectTrend", buildDefectTrend(data.get("trend")));
            return data;
        }

        String qualityTable = daily ? "agg_quality_day" : "agg_quality_30m";
        String defectTable = daily ? "agg_defect_type_day" : "agg_defect_type_30m";
        String timeColumn = daily ? "date_bucket" : "time_bucket";

        List<Object> qualityParams = new ArrayList<>();
        String qualityWhere = buildQualityWhere(timeColumn, daily, start, end, factoryId, aggLineId, aggWorkstationId, cameraId, productId, shiftId, qualityParams);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("aggregationLevel", daily ? "DAY" : "30M");
        data.put("aggregationMessage", daily ? "当前时间范围较大，已自动使用日聚合表查询。" : "当前使用30分钟聚合表查询。");
        data.put("aggregationThresholdDays", DAILY_AGGREGATION_THRESHOLD_DAYS);
        Map<String, Object> kpi = queryRepository.queryKpi(qualityTable, qualityWhere, qualityParams);
        long total = longVal(kpi.get("totalCount"));
        long ok = longVal(kpi.get("okCount"));
        long ng = longVal(kpi.get("ngCount"));
        // ★ 2026-11-20 复测 R-6（无数据 ≠ 0）：原来 total==0 时良率/NG 率给 **0.0**，
        //   前端 `percent(0)` → 显示「良率 0.00%」——
        //   现场实测：切到今天没有上报的产线（ZK65 / lineId=9，11-20 至今 0 张图），
        //   页面显示「检测总数 0 / OK数 0 / NG数 0 / **良率 0.00%**」，
        //   用户会读成「这条线今天良率为 0、全是废品」，
        //   而真相是「这条线**今天没有上报**，无法计算良率」。
        //   违反项目铁律「无数据 ≠ 0」（图片通道已按此处理，聚合通道漏了）。
        //   现在无数据时置 **null** + `yieldRateAvailable=false`，
        //   前端显示「—（无数据）」而不是 0.00%。
        boolean hasData = total > 0;
        kpi.put("yieldRate", hasData ? Math.round(ok * 10000.0 / total) / 100.0 : null);
        kpi.put("ngRate", hasData ? Math.round(ng * 10000.0 / total) / 100.0 : null);
        kpi.put("yieldRateAvailable", hasData);
        if (!hasData) {
            kpi.put("noDataReason", "当前筛选范围内没有检测记录（该范围可能未上报），良率无法计算");
        }
        data.put("kpi", kpi);

        data.put("trend", queryRepository.queryTrend(qualityTable, timeColumn, qualityWhere, qualityParams));

        List<Object> defectParams = new ArrayList<>();
        String defectWhere = buildDefectWhere(timeColumn, daily, start, end, factoryId, aggLineId, aggWorkstationId, cameraId, productId, shiftId, defectTypeId, severity, defectParams);
        data.put("defectRanking", queryRepository.queryDefectRanking(defectTable, defectWhere, defectParams));
        List<Object> stationParams = new ArrayList<>();
        String stationWhere = buildQualityWhereAlias("q", timeColumn, daily, start, end, factoryId, aggLineId, aggWorkstationId, cameraId, productId, shiftId, stationParams);
        data.put("stationRanking", queryRepository.queryStationRanking(qualityTable, stationWhere, stationParams));
        List<Object> cameraParams = new ArrayList<>();
        String cameraWhere = buildQualityWhereAlias("q", timeColumn, daily, start, end, factoryId, aggLineId, aggWorkstationId, cameraId, productId, shiftId, cameraParams);
        data.put("cameraRanking", queryRepository.queryCameraRanking(qualityTable, cameraWhere, cameraParams));
        data.put("defectPivot", buildDefectPivot(defectTable, timeColumn, daily, start, end, factoryId, aggLineId, aggWorkstationId, cameraId, productId, shiftId));
        data.put("mappingExceptions", queryRepository.queryOpenMappingExceptions());

        // ★ 2026-11-05：走到这里说明「缺陷图片事实表」在当前范围没有数据
        //   （可能查的是图片保留期之外的历史区间）。此时用质量聚合表兜底。
        data.put("dataSource", "AGGREGATION");
        data.put("dataSourceMessage", "当前范围缺陷图片事实表无数据，已切换到质量聚合表统计。");
        // P0-1 结构一致性：两条数据源分支必须返回同一套键，否则前端判断会静默失效
        //   （历史教训：aggregationStale 只挂在聚合分支，前端读到 undefined）。
        //   聚合表本身带产品维（product_id），所以这里没有任何被丢弃的筛选。
        data.put("ignoredFilters", new ArrayList<String>());
        data.put("trendGranularity", daily ? "DAY" : "HOUR");
        data.put("dailyCalendar", new ArrayList<Map<String, Object>>());
        // NEW-06：与 DEFECT_IMAGE 分支保持同一套键（前端只需判断 dataFreshness）
        data.put("dataFreshness", "MATERIALIZED");

        // v3 H-1：聚合表水位自检（两列只读查询）。落后时**绝不在请求线程里重建**，
        // 只异步提交一次补齐任务（10 分钟节流），并如实告诉前端「本次结果可能不完整」。
        LocalDate expectEnd = end.toLocalDate();
        LocalDate watermark = aggregationRepository.latestQualityDay();
        boolean stale = watermark == null || watermark.isBefore(expectEnd);
        data.put("aggregationWatermark", watermark == null ? null : watermark.toString());
        data.put("aggregationStale", stale);
        if (stale) {
            // ⚠ 只有「曾经物化过、现在落后」才自动补齐。
            //   watermark 为 null 说明日聚合表从未有数据（现场设备走图片通道、
            //   agg_quality_30m 本身就是空表），补齐只会产出 0 行并把
            //   analytics_aggregation_job 刷成一堆无意义的 AUTO_STALE 记录。
            //   这种情况交给 5 分钟刷新任务（它每次都会重建近期窗口，源表有数据就会自动接上），
            //   历史区间则由运维显式调用 /aggregation/daily/run。
            boolean submitted = watermark != null
                    && dailyAggregationService.requestAsyncAggregation(
                            start.toLocalDate(), end.toLocalDate(), factoryId, aggLineId);
            data.put("aggregationMessage", "日聚合表最新水位为 " + (watermark == null ? "无数据" : watermark.toString())
                    + "，落后于查询区间末 " + expectEnd + "；本次结果仅含已物化部分。"
                    + (submitted
                        ? "已提交后台补齐任务，稍后刷新即可看到完整数据。"
                        : "聚合表尚未物化（或刚提交过补齐），历史区间可用 POST /api/v1/analytics/aggregation/daily/run 显式补齐。"));
        }

        // ---- 工厂厂长视角指标（严重度分布 / 帕累托 / 总览 / 缺陷趋势）----
        // ⚠️ 严重度分布必须用「与主数据源同源」的查询，否则数据源切换时会被空结果覆盖。
        //   2026-11-05 起主数据源是「缺陷图片事实表」，它自带 severityDistribution；
        //   走到这里说明用的是聚合表 → 用聚合表口径重新查。
        data.put("severityDistribution", buildSeverityDistribution(defectTable, timeColumn, daily, start, end,
                factoryId, aggLineId, aggWorkstationId, cameraId, productId, shiftId, severity));
        data.put("defectPareto", buildPareto(data.get("defectRanking")));
        data.put("plantOverview", buildPlantOverview(data));
        data.put("defectTrend", buildDefectTrend(data.get("trend")));
        // ★ 2026-11-19 评审 B-6：**两个数据源分支必须返回同一套响应键**。
        //   代码里一直写着这条不变量（P0-1 / NEW-06 的注释），
        //   但后来新增 hourlyHeatmap / shiftCompare / shiftNames 时只加在图片分支，
        //   聚合分支漏了 → 实测两个分支键数 25 vs 22。
        //   后果：① 前端 `data.hourlyHeatmap||[]` 兜底 → 图表渲染成**空图**；
        //        ② **导出**走 `listMap(summary.get(...))` → 导出**只有表头没有数据行**的 Excel，
        //           用户会以为「这个时段真的没有缺陷」。
        //   修法：直接复用 imageData 里已算好的这 3 块 ——
        //   走到聚合分支的前提是「图片表 totalCount == 0」，此时图片表的热力图/班次对比
        //   本来就必然为空 → 复用既保证键集一致，语义也正确，无需新写聚合表 SQL。
        data.put("hourlyHeatmap", imageData.get("hourlyHeatmap"));
        data.put("shiftCompare", imageData.get("shiftCompare"));
        data.put("shiftNames", imageData.get("shiftNames"));
        return data;
    }

    /**
     * 缺陷趋势 —— 与质量趋势区分：只画缺陷数与高危缺陷数，不画良率。
     * 厂长的关注点是「问题在变多还是变少」，不是良率曲线。
     */
    private List<Map<String, Object>> buildDefectTrend(Object trend) {
        List<Map<String, Object>> rows = listMap(trend);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>(r);
            item.put("defectCount", longVal(r.get("defectCount")));
            item.put("ngCount", longVal(r.get("ngCount")));
            result.add(item);
        }
        return result;
    }

    /**
     * 严重度分布（高/中/低）—— 工厂厂长判断质量风险等级的第一眼指标。
     */
    private List<Map<String, Object>> buildSeverityDistribution(String defectTable, String timeColumn, boolean daily,
                                                                 LocalDateTime start, LocalDateTime end,
                                                                 Long factoryId, Long lineId, Long workstationId,
                                                                 Long cameraId, Long productId, Long shiftId, String severity) {
        List<Object> params = new ArrayList<>();
        String where = buildDefectWhere(timeColumn, daily, start, end, factoryId, lineId, workstationId, cameraId, productId, shiftId, null, severity, params);
        return queryRepository.querySeverityDistribution(defectTable, where, params);
    }

    /**
     * 帕累托：缺陷类型排行 + 累计占比。
     * 厂长用帕累托一眼看出「80% 的问题来自哪几类缺陷」，比单纯排行更可决策。
     */
    private List<Map<String, Object>> buildPareto(Object defectRanking) {
        List<Map<String, Object>> rows = listMap(defectRanking);
        long total = 0;
        for (Map<String, Object> r : rows) total += longVal(r.get("defectCount"));
        long acc = 0;
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>(r);
            long count = longVal(r.get("defectCount"));
            acc += count;
            item.put("totalDefect", total);
            item.put("accumulatedDefect", acc);
            item.put("accumulatedRate", total > 0 ? Math.round(acc * 10000.0 / total) / 100.0 : 0.0);
            result.add(item);
        }
        return result;
    }

    /**
     * 工厂总览 —— 面向厂长的「一页看清」汇总卡。
     *
     * <p>字段含义：
     * <ul>
     *   <li>{@code detectionTotal} 检测总量；{@code defectTotal} 缺陷总数；</li>
     *   <li>{@code highDefect} 高危缺陷数；{@code highRate} 高危占比（%）；</li>
     *   <li>{@code affectedWorkstation} 受影响工位数；{@code affectedCamera} 涉及相机数；</li>
     *   <li>{@code topDefectName} 首要缺陷类型；{@code topDefectRate} 其占比（%）；</li>
     *   <li>{@code yieldRateAvailable} 良率是否可算（图片通道无良品样本 → false）。</li>
     * </ul>
     */
    private Map<String, Object> buildPlantOverview(Map<String, Object> data) {
        Map<String, Object> kpi = map(data.get("kpi"));
        Map<String, Object> overview = new LinkedHashMap<>();
        long detection = longVal(kpi.get("totalCount"));
        long defect = longVal(kpi.get("defectCount"));
        long high = longVal(kpi.get("highCount"));
        overview.put("detectionTotal", detection);
        overview.put("defectTotal", defect);
        overview.put("highDefect", high);
        overview.put("highRate", defect > 0 ? Math.round(high * 10000.0 / defect) / 100.0 : 0.0);
        overview.put("defectPerImage", detection > 0 ? Math.round(defect * 10000.0 / detection) / 100.0 : 0.0);
        overview.put("affectedWorkstation", longVal(kpi.get("workstationCount")));
        overview.put("affectedCamera", longVal(kpi.get("cameraCount")));
        overview.put("yieldRateAvailable", !Boolean.FALSE.equals(kpi.get("yieldRateAvailable")));
        Object rate = kpi.get("yieldRate");
        overview.put("yieldRate", rate == null ? null : rate);
        List<Map<String, Object>> ranking = listMap(data.get("defectRanking"));
        if (!ranking.isEmpty()) {
            Map<String, Object> top = ranking.get(0);
            overview.put("topDefectName", top.get("defectName"));
            long topCount = longVal(top.get("defectCount"));
            overview.put("topDefectCount", topCount);
            overview.put("topDefectRate", defect > 0 ? Math.round(topCount * 10000.0 / defect) / 100.0 : 0.0);
        } else {
            overview.put("topDefectName", null);
            overview.put("topDefectCount", 0L);
            overview.put("topDefectRate", 0.0);
        }
        overview.put("dataSource", data.get("dataSource"));
        // ★ 2026-11-14 看板 D：等长前移窗口环比（较上一时段）。
        //   仅图片通道计算（appendWindowCompare 塞进 kpi）；聚合表通道无此键 → 前端显示「—」。
        Object prevWindow = kpi.get("prevWindowCount");
        if (prevWindow != null) {
            long prev = longVal(prevWindow);
            overview.put("dayOverDayCurrent", detection);
            overview.put("dayOverDayPrevious", prev);
            overview.put("dayOverDayRate", prev > 0
                    ? Math.round((detection - prev) * 10000.0 / prev) / 100.0 : null);
            overview.put("dayOverDayLabel", kpi.get("dayOverDayLabel"));
        }
        return overview;
    }

    /**
     * 图片统计「单遍内存聚合」入口（性能优化 2026-11-21）。
     *
     * <p>把 effectiveDefectType 解析、班次定义、诚实降级上报这些与 SQL 路径
     * <b>共用</b>的前置逻辑先算好，再交给 {@link DefectImageSummaryFastAggregator}。
     * 任何一步抛异常（如班次不存在 → IAE → 400）都由调用方整体回退 SQL 路径。
     */
    private Map<String, Object> buildDefectImageSummaryFast(LocalDateTime start, LocalDateTime end,
                                                            Long factoryId, Long lineId, List<Long> lineIds,
                                                            Long workstationId, List<Long> workstationIds,
                                                            Long cameraId, Long productId, String severity,
                                                            String defectType, Long shiftId, Long defectTypeId,
                                                            String dim) {
        // ★ 2026-11-21 评审 P1-4：defectTypeId 经映射表解析为现场上报名称（与 SQL 路径逐字一致）
        String effectiveDefectType = defectType;
        List<String> mappedNames = defectTypeId != null ? queryRepository.resolveDefectTypeNames(defectTypeId) : new ArrayList<>();
        boolean defectTypeIdApplied = false;
        if (mappedNames.size() == 1 && (effectiveDefectType == null || effectiveDefectType.trim().isEmpty())) {
            effectiveDefectType = mappedNames.get(0);
            defectTypeIdApplied = true;
        }
        Map<String, Object> shiftFilter = resolveShift(shiftId);
        Map<String, Object> shiftWindows = resolveShiftWindows();
        Map<String, Object> block = imageIgnoredFiltersBlock(productId, defectTypeId, defectTypeIdApplied, severity);
        @SuppressWarnings("unchecked")
        List<String> ignoredFilters = (List<String>) block.get("ignoredFilters");
        String ignoredMsg = (String) block.get("ignoredFilterMessage");
        Map<String, Object> data = buildTier2IfEligible(start, end, factoryId, lineId, lineIds,
                workstationId, workstationIds, cameraId, severity, effectiveDefectType, defectType,
                shiftId, dim, shiftWindows, ignoredFilters, ignoredMsg);
        if (data == null) {
            data = defectImageSummaryFastAggregator.build(start, end, factoryId, lineId, lineIds,
                    workstationId, workstationIds, cameraId, severity, effectiveDefectType, defectType,
                    shiftId, shiftFilter, dim, shiftWindows, ignoredFilters, ignoredMsg);
        }
        if (data == null) {
            return null;   // 主窗无图：让位 SQL 路径的聚合表兜底分支（口径不变）
        }

        // ★ 2026-12-16 第 1 层拆查询：日历块改为独立按天聚合 SQL，口径与 SQL 路径逐字一致。
        // ★ 2026-12-23 H-2：日历历史段（end-29d ~ 昨日）进一步改走 agg_stats_quality_30m 预聚合，
        //   当日段仍走明细；覆盖不足 / 带缺陷类型·严重度·班次筛选 / 异常时逐字回退原 30 天明细 SQL。
        //   ★ 缺陷类型用「原始」defectType（与 SQL 路径一致），不是映射后的 effectiveDefectType。
        try {
            data.put("dailyCalendar", resolveDailyCalendar(end, factoryId, lineId, lineIds,
                    workstationId, workstationIds, cameraId, defectType, effectiveDefectType,
                    severity, shiftId, dim));
        } catch (Exception ex) {
            // 日历是增强块，失败保留聚合器留的空列表即可，绝不影响主 KPI（与 SQL 路径容错一致）
            log.warn("图片统计日历块查询失败（保留空日历）：{}", ex.getMessage());
        }
        return data;
    }

    /**
     * line-summary 层 2 入口（2026-12-22）：长窗口的「历史整自然日」段改用预聚合表
     * （{@code agg_stats_quality_30m} / {@code agg_stats_defect_30m}），当日零碎时段仍走
     * 明细聚合器，两者相加合并。任何资格条件不满足即返回 null（调用方回退明细路径）。
     *
     * <p>资格条件（全部满足才启用，宁可不启用也不能算错）：
     * <ul>
     *   <li>开关 {@code analytics.line-summary-tier2=true}；</li>
     *   <li>窗口跨度 ≥ {@code min-days}（默认 7 天）；start 对齐零点、end 不是整零点；</li>
     *   <li>无班次筛 / 无缺陷类型筛 / 无严重度筛；dim ∈ {null, line, camera, workstation}；</li>
     *   <li>预聚合日表完整覆盖历史每一天（缺一天就回退）；</li>
     *   <li>白/夜班边界落在 30 分钟刻度（否则 30m 桶无法判定班次归属）。</li>
     * </ul>
     * 环比 prevWindowCount 在层 2 下不做（置 null）。
     */
    private Map<String, Object> buildTier2IfEligible(LocalDateTime start, LocalDateTime end,
                                                     Long factoryId, Long lineId, List<Long> lineIds,
                                                     Long workstationId, List<Long> workstationIds,
                                                     Long cameraId, String severity,
                                                     String effectiveDefectType, String rawDefectType,
                                                     Long shiftId, String dim,
                                                     Map<String, Object> shiftWindows,
                                                     List<String> ignoredFilters, String ignoredFilterMessage) {
        if (!tier2Enabled || preAggSummaryBuilder == null) {
            return null;
        }
        try {
            if (shiftId != null
                    || trimToNull(severity) != null
                    || trimToNull(effectiveDefectType) != null
                    || trimToNull(rawDefectType) != null) {
                return null;
            }
            String rawDim = dim == null ? "" : dim.trim();
            String dimToken;
            if (rawDim.isEmpty()) {
                dimToken = null;
            } else if ("line".equals(rawDim) || "camera".equals(rawDim) || "workstation".equals(rawDim)) {
                dimToken = rawDim;
            } else {
                return null;   // defectType / severity / shift 等维度走明细路径
            }
            if (!start.equals(start.toLocalDate().atStartOfDay())) {
                return null;
            }
            if (end.equals(end.toLocalDate().atStartOfDay())) {
                return null;
            }
            Duration span = Duration.between(start, end);
            if (span.toDays() < tier2MinDays) {
                return null;
            }
            LocalDate firstDay = start.toLocalDate();
            LocalDate lastHistDay = end.toLocalDate().minusDays(1);
            if (lastHistDay.isBefore(firstDay)) {
                return null;
            }
            if (!preAggSummaryBuilder.covers(firstDay, lastHistDay)) {
                return null;
            }
            LocalTime dayS = parseHhmmssLoose(shiftWindows == null ? null : shiftWindows.get("dayStart"));
            LocalTime dayE = parseHhmmssLoose(shiftWindows == null ? null : shiftWindows.get("dayEnd"));
            if (dayS == null || dayE == null || !halfHourAligned(dayS) || !halfHourAligned(dayE)) {
                return null;
            }
            boolean dayBucket = span.toDays() >= TREND_DAILY_BUCKET_THRESHOLD_DAYS;
            LocalDateTime histTo = end.toLocalDate().atStartOfDay();
            Map<String, Object> hist = preAggSummaryBuilder.build(start, histTo,
                    factoryId, lineId, lineIds, workstationId, workstationIds, cameraId,
                    dimToken, dayBucket, dayS, dayE, shiftWindows, ignoredFilters, ignoredFilterMessage);
            Map<String, Object> tail = null;
            if (end.isAfter(histTo)) {
                tail = defectImageSummaryFastAggregator.build(histTo, end,
                        factoryId, lineId, lineIds, workstationId, workstationIds, cameraId,
                        severity, effectiveDefectType, rawDefectType, shiftId, Collections.emptyMap(),
                        dim, shiftWindows, ignoredFilters, ignoredFilterMessage);
            }
            Map<String, Object> merged = preAggSummaryBuilder.merge(hist, tail, dayBucket);
            if (merged == null) {
                return null;
            }
            if (longVal(map(merged.get("kpi")).get("totalCount")) <= 0) {
                return null;
            }
            return merged;
        } catch (Exception ex) {
            log.warn("line-summary 层2 预聚合分支失败，回退明细路径：{}", ex.getMessage());
            return null;
        }
    }

    /**
     * 近 30 天日×缺陷数日历（2026-12-23 H-2）：历史段走 30m 预聚合，当日段走明细。
     *
     * <p>改造前每次冷查都跑一条固定 {@code end-29d ~ end} 的明细 SQL（现场慢日志头号：
     * 571 次 / 均 4.76s / 扫 431 万行），即使主统计已命中层 2 仍被它拖住。
     * 现在历史段从 {@code agg_stats_quality_30m} 按「自然日 × 相机」汇总
     * （{@code image_count = COUNT(f)}、{@code defect_count = SUM(f.defect_count)}，与明细逐字同口径），
     * 当日段只扫 1 天明细，再按 dayKey 累加、按 cameraId 去重重算 cameraCount。
     *
     * <p><b>回退纪律</b>：层 2 开关关闭、带缺陷类型/严重度/班次筛选、dim 非受控值、
     * 30m 表未覆盖历史段、或预聚合分支任何异常 → 一律回退原明细 SQL，口径绝不打折。
     */
    private List<Map<String, Object>> resolveDailyCalendar(
            LocalDateTime end, Long factoryId, Long lineId, List<Long> lineIds,
            Long workstationId, List<Long> workstationIds, Long cameraId,
            String defectType, String effectiveDefectType, String severity,
            Long shiftId, String dim) {
        LocalDateTime calStart = end.toLocalDate().minusDays(29).atStartOfDay();
        String rawDim = dim == null ? "" : dim.trim();
        boolean dimOk = rawDim.isEmpty() || "line".equals(rawDim)
                || "camera".equals(rawDim) || "workstation".equals(rawDim);
        boolean noFilter = shiftId == null && isBlank(defectType)
                && isBlank(effectiveDefectType) && isBlank(severity);
        if (tier2Enabled && preAggSummaryBuilder != null && preAggSummaryRepository != null
                && dimOk && noFilter) {
            LocalDate histFirst = calStart.toLocalDate();
            LocalDate histLast = end.toLocalDate().minusDays(1);
            if (!histLast.isBefore(histFirst)
                    && preAggSummaryBuilder.coversQuality30m(histFirst, histLast)) {
                try {
                    LocalDateTime histTo = end.toLocalDate().atStartOfDay();
                    List<Map<String, Object>> histRows = preAggSummaryRepository.fetchCalendarByCamera(
                            calStart, histTo, factoryId, unionIds(lineId, lineIds),
                            unionIds(workstationId, workstationIds), cameraId);
                    List<Object> tailParams = new ArrayList<>();
                    StringBuilder tailWhere = buildImageWhere(histTo, end, factoryId, lineId, lineIds,
                            workstationId, workstationIds, cameraId, null, null, tailParams);
                    List<Map<String, Object>> tailRows = queryRepository.queryDefectImageDailyCalendarByCamera(
                            CALENDAR_JOIN_CAM, tailWhere.toString(), tailParams);
                    return mergeDailyCalendarByCamera(histRows, tailRows);
                } catch (Exception ex) {
                    log.warn("日历预聚合分支失败，回退明细 SQL：{}", ex.getMessage());
                }
            }
        }
        List<Object> calendarParams = new ArrayList<>();
        StringBuilder calendarWhere = buildImageWhere(calStart, end, factoryId, lineId, lineIds,
                workstationId, workstationIds, cameraId, defectType, shiftId, calendarParams);
        return queryRepository.queryDefectImageDailyCalendar(
                CALENDAR_JOIN_CAM, calendarWhere.toString(), calendarParams);
    }

    /** 合并「历史预聚合」与「当日明细」两组 日×相机 行，口径与 COUNT(DISTINCT c.camera_id) 一致 */
    private List<Map<String, Object>> mergeDailyCalendarByCamera(
            List<Map<String, Object>> histRows, List<Map<String, Object>> tailRows) {
        Map<String, long[]> sums = new LinkedHashMap<>();
        Map<String, Set<Object>> cameras = new LinkedHashMap<>();
        for (Map<String, Object> r : histRows) {
            accumulateCalendarRow(sums, cameras, r);
        }
        for (Map<String, Object> r : tailRows) {
            accumulateCalendarRow(sums, cameras, r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : sums.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dayKey", e.getKey());
            m.put("imageCount", e.getValue()[0]);
            m.put("defectCount", e.getValue()[1]);
            m.put("cameraCount", cameras.get(e.getKey()).size());
            out.add(m);
        }
        out.sort(Comparator.comparing(o -> String.valueOf(o.get("dayKey"))));
        return out;
    }

    /** 辅助：把一条 日×相机 行累加进日历合并器 */
    private void accumulateCalendarRow(Map<String, long[]> sums, Map<String, Set<Object>> cameras,
                                       Map<String, Object> r) {
        if (r == null || r.get("dayKey") == null) {
            return;
        }
        String day = String.valueOf(r.get("dayKey"));
        long[] acc = sums.computeIfAbsent(day, k -> new long[2]);
        acc[0] += longVal(r.get("imageCount"));
        acc[1] += longVal(r.get("defectCount"));
        Object camId = r.get("cameraId");
        if (camId != null) {
            cameras.computeIfAbsent(day, k -> new HashSet<>()).add(camId);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static Set<Long> unionIds(Long single, List<Long> multi) {
        Set<Long> s = new LinkedHashSet<>();
        if (single != null) s.add(single);
        if (multi != null) s.addAll(multi);
        return s;
    }

    private static boolean halfHourAligned(LocalTime t) {
        return t.getNano() == 0 && t.getSecond() == 0 && (t.getMinute() == 0 || t.getMinute() == 30);
    }

    private static LocalTime parseHhmmssLoose(Object v) {
        if (v == null) {
            return null;
        }
        String s = v.toString().trim();
        if (s.length() == 5) {
            s = s + ":00";
        }
        try {
            return LocalTime.parse(s);
        } catch (Exception e) {
            return null;
        }
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /**
     * 图片通道「被丢弃的筛选」诚实降级上报块（P0-1 / B-1 / B-2，2026-11-21 抽取共用）。
     *
     * <p>返回的 Map 含 {@code ignoredFilters}（恒有）与
     * {@code ignoredFilterMessage}（列表非空时才有）—— 与旧内联代码的 put 顺序一致。
     */
    private static Map<String, Object> imageIgnoredFiltersBlock(Long productId, Long defectTypeId,
                                                                boolean defectTypeIdApplied, String severity) {
        List<String> ignoredFilters = new ArrayList<>();
        List<String> ignoredFilterNotes = new ArrayList<>();
        if (productId != null) {
            ignoredFilters.add("productId");
            ignoredFilterNotes.add("产品筛选对缺陷图片通道不生效：图片事实表不记录产品"
                    + "（camera_status.product_name 只是当前心跳快照，无历史）");
        }
        if (defectTypeId != null && !defectTypeIdApplied) {
            ignoredFilters.add("defectTypeId");
            ignoredFilterNotes.add("缺陷类型 ID 筛选未命中任何现场上报名称映射："
                    + "请在系统配置中维护「标准缺陷类型 → 设备上报名(source_code)」映射后重试");
        }
        if (severity != null && !severity.trim().isEmpty()) {
            ignoredFilters.add("severity(部分)");
            ignoredFilterNotes.add("严重度筛选**只作用于缺陷类型排行 / 缺陷透视 / 严重度分布**；"
                    + "KPI、趋势、工位与相机排行、时段热力图、班次对比按全部严重度统计");
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("ignoredFilters", ignoredFilters);
        if (!ignoredFilters.isEmpty()) {
            block.put("ignoredFilterMessage", String.join("；", ignoredFilterNotes) + "。");
        }
        return block;
    }

    /**
     * 基于「缺陷图片事实表」的统计（聚合表无数据时的兜底数据源）。
     *
     * <p>现场设备通过 {@code /api/v1/defect-images/upload} 上报，
     * 该通道只写 {@code defect_image_batch / defect_image_file / defect_image_box}，
     * <b>不写</b> {@code agg_quality_30m}。因此统计页若只读聚合表，
     * 在只有图片上报的现场就永远是 0 —— 实测线上 KPI 全为 0 正是此原因。
     *
     * <p>口径说明（与聚合表不同，前端需按 dataSource 区分展示）：
     * <ul>
     *   <li>{@code totalCount} = 缺陷图片张数（每张图代表一次检测事件）；</li>
     *   <li>{@code defectCount} = 缺陷框总数（一张图可能有多个缺陷框）；</li>
     *   <li>{@code okCount} = 0，{@code ngCount} = 缺陷图片数
     *       —— <b>图片通道只上报缺陷图，没有良品样本</b>，所以良率不可计算，
     *       前端对 {@code dataSource=DEFECT_IMAGE} 应显示「—」而不是 0%；</li>
     *   <li>{@code yieldRate} = null（不可计算），由前端显示「—」。</li>
     * </ul>
     */
    private Map<String, Object> buildDefectImageSummary(LocalDateTime start, LocalDateTime end,
                                                        Long factoryId, Long lineId, List<Long> lineIds,
                                                        Long workstationId, List<Long> workstationIds,
                                                        Long cameraId, Long productId, String severity,
                                                        String defectType, Long shiftId, Long defectTypeId,
                                                        String dim) {
        Map<String, Object> data = new LinkedHashMap<>();

        // 图片表的 camera_id 存的是相机编号（camera_code），需经 dim_camera 关联出维度
        // ★ H3（2026-11-24 深度评审）：补 IFNULL(c.is_deleted,0)=0 —— 软删相机不再提供
        //   维度（对齐 DailyReportRepository.REAL_CAMERA_JOIN 与图片列表路径
        //   cameraStatusJoinSql 的 cs.is_active=1 同一语义）。
        //   放 ON 子句保持 LEFT JOIN 语义：软删相机行 c.* 为 null → 归"未知"维度，
        //   与 fast 路径 fetchCameraDims 过滤后 get() 不到归 null 的行为一致；
        //   未建档相机的图片仍以 null 维度计入（与旧口径一致，避免总数跳变）。
        String joinCam = " LEFT JOIN dim_camera c ON c.camera_code = f.camera_id AND IFNULL(c.is_deleted, 0) = 0 ";

        // ★ 2026-11-21 评审 P1-4：若前端传了 defectTypeId，先经映射表解析为现场上报名称，
        //   再叠加到 defectType 筛选。映射不存在时 names 为空 → 保持原 ignoredFilter 上报，
        //   绝不静默吞（现场 source_code 目前是种子数据 p1/p2，未必等于上报名 → 落空属正常）。
        String effectiveDefectType = defectType;
        List<String> mappedNames = defectTypeId != null ? queryRepository.resolveDefectTypeNames(defectTypeId) : new ArrayList<>();
        boolean defectTypeIdApplied = false;
        if (mappedNames.size() == 1 && (effectiveDefectType == null || effectiveDefectType.trim().isEmpty())) {
            effectiveDefectType = mappedNames.get(0);
            defectTypeIdApplied = true;
        }

        List<Object> params = new ArrayList<>();
        StringBuilder where = buildImageWhere(start, end, factoryId, lineId, lineIds, workstationId,
                workstationIds, cameraId, effectiveDefectType, shiftId, params);
        String sevWhere = "";
        if (severity != null && !severity.trim().isEmpty()) {
            sevWhere = " AND b.severity = ? ";
        }

        // ================================================================
        // ★ 2026-11-15 P0-1（缺口 #2 收尾）：被丢弃的筛选必须**显式上报**
        // ================================================================
        // defectType / shiftId 已经真正落进 SQL（EXISTS + 时间窗）。
        // 但 productId 在图片通道**没有任何数据源**：defect_image_file/_box/_batch
        // 三张表都没有产品列，批次 metadata_json 里也不保证有。
        // camera_status.product_name 只是「心跳当前快照」，把它贴到历史行上是时间错配
        // （见 DefectImageRepository 的同类注释），所以不能拿来兜底。
        // 旧行为是静默忽略 —— 用户选了「产品 A」却看到全部数据，只会怀疑系统坏了。
        // 现在改为：如实回传 ignoredFilters，前端在筛选区给出「该筛选不生效」提示。
        // ★ 2026-11-21 计算逻辑抽到 imageIgnoredFiltersBlock（单遍快速聚合路径共用，
        //   保证两条路径的上报内容不漂移）。
        data.putAll(imageIgnoredFiltersBlock(productId, defectTypeId, defectTypeIdApplied, severity));

        Map<String, Object> kpi = new LinkedHashMap<>();
        List<Object> kpiParams = new ArrayList<>(params);
        Map<String, Object> imgStat = queryRepository.queryDefectImageKpi(joinCam, where.toString(), kpiParams);
        long imageCount = longVal(imgStat.get("imageCount"));
        long defectCount = longVal(imgStat.get("defectCount"));
        kpi.put("totalCount", imageCount);
        kpi.put("defectCount", defectCount);
        kpi.put("okCount", 0L);
        kpi.put("ngCount", imageCount);
        kpi.put("highCount", longVal(imgStat.get("highCount")));
        kpi.put("mediumCount", longVal(imgStat.get("mediumCount")));
        kpi.put("lowCount", longVal(imgStat.get("lowCount")));
        kpi.put("cameraCount", longVal(imgStat.get("cameraCount")));
        kpi.put("workstationCount", longVal(imgStat.get("workstationCount")));
        kpi.put("yieldRate", null);   // 图片通道无良品样本，良率不可计算
        kpi.put("ngRate", null);
        kpi.put("yieldRateAvailable", false);
        appendWindowCompare(kpi, start, end, joinCam, factoryId, lineId, lineIds, workstationId, workstationIds, cameraId, defectType, shiftId);
        data.put("kpi", kpi);

        // 趋势：按小时/整天聚合缺陷图与缺陷数。
        // ★ 2026-11-14 维度生效：dim 指定拆分维度时，趋势行带 seriesKey（多序列），
        //   缺陷排行按该维度分组（代替固定 defect_type）。其余数据块不受 dim 影响。
        // ★ 2026-11-15 P0-2：分桶粒度随跨度自适应 —— 30 天仍按小时分桶会返回 720 个点，
        //   折线糊成一片且分组本身是纯开销；跨度超过 3 天改按天分桶。
        String bucketExpr = TREND_HOUR_BUCKET;
        String granularity = "HOUR";
        if (java.time.Duration.between(start, end).toDays() >= TREND_DAILY_BUCKET_THRESHOLD_DAYS) {
            bucketExpr = TREND_DAY_BUCKET;
            granularity = "DAY";
        }
        data.put("trendGranularity", granularity);
        DimSplit split = resolveDimSplit(dim);
        List<Object> trendParams = new ArrayList<>(params);
        if (split == null) {
            data.put("trend", queryRepository.queryDefectImageTrend(joinCam, where.toString(), trendParams, bucketExpr));
        } else {
            String trendJoin = joinCam + split.join
                    + (split.needBoxJoin ? " LEFT JOIN defect_image_box b ON b.image_id = f.image_id " : "");
            data.put("trend", queryRepository.queryDefectImageTrendGrouped(
                    trendJoin, where.toString(), trendParams, split.expr, bucketExpr));
        }

        // 日×缺陷数日历（P2 日历热力图）：**固定近 30 天窗口**，不跟随当前时间范围收窄。
        // ★ 2026-11-17 现场复核：原先复用主 where，时间范围选「今天」时日历只剩 1 个数据点，
        //   内置「缺陷日历（近 30 天）」名不副实、图上一个格子 —— 日历的用途是看节律与
        //   停线空档，需要连续日序列。其余筛选（工厂/产线/工位/相机/缺陷类型/班次）照常生效。
        data.put("dailyCalendar", resolveDailyCalendar(end, factoryId, lineId, lineIds,
                workstationId, workstationIds, cameraId, defectType, defectType,
                null, shiftId, dim));

        // 缺陷类型排行：按 defect_image_box 的 defect_type（现场口径为中文缺陷名）
        List<Object> rankParams = new ArrayList<>(params);
        if (!sevWhere.isEmpty()) { rankParams.add(severity.trim().toUpperCase(Locale.ROOT)); }
        if (split == null) {
            data.put("defectRanking", queryRepository.queryDefectImageRanking(joinCam, where.toString(), sevWhere, rankParams));
        } else {
            // 排行 SQL 自带 defect_image_box b，split.join 只能拼非 box 的额外 JOIN
            data.put("defectRanking", queryRepository.queryDefectImageRankingGrouped(
                    joinCam + split.join, where.toString(), sevWhere, rankParams, split.expr));
        }

        // 工位排行
        List<Object> stationParams = new ArrayList<>(params);
        data.put("stationRanking", queryRepository.queryDefectImageStationRanking(joinCam, where.toString(), stationParams));

        // 相机排行
        List<Object> cameraParams = new ArrayList<>(params);
        data.put("cameraRanking", queryRepository.queryDefectImageCameraRanking(joinCam, where.toString(), cameraParams));

        // 产品缺陷透视：图片通道无产品维度，用缺陷类型作列
        data.put("defectPivot", queryRepository.queryDefectImagePivot(joinCam, where.toString(), sevWhere, rankParams));

        // 严重度分布
        data.put("severityDistribution", queryRepository.queryDefectImageSeverityDistribution(joinCam, where.toString(), sevWhere, rankParams));

        // ★ 2026-11-14 看板 A / D 新增数据块（均受当前全部筛选约束）：
        //   时段×类型热力图、班次×类型对比（含班次名，供前端图例）。
        //   班次分桶窗口固定取班次定义（白班 08-20 / 夜班 20-08），
        //   与「筛选了某个班次」无关 —— 筛选只收窄数据范围，不改变分桶。
        List<Object> heatParams = new ArrayList<>(params);
        List<Map<String, Object>> heatmap =
                queryRepository.queryDefectImageHourlyHeatmap(joinCam, where.toString(), heatParams);
        data.put("hourlyHeatmap", heatmap);
        // ★ 2026-11-20 复测 R-1：热力图 SQL 是 LIMIT 360，现场实测完整组合数 422
        //   → **静默丢 62 格（14.7%）**且无任何提示 → 用户以为看到的是完整热力图。
        //   修法（诚实降级）：如实回传真实组合数与被截断的格数，由前端提示。
        //   不改 LIMIT —— 完整 422 行本身不是大数据量，但把上限放大到不设限会让
        //   极端筛选（多产线 + 长时间窗）下的查询量不可控。
        int heatTotalCombos = queryRepository.countDefectImageHourlyHeatmapCombos(joinCam, where.toString(), heatParams);
        data.put("hourlyHeatmapTotalCombos", heatTotalCombos);
        data.put("hourlyHeatmapTruncated", heatTotalCombos > heatmap.size());
        data.put("hourlyHeatmapTruncatedCount", Math.max(heatTotalCombos - heatmap.size(), 0));

        Map<String, Object> shiftWindows = resolveShiftWindows();
        List<Object> shiftParams = new ArrayList<>(params);
        List<Map<String, Object>> shiftCompare = queryRepository.queryDefectImageShiftCompare(joinCam, where.toString(),
                shiftParams, (String) shiftWindows.get("dayStart"), (String) shiftWindows.get("dayEnd"));
        data.put("shiftCompare", shiftCompare);
        // ★ 2026-11-20 复测 R-2：班次对比 SQL 是 LIMIT 12，现场实测有 37 种缺陷类型
        //   → **静默丢掉 25 种（67.6%）**，被截类型合计 10706 个缺陷框。
        //   班次对比是「对比」场景，缺 2/3 的类型 → 对比结论直接失真。
        int shiftTotalTypes = queryRepository.countDefectImageShiftCompareTypes(joinCam, where.toString(), shiftParams);
        data.put("shiftCompareTotalTypes", shiftTotalTypes);
        data.put("shiftCompareTruncated", shiftTotalTypes > shiftCompare.size());
        data.put("shiftCompareTruncatedCount", Math.max(shiftTotalTypes - shiftCompare.size(), 0));
        data.put("shiftNames", shiftWindows);

        return data;
    }

    /**
     * 图片通道公共 WHERE 片段（2026-11-14 提取，供环比前移窗口复用）。
     *
     * <p>defectType 为现场实际上报的类型文本（接头/小污点…），与 dim_defect_type 的
     * 标准类型 ID 完全不相交，因此按文本对 defect_image_box 精确匹配（EXISTS）——
     * 与 DefectImageRepository 的口径一致，绝不能用 LIKE（类型名互相包含会放大结果集）。
     *
     * <p>shiftId 按时间窗推导：dim_shift 里白班 08:00-20:00、夜班 20:00-08:00（跨天）。
     * 事实表没有 shift_id 列，只能从 capture_time 的小钟点落在哪个班次窗口来判断。
     */
    /**
     * 维度拆分解析（2026-11-14 看板维度生效）。
     *
     * <p>返回 null 表示不拆分（dim 缺省或不可识别，行为与旧版完全一致）。
     * expr 是 GROUP BY 的维度表达式；join 是该表达式需要的额外 JOIN 片段。
     * 相机维度按 code-first 取编号（camera_name 跨产线重名，两个 Cam1 会并成一根柱）。
     */
    private DimSplit resolveDimSplit(String dim) {
        if (dim == null || dim.trim().isEmpty()) {
            return null;
        }
        // ★ 不能 toLowerCase：维度 token 是 camelCase（defectType），小写后永远匹配不上
        String token = dim.trim();
        switch (token) {
            case "camera":
                return new DimSplit("COALESCE(NULLIF(c.camera_code,''), c.camera_name, f.camera_id)", "", false);
            case "workstation":
                return new DimSplit("COALESCE(NULLIF(w.station_name,''), CONCAT('工位#', IFNULL(c.workstation_id, 0)))",
                        " LEFT JOIN dim_workstation w ON w.workstation_id = c.workstation_id ", false);
            case "line":
                // 产线维（2026-11-16）：相机→产线，支撑「同工位跨产线」「同类型跨产线」对比。
                // 序列名 code-first：优先 line_name，其次 line_code；无产线归属的相机
                // （c.line_id 为空）归入「产线#0」，LEFT JOIN 不丢图，与工位/相机维的兜底口径一致。
                return new DimSplit("COALESCE(NULLIF(l.line_name,''), l.line_code, CONCAT('产线#', IFNULL(c.line_id, 0)))",
                        " LEFT JOIN dim_production_line l ON l.line_id = c.line_id ", false);
            case "defectType":
                // 趋势块本不带 box 表，由 needBoxJoin 标记在趋势处补 LEFT JOIN
                // （有 40 张图无缺陷框，不能 INNER JOIN 丢图）；join 只放非 box 的额外 JOIN，
                // 因为排行块 SQL 自带 defect_image_box b，再拼一次会别名冲突。
                return new DimSplit("COALESCE(b.defect_type, '未知')", "", true);
            case "severity":
                return new DimSplit("COALESCE(b.severity, 'UNKNOWN')", "", true);
            case "shift":
                Map<String, Object> windows = resolveShiftWindows();
                String dayStart = String.valueOf(windows.get("dayStart"));
                String dayEnd = String.valueOf(windows.get("dayEnd"));
                return new DimSplit("CASE WHEN TIME(f.capture_time) >= '" + dayStart
                        + "' AND TIME(f.capture_time) < '" + dayEnd + "' THEN '白班' ELSE '夜班' END", "", false);
            default:
                return null;
        }
    }

    /** 维度拆分的表达式 + 额外 JOIN（不可变小对象）。needBoxJoin：趋势块是否要补 box 表 JOIN。 */
    private static final class DimSplit {
        final String expr;
        final String join;
        final boolean needBoxJoin;

        DimSplit(String expr, String join, boolean needBoxJoin) {
            this.expr = expr;
            this.join = join;
            this.needBoxJoin = needBoxJoin;
        }
    }

    /**
     * 单值 ID（xxxId）与集合 ID（xxxIds）取并集后追加 {@code = ?} / {@code IN (?,?…)} 条件。
     * 产线、工位共用（2026-11-17）：前端多选时同时带上单值兜底与全集，只认单值会退化成第一条。
     */
    private static void appendIdFilter(StringBuilder where, List<Object> params, String column,
                                       Long single, List<Long> multi) {
        List<Long> effective = new ArrayList<>();
        if (single != null) effective.add(single);
        if (multi != null) for (Long id : multi) if (!effective.contains(id)) effective.add(id);
        if (effective.isEmpty()) return;
        if (effective.size() == 1) {
            where.append(" AND ").append(column).append(" = ? ");
            params.add(effective.get(0));
            return;
        }
        where.append(" AND ").append(column).append(" IN (");
        for (int i = 0; i < effective.size(); i++) {
            if (i > 0) where.append(',');
            where.append('?');
            params.add(effective.get(i));
        }
        where.append(") ");
    }

    private StringBuilder buildImageWhere(LocalDateTime start, LocalDateTime end,
                                          Long factoryId, Long lineId, List<Long> lineIds,
                                          Long workstationId, List<Long> workstationIds, Long cameraId,
                                          String defectType, Long shiftId, List<Object> params) {
        StringBuilder where = new StringBuilder(" WHERE f.capture_time BETWEEN ? AND ? ");
        params.add(Timestamp.valueOf(start));
        params.add(Timestamp.valueOf(end));
        if (factoryId != null) { where.append(" AND c.factory_id = ? "); params.add(factoryId); }
        // ★ 2026-11-17 多产线 / 多工位：单值参数与集合参数取**并集**后按 IN 汇总。
        //   前端多选时会同时带 lineId=lineIds[0]（单值兜底）与 lineIds（全集），
        //   若只认 lineId 会把多选退化成第一条（现场实测：勾 ZK09+ZK06 只出 ZK09）。
        appendIdFilter(where, params, "c.line_id", lineId, lineIds);
        appendIdFilter(where, params, "c.workstation_id", workstationId, workstationIds);
        if (cameraId != null) { where.append(" AND c.camera_id = ? "); params.add(cameraId); }
        if (defectType != null && !defectType.trim().isEmpty()) {
            where.append(" AND EXISTS (SELECT 1 FROM defect_image_box bt " +
                    "WHERE bt.image_id = f.image_id AND bt.defect_type = ?) ");
            params.add(defectType.trim());
        }
        if (shiftId != null) {
            Map<String, Object> shift = resolveShift(shiftId);
            if (!shift.isEmpty()) {
                String s = hhmmss(shift.get("startTime"));
                String e = hhmmss(shift.get("endTime"));
                boolean crossDay = longVal(shift.get("crossDay")) == 1;
                // 时间窗字面量来自 dim_shift 的 LocalTime，无注入面
                if (crossDay) {
                    where.append(" AND (TIME(f.capture_time) >= '").append(s)
                            .append("' OR TIME(f.capture_time) < '").append(e).append("') ");
                } else {
                    // ★ 2026-11-14 线上验证抓到的拼接 bug：这里曾多写一个右括号
                    //   （... < '08:00:00')）→ 白班筛选 SQL 语法错 → 500。
                    //   mock 契约测试不执行真 SQL，这类拼接错误只能靠线上验证暴露。
                    where.append(" AND TIME(f.capture_time) >= '").append(s)
                            .append("' AND TIME(f.capture_time) < '").append(e).append("' ");
                }
            }
        }
        return where;
    }

    /** 等长前移窗口环比：本窗口 vs 紧邻的前一等长窗口（厂长日报「较上一时段」卡）。 */
    private void appendWindowCompare(Map<String, Object> kpi, LocalDateTime start, LocalDateTime end,
                                     String joinCam, Long factoryId, Long lineId, List<Long> lineIds,
                                     Long workstationId, List<Long> workstationIds,
                                     Long cameraId, String defectType, Long shiftId) {
        kpi.put("prevWindowCount", null);
        kpi.put("dayOverDayRate", null);
        kpi.put("dayOverDayLabel", null);
        try {
            java.time.Duration span = java.time.Duration.between(start, end);
            if (span.isZero() || span.isNegative()) {
                return;
            }
            List<Object> prevParams = new ArrayList<>();
            StringBuilder prevWhere = buildImageWhere(start.minus(span), start, factoryId, lineId, lineIds,
                    workstationId, workstationIds, cameraId, defectType, shiftId, prevParams);
            long prevCount = queryRepository.countDefectImages(joinCam, prevWhere.toString(), prevParams);
            long current = longVal(kpi.get("totalCount"));
            kpi.put("prevWindowCount", prevCount);
            if (prevCount > 0) {
                kpi.put("dayOverDayRate", Math.round((current - prevCount) * 10000.0 / prevCount) / 100.0);
            }
            long days = span.toDays();
            long hours = span.toHours();
            kpi.put("dayOverDayLabel", days >= 1 ? "较前 " + days + " 天" : (hours >= 1 ? "较前 " + hours + " 小时" : "较前时段"));
        } catch (Exception ex) {
            // 环比是增强信息，任何失败都不能影响主 KPI
            log.warn("计算前移窗口环比失败（不影响主统计）：{}", ex.getMessage());
        }
    }

    /**
     * 班次定义查询（dim_shift 主键）。
     *
     * <p>★ 2026-11-19 评审 B-7：原实现查不到时返回<b>空 Map</b>，
     * 而调用处 {@code if (!shift.isEmpty())} 判断「空 Map = 不加条件」
     * → 传了一个**不存在的班次 ID**（如 {@code shiftId=99999}）时，
     * 结果是**不加任何班次条件** → 返回**全量数据** ——
     * 用户以为在看某个班次，实际看到的是全部班次。
     *
     * <p>而 {@code lineId} / {@code cameraId} 传不存在的值是返回**空集**（正确）——
     * 只有班次这一路行为不一致。
     *
     * <p>现在：{@code shiftId != null} 但查不到定义 → 抛
     * {@link IllegalArgumentException} → HTTP 400，明确告诉调用方「这个班次不存在」，
     * 而不是悄悄返回全量。
     *
     * <p>注：SQL 异常仍按原样吞掉返回空 Map（那是**服务端故障**，
     * 不该伪装成「班次不存在」），但这种情况由日志记录。
     */
    private Map<String, Object> resolveShift(Long shiftId) {
        if (shiftId == null) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> shift = queryRepository.findShiftById(shiftId);
            if (shift == null || shift.isEmpty()) {
                throw new IllegalArgumentException("班次不存在: shiftId=" + shiftId);
            }
            return shift;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception ex) {
            log.warn("查询班次定义失败（按不筛选班次处理）: shiftId={} err={}", shiftId, ex.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /** LocalTime/Time → 'HH:mm:ss' 字面量（时间窗拼接用） */
    private String hhmmss(Object time) {
        if (time == null) {
            return "00:00:00";
        }
        String s = time.toString();
        return s.length() == 5 ? s + ":00" : s;
    }

    /**
     * 班次对比的分桶窗口：dim_shift 里不跨天且最早开始的为白班，跨天的为夜班。
     * 取不到定义时退化为硬编码 08:00-20:00（与现场 dim_shift 实际配置一致）。
     */
    private Map<String, Object> resolveShiftWindows() {
        Map<String, Object> windows = new LinkedHashMap<>();
        windows.put("day", "白班");
        windows.put("night", "夜班");
        windows.put("dayStart", "08:00:00");
        windows.put("dayEnd", "20:00:00");
        try {
            List<Map<String, Object>> shifts = queryRepository.listShiftsForCompare();
            if (shifts.size() >= 2) {
                windows.put("day", String.valueOf(shifts.get(0).getOrDefault("shiftName", "白班")));
                windows.put("night", String.valueOf(shifts.get(1).getOrDefault("shiftName", "夜班")));
                windows.put("dayStart", hhmmss(shifts.get(0).get("startTime")));
                windows.put("dayEnd", hhmmss(shifts.get(0).get("endTime")));
            }
        } catch (Exception ex) {
            log.warn("读取班次定义失败，班次对比退化为默认 08:00-20:00：{}", ex.getMessage());
        }
        return windows;
    }

    // ==================== 以下为随查询引擎一并迁入的 SQL 构建器与参数工具 ====================
    // 原位于 Controller 尾部工具区；因被 buildSummary 链路调用而一并下沉。
    // Controller 侧保留同名副本供看板 CRUD / 导出使用（见类注释「刻意保留的工具方法副本」）。

    private List<Map<String, Object>> buildDefectPivot(String defectTable, String timeColumn, boolean daily,
                                                       LocalDateTime start, LocalDateTime end,
                                                       Long factoryId, Long lineId, Long workstationId,
                                                       Long cameraId, Long productId, Long shiftId) {
        List<Object> params = new ArrayList<>();
        String where = buildDefectWhere(timeColumn, daily, start, end, factoryId, lineId, workstationId,
                cameraId, productId, shiftId, null, null, params);
        return queryRepository.queryDefectPivot(defectTable, where, params);
    }

    private String buildQualityWhere(String timeColumn, boolean daily, LocalDateTime start, LocalDateTime end,
                                     Long factoryId, Long lineId, Long workstationId,
                                     Long cameraId, Long productId, Long shiftId, List<Object> params) {
        return buildQualityWhereAlias(null, timeColumn, daily, start, end, factoryId, lineId,
                workstationId, cameraId, productId, shiftId, params);
    }

    private String buildQualityWhereAlias(String alias, String timeColumn, boolean daily,
                                          LocalDateTime start, LocalDateTime end,
                                          Long factoryId, Long lineId, Long workstationId,
                                          Long cameraId, Long productId, Long shiftId, List<Object> params) {
        String prefix = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        StringBuilder where = new StringBuilder(" WHERE " + prefix + timeColumn + " BETWEEN ? AND ? ");
        addTimeParams(daily, start, end, params);
        add(where, params, prefix + "factory_id", factoryId);
        add(where, params, prefix + "line_id", lineId);
        add(where, params, prefix + "workstation_id", workstationId);
        add(where, params, prefix + "camera_id", cameraId);
        add(where, params, prefix + "product_id", productId);
        add(where, params, prefix + "shift_id", shiftId);
        return where.toString();
    }

    private String buildDefectWhere(String timeColumn, boolean daily, LocalDateTime start, LocalDateTime end,
                                    Long factoryId, Long lineId, Long workstationId,
                                    Long cameraId, Long productId, Long shiftId,
                                    Long defectTypeId, String severity, List<Object> params) {
        StringBuilder where = new StringBuilder(" WHERE " + timeColumn + " BETWEEN ? AND ? ");
        addTimeParams(daily, start, end, params);
        add(where, params, "factory_id", factoryId);
        add(where, params, "line_id", lineId);
        add(where, params, "workstation_id", workstationId);
        add(where, params, "camera_id", cameraId);
        add(where, params, "product_id", productId);
        add(where, params, "shift_id", shiftId);
        add(where, params, "defect_type_id", defectTypeId);
        if (severity != null && !severity.trim().isEmpty()) {
            where.append(" AND severity = ? ");
            params.add(severity.trim().toUpperCase(Locale.ROOT));
        }
        return where.toString();
    }

    private void addTimeParams(boolean daily, LocalDateTime start, LocalDateTime end, List<Object> params) {
        if (daily) {
            params.add(java.sql.Date.valueOf(start.toLocalDate()));
            params.add(java.sql.Date.valueOf(end.toLocalDate()));
        } else {
            params.add(java.sql.Timestamp.valueOf(start));
            params.add(java.sql.Timestamp.valueOf(end));
        }
    }

    private boolean shouldUseDailyAggregation(LocalDateTime start, LocalDateTime end) {
        long days = ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate()) + 1;
        return days >= DAILY_AGGREGATION_THRESHOLD_DAYS;
    }

    private void add(StringBuilder where, List<Object> params, String column, Long value) {
        if (value != null) {
            where.append(" AND ").append(column).append(" = ? ");
            params.add(value);
        }
    }

    private LocalDateTime parseTime(String value, LocalDateTime defaultValue) {
        if (value == null || value.trim().isEmpty()) return defaultValue;
        String text = value.trim();
        try {
            return LocalDateTime.parse(text, DT);
        } catch (java.time.format.DateTimeParseException e) {
            try {
                return LocalDateTime.parse(text);
            } catch (java.time.format.DateTimeParseException e2) {
                throw new IllegalArgumentException(
                        "时间格式错误，应为 yyyy-MM-dd HH:mm:ss，收到: " + value);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        if (value instanceof Map) return (Map<String, Object>) value;
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> listMap(Object value) {
        if (value instanceof List) return (List<Map<String, Object>>) value;
        return new ArrayList<>();
    }

    private Long longVal(Object o) {
        Long value = longOrNull(o);
        return value == null ? 0L : value;
    }

    private Long longOrNull(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return ((Number) o).longValue();
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }

    private String strOrNull(Object o) { return o == null ? null : String.valueOf(o); }

    private int intVal(Object o, int defaultValue) {
        if (o == null) return defaultValue;
        if (o instanceof Number) return ((Number) o).intValue();
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? defaultValue : Integer.parseInt(s);
    }

    private boolean boolVal(Object o, boolean defaultValue) {
        if (o == null) return defaultValue;
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        String s = String.valueOf(o).trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return defaultValue;
        return "1".equals(s) || "true".equals(s) || "yes".equals(s) || "on".equals(s);
    }

    private String firstNonBlank(String a, String b) {
        return a == null || a.trim().isEmpty() ? b : a.trim();
    }

    private String clip(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
