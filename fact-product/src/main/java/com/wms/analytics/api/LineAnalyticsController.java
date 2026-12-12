package com.wms.analytics.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.analytics.app.DailyAggregationService;
import com.wms.analytics.app.LineAnalyticsQueryService;
import com.wms.analytics.app.DefectImageSummaryFastAggregator;
import com.wms.analytics.infra.repository.AnalyticsAggregationRepository;
import com.wms.analytics.infra.repository.AnalyticsDashboardRepository;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository;
import com.wms.analytics.infra.repository.LineAnalyticsRepository;
import com.wms.shared.common.ResultVO;
import com.wms.shared.common.TtlCache;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 产线统计 P0 接口。
 *
 * 首期直接基于 agg_quality_30m / agg_defect_type_30m 查询，
 * 后续动态报表配置仍使用 cfg_analytics_dashboard / cfg_analytics_widget 扩展。
 *
 * <p><b>DDD P3 批次④</b>：全部 SQL 已下沉到 analytics 域的四个 Repository
 * （查询 / 看板配置 / 聚合任务 / 元数据），本类只保留 HTTP 编排、
 * WHERE 拼装与响应封装。
 */
@RestController
@RequestMapping("/api/v1/analytics")
public class LineAnalyticsController {

    /**
     * 多选 ID（lineIds / workstationIds）的数量上限。
     *
     * <p>★ 2026-11-20 复测 R-4：超限时**明确报错**而非静默截断。
     * 现场只有 6 条产线 / 6 个工位 → 传超 50 个几乎必然是调用方 bug。
     */
    private static final int MAX_MULTI_ID_COUNT = 50;

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LineAnalyticsController.class);

    @Autowired
    private LineAnalyticsRepository lineAnalyticsRepository;

    @Autowired
    private LineAnalyticsQueryRepository queryRepository;

    @Autowired
    private AnalyticsDashboardRepository dashboardRepository;

    @Autowired
    private AnalyticsAggregationRepository aggregationRepository;

    @Autowired
    private DefectImageSummaryFastAggregator defectImageSummaryFastAggregator;

    /**
     * 图片统计「单遍内存聚合」开关（性能优化 2026-11-21）。
     *
     * <p>开（默认）：一次响应只跑 1 条窗口取数 SQL + 3 条小维表 SQL，其余 12 个数据块
     * 全部内存聚合（原路径是 12+ 条全表扫描 SQL，冷查 ~3.9s）。主窗口无数据或聚合异常
     * 时自动回退原 SQL 路径；配置关闭即完全回退。
     */
    @Value("${analytics.image-summary-fast:true}")
    private boolean imageSummaryFastEnabled;

    /**
     * 时间格式解析器（严格模式）。
     *
     * <p>★ 2026-11-19 评审 B-5：原用默认的 {@code ResolverStyle.SMART}，
     * 它会把**不存在的日期静默纠正到当月最后一天** ——
     * {@code 2026-11-31} → {@code 2026-11-30}、{@code 2026-02-30} → {@code 2026-02-28}，
     * 且<b>完全不报错</b>。后果：用户以为查的是 11-31，实际查的是 11-30
     * → <b>在有数据的月份上会少算一天，且页面毫无异常表现</b>。
     *
     * <p>改用 {@code ResolverStyle.STRICT}：日期越界直接抛
     * {@link java.time.format.DateTimeParseException} → 由 {@link #parseTime}
     * 转成 {@link IllegalArgumentException} → HTTP 400。
     *
     * <p>★ 注意：STRICT 模式下<b>年必须写 {@code uuuu} 而不是 {@code yyyy}</b>
     * （{@code yyyy} 是「年-of-era」，STRICT 下会被严格校验而失败）。
     */
    private static final DateTimeFormatter DT = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final int DAILY_AGGREGATION_THRESHOLD_DAYS = 3;
    /**
     * 默认视图预热间隔（2026-11-25 诊断 O-2）。
     *
     * <p>原 45s + 缓存键按分钟归一化 → 分钟切换后最长 45s 冷查（现场实测 1.6s×2）。
     * 2026-12-12 性能评审 P0-1：定时任务间隔 25s → 55s（与 60s TTL 对齐），
     * 且预热写缓存前先查缓存，同一分钟内只真正计算一次；
     * 分钟切换仍由「第 45 秒起预热下一分钟键」兜住，最大数据延迟仍由 TTL 60s 约束。
     */
    private static final long SUMMARY_WARMUP_INTERVAL_MS = 55_000L;
    /** 每分钟第 45 秒起开始预热下一分钟的缓存键 */
    private static final int SUMMARY_WARMUP_NEXT_MINUTE_AFTER_SECOND = 45;
    // 2026-12-12：RECENT_REFRESH_WINDOW_DAYS / RECENT_REFRESH_INTERVAL_MS /
    //   STALE_TRIGGER_MIN_INTERVAL_MS / ORPHAN_PURGE_MIN_INTERVAL_MS /
    //   SCHEDULED_RETRY_INTERVAL_MS 已随聚合逻辑迁至 DailyAggregationService，
    //   对外暴露的三个值改为读 DailyAggregationService 的公开常量。
    /** line-summary 响应短缓存：TTL 60s（前端 30s 轮询可命中一半以上），容量按并发筛选组合封顶 */
    private static final long SUMMARY_CACHE_TTL_MS = 60 * 1000L;
    private static final int SUMMARY_CACHE_MAX_ENTRIES = 64;
    private static final String XLSX_MEDIA_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    /**
     * 趋势分桶表达式（常量白名单，绝不拼接用户输入）。
     * 跨度 ≤ 阈值按小时（现场看小时分布），超过则按天（30 天 = 720 点 → 31 点）。
     */
    private static final String TREND_HOUR_BUCKET = "DATE_FORMAT(f.capture_time,'%Y-%m-%d %H:00:00')";
    private static final String TREND_DAY_BUCKET = "DATE_FORMAT(f.capture_time,'%Y-%m-%d')";
    private static final int TREND_DAILY_BUCKET_THRESHOLD_DAYS = 3;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 日聚合应用服务（2026-12-12 从本类迁出）。
     *
     * <p>原在本类的 {@code @Scheduled} 定时任务、单线程执行器、{@code TransactionTemplate}
     * 与 4 个节流状态字段，已全部下沉到 {@link com.wms.analytics.app.DailyAggregationService}
     * 与 {@link com.wms.analytics.infra.task.DailyAggregationTask}（规范 N1 §5.1 铁律④）。
     * 本类只保留 HTTP 编排：解析参数 → 调服务 → 封装 {@code ResultVO}。</p>
     */
    @Autowired
    private DailyAggregationService dailyAggregationService;

    /**
     * 产线统计查询服务（2026-12-12 从本类迁出）。
     *
     * <p>查询引擎（数据源路由、12 个数据块聚合、维度拆分、WHERE 拼装、短缓存与预热）
     * 已下沉到 {@link com.wms.analytics.app.LineAnalyticsQueryService}。
     * 本类只保留：参数解析 → 调服务 → 封装 {@code ResultVO}。</p>
     */
    @Autowired
    private LineAnalyticsQueryService queryService;

    /**
     * line-summary 短缓存（v3 H-2 / PERF-03）。
     *
     * <p>一次 {@code /line-summary} 要打 69 次 Repository 聚合查询，页面 30s 轮询时
     * 完全相同的筛选条件会被反复重算。这里按「全部筛选参数 + 时间窗」做键，
     * 60s 内直接复用上一次的响应。
     *
     * <p><b>为什么不缓存到更久</b>：产线是实时看板，超过 1 分钟的数据在现场会被质疑；
     * 12 次/分钟的重复计算已经足够消除。
     * <p><b>为什么不用 Spring Cache</b>：现场离线部署，少一个三方依赖少一条发版链。
     */
    private final TtlCache<String, Map<String, Object>> summaryCache =
            new TtlCache<>(SUMMARY_CACHE_TTL_MS, SUMMARY_CACHE_MAX_ENTRIES);

    // 2026-12-12：以下并发状态与台账字段已随聚合逻辑迁出至 DailyAggregationService ——
    //   recentRefreshInFlight / lastStaleTriggerAt / lastOrphanPurgeAt /
    //   lastScheduledSubmitAt / lastRecentRefreshAt / emptySourceNoticeLogged /
    //   transactionManager / txTemplate()。读写入口改为 dailyAggregationService.getLastRecentRefreshAt()。

    @GetMapping("/metadata")
    public ResultVO<Map<String, Object>> metadata() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("products", lineAnalyticsRepository.listEnabledProducts());
        data.put("defectTypes", lineAnalyticsRepository.listEnabledDefectTypes());
        data.put("positions", lineAnalyticsRepository.listEnabledPositions());
        data.put("cameras", lineAnalyticsRepository.listEnabledCameras());
        data.put("shifts", lineAnalyticsRepository.listEnabledShifts());

        List<Map<String, Object>> widgetTypes = new ArrayList<>();
        widgetTypes.add(item("KPI", "指标卡", "展示产量、OK、NG、良率等核心指标"));
        widgetTypes.add(item("LINE", "趋势折线", "按时间展示产量、NG、良率趋势"));
        widgetTypes.add(item("BAR", "柱状图", "按产线、工位、相机、产品对比"));
        widgetTypes.add(item("STACK_BAR", "堆叠柱状图", "按缺陷类型堆叠展示"));
        widgetTypes.add(item("RANK", "排行", "展示 Top 缺陷/工位/相机"));
        widgetTypes.add(item("PIVOT", "透视表", "动态生成产品缺陷列"));
        widgetTypes.add(item("PLANT_OVERVIEW", "工厂总览", "厂长视角：规模、风险等级、首要缺陷一页看清"));
        widgetTypes.add(item("PARETO", "帕累托图", "缺陷类型累计占比，定位主要矛盾"));
        widgetTypes.add(item("SEVERITY", "严重度构成", "高/中/低缺陷占比，判断质量风险等级"));
        widgetTypes.add(item("HEATMAP", "时段热力图", "小时×缺陷类型，定位高发时段"));
        widgetTypes.add(item("PIE", "占比饼图", "缺陷类型/严重度占比构成（环形图）"));
        widgetTypes.add(item("CALENDAR", "日历热力图", "按自然日看缺陷量的节律与空档"));
        data.put("widgetTypes", widgetTypes);

        List<Map<String, Object>> dimensions = new ArrayList<>();
        dimensions.add(item("time", "时间", "30分钟/日粒度"));
        dimensions.add(item("factory", "工厂", "按工厂筛选和汇总"));
        dimensions.add(item("line", "产线", "按产线筛选和对比"));
        dimensions.add(item("workstation", "工位", "按工位定位异常"));
        dimensions.add(item("camera", "相机", "按相机追溯"));
        dimensions.add(item("product", "产品", "按产品动态缺陷列"));
        dimensions.add(item("shift", "班次", "白班/夜班"));
        dimensions.add(item("defectType", "缺陷类型", "按标准缺陷配置统计"));
        dimensions.add(item("position", "缺陷位置", "按位置分析"));
        dimensions.add(item("severity", "严重度", "HIGH/MEDIUM/LOW"));
        // ★ 2026-11-19 评审 B-11：metadata 原来**只声明维度名**，没说哪些真能拆分。
        //   实测 resolveDimSplit 只支持 camera/workstation/line/defectType/severity/shift 六个，
        //   而 metadata 声明了 10 个 → 界面上「工厂/产品/缺陷位置」看着可选，
        //   传进去后端**静默忽略**（与不传完全等价）。
        //   现在给每个维度加 `supported` 标记，前端据此标注，避免"看着能选其实没反应"。
        //   · time：本身是趋势横轴、无需拆分（传了等价不传）→ 标 false 但保留声明
        //   · factory：图片表有 factory_id，理论可拆，但**尚未在 resolveDimSplit 实现** → false
        //   · product：图片表不记录产品（见 ignoredFilters 的 productId）→ false
        //   · position：缺陷框的位置/面积列实测全 0（位置不可用）→ false
        for (Map<String, Object> d : dimensions) {
            String code = String.valueOf(d.get("code"));
            boolean supported = "camera".equals(code) || "workstation".equals(code)
                    || "line".equals(code) || "defectType".equals(code)
                    || "severity".equals(code) || "shift".equals(code);
            d.put("supported", supported);
        }
        data.put("dimensions", dimensions);

        return ResultVO.success(data);
    }

    @GetMapping("/line-summary")
    public ResultVO<Map<String, Object>> lineSummary(@RequestParam(required = false) String startTime,
                                                     @RequestParam(required = false) String endTime,
                                                     @RequestParam(required = false) Long factoryId,
                                                     @RequestParam(required = false) Long lineId,
                                                     @RequestParam(required = false) String lineIds,
                                                     @RequestParam(required = false) Long workstationId,
                                                     @RequestParam(required = false) String workstationIds,
                                                     @RequestParam(required = false) Long cameraId,
                                                     @RequestParam(required = false) Long productId,
                                                     @RequestParam(required = false) Long shiftId,
                                                     @RequestParam(required = false) Long defectTypeId,
                                                     @RequestParam(required = false) String severity,
                                                     @RequestParam(required = false) String defectType,
                                                     @RequestParam(required = false) String dim) {
        LocalDateTime start = parseTime(startTime, LocalDateTime.of(LocalDate.now(), LocalTime.MIN));
        LocalDateTime end = parseTime(endTime, LocalDateTime.of(LocalDate.now(), LocalTime.MAX.withNano(0)));
        // ★ 2026-11-17 多产线筛选：顶部级联支持多选产线，单值 lineId 只能表达第一条
        //   （现场实测：勾 ZK09+ZK06 时相机排行只出 ZK09 的相机）。lineIds 为逗号分隔
        //   产线 ID 串，图片通道按 c.line_id IN (...) 汇总；单选仍走 lineId，行为不变。
        return ResultVO.success(queryService.query(start, end, factoryId, lineId, parseLineIds(lineIds),
                workstationId, parseLineIds(workstationIds), cameraId, productId, shiftId, defectTypeId, severity,
                defectType, dim));
    }

    /**
     * 解析逗号分隔的多产线参数（2026-11-17）。
     * 容错规则：空串/null → null（等同不筛选）；非法 token 忽略；去重；上限 50 个
     * （正常产线数远小于此，防御异常超长串拖垮 SQL）。
     */
    static List<Long> parseLineIds(String lineIds) {
        return parseIds(lineIds);
    }

    /**
     * 解析逗号分隔的 ID 串（产线 lineIds / 工位 workstationIds 共用，2026-11-17）。
     *
     * <p>★ 2026-11-20 复测 R-4：原来超过 50 个时**静默截断**（{@code subList(0, 50)}），
     * 用户传 60 个产线 → 实际只按前 50 个筛选，**且没有任何提示**
     * → 「静默吞掉筛选是最伤信任的失败模式」（PRD 原文）。
     * 现在改为**明确报错**（HTTP 400）—— 现场只有 6 条产线 / 6 个工位，
     * 传超 50 个几乎一定是调用方 bug（如误传了原始 ID 列表），早报错比静默算错好。
     *
     * <p>非法 token 仍按既定语义**忽略**（与旧接口一致，不 500）——
     * 但这一点在 R-3 里通过 {@code ignoredFilterNotes} 上报了。
     */
    static List<Long> parseIds(String ids) {
        if (ids == null || ids.trim().isEmpty()) {
            return null;
        }
        LinkedHashSet<Long> set = new LinkedHashSet<>();
        for (String token : ids.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) continue;
            try {
                set.add(Long.parseLong(t));
            } catch (NumberFormatException ignore) {
                // 与旧接口一致：非法值忽略而不是 500（R-3 已在上报区如实披露）
            }
        }
        if (set.isEmpty()) return null;
        List<Long> list = new ArrayList<>(set);
        if (list.size() > MAX_MULTI_ID_COUNT) {
            throw new IllegalArgumentException(
                    "多选 ID 数量超过上限 " + MAX_MULTI_ID_COUNT + " 个（实际 " + list.size()
                            + " 个），请检查是否误传了完整 ID 列表");
        }
        return list;
    }

    /** 多产线 ID 集合 → 缓存键片段（null 返回空串） */
    /**
     * 通用查询入口，P0 支持 SUMMARY/TRend/DEFECT_RANK 三类。
     */
    @PostMapping("/query")
    public ResultVO<Map<String, Object>> query(@RequestBody Map<String, Object> body) {
        String startTime = strOrNull(body.get("startTime"));
        String endTime = strOrNull(body.get("endTime"));
        String lineIdsParam = idsParam(body.get("lineIds"));
        String workstationIdsParam = idsParam(body.get("workstationIds"));
        return lineSummary(startTime, endTime,
                longOrNull(body.get("factoryId")), longOrNull(body.get("lineId")), lineIdsParam,
                longOrNull(body.get("workstationId")), workstationIdsParam,
                longOrNull(body.get("cameraId")), longOrNull(body.get("productId")), longOrNull(body.get("shiftId")),
                longOrNull(body.get("defectTypeId")), strOrNull(body.get("severity")),
                strOrNull(body.get("defectType")), strOrNull(body.get("dim")));
    }

    /** body 里的集合参数既可能是数组 ["3","11"]/[3,11]，也可能是逗号串 "3,11" */
    private String idsParam(Object raw) {
        if (raw instanceof List) {
            StringJoiner j = new StringJoiner(",");
            for (Object o : (List<?>) raw) {
                // ★ Java 8 等价写法：字符串的空白判定在 Java 11 才有，
                //   本机 JDK 17 编译得过，CI 用 JDK 8 会直接失败。
                String v = o == null ? "" : String.valueOf(o).trim();
                if (!v.isEmpty()) j.add(v);
            }
            return j.length() > 0 ? j.toString() : null;
        }
        return strOrNull(raw);
    }

    // ==================== P1 动态报表配置 ====================

    @GetMapping("/dashboards")
    public ResultVO<List<Map<String, Object>>> dashboards(@RequestParam(required = false) Long factoryId,
                                                          @RequestParam(required = false) Long ownerUserId) {
        return ResultVO.success(lineAnalyticsRepository.listDashboards(factoryId, ownerUserId));
    }

    @GetMapping("/dashboards/default")
    public ResultVO<Map<String, Object>> defaultDashboard(@RequestParam(required = false) Long factoryId) {
        // 旧版默认看板升级为「工厂质量看板（厂长视角）」
        upgradeLegacyDefaultDashboard(factoryId);
        Map<String, Object> dashboard = findDefaultDashboard(factoryId);
        if (dashboard == null) {
            Long dashboardId = createDefaultDashboard(factoryId);
            dashboard = findDashboard(dashboardId);
        }
        dashboard.put("widgets", listWidgets(longVal(dashboard.get("dashboardId"))));
        return ResultVO.success(dashboard);
    }

    @GetMapping("/dashboards/{id}")
    public ResultVO<Map<String, Object>> dashboardDetail(@PathVariable Long id) {
        Map<String, Object> dashboard = findDashboard(id);
        // ★ 2026-11-19 评审 B-10：原来返回 `ResultVO.fail("看板不存在")`
        //   → HTTP 200 + body.code=500（HTTP 说"成功"、业务码说"失败"，自相矛盾），
        //   而相邻的 /dashboards/{id}/widgets 对同一事实返回「成功 + 空数组」——
        //   **两个相邻接口对同一错误事实给出两种结论**。
        //   现在统一为 HTTP 400 + 可读消息（项目既有约定：参数/资源错误用 400）。
        if (dashboard == null) throw new IllegalArgumentException("看板不存在: id=" + id);
        dashboard.put("widgets", listWidgets(id));
        return ResultVO.success(dashboard);
    }

    @PostMapping("/dashboards")
    public ResultVO<Map<String, Object>> createDashboard(@RequestBody Map<String, Object> body) {
        String name = required(body, "dashboardName", "看板名称不能为空");
        Long factoryId = longOrNull(body.get("factoryId"));
        Long ownerUserId = longOrNull(body.get("ownerUserId"));
        String scopeType = firstNonBlank(strOrNull(body.get("scopeType")), "FACTORY");
        int isDefault = intVal(body.get("isDefault"), 0);
        String layoutJson = jsonValue(body.get("layoutJson"), "{\"cols\":12,\"rowHeight\":120}");
        Long id = dashboardRepository.insertDashboard(name, factoryId, ownerUserId, scopeType, isDefault, layoutJson);
        return dashboardDetail(id);
    }

    @PostMapping("/dashboards/{id}/copy")
    public ResultVO<Map<String, Object>> copyDashboard(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> source = findDashboard(id);
        if (source == null) return ResultVO.fail("源看板不存在");
        Map<String, Object> payload = body == null ? new LinkedHashMap<>() : body;
        String name = firstNonBlank(strOrNull(payload.get("dashboardName")), strOrNull(source.get("dashboardName")) + " 副本");
        Long factoryId = payload.containsKey("factoryId") ? longOrNull(payload.get("factoryId")) : longOrNull(source.get("factoryId"));
        Long ownerUserId = payload.containsKey("ownerUserId") ? longOrNull(payload.get("ownerUserId")) : longOrNull(source.get("ownerUserId"));
        String scopeType = firstNonBlank(strOrNull(payload.get("scopeType")), firstNonBlank(strOrNull(source.get("scopeType")), "FACTORY"));
        int isDefault = intVal(payload.get("isDefault"), 0);
        Long newId = dashboardRepository.copyDashboard(id, name, factoryId, ownerUserId, scopeType, isDefault);
        return dashboardDetail(newId);
    }

    @PutMapping("/dashboards/{id}")
    public ResultVO<Map<String, Object>> updateDashboard(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        String name = required(body, "dashboardName", "看板名称不能为空");
        String scopeType = firstNonBlank(strOrNull(body.get("scopeType")), "FACTORY");
        String layoutJson = jsonValue(body.get("layoutJson"), "{\"cols\":12,\"rowHeight\":120}");
        dashboardRepository.updateDashboard(id, name, longOrNull(body.get("factoryId")),
                longOrNull(body.get("ownerUserId")), scopeType, intVal(body.get("isDefault"), 0), layoutJson);
        return dashboardDetail(id);
    }

    @DeleteMapping("/dashboards/{id}")
    public ResultVO<String> deleteDashboard(@PathVariable Long id) {
        // 2026-11-23 决策 #10：删除端点此前对任意 id 都返回「成功」（UPDATE 影响 0 行也不报错），
        // 且 is_default=1 的看板也能删——删掉后 /dashboards/default 会取不到。
        // 补齐两处防御：① 不存在的看板 400；② 默认看板禁止删除（先改默认指向再删）。
        Map<String, Object> existing = findDashboard(id);
        if (existing == null) throw new IllegalArgumentException("看板不存在: id=" + id);
        if (intVal(existing.get("isDefault"), 0) == 1) {
            throw new IllegalArgumentException("默认看板不可删除，请先将其他看板设为默认: id=" + id);
        }
        dashboardRepository.disableDashboard(id);
        return ResultVO.success("删除成功");
    }

    @GetMapping("/dashboards/{id}/widgets")
    public ResultVO<List<Map<String, Object>>> dashboardWidgets(@PathVariable Long id) {
        // ★ B-10：与 /dashboards/{id} 保持一致 —— 看板不存在时**不能**返回「成功 + 空数组」
        //   （前端会当成"这个看板没有组件"，而不是"看板不存在"）。
        if (findDashboard(id) == null) throw new IllegalArgumentException("看板不存在: id=" + id);
        return ResultVO.success(listWidgets(id));
    }

    @PostMapping("/widgets")
    public ResultVO<Map<String, Object>> createWidget(@RequestBody Map<String, Object> body) {
        Long dashboardId = requiredLong(body, "dashboardId", "看板不能为空");
        String widgetName = required(body, "widgetName", "图表名称不能为空");
        String widgetType = firstNonBlank(strOrNull(body.get("widgetType")), "KPI").toUpperCase(Locale.ROOT);
        Long id = dashboardRepository.insertWidget(dashboardId, widgetName, widgetType,
                jsonValue(body.get("metricJson"), "{}"),
                jsonValue(body.get("dimensionJson"), "[]"),
                jsonValue(body.get("filterJson"), "{}"),
                jsonValue(body.get("optionJson"), "{}"),
                jsonValue(body.get("layoutJson"), "{\"w\":6,\"h\":2}"),
                intVal(body.get("followGlobalFilter"), 1),
                intVal(body.get("sortOrder"), 0));
        return ResultVO.success(findWidget(id));
    }

    @PutMapping("/widgets/{id}")
    public ResultVO<Map<String, Object>> updateWidget(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        String widgetName = required(body, "widgetName", "图表名称不能为空");
        String widgetType = firstNonBlank(strOrNull(body.get("widgetType")), "KPI").toUpperCase(Locale.ROOT);
        dashboardRepository.updateWidget(id, widgetName, widgetType,
                jsonValue(body.get("metricJson"), "{}"),
                jsonValue(body.get("dimensionJson"), "[]"),
                jsonValue(body.get("filterJson"), "{}"),
                jsonValue(body.get("optionJson"), "{}"),
                jsonValue(body.get("layoutJson"), "{\"w\":6,\"h\":2}"),
                intVal(body.get("followGlobalFilter"), 1),
                intVal(body.get("sortOrder"), 0),
                intVal(body.get("isEnabled"), 1));
        return ResultVO.success(findWidget(id));
    }

    @DeleteMapping("/widgets/{id}")
    public ResultVO<String> deleteWidget(@PathVariable Long id) {
        dashboardRepository.disableWidget(id);
        return ResultVO.success("删除成功");
    }

    @PostMapping("/widgets/reorder")
    public ResultVO<String> reorderWidgets(@RequestBody Map<String, Object> body) {
        Object list = body.get("widgets");
        if (list instanceof List) {
            for (Object obj : (List<?>) list) {
                if (!(obj instanceof Map)) continue;
                Map<?, ?> item = (Map<?, ?>) obj;
                Long widgetId = longOrNull(item.get("widgetId"));
                if (widgetId == null) continue;
                dashboardRepository.reorderWidget(widgetId,
                        intVal(item.get("sortOrder"), 0),
                        jsonValue(item.get("layoutJson"), "{\"w\":6,\"h\":2}"));
            }
        }
        return ResultVO.success("保存成功");
    }

    // ==================== P1 日聚合 / 异步聚合任务 ====================


    @GetMapping(value = "/widgets/{id}/export", produces = XLSX_MEDIA_TYPE)
    public ResponseEntity<byte[]> exportWidget(@PathVariable Long id,
                                               @RequestParam(required = false) String startTime,
                                               @RequestParam(required = false) String endTime,
                                               @RequestParam(required = false) Long factoryId,
                                               @RequestParam(required = false) Long lineId,
                                               @RequestParam(required = false) Long workstationId,
                                               @RequestParam(required = false) Long cameraId,
                                               @RequestParam(required = false) Long productId,
                                               @RequestParam(required = false) Long shiftId,
                                               @RequestParam(required = false) Long defectTypeId,
                                               @RequestParam(required = false) String severity,
                                               @RequestParam(required = false) String defectType) throws Exception {
        Map<String, Object> widget = findWidget(id);
        if (widget == null) {
            return ResponseEntity.notFound().build();
        }
        LocalDateTime start = parseTime(startTime, LocalDateTime.of(LocalDate.now(), LocalTime.MIN));
        LocalDateTime end = parseTime(endTime, LocalDateTime.of(LocalDate.now(), LocalTime.MAX.withNano(0)));
        // 导出走 buildSummary（不带短缓存）：导出是一次性动作，命中缓存反而可能导出旧数据
        Map<String, Object> data = queryService.buildSummary(start, end, factoryId, lineId, null, workstationId, null, cameraId, productId, shiftId, defectTypeId, severity, defectType, null);
        ExportTable table = exportTable(widgetMetric(widget), data);
        String widgetName = String.valueOf(widget.getOrDefault("widgetName", "chart"));
        byte[] bytes = writeWorkbook(widgetName, table.headers, table.rows);
        String filename = sanitizeFileName(widgetName) + "-" + LocalDate.now() + ".xlsx";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(XLSX_MEDIA_TYPE));
        headers.setContentDisposition(ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build());
        headers.setContentLength(bytes.length);
        return ResponseEntity.ok().headers(headers).body(bytes);
    }
    @PostMapping("/aggregation/daily/run")
    public ResultVO<Map<String, Object>> runDailyAggregation(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? new LinkedHashMap<>() : body;
        LocalDate startDate = parseDate(firstNonBlank(strOrNull(payload.get("startDate")), strOrNull(payload.get("startTime"))), LocalDate.now().minusDays(7));
        LocalDate endDate = parseDate(firstNonBlank(strOrNull(payload.get("endDate")), strOrNull(payload.get("endTime"))), LocalDate.now());
        if (endDate.isBefore(startDate)) {
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        }
        Long factoryId = longOrNull(payload.get("factoryId"));
        Long lineId = longOrNull(payload.get("lineId"));
        // 建表检查与任务提交都在 service 内完成（含 ensureDailyAggregationTables / ensureAggregationJobTable）
        return ResultVO.success(dailyAggregationService
                .submitDailyAggregation(startDate, endDate, factoryId, lineId, "MANUAL", null));
    }

    @GetMapping("/aggregation/schedule")
    public ResultVO<Map<String, Object>> aggregationSchedule() {
        Map<String, Object> data = dailyAggregationService.findAggregationSchedule();
        // v3 H-1：把「数据新鲜度」一并暴露给运维 —— 改造后查询不再自动重建，
        // 现场若看到水位落后，可据此判断是定时任务没跑还是数据源本身没数据。
        LocalDate watermark = aggregationRepository.latestQualityDay();
        data.put("qualityWatermark", watermark == null ? null : watermark.toString());
        long refreshedAt = dailyAggregationService.getLastRecentRefreshAt();
        data.put("lastRecentRefreshAt", refreshedAt == 0 ? null
                : java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(refreshedAt),
                        java.time.ZoneId.systemDefault()).format(DT));
        data.put("recentRefreshIntervalMinutes", DailyAggregationService.RECENT_REFRESH_INTERVAL_MS / 60000);
        data.put("recentRefreshWindowDays", DailyAggregationService.RECENT_REFRESH_WINDOW_DAYS);
        data.put("summaryCacheTtlSeconds", SUMMARY_CACHE_TTL_MS / 1000);
        return ResultVO.success(data);
    }

    @PutMapping("/aggregation/schedule")
    public ResultVO<Map<String, Object>> updateAggregationSchedule(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? new LinkedHashMap<>() : body;
        int enabled = boolVal(payload.get("enabled"), true) ? 1 : 0;
        String scheduleTime = firstNonBlank(strOrNull(payload.get("scheduleTime")), "02:00");
        LocalTime time = parseScheduleTime(scheduleTime);
        int lookbackDays = Math.max(1, Math.min(365, intVal(payload.get("lookbackDays"), 7)));
        Long factoryId = longOrNull(payload.get("factoryId"));
        Long lineId = longOrNull(payload.get("lineId"));
        dailyAggregationService.updateAggregationSchedule(enabled, time.toString(), lookbackDays, factoryId, lineId);
        return ResultVO.success(dailyAggregationService.findAggregationSchedule());
    }

    @GetMapping("/aggregation/jobs")
    public ResultVO<Map<String, Object>> aggregationJobs(@RequestParam(required = false, defaultValue = "1") Integer page,
                                                         @RequestParam(required = false, defaultValue = "10") Integer pageSize,
                                                         @RequestParam(required = false) String status) {
        int p = Math.max(1, page == null ? 1 : page);
        int size = Math.max(5, Math.min(100, pageSize == null ? 10 : pageSize));
        return ResultVO.success(dailyAggregationService.queryAggregationJobs(status, p, size));
    }

    @GetMapping("/aggregation/jobs/{id}")
    public ResultVO<Map<String, Object>> aggregationJobDetail(@PathVariable Long id) {
        Map<String, Object> job = dailyAggregationService.findAggregationJob(id);
        if (job.isEmpty()) return ResultVO.fail("聚合任务不存在");
        return ResultVO.success(job);
    }

    @PostMapping("/aggregation/jobs/{id}/retry")
    public ResultVO<Map<String, Object>> retryAggregationJob(@PathVariable Long id) {
        Map<String, Object> job = dailyAggregationService.findAggregationJob(id);
        if (job.isEmpty()) return ResultVO.fail("聚合任务不存在");
        LocalDate startDate = parseDate(strOrNull(job.get("startDate")), LocalDate.now().minusDays(7));
        LocalDate endDate = parseDate(strOrNull(job.get("endDate")), LocalDate.now());
        return ResultVO.success(dailyAggregationService.submitDailyAggregation(startDate, endDate,
                longOrNull(job.get("factoryId")), longOrNull(job.get("lineId")), "RETRY", id));
    }

    @GetMapping("/aggregation/jobs/recent")
    public ResultVO<List<Map<String, Object>>> recentAggregationJobs() {
        return ResultVO.success(dailyAggregationService.queryRecentAggregationJobs());
    }

    private List<Map<String, Object>> buildDefectPivot(String defectTable, String timeColumn, boolean daily,
                                                       LocalDateTime start, LocalDateTime end,
                                                       Long factoryId, Long lineId, Long workstationId,
                                                       Long cameraId, Long productId, Long shiftId) {
        List<Object> params = new ArrayList<>();
        String where = buildDefectWhere(timeColumn, daily, start, end, factoryId, lineId, workstationId, cameraId, productId, shiftId, null, null, params);
        return queryRepository.queryDefectPivot(defectTable, where, params);
    }

    private String buildDefectWhere(String timeColumn, boolean daily, LocalDateTime start, LocalDateTime end, Long factoryId, Long lineId, Long workstationId,
                                    Long cameraId, Long productId, Long shiftId, Long defectTypeId, String severity, List<Object> params) {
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
            params.add(Timestamp.valueOf(start));
            params.add(Timestamp.valueOf(end));
        }
    }

    private void add(StringBuilder where, List<Object> params, String column, Long value) {
        if (value != null) {
            where.append(" AND ").append(column).append(" = ? ");
            params.add(value);
        }
    }

    /**
     * 解析用户传入的时间。
     *
     * <p>★ 2026-11-19 评审 B-3：原实现两种格式都失败时抛出的
     * {@link java.time.format.DateTimeParseException} <b>不是</b>
     * {@link IllegalArgumentException} 的子类（它继承 {@code DateTimeException}
     * → {@code RuntimeException}）→ 绕过 {@code GlobalExceptionHandler} 的
     * {@code IllegalArgumentException} 处理器 → 落进兜底 → <b>HTTP 500</b>。
     *
     * <p>这是<b>调用方的参数错误</b>，返回 500 会让前端当成服务端故障反复重试，
     * 还会把这类错误计入 5xx 可用性告警 → 污染监控。
     *
     * <p>现在统一转成 {@link IllegalArgumentException} → <b>HTTP 400</b> + 可读提示。
     *
     * <p>★ B-5：{@link #DT} 已改严格模式，不存在的日期（如 {@code 2026-11-31}）
     * 不再被静默纠正，而是走到这里报 400。
     */
    private LocalDateTime parseTime(String value, LocalDateTime defaultValue) {
        if (value == null || value.trim().isEmpty()) return defaultValue;
        String text = value.trim();
        try {
            return LocalDateTime.parse(text, DT);
        } catch (java.time.format.DateTimeParseException e) {
            // 退而求其次：ISO 格式（带 T / 带毫秒 / 带时区）
            try {
                return LocalDateTime.parse(text);
            } catch (java.time.format.DateTimeParseException e2) {
                throw new IllegalArgumentException(
                        "时间格式错误，应为 yyyy-MM-dd HH:mm:ss，收到: " + value);
            }
        }
    }

    private LocalDate parseDate(String value, LocalDate defaultValue) {
        if (value == null || value.trim().isEmpty()) return defaultValue;
        String text = value.trim();
        if (text.length() >= 10) text = text.substring(0, 10);
        try {
            return LocalDate.parse(text);
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private LocalTime parseScheduleTime(String value) {
        String text = firstNonBlank(value, "02:00").trim();
        try {
            if (text.length() == 5) text = text + ":00";
            return LocalTime.parse(text);
        } catch (Exception e) {
            return LocalTime.of(2, 0);
        }
    }

    private Map<String, Object> findDefaultDashboard(Long factoryId) {
        return lineAnalyticsRepository.findDefaultDashboard(factoryId);
    }

    private Map<String, Object> findDashboard(Long id) {
        return lineAnalyticsRepository.findDashboard(id);
    }

    private Map<String, Object> findWidget(Long id) {
        return lineAnalyticsRepository.findWidget(id);
    }

    private List<Map<String, Object>> listWidgets(Long dashboardId) {
        return lineAnalyticsRepository.listWidgets(dashboardId);
    }

    /**
     * 默认看板 —— **工厂厂长视角**（2026-11-02 设计）。
     *
     * <p><b>设计主线：质量总览 → 缺陷帕累托 → 责任工位定位 → 严重度构成 → 缺陷趋势</b>
     *
     * <p>为什么是这条主线而不是「良率 + 产量」：
     * <ul>
     *   <li>现场设备走的是缺陷图片上报通道，<b>只上传缺陷图，没有良品样本</b>，
     *       良率在当前数据源下<b>根本算不出来</b>；</li>
     *   <li>厂长的决策链是「质量好不好 → 主要矛盾是什么 → 谁的工位 → 多严重 → 趋势如何」，
     *       帕累托与责任工位正好对应「主要矛盾」和「责任人」这两个动作；</li>
     *   <li>等设备端补齐良品样本后，产量/良率维度可以再加回来，不影响本主线。</li>
     * </ul>
     */
    private Long createDefaultDashboard(Long factoryId) {
        Long dashboardId = dashboardRepository.insertDefaultDashboard(factoryId);
        // 1. 质量总览：一眼看清规模、风险等级、首要缺陷
        insertDefaultWidget(dashboardId, "质量总览（厂长视角）", "KPI", "{\"metric\":\"plantOverview\"}", "[\"time\"]", "{\"x\":0,\"y\":0,\"w\":12,\"h\":1}", 1);
        // 2. 缺陷帕累托：80/20 定位主要矛盾
        insertDefaultWidget(dashboardId, "缺陷类型帕累托（累计占比）", "BAR", "{\"metric\":\"defectPareto\"}", "[\"defectType\"]", "{\"x\":0,\"y\":1,\"w\":8,\"h\":3}", 2);
        // 3. 严重度构成：质量风险等级
        insertDefaultWidget(dashboardId, "缺陷严重度构成", "STACK_BAR", "{\"metric\":\"severityDistribution\"}", "[\"severity\"]", "{\"x\":8,\"y\":1,\"w\":4,\"h\":3}", 3);
        // 4. 责任工位：找问题出在哪个工位
        insertDefaultWidget(dashboardId, "责任工位定位（缺陷数）", "BAR", "{\"metric\":\"stationRanking\"}", "[\"workstation\"]", "{\"x\":0,\"y\":4,\"w\":6,\"h\":3}", 4);
        // 5. 责任相机：排查设备或视角问题
        insertDefaultWidget(dashboardId, "责任相机定位（缺陷数）", "BAR", "{\"metric\":\"cameraRanking\"}", "[\"camera\"]", "{\"x\":6,\"y\":4,\"w\":6,\"h\":3}", 5);
        // 6. 缺陷趋势：看问题是在收敛还是在恶化
        insertDefaultWidget(dashboardId, "缺陷发生趋势", "LINE", "{\"metric\":\"defectTrend\"}", "[\"time\"]", "{\"x\":0,\"y\":7,\"w\":12,\"h\":3}", 6);
        return dashboardId;
    }

    /**
     * 已存在的旧默认看板（老名字 + 老组件）升级为厂长视角。
     *
     * <p>只做一次：把「默认产线统计看板」重命名并按新蓝图重建组件。
     * 若用户已自行改造过该看板（有非内置组件），则跳过，避免覆盖用户配置。
     */
    private void upgradeLegacyDefaultDashboard(Long factoryId) {
        try {
            List<Map<String, Object>> legacy = dashboardRepository.findLegacyDefaultDashboard(factoryId);
            if (legacy.isEmpty()) return;
            Long dashboardId = longVal(legacy.get(0).get("dashboardId"));
            // 只升级「组件全是内置默认组件」的看板，保留用户手工改造过的
            Integer customCount = dashboardRepository.countCustomWidgets(dashboardId);
            if (customCount != null && customCount > 0) return;
            dashboardRepository.renameDashboard(dashboardId);
            dashboardRepository.deleteWidgets(dashboardId);
            createDashboardWidgets(dashboardId);
        } catch (Exception ignored) {
            // 升级失败不影响主流程，用户仍可手工新建看板
        }
    }

    /** 按厂长视角蓝图写入组件（新建与升级共用）。 */
    private void createDashboardWidgets(Long dashboardId) {
        insertDefaultWidget(dashboardId, "质量总览（厂长视角）", "KPI", "{\"metric\":\"plantOverview\"}", "[\"time\"]", "{\"x\":0,\"y\":0,\"w\":12,\"h\":1}", 1);
        insertDefaultWidget(dashboardId, "缺陷类型帕累托（累计占比）", "BAR", "{\"metric\":\"defectPareto\"}", "[\"defectType\"]", "{\"x\":0,\"y\":1,\"w\":8,\"h\":3}", 2);
        insertDefaultWidget(dashboardId, "缺陷严重度构成", "STACK_BAR", "{\"metric\":\"severityDistribution\"}", "[\"severity\"]", "{\"x\":8,\"y\":1,\"w\":4,\"h\":3}", 3);
        insertDefaultWidget(dashboardId, "责任工位定位（缺陷数）", "BAR", "{\"metric\":\"stationRanking\"}", "[\"workstation\"]", "{\"x\":0,\"y\":4,\"w\":6,\"h\":3}", 4);
        insertDefaultWidget(dashboardId, "责任相机定位（缺陷数）", "BAR", "{\"metric\":\"cameraRanking\"}", "[\"camera\"]", "{\"x\":6,\"y\":4,\"w\":6,\"h\":3}", 5);
        insertDefaultWidget(dashboardId, "缺陷发生趋势", "LINE", "{\"metric\":\"defectTrend\"}", "[\"time\"]", "{\"x\":0,\"y\":7,\"w\":12,\"h\":3}", 6);
    }

    private void insertDefaultWidget(Long dashboardId, String name, String type, String metricJson,
                                     String dimensionJson, String layoutJson, int sortOrder) {
        dashboardRepository.insertDefaultWidget(dashboardId, name, type, metricJson, dimensionJson, layoutJson, sortOrder);
    }


    private ExportTable exportTable(String metric, Map<String, Object> summary) {
        ExportTable table = new ExportTable();
        if ("quality".equals(metric)) {
            table.headers = list("指标", "数值");
            Map<String, Object> kpi = map(summary.get("kpi"));
            table.rows.add(row("检测总数", kpi.get("totalCount")));
            table.rows.add(row("OK数", kpi.get("okCount")));
            table.rows.add(row("NG数", kpi.get("ngCount")));
            table.rows.add(row("缺陷数", kpi.get("defectCount")));
            table.rows.add(row("良率", kpi.get("yieldRate")));
            table.rows.add(row("NG率", kpi.get("ngRate")));
        } else if ("trend".equals(metric)) {
            table.headers = list("时间", "检测总数", "OK数", "NG数", "良率");
            for (Map<String, Object> r : listMap(summary.get("trend"))) {
                table.rows.add(row(r.get("timeBucket"), r.get("totalCount"), r.get("okCount"), r.get("ngCount"), r.get("yieldRate")));
            }
        } else if ("stationRanking".equals(metric)) {
            table.headers = list("工位", "检测总数", "OK数", "NG数", "良率");
            for (Map<String, Object> r : listMap(summary.get("stationRanking"))) {
                table.rows.add(row(r.get("workstationName"), r.get("totalCount"), r.get("okCount"), r.get("ngCount"), r.get("yieldRate")));
            }
        } else if ("cameraRanking".equals(metric)) {
            table.headers = list("相机", "相机编号", "检测总数", "OK数", "NG数", "良率");
            for (Map<String, Object> r : listMap(summary.get("cameraRanking"))) {
                table.rows.add(row(r.get("cameraName"), r.get("cameraCode"), r.get("totalCount"), r.get("okCount"), r.get("ngCount"), r.get("yieldRate")));
            }
        } else if ("defectPivot".equals(metric)) {
            table.headers = list("产品ID", "缺陷ID", "缺陷编码", "缺陷名称", "缺陷数");
            for (Map<String, Object> r : listMap(summary.get("defectPivot"))) {
                table.rows.add(row(r.get("productId"), r.get("defectTypeId"), r.get("defectCode"), r.get("defectName"), r.get("defectCount")));
            }
        } else if ("mappingExceptions".equals(metric)) {
            table.headers = list("时间", "相机编号", "产品", "上报编码", "异常类型", "失败原因");
            for (Map<String, Object> r : listMap(summary.get("mappingExceptions"))) {
                table.rows.add(row(r.get("createTime"), r.get("cameraCode"), r.get("productName"), r.get("sourceCode"), r.get("exceptionType"), r.get("exceptionMessage")));
            }
        } else if ("plantOverview".equals(metric)) {
            table.headers = list("指标", "数值");
            Map<String, Object> o = map(summary.get("plantOverview"));
            table.rows.add(row("检测总量", o.get("detectionTotal")));
            table.rows.add(row("缺陷总数", o.get("defectTotal")));
            table.rows.add(row("高危缺陷数", o.get("highDefect")));
            table.rows.add(row("高危占比(%)", o.get("highRate")));
            table.rows.add(row("单图缺陷数", o.get("defectPerImage")));
            table.rows.add(row("受影响工位数", o.get("affectedWorkstation")));
            table.rows.add(row("涉及相机数", o.get("affectedCamera")));
            table.rows.add(row("首要缺陷", o.get("topDefectName")));
            table.rows.add(row("首要缺陷占比(%)", o.get("topDefectRate")));
            table.rows.add(row("良率(%)", o.get("yieldRateAvailable") == Boolean.FALSE ? "不可计算（无良品样本）" : o.get("yieldRate")));
        } else if ("defectPareto".equals(metric)) {
            table.headers = list("缺陷类型", "严重度", "缺陷数", "累计缺陷数", "累计占比(%)");
            for (Map<String, Object> r : listMap(summary.get("defectPareto"))) {
                table.rows.add(row(r.get("defectName"), r.get("severity"), r.get("defectCount"), r.get("accumulatedDefect"), r.get("accumulatedRate")));
            }
        } else if ("severityDistribution".equals(metric)) {
            table.headers = list("严重度", "缺陷数");
            for (Map<String, Object> r : listMap(summary.get("severityDistribution"))) {
                table.rows.add(row(r.get("severity"), r.get("defectCount")));
            }
        } else if ("defectTrend".equals(metric)) {
            table.headers = list("时间", "缺陷数", "异常数");
            for (Map<String, Object> r : listMap(summary.get("defectTrend"))) {
                table.rows.add(row(r.get("timeBucket"), r.get("defectCount"), r.get("ngCount")));
            }
        } else if ("defectTypeShare".equals(metric)) {
            table.headers = list("缺陷类型", "缺陷数");
            for (Map<String, Object> r : listMap(summary.get("defectRanking"))) {
                table.rows.add(row(r.get("defectName"), r.get("defectCount")));
            }
        } else if ("defectCalendar".equals(metric)) {
            table.headers = list("日期", "缺陷图片数", "缺陷数", "涉及相机数");
            for (Map<String, Object> r : listMap(summary.get("dailyCalendar"))) {
                table.rows.add(row(r.get("dayKey"), r.get("imageCount"), r.get("defectCount"), r.get("cameraCount")));
            }
        } else if ("defectHeatmap".equals(metric)) {
            table.headers = list("小时", "缺陷类型", "缺陷数");
            for (Map<String, Object> r : listMap(summary.get("hourlyHeatmap"))) {
                table.rows.add(row(r.get("hourOfDay"), r.get("defectType"), r.get("defectCount")));
            }
        } else if ("shiftCompare".equals(metric)) {
            Object names = summary.get("shiftNames");
            Map<String, Object> nm = map(names);
            table.headers = list("缺陷类型", String.valueOf(nm.getOrDefault("day", "白班")),
                    String.valueOf(nm.getOrDefault("night", "夜班")), "合计");
            for (Map<String, Object> r : listMap(summary.get("shiftCompare"))) {
                table.rows.add(row(r.get("defectType"), r.get("dayCount"), r.get("nightCount"), r.get("totalCount")));
            }
        } else {
            table.headers = list("缺陷ID", "缺陷编码", "缺陷名称", "严重度", "缺陷数");
            for (Map<String, Object> r : listMap(summary.get("defectRanking"))) {
                table.rows.add(row(r.get("defectTypeId"), r.get("defectCode"), r.get("defectName"), r.get("severity"), r.get("defectCount")));
            }
        }
        return table;
    }

    private byte[] writeWorkbook(String sheetName, List<String> headers, List<List<Object>> rows) throws Exception {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet(clip(sanitizeSheetName(sheetName), 31));
            Row header = sheet.createRow(0);
            for (int i = 0; i < headers.size(); i++) {
                Cell cell = header.createCell(i);
                cell.setCellValue(headers.get(i));
            }
            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r + 1);
                List<Object> values = rows.get(r);
                for (int c = 0; c < values.size(); c++) {
                    Cell cell = row.createCell(c);
                    Object value = values.get(c);
                    if (value instanceof Number) cell.setCellValue(((Number) value).doubleValue());
                    else cell.setCellValue(value == null ? "" : String.valueOf(value));
                }
            }
            for (int i = 0; i < Math.min(headers.size(), 12); i++) sheet.autoSizeColumn(i);
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private String widgetMetric(Map<String, Object> widget) {
        Map<String, Object> metricJson = parseJsonMap(widget.get("metricJson"));
        String metric = strOrNull(metricJson.get("metric"));
        if (metric != null && !metric.trim().isEmpty()) return metric.trim();
        String type = strOrNull(widget.get("widgetType"));
        if ("KPI".equalsIgnoreCase(type)) return "quality";
        if ("LINE".equalsIgnoreCase(type)) return "trend";
        if ("BAR".equalsIgnoreCase(type)) return "stationRanking";
        if ("STACK_BAR".equalsIgnoreCase(type)) return "stackDefectBySeverity";
        if ("PIVOT".equalsIgnoreCase(type)) return "defectPivot";
        if ("PLANT_OVERVIEW".equalsIgnoreCase(type)) return "plantOverview";
        if ("PARETO".equalsIgnoreCase(type)) return "defectPareto";
        if ("SEVERITY".equalsIgnoreCase(type)) return "severityDistribution";
        return "defectRanking";
    }

    private Map<String, Object> parseJsonMap(Object value) {
        if (value == null) return new LinkedHashMap<>();
        if (value instanceof Map) return map(value);
        try {
            return objectMapper.readValue(String.valueOf(value), new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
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

    private List<String> list(String... values) {
        List<String> list = new ArrayList<>();
        Collections.addAll(list, values);
        return list;
    }

    private List<Object> row(Object... values) {
        List<Object> row = new ArrayList<>();
        Collections.addAll(row, values);
        return row;
    }

    private String sanitizeFileName(String value) {
        String s = value == null ? "chart" : value.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return s.isEmpty() ? "chart" : s;
    }

    private String sanitizeSheetName(String value) {
        String s = sanitizeFileName(value).replaceAll("[\\[\\]]", "_");
        return s.isEmpty() ? "data" : s;
    }

    private String clip(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
    private Map<String, Object> item(String code, String name, String desc) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("code", code);
        item.put("name", name);
        item.put("description", desc);
        return item;
    }

    private String required(Map<String, Object> body, String key, String message) {
        String value = strOrNull(body.get(key));
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(message);
        return value.trim();
    }

    private Long requiredLong(Map<String, Object> body, String key, String message) {
        Long value = longOrNull(body.get(key));
        if (value == null || value <= 0) throw new IllegalArgumentException(message);
        return value;
    }

    private String firstNonBlank(String a, String b) {
        return a == null || a.trim().isEmpty() ? b : a.trim();
    }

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

    private String jsonValue(Object value, String defaultJson) {
        if (value == null) return defaultJson;
        if (value instanceof String) {
            String text = ((String) value).trim();
            return text.isEmpty() ? defaultJson : text;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return defaultJson;
        }
    }

    private String strOrNull(Object o) { return o == null ? null : String.valueOf(o); }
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

    private static class ExportTable {
        List<String> headers = new ArrayList<>();
        List<List<Object>> rows = new ArrayList<>();
    }
}
