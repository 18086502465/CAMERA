package com.wms.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.analytics.api.LineAnalyticsController;
import com.wms.analytics.app.DailyAggregationService;
import com.wms.analytics.infra.repository.AnalyticsAggregationRepository;
import com.wms.analytics.infra.repository.AnalyticsDashboardRepository;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository;
import com.wms.analytics.infra.repository.LineAnalyticsRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DDD 重构 P3 批次④ 契约测试（产线统计 LineAnalytics）。
 *
 * <p>冻结点（SQL 下沉后最容易改坏的分支）：
 * <ul>
 *   <li>{@code line-summary} 的<b>数据源兜底</b>：聚合表无数据时切到缺陷图片事实表，
 *       并写入 {@code dataSource=DEFECT_IMAGE}；</li>
 *   <li>良率<b>不可计算</b>时（图片通道无良品样本）必须是 {@code yieldRate=null}
 *       且 {@code yieldRateAvailable=false} —— 绝不显示 0%；</li>
 *   <li>结束时间早于开始时间 → 报错；</li>
 *   <li>看板复制 / 组件 CRUD 的参数校验分支。</li>
 * </ul>
 *
 * <p>重构期间这些断言失败 = 行为变化，必须停。
 */
@ExtendWith(MockitoExtension.class)
class P3Batch4ContractTest {

    private final ObjectMapper om = new ObjectMapper();

    @Mock
    private LineAnalyticsRepository lineAnalyticsRepository;
    @Mock
    private LineAnalyticsQueryRepository queryRepository;
    @Mock
    private AnalyticsDashboardRepository dashboardRepository;
    @Mock
    private AnalyticsAggregationRepository aggregationRepository;
    @Mock
    private com.wms.analytics.app.DefectImageSummaryFastAggregator defectImageSummaryFastAggregator;

    @InjectMocks
    private LineAnalyticsController controller;

    /**
     * 真实的聚合服务 + mock 仓储（2026-12-12）。
     *
     * <p>聚合逻辑从 Controller 下沉到 {@code DailyAggregationService} 后，
     * 若把 service 也 mock 掉，这些用例就只剩「转发验证」，测不出
     * 「调度配置读取 / 分页归一化 / 任务不存在判定」的真实口径。</p>
     *
     * <p>因此这里用真实 service，只把三个依赖替换成测试替身：</p>
     * <ul>
     *   <li>仓储 = mock（各用例自行 stub）；</li>
     *   <li>执行器 = {@code Runnable::run}（同步执行，测试里不要后台线程，
     *       否则 {@code submitDailyAggregation} 的异步分支无法断言）；</li>
     *   <li>事务管理器 = mock（这几个用例不触发写事务，{@code TransactionTemplate}
     *       只在真正 execute 时才用到它）。</li>
     * </ul>
     */
    @org.junit.jupiter.api.BeforeEach
    void injectDailyAggregationService() {
        DailyAggregationService service = new DailyAggregationService(
                aggregationRepository,
                synchronousExecutor(),
                org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class));
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "dailyAggregationService", service);

        // 查询引擎（2026-12-12 下沉）：line-summary 的 8 个契约用例走真实 service，
        // imageSummaryFastEnabled=false 与原 @InjectMocks（boolean 默认 false）行为一致 ——
        // 打开 fast 路径会改由 aggregator 内存聚合，这些用例断言的 SQL 分支就不再产生。
        com.wms.analytics.app.LineAnalyticsQueryService queryService =
                new com.wms.analytics.app.LineAnalyticsQueryService(
                        lineAnalyticsRepository,
                        queryRepository,
                        aggregationRepository,
                        defectImageSummaryFastAggregator,
                        service,
                        false);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "queryService", queryService);
    }

    /**
     * 同步执行器：{@code submit(task)} 当场跑完再返回。
     *
     * <p>不能直接用 lambda —— {@code ExecutorService} 有多个抽象方法，不是函数式接口。
     * 用 mock 只拦 {@code submit(Runnable)}，其余方法不会被调用。</p>
     *
     * <p>同步执行是这几个用例的关键：原有断言依赖「提交后立刻能查到任务状态」，
     * 若真起后台线程，断言会与执行竞态、偶发失败。</p>
     */
    private static java.util.concurrent.ExecutorService synchronousExecutor() {
        java.util.concurrent.ExecutorService executor =
                org.mockito.Mockito.mock(java.util.concurrent.ExecutorService.class);
        // lenient：只有走聚合提交分支的用例才会用到 submit，
        // 其余用例（metadata / line-summary / 看板 CRUD）根本不提交 → 严格模式会误判为「多余 stub」
        org.mockito.Mockito.lenient().doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).submit(org.mockito.ArgumentMatchers.any(Runnable.class));
        return executor;
    }

    private MockMvc mvc() {
        // ★ 2026-11-19：注册全局异常处理器 —— 生产环境它是 @RestControllerAdvice（全局生效），
        //   而 standaloneSetup 不会自动带上 advice → Controller 抛出的 IllegalArgumentException
        //   会直接冒泡成 NestedServletException，测不出真实的 HTTP 400 行为。
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.wms.shared.web.GlobalExceptionHandler())
                .build();
    }

    /** 空的 KPI（聚合表无数据） */
    private Map<String, Object> emptyKpi() {
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("totalCount", 0);
        kpi.put("okCount", 0);
        kpi.put("ngCount", 0);
        kpi.put("defectCount", 0);
        return kpi;
    }

    /** 空的图片事实表 KPI（图片通道无数据） */
    private Map<String, Object> emptyImageKpi() {
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("imageCount", 0);
        kpi.put("defectCount", 0);
        kpi.put("highCount", 0);
        kpi.put("mediumCount", 0);
        kpi.put("lowCount", 0);
        kpi.put("cameraCount", 0);
        kpi.put("workstationCount", 0);
        return kpi;
    }

    // ---------------- 元数据 ----------------

    @Test
    @DisplayName("metadata: 顶层键结构固定（products/defectTypes/positions/cameras/shifts/widgetTypes/dimensions）")
    void metadataStructure() throws Exception {
        when(lineAnalyticsRepository.listEnabledProducts()).thenReturn(Collections.emptyList());
        when(lineAnalyticsRepository.listEnabledDefectTypes()).thenReturn(Collections.emptyList());
        when(lineAnalyticsRepository.listEnabledPositions()).thenReturn(Collections.emptyList());
        when(lineAnalyticsRepository.listEnabledCameras()).thenReturn(Collections.emptyList());
        when(lineAnalyticsRepository.listEnabledShifts()).thenReturn(Collections.emptyList());

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/metadata"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.products").isArray())
                .andExpect(jsonPath("$.data.defectTypes").isArray())
                .andExpect(jsonPath("$.data.positions").isArray())
                .andExpect(jsonPath("$.data.cameras").isArray())
                .andExpect(jsonPath("$.data.shifts").isArray())
                .andExpect(jsonPath("$.data.widgetTypes").isArray())
                .andExpect(jsonPath("$.data.dimensions").isArray());
    }

    // ---------------- 产线汇总：数据源兜底与良率语义 ----------------

    @Test
    @DisplayName("line-summary: 图片事实表无数据、聚合表有数据 → dataSource=AGGREGATION")
    void lineSummaryAggregationSource() throws Exception {
        // ★ 2026-11-05 起「缺陷图片事实表」优先，聚合表是兜底。
        //   本用例覆盖「图片表无数据」的场景 → 落到聚合表。
        when(queryRepository.queryDefectImageKpi(anyString(), anyString(), any())).thenReturn(emptyImageKpi());
        when(queryRepository.queryDefectImageTrend(anyString(), anyString(), any(), anyString())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageRanking(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageStationRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageCameraRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImagePivot(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageSeverityDistribution(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());

        Map<String, Object> kpi = emptyKpi();
        kpi.put("totalCount", 100);
        kpi.put("okCount", 90);
        kpi.put("ngCount", 10);
        when(queryRepository.queryKpi(anyString(), anyString(), any())).thenReturn(kpi);
        when(queryRepository.queryTrend(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryStationRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryCameraRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectPivot(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(Collections.emptyList());
        when(queryRepository.querySeverityDistribution(anyString(), anyString(), any())).thenReturn(Collections.emptyList());

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/line-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dataSource").value("AGGREGATION"))
                .andExpect(jsonPath("$.data.kpi.totalCount").value(100))
                .andExpect(jsonPath("$.data.kpi.yieldRate").value(90.0))
                .andExpect(jsonPath("$.data.aggregationLevel").exists())
                .andExpect(jsonPath("$.data.plantOverview").exists())
                .andExpect(jsonPath("$.data.defectPareto").isArray())
                .andExpect(jsonPath("$.data.defectTrend").isArray());
    }

    @Test
    @DisplayName("line-summary: 图片表与聚合表都有数据 → 必须用图片表（现场实测的「子集比全集大」回归）")
    void lineSummaryPrefersDefectImageOverAggregation() throws Exception {
        // ★ 2026-11-05 现场 bug 回归：
        //   旧实现「聚合表完全无数据才兜底」→ 聚合表里残留几条**孤儿行**
        //   （产线已删除的历史数据）时，不筛选产线会显示聚合表的 4 条，
        //   而筛选产线却显示图片表的 3041 条 → **子集比全集还大**。
        //   现在图片事实表优先，两者都有数据时必须取图片表。
        Map<String, Object> imgKpi = new LinkedHashMap<>();
        imgKpi.put("imageCount", 3041);
        imgKpi.put("defectCount", 3041);
        imgKpi.put("highCount", 100);
        imgKpi.put("mediumCount", 200);
        imgKpi.put("lowCount", 300);
        imgKpi.put("cameraCount", 2);
        imgKpi.put("workstationCount", 2);
        when(queryRepository.queryDefectImageKpi(anyString(), anyString(), any())).thenReturn(imgKpi);
        when(queryRepository.queryDefectImageTrend(anyString(), anyString(), any(), anyString())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageRanking(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageStationRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageCameraRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImagePivot(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageSeverityDistribution(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(Collections.emptyList());

        // 聚合表也有数据（孤儿行）—— 但不应被采用。
        // ★ 用 lenient()：图片表优先后这些 stub 不会被调用，
        //   而它们的存在正是本用例要验证的前提（"聚合表也有数据"）。
        Map<String, Object> aggKpi = emptyKpi();
        aggKpi.put("totalCount", 4);
        aggKpi.put("okCount", 0);
        aggKpi.put("ngCount", 4);
        aggKpi.put("defectCount", 4);
        lenient().when(queryRepository.queryKpi(anyString(), anyString(), any())).thenReturn(aggKpi);
        lenient().when(queryRepository.queryTrend(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        lenient().when(queryRepository.queryDefectRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        lenient().when(queryRepository.queryStationRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        lenient().when(queryRepository.queryCameraRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        lenient().when(queryRepository.queryDefectPivot(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        lenient().when(queryRepository.querySeverityDistribution(anyString(), anyString(), any())).thenReturn(Collections.emptyList());

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/line-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dataSource").value("DEFECT_IMAGE"))
                .andExpect(jsonPath("$.data.kpi.totalCount").value(3041))
                .andExpect(jsonPath("$.data.kpi.ngCount").value(3041))
                // 良率不可计算，绝不是 0 或 100
                .andExpect(jsonPath("$.data.kpi.yieldRate").doesNotExist())
                .andExpect(jsonPath("$.data.kpi.yieldRateAvailable").value(false));
    }

    @Test
    @DisplayName("line-summary: 图片事实表有数据 → dataSource=DEFECT_IMAGE，良率为 null 且 yieldRateAvailable=false")
    void lineSummaryDefectImageFallback() throws Exception {
        // ★ 2026-11-05 起图片事实表是**主数据源**（不是兜底）——
        //   现场设备走 defect-images/upload 通道，只写 defect_image_*，不写 agg_*。
        //   聚合表此时根本不会被查询，故不 mock（Mockito 严格模式会报多余 stub）。
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(Collections.emptyList());
        // 图片事实表有数据
        Map<String, Object> imgKpi = new LinkedHashMap<>();
        imgKpi.put("imageCount", 50);
        imgKpi.put("defectCount", 8);
        imgKpi.put("highCount", 3);
        imgKpi.put("mediumCount", 4);
        imgKpi.put("lowCount", 1);
        imgKpi.put("cameraCount", 2);
        imgKpi.put("workstationCount", 1);
        when(queryRepository.queryDefectImageKpi(anyString(), anyString(), any())).thenReturn(imgKpi);
        when(queryRepository.queryDefectImageTrend(anyString(), anyString(), any(), anyString())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageRanking(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageStationRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageCameraRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImagePivot(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageSeverityDistribution(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/line-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dataSource").value("DEFECT_IMAGE"))
                // ★ 图片通道无良品样本 → 良率不可计算，必须是 null，绝不是 0
                .andExpect(jsonPath("$.data.kpi.yieldRate").doesNotExist())
                .andExpect(jsonPath("$.data.kpi.yieldRateAvailable").value(false))
                .andExpect(jsonPath("$.data.kpi.okCount").value(0))
                .andExpect(jsonPath("$.data.kpi.totalCount").value(50))
                .andExpect(jsonPath("$.data.plantOverview.yieldRateAvailable").value(false));
    }

    @Test
    void lineSummaryDimSplit() throws Exception {
        // ★ 2026-11-14 维度生效：dim 参数把趋势行拆成多序列（seriesKey）、排行按维度分组。
        //   之前向导勾维度是纯装饰，勾了不改数据。
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(Collections.emptyList());
        Map<String, Object> imgKpi = new LinkedHashMap<>();
        imgKpi.put("imageCount", 10);
        imgKpi.put("defectCount", 2);
        imgKpi.put("highCount", 1);
        imgKpi.put("mediumCount", 1);
        imgKpi.put("lowCount", 0);
        imgKpi.put("cameraCount", 2);
        imgKpi.put("workstationCount", 1);
        when(queryRepository.queryDefectImageKpi(anyString(), anyString(), any())).thenReturn(imgKpi);

        List<Map<String, Object>> groupedTrend = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("timeBucket", "2026-11-14 08:00:00");
        row.put("seriesKey", "DA8119489");
        row.put("totalCount", 6);
        row.put("defectCount", 6);
        groupedTrend.add(row);
        when(queryRepository.queryDefectImageTrendGrouped(anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(groupedTrend);

        List<Map<String, Object>> groupedRanking = new ArrayList<>();
        Map<String, Object> rankRow = new LinkedHashMap<>();
        rankRow.put("defectName", "DA8119489");
        rankRow.put("defectCount", 6);
        groupedRanking.add(rankRow);
        when(queryRepository.queryDefectImageRankingGrouped(anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(groupedRanking);

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/line-summary").param("dim", "camera"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dataSource").value("DEFECT_IMAGE"))
                // 趋势行带 seriesKey（多序列），排行按相机分组
                .andExpect(jsonPath("$.data.trend[0].seriesKey").value("DA8119489"))
                .andExpect(jsonPath("$.data.trend[0].totalCount").value(6))
                .andExpect(jsonPath("$.data.defectRanking[0].defectName").value("DA8119489"));
    }

    @Test
    @DisplayName("line-summary: dim=line → 趋势/排行按产线拆分（JOIN dim_production_line，跨产线对比）")
    void lineSummaryDimSplitByLine() throws Exception {
        // ★ 2026-11-16 产线维上线：支撑「同工位跨产线」「同类型跨产线」对比。
        //   expr 必须来自 dim_production_line（line_name 优先、line_code 兜底）——
        //   桩用 contains 匹配，表达式退化（比如误写成相机维）时匹配不上、trend 为 null，断言直接红。
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(Collections.emptyList());
        Map<String, Object> imgKpi = new LinkedHashMap<>();
        imgKpi.put("imageCount", 10);
        imgKpi.put("defectCount", 2);
        imgKpi.put("highCount", 1);
        imgKpi.put("mediumCount", 1);
        imgKpi.put("lowCount", 0);
        imgKpi.put("cameraCount", 1);
        imgKpi.put("workstationCount", 1);
        when(queryRepository.queryDefectImageKpi(anyString(), anyString(), any())).thenReturn(imgKpi);

        List<Map<String, Object>> groupedTrend = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("timeBucket", "2026-11-16 09:00:00");
        row.put("seriesKey", "ZK23");
        row.put("totalCount", 4);
        row.put("defectCount", 4);
        groupedTrend.add(row);
        // 桩匹配维度表达式（第 4 参）；JOIN 片段（第 1 参）用 verify 单独校验
        when(queryRepository.queryDefectImageTrendGrouped(anyString(), anyString(), any(),
                contains("line_name"), anyString())).thenReturn(groupedTrend);

        List<Map<String, Object>> groupedRanking = new ArrayList<>();
        Map<String, Object> rankRow = new LinkedHashMap<>();
        rankRow.put("defectName", "ZK23");
        rankRow.put("defectCount", 4);
        groupedRanking.add(rankRow);
        when(queryRepository.queryDefectImageRankingGrouped(anyString(), anyString(), anyString(), any(),
                contains("line_name"))).thenReturn(groupedRanking);

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/line-summary").param("dim", "line"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dataSource").value("DEFECT_IMAGE"))
                .andExpect(jsonPath("$.data.trend[0].seriesKey").value("ZK23"))
                .andExpect(jsonPath("$.data.defectRanking[0].defectName").value("ZK23"));
        // JOIN 片段必须是 dim_production_line（跨产线对比的数据来源），否则对比是假的
        verify(queryRepository).queryDefectImageTrendGrouped(
                contains("dim_production_line"), anyString(), any(), contains("line_name"), anyString());
        verify(queryRepository).queryDefectImageRankingGrouped(
                contains("dim_production_line"), anyString(), anyString(), any(), contains("line_name"));
    }

    @Test
    @DisplayName("line-summary: P0-1 筛选诚实化 —— productId 在图片通道被丢弃时必须显式上报；P2 日历块与趋势粒度随跨度返回")
    void lineSummaryFilterHonestyAndCalendar() throws Exception {
        // ★ 2026-11-15 P0-1：defect_image_* 三张表都没有产品列，productId 在图片通道
        //   物理上无法落 SQL。旧行为静默忽略 → 用户选了产品却看到全量数据。
        //   冻结点：必须回传 ignoredFilters 命中 productId，且不改变 dataSource。
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(Collections.emptyList());
        Map<String, Object> imgKpi = new LinkedHashMap<>();
        imgKpi.put("imageCount", 120);
        imgKpi.put("defectCount", 120);
        imgKpi.put("highCount", 120);
        imgKpi.put("mediumCount", 0);
        imgKpi.put("lowCount", 0);
        imgKpi.put("cameraCount", 3);
        imgKpi.put("workstationCount", 2);
        when(queryRepository.queryDefectImageKpi(anyString(), anyString(), any())).thenReturn(imgKpi);
        when(queryRepository.queryDefectImageTrend(anyString(), anyString(), any(), anyString()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageRanking(anyString(), anyString(), anyString(), any()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageStationRanking(anyString(), anyString(), any()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageCameraRanking(anyString(), anyString(), any()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImagePivot(anyString(), anyString(), anyString(), any()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageSeverityDistribution(anyString(), anyString(), anyString(), any()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageHourlyHeatmap(anyString(), anyString(), any()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageShiftCompare(anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(Collections.emptyList());
        when(queryRepository.countDefectImages(anyString(), anyString(), any())).thenReturn(10L);

        Map<String, Object> calendarRow = new LinkedHashMap<>();
        calendarRow.put("dayKey", "2026-11-14");
        calendarRow.put("imageCount", 120);
        calendarRow.put("defectCount", 120);
        calendarRow.put("cameraCount", 3);
        when(queryRepository.queryDefectImageDailyCalendar(anyString(), anyString(), any()))
                .thenReturn(Collections.singletonList(calendarRow));

        MockMvc mvc = mvc();
        // 当天范围（跨度 < 3 天）→ 按小时分桶
        mvc.perform(get("/api/v1/analytics/line-summary")
                        .param("startTime", "2026-11-14 00:00:00")
                        .param("endTime", "2026-11-14 23:59:59")
                        .param("productId", "9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dataSource").value("DEFECT_IMAGE"))
                .andExpect(jsonPath("$.data.ignoredFilters[0]").value("productId"))
                .andExpect(jsonPath("$.data.ignoredFilterMessage").isNotEmpty())
                .andExpect(jsonPath("$.data.trendGranularity").value("HOUR"))
                .andExpect(jsonPath("$.data.dailyCalendar[0].dayKey").value("2026-11-14"))
                .andExpect(jsonPath("$.data.dailyCalendar[0].imageCount").value(120));

        // 十天范围（跨度 ≥ 3 天）→ 按天分桶，日历块同样返回
        mvc.perform(get("/api/v1/analytics/line-summary")
                        .param("startTime", "2026-11-05 00:00:00")
                        .param("endTime", "2026-11-14 23:59:59"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trendGranularity").value("DAY"))
                // 没传 productId 时 ignoredFilters 必须是空数组（不是缺键）——前端据此判断
                .andExpect(jsonPath("$.data.ignoredFilters").isEmpty());
    }

    @Test
    @DisplayName("line-summary: 看板A/D 新增块 —— 热力图/班次对比/环比随 DEFECT_IMAGE 返回，defectType+shiftId 筛选被接受")
    void lineSummaryNewBlocksForBoardAandD() throws Exception {
        // ★ 2026-11-14 看板 A（时段×类型热力图、班次对比）与看板 D（等长窗口环比）。
        //   冻结点：新数据块必须挂在 DEFECT_IMAGE 分支；defectType（现场类型文本）
        //   与 shiftId（班次时间窗推导）两个筛选参数必须被端点接受且不改变数据源语义。
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(Collections.emptyList());
        Map<String, Object> imgKpi = new LinkedHashMap<>();
        imgKpi.put("imageCount", 6426);
        imgKpi.put("defectCount", 6426);
        imgKpi.put("highCount", 6426);
        imgKpi.put("mediumCount", 0);
        imgKpi.put("lowCount", 0);
        imgKpi.put("cameraCount", 2);
        imgKpi.put("workstationCount", 2);
        when(queryRepository.queryDefectImageKpi(anyString(), anyString(), any())).thenReturn(imgKpi);
        when(queryRepository.queryDefectImageTrend(anyString(), anyString(), any(), anyString())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageRanking(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageStationRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageCameraRanking(anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImagePivot(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        when(queryRepository.queryDefectImageSeverityDistribution(anyString(), anyString(), anyString(), any())).thenReturn(Collections.emptyList());
        // 热力图 / 班次对比 / 环比前窗计数 / 班次定义
        Map<String, Object> heat = new LinkedHashMap<>();
        heat.put("hourOfDay", 15);
        heat.put("defectType", "接头");
        heat.put("defectCount", 812);
        when(queryRepository.queryDefectImageHourlyHeatmap(anyString(), anyString(), any()))
                .thenReturn(Collections.singletonList(heat));
        Map<String, Object> shiftRow = new LinkedHashMap<>();
        shiftRow.put("defectType", "接头");
        shiftRow.put("dayCount", 9000);
        shiftRow.put("nightCount", 3188);
        shiftRow.put("totalCount", 12188);
        when(queryRepository.queryDefectImageShiftCompare(anyString(), anyString(), any(), anyString(), anyString()))
                .thenReturn(Collections.singletonList(shiftRow));
        when(queryRepository.countDefectImages(anyString(), anyString(), any())).thenReturn(5000L);
        Map<String, Object> dayShift = new LinkedHashMap<>();
        dayShift.put("shiftName", "白班");
        dayShift.put("startTime", "08:00:00");
        dayShift.put("endTime", "20:00:00");
        dayShift.put("crossDay", 0);
        Map<String, Object> nightShift = new LinkedHashMap<>();
        nightShift.put("shiftName", "夜班");
        nightShift.put("startTime", "20:00:00");
        nightShift.put("endTime", "08:00:00");
        nightShift.put("crossDay", 1);
        when(queryRepository.listShiftsForCompare())
                .thenReturn(java.util.Arrays.asList(dayShift, nightShift));
        Map<String, Object> shiftById = new LinkedHashMap<>();
        shiftById.put("shiftName", "白班");
        shiftById.put("startTime", "08:00:00");
        shiftById.put("endTime", "20:00:00");
        shiftById.put("crossDay", 0);
        when(queryRepository.findShiftById(anyLong())).thenReturn(shiftById);

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/line-summary")
                        .param("defectType", "接头")
                        .param("shiftId", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dataSource").value("DEFECT_IMAGE"))
                // 看板 A：热力图与班次对比
                .andExpect(jsonPath("$.data.hourlyHeatmap").isArray())
                .andExpect(jsonPath("$.data.hourlyHeatmap[0].defectType").value("接头"))
                .andExpect(jsonPath("$.data.hourlyHeatmap[0].hourOfDay").value(15))
                .andExpect(jsonPath("$.data.shiftCompare").isArray())
                .andExpect(jsonPath("$.data.shiftCompare[0].nightCount").value(3188))
                .andExpect(jsonPath("$.data.shiftNames.day").value("白班"))
                .andExpect(jsonPath("$.data.shiftNames.night").value("夜班"))
                // 看板 D：等长前移窗口环比（6426 vs 5000 = +28.52%）
                .andExpect(jsonPath("$.data.kpi.prevWindowCount").value(5000))
                .andExpect(jsonPath("$.data.plantOverview.dayOverDayCurrent").value(6426))
                .andExpect(jsonPath("$.data.plantOverview.dayOverDayPrevious").value(5000))
                .andExpect(jsonPath("$.data.plantOverview.dayOverDayRate").value(28.52))
                .andExpect(jsonPath("$.data.plantOverview.dayOverDayLabel").exists());
    }

    @Test
    @DisplayName("line-summary: 结束时间早于开始时间 → 抛 IllegalArgumentException 且不查库")
    void lineSummaryInvalidRange() throws Exception {
        MockMvc mvc = mvc();
        // ★ 2026-11-19：断言由"抛 NestedServletException"改为 **HTTP 400**。
        //   原断言固化的是**测试环境的假象** —— standaloneSetup 不带 @RestControllerAdvice，
        //   而生产里 GlobalExceptionHandler 是全局 advice（线上实测：缺名称 → HTTP 400）。
        //   「语义下沉不应改变这一点」仍然成立：请求**依然失败**，只是失败的表现形式
        //   从"异常冒泡"变成"结构化的 400 响应"。
        mvc.perform(get("/api/v1/analytics/line-summary")
                        .param("startTime", "2026-11-10 00:00:00")
                        .param("endTime", "2026-11-01 00:00:00"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("结束时间不能早于开始时间")));

        verify(queryRepository, never()).queryKpi(anyString(), anyString(), any());
    }

    // ---------------- 看板配置 ----------------

    @Test
    @DisplayName("dashboards: 列表返回数组")
    void dashboardsList() throws Exception {
        when(lineAnalyticsRepository.listDashboards(any(), any())).thenReturn(Collections.emptyList());

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/dashboards"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @DisplayName("dashboards: 缺看板名称 → 业务错误且不写库")
    void createDashboardMissingName() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("factoryId", 1);

        MockMvc mvc = mvc();
        // ★ 2026-11-19：同 lineSummaryInvalidRange —— 生产是 HTTP 400（全局 advice 生效）。
        mvc.perform(post("/api/v1/analytics/dashboards")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("看板名称不能为空")));

        verify(dashboardRepository, never()).insertDashboard(any(), any(), any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("dashboards: 新建成功 → 写库并返回看板详情")
    void createDashboardOk() throws Exception {
        when(dashboardRepository.insertDashboard(any(), any(), any(), any(), anyInt(), any())).thenReturn(7L);
        Map<String, Object> dashboard = new LinkedHashMap<>();
        dashboard.put("dashboardId", 7L);
        dashboard.put("dashboardName", "ZZTEST看板");
        when(lineAnalyticsRepository.findDashboard(7L)).thenReturn(dashboard);
        when(lineAnalyticsRepository.listWidgets(7L)).thenReturn(Collections.emptyList());

        Map<String, Object> body = new HashMap<>();
        body.put("dashboardName", "ZZTEST看板");
        body.put("factoryId", 1);

        MockMvc mvc = mvc();
        mvc.perform(post("/api/v1/analytics/dashboards")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dashboardId").value(7));
    }

    @Test
    @DisplayName("dashboards/{id}: 看板不存在 → HTTP 400（★ 2026-11-19 评审 B-10 改了契约）")
    void dashboardNotFound() throws Exception {
        when(lineAnalyticsRepository.findDashboard(999L)).thenReturn(null);

        MockMvc mvc = mvc();
        // ★ 契约变更说明：
        //   原行为是 `ResultVO.fail("看板不存在")` → HTTP 200 + body.code=500
        //   （HTTP 说"成功"、业务码说"失败"，自相矛盾），
        //   而相邻的 /dashboards/{id}/widgets 对同一事实返回「成功 + 空数组」
        //   —— **两个相邻接口对同一错误事实给出两种结论**。
        //   现统一为 HTTP 400 + 可读消息（项目既有约定：参数/资源错误用 400）。
        mvc.perform(get("/api/v1/analytics/dashboards/999"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("看板不存在")));
    }

    @Test
    @DisplayName("dashboards/{id}/widgets: 看板不存在 → 与 detail 一致（HTTP 400，不再返回空数组）")
    void dashboardWidgetsNotFound() throws Exception {
        when(lineAnalyticsRepository.findDashboard(999L)).thenReturn(null);

        MockMvc mvc = mvc();
        // ★ B-10：原来这里返回「成功 + 空数组」→ 前端会当成"这个看板没有组件"，
        //   而不是"看板不存在"。现在与 /dashboards/{id} 保持一致。
        mvc.perform(get("/api/v1/analytics/dashboards/999/widgets"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("看板不存在")));
    }

    @Test
    @DisplayName("dashboards/{id}: 删除走逻辑删除（同时停用组件）")
    void deleteDashboard() throws Exception {
        MockMvc mvc = mvc();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/v1/analytics/dashboards/3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value("删除成功"));

        verify(dashboardRepository).disableDashboard(3L);
    }

    @Test
    @DisplayName("widgets: 缺看板ID → 业务错误且不写库")
    void createWidgetMissingDashboard() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("widgetName", "ZZTEST图表");

        MockMvc mvc = mvc();
        // ★ 2026-11-19：同上（生产 HTTP 400）
        mvc.perform(post("/api/v1/analytics/widgets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("看板不能为空")));

        verify(dashboardRepository, never()).insertWidget(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), anyInt());
    }

    // ---------------- 聚合任务 ----------------

    @Test
    @DisplayName("aggregation/schedule: 返回配置对象")
    void aggregationSchedule() throws Exception {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("enabled", true);
        cfg.put("scheduleTime", "02:00");
        cfg.put("lookbackDays", 7);
        when(aggregationRepository.findAggregationSchedule()).thenReturn(cfg);

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/aggregation/schedule"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.scheduleTime").value("02:00"));
    }

    @Test
    @DisplayName("aggregation/jobs: 分页结构固定（records/total/page/pageSize）")
    void aggregationJobsPaging() throws Exception {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("records", Collections.emptyList());
        page.put("total", 0);
        page.put("page", 1);
        page.put("pageSize", 10);
        when(aggregationRepository.queryAggregationJobs(any(), anyInt(), anyInt())).thenReturn(page);

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/aggregation/jobs").param("page", "1").param("pageSize", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.records").isArray())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(10));
    }

    @Test
    @DisplayName("aggregation/jobs/recent: 返回最近任务数组")
    void recentAggregationJobs() throws Exception {
        when(aggregationRepository.queryRecentAggregationJobs()).thenReturn(Collections.emptyList());

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/aggregation/jobs/recent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @DisplayName("aggregation/jobs/{id}: 任务不存在 → code=500")
    void aggregationJobNotFound() throws Exception {
        when(aggregationRepository.findAggregationJob(999L)).thenReturn(new HashMap<>());

        MockMvc mvc = mvc();
        mvc.perform(get("/api/v1/analytics/aggregation/jobs/999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("聚合任务不存在"));
    }
}
