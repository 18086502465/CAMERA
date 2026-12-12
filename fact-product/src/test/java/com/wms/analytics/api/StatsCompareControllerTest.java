package com.wms.analytics.api;

import com.wms.analytics.infra.repository.StatsCompareRepository;
import com.wms.analytics.infra.repository.StatsCompareRepository.Dimension;
import com.wms.analytics.infra.repository.StatsCompareRepository.Granularity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统计对比查询接口的回归测试（2026-12-11）。
 *
 * <p>锁住四类容易出错的地方：
 * <ol>
 *   <li><b>标识符注入面</b>：表名/列名必须来自枚举常量，用户输入只能进 {@code ?} 占位符；</li>
 *   <li><b>上限硬拒绝</b>：对象数、类型数、桶数超限必须报错，静默截断会让用户以为看到了全部；</li>
 *   <li><b>桶序列完整</b>：无数据的桶也要占位，否则折线会在缺口处错位；</li>
 *   <li><b>实时回补分块</b>：明细侧必须按日切分（整月一条 SQL 实测 13.7 秒，会被 10 秒阈值断连）。</li>
 * </ol>
 */
class StatsCompareControllerTest {

    /** query 的参数签名：9 个 String + Integer + 2 个 String + metrics（2026-12-11 多指标）。 */
    private static Method queryMethod() throws Exception {
        return StatsCompareController.class.getMethod("query",
                String.class, String.class, String.class, String.class, String.class,
                String.class, String.class, String.class, Integer.class,
                String.class, String.class, String.class);
    }

    /** 依赖传 null：参数校验分支都在访问 repository 之前抛错（顺序已被测试锁死）。 */
    private static StatsCompareController newController() {
        return new StatsCompareController(null);
    }

    private static ResultVOStub query(String metric, String dimension, String objectIds,
                                      String defectTypes, String granularity,
                                      String start, String end) throws Exception {
        Method m = queryMethod();
        return new ResultVOStub(m.invoke(newController(), metric, dimension, objectIds, defectTypes,
                "TYPE", granularity, start, end, null, null, null, null));
    }

    /** 直接调私有解析方法 —— 多指标校验分支全在这里，不必绕过 repository。 */
    @SuppressWarnings("unchecked")
    private static java.util.List<String> parseMetrics(String metricsCsv, String metric) throws Exception {
        Method m = StatsCompareController.class.getDeclaredMethod("parseMetrics", String.class, String.class);
        m.setAccessible(true);
        return (java.util.List<String>) m.invoke(newController(), metricsCsv, metric);
    }

    /** 只需要知道「抛没抛」，不关心返回体。 */
    private static class ResultVOStub {
        final Object value;

        ResultVOStub(Object value) {
            this.value = value;
        }
    }

    @Test
    @DisplayName("参数校验必须排在「查表是否就绪」之前 —— 参数写错时报参数错才有排查价值")
    void validationRunsBeforeTableCheck() throws Exception {
        // repository 为 null：若先查表会 NPE，先校验则抛 IllegalArgumentException
        Exception ex = assertThrows(Exception.class, () ->
                query("DETECT", "LINE", "1", null, "NOT_A_GRAN", "2026-12-01", "2026-12-05"));
        assertTrue(rootCause(ex) instanceof IllegalArgumentException,
                "应先报参数错，实际：" + rootCause(ex));
    }

    @Test
    @DisplayName("对比对象 / 缺陷类型超上限必须硬拒绝，不能静默截断")
    void rejectsTooManyObjectsAndTypes() {
        String nine = "1,2,3,4,5,6,7,8,9";
        Exception ex = assertThrows(Exception.class, () ->
                query("DETECT", "LINE", nine, null, "DAY", "2026-12-01", "2026-12-05"));
        assertTrue(rootCause(ex).getMessage().contains("对比对象最多 8 个"),
                "实际：" + rootCause(ex).getMessage());

        Exception ex2 = assertThrows(Exception.class, () ->
                query("DEFECT_TYPE", "LINE", "1", "a,b,c,d,e,f,g,h,i", "DAY",
                        "2026-12-01", "2026-12-05"));
        assertTrue(rootCause(ex2).getMessage().contains("缺陷类型最多 8 个"),
                "实际：" + rootCause(ex2).getMessage());
    }

    @Test
    @DisplayName("缺陷类型统计必须至少选 1 个类型；其它指标不强制")
    void defectTypeMetricRequiresTypes() {
        Exception ex = assertThrows(Exception.class, () ->
                query("DEFECT_TYPE", "LINE", "1", null, "DAY", "2026-12-01", "2026-12-05"));
        assertTrue(rootCause(ex).getMessage().contains("至少选择 1 个缺陷类型"),
                "实际：" + rootCause(ex).getMessage());
    }

    @Test
    @DisplayName("桶数超粒度上限必须硬拒绝，且提示里要给出可执行的建议粒度")
    void rejectsTooManyBuckets() {
        // 日粒度上限 92 桶（2026-12-12 从 31 放宽到一季度），跨 150 天必超
        Exception ex = assertThrows(Exception.class, () ->
                query("DETECT", "LINE", "1", null, "DAY", "2026-07-01", "2026-12-05"));
        String msg = rootCause(ex).getMessage();
        assertTrue(msg.contains("时间桶"), "实际：" + msg);
        // 光说「超了」没用，必须告诉用户改选哪个粒度
        assertTrue(msg.contains("建议改用"), "实际：" + msg);
    }

    @Test
    @DisplayName("日期格式错 / 结束早于开始 / 区间超 400 天都必须明确报错")
    void rejectsBadDateInput() {
        assertTrue(rootCause(assertThrows(Exception.class, () ->
                query("DETECT", "LINE", "1", null, "DAY", "2026/12/01", "2026-12-05")))
                .getMessage().contains("yyyy-MM-dd"));

        assertTrue(rootCause(assertThrows(Exception.class, () ->
                query("DETECT", "LINE", "1", null, "DAY", "2026-12-05", "2026-12-01")))
                .getMessage().contains("不能早于"));

        assertTrue(rootCause(assertThrows(Exception.class, () ->
                query("DETECT", "LINE", "1", null, "MONTH", "2020-01-01", "2026-12-05")))
                .getMessage().contains("不得超过 400 天"));
    }

    @Test
    @DisplayName("未知粒度 / 维度 / 指标必须报错，不能静默回落到默认")
    void rejectsUnknownEnums() {
        assertTrue(rootCause(assertThrows(Exception.class, () ->
                query("DETECT", "LINE", "1", null, "YEAR", "2026-12-01", "2026-12-05")))
                .getMessage().contains("未知时间粒度"));

        assertTrue(rootCause(assertThrows(Exception.class, () ->
                query("DETECT", "PRODUCT", "1", null, "DAY", "2026-12-01", "2026-12-05")))
                .getMessage().contains("未知对比维度"));

        assertTrue(rootCause(assertThrows(Exception.class, () ->
                query("YIELD", "LINE", "1", null, "DAY", "2026-12-01", "2026-12-05")))
                .getMessage().contains("未知指标"));
    }

    @Test
    @DisplayName("桶序列必须完整占位（无数据的桶也要有 key），否则折线会在缺口处错位")
    @SuppressWarnings("unchecked")
    void bucketsAreComplete() throws Exception {
        Method m = StatsCompareController.class.getDeclaredMethod("buildBuckets",
                Granularity.class, LocalDate.class, LocalDate.class);
        m.setAccessible(true);
        StatsCompareController c = newController();

        List<Object> day = (List<Object>) m.invoke(c, Granularity.DAY,
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 5));
        assertEquals(5, day.size(), "日粒度 12-01~12-05 应为 5 桶");

        // 班次：每天 2 桶（白班/夜班），key 形如 2026-12-01#1
        List<Object> shift = (List<Object>) m.invoke(c, Granularity.SHIFT,
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3));
        assertEquals(6, shift.size(), "班粒度 3 天应为 6 桶");
        assertEquals("2026-12-01#1", keyOf(shift.get(0)));
        assertEquals("2026-12-01#2", keyOf(shift.get(1)));

        // 时：每天 24 桶
        List<Object> hour = (List<Object>) m.invoke(c, Granularity.HOUR,
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 1));
        assertEquals(24, hour.size());

        // 季：跨年要正确编号
        List<Object> quarter = (List<Object>) m.invoke(c, Granularity.QUARTER,
                LocalDate.of(2025, 11, 1), LocalDate.of(2026, 5, 1));
        assertEquals("2025-Q4", keyOf(quarter.get(0)));
        assertEquals("2026-Q1", keyOf(quarter.get(1)));
    }

    private static String keyOf(Object bucket) throws Exception {
        java.lang.reflect.Field f = bucket.getClass().getDeclaredField("key");
        f.setAccessible(true);
        return String.valueOf(f.get(bucket));
    }

    @Test
    @DisplayName("表名与列名只能来自枚举常量 —— 用户输入绝不能进标识符位置")
    void identifiersComeFromEnumsOnly() throws Exception {
        String repo = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/repository/StatsCompareRepository.java")),
                StandardCharsets.UTF_8);

        // 粒度/维度只接受枚举，不接受字符串直传
        assertTrue(repo.contains("public static Granularity of(String code)"),
                "粒度必须走枚举解析");
        assertTrue(repo.contains("public static Dimension of(String code)"),
                "维度必须走枚举解析");
        // SQL 里不得出现把请求参数拼进表名的写法
        assertFalse(repo.contains("\" FROM \" + gran"),
                "表名必须取自枚举常量 getQualityTable()/getDefectTable()");
        assertTrue(repo.contains("gran.getQualityTable()"), "表名必须走枚举常量");
        assertTrue(repo.contains("gran.getBucketExpr()"), "桶表达式必须走枚举常量");
        assertTrue(repo.contains("dim.getColumn()"), "分组列必须走枚举常量");
    }

    @Test
    @DisplayName("实时回补必须按日分块 —— 整月一条 SQL 实测 13.7 秒，会被 10 秒阈值断连")
    void realtimeQueryChunksByDay() throws Exception {
        String repo = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/repository/StatsCompareRepository.java")),
                StandardCharsets.UTF_8);
        assertTrue(repo.contains("cursor = cursor.plusDays(1)"),
                "实时查询必须按日循环分块");
        assertTrue(repo.contains("queryRealtimeQualityChunk"),
                "质量实时查询必须走单日分块实现");
        assertTrue(repo.contains("queryRealtimeDefectChunk"),
                "缺陷类型实时查询必须走单日分块实现");
        // 差分读窗口必须向前多读 1 天，否则区间首条心跳 LAG 为 NULL、增量被整条丢弃
        assertTrue(repo.contains("minusDays(1)"),
                "差分读窗口必须向前多读 1 天");
    }

    @Test
    @DisplayName("周/月/季不得标为可实时回补 —— 明细仅保留 31 天，标 true 会给出补不齐的承诺")
    void coarseGranularityIsNotRealtimeCapable() {
        assertTrue(Granularity.HOUR.isRealtimeCapable());
        assertTrue(Granularity.SHIFT.isRealtimeCapable());
        assertTrue(Granularity.DAY.isRealtimeCapable());
        assertFalse(Granularity.WEEK.isRealtimeCapable());
        assertFalse(Granularity.MONTH.isRealtimeCapable());
        assertFalse(Granularity.QUARTER.isRealtimeCapable());
    }

    @Test
    @DisplayName("NG率必须是加权（ΣNG ÷ Σ检测），分母为 0 时留空 —— 绝不记 0%")
    void ngRateIsWeightedAndNullWhenNoDetect() throws Exception {
        String src = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/api/StatsCompareController.java")),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("sum[1] * 100.0 / sum[0]"),
                "NG率必须是 ΣNG ÷ Σ检测");
        assertTrue(src.contains("agg[0] == 0 ? null"),
                "分母为 0 时必须留空，不能记 0%");
        assertTrue(src.contains("分母为 0 时显示「—」"),
                "口径说明必须写清分母为 0 的表现");
    }

    @Test
    @DisplayName("查询接口必须是 GET —— POST /api/v1/analytics/** 是 ADMIN-only，会把普通用户挡在外面")
    void queryMustBeGet() throws Exception {
        Method m = queryMethod();
        org.springframework.web.bind.annotation.GetMapping ann =
                m.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class);
        assertNotNull(ann, "query 必须标注 @GetMapping —— 用 POST 会被 SecurityConfig 限成 ADMIN");
        assertNull(m.getAnnotation(org.springframework.web.bind.annotation.PostMapping.class),
                "不得同时标注 @PostMapping");
    }

    @Test
    @DisplayName("工位 / 相机显示名必须带产线前缀 —— 现场不同产线存在同名工位，只给工位名无法区分")
    void stationAndCameraNamesCarryLinePrefix() throws Exception {
        String repo = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/repository/StatsCompareRepository.java")),
                StandardCharsets.UTF_8);
        assertTrue(repo.contains("LEFT JOIN dim_production_line l ON l.line_id = w.line_id"),
                "工位名称必须 JOIN 产线表取产线名");
        assertTrue(repo.contains("LEFT JOIN dim_production_line l ON l.line_id = c.line_id"),
                "相机名称必须 JOIN 产线表取产线名");
        assertTrue(repo.contains("lineName + \" / \" + name"),
                "工位显示名必须是「产线 / 工位」");
        // 产线名在 Java 侧拼接：SQL 里出现 CONCAT 拼产线名容易被 Druid wall 判为可疑拼接
        assertFalse(repo.contains("CONCAT(l.line_name"),
                "产线前缀必须在 Java 侧拼接，不要在 SQL 里 CONCAT");
    }

    @Test
    @DisplayName("统计维度多选：默认单指标兼容，最多 3 个，缺陷类型不可混选")
    void metricsParameterSupportsMultiSelect() throws Exception {
        // 旧参数 metric 单独给 → 单指标
        assertEquals(java.util.Arrays.asList("DETECT"), parseMetrics(null, "DETECT"));
        // 新参数优先，且自动去重
        assertEquals(java.util.Arrays.asList("DETECT", "DEFECT"), parseMetrics("DETECT,DEFECT", "NG_RATE"));
        assertEquals(java.util.Arrays.asList("DETECT", "DEFECT"),
                parseMetrics(" detect , DEFECT , DETECT ", null));
        // 空值必须报错，不能静默回落成某个默认指标
        assertTrue(rootCause(assertThrows(Exception.class, () -> parseMetrics(null, null)))
                .getMessage().contains("至少选择 1 个统计维度"));
        // 超过 3 个硬拒绝
        assertTrue(rootCause(assertThrows(Exception.class,
                () -> parseMetrics("DETECT,DEFECT,OK,IMAGE", null)))
                .getMessage().contains("最多同时选 3 个"));
        // 缺陷类型是构成口径，不能与数量/比率混选
        assertTrue(rootCause(assertThrows(Exception.class,
                () -> parseMetrics("DEFECT_TYPE,DETECT", null)))
                .getMessage().contains("不能与其他统计维度同时选择"));
        // 未知指标照旧报错
        assertTrue(rootCause(assertThrows(Exception.class,
                () -> parseMetrics("YIELD", null)))
                .getMessage().contains("未知指标"));
    }

    @Test
    @DisplayName("新增指标取值：良品/缺陷图/缺陷率/缺陷密度 都由同一五元组算出，分母 0 留空")
    void newMetricsComputeFromSameAggregate() throws Exception {
        Method m = StatsCompareController.class.getDeclaredMethod("metricValue", String.class, long[].class);
        m.setAccessible(true);
        // [detect, ok, ng, defect, image]
        long[] agg = {1000L, 850L, 150L, 400L, 120L};

        assertEquals(850.0, (Double) m.invoke(null, "OK", agg));
        assertEquals(400.0, (Double) m.invoke(null, "DEFECT", agg));
        assertEquals(120.0, (Double) m.invoke(null, "IMAGE", agg));
        assertEquals(15.0, (Double) m.invoke(null, "NG_RATE", agg));
        assertEquals(40.0, (Double) m.invoke(null, "DEFECT_RATE", agg), "缺陷率 = 400/1000");
        assertEquals(3.33, (Double) m.invoke(null, "DEFECT_DENSITY", agg), "密度 = 400/120");
        // 分母为 0 的三种比率都必须留空，不能记 0
        long[] zero = {0L, 0L, 0L, 5L, 0L};
        assertNull(m.invoke(null, "NG_RATE", zero));
        assertNull(m.invoke(null, "DEFECT_RATE", zero));
        assertNull(m.invoke(null, "DEFECT_DENSITY", zero));
    }

    @Test
    @DisplayName("多指标共用一个 SQL：buildSeries 不能按指标重复查库，只能按指标投影")
    void multiMetricSharesOneQuery() throws Exception {
        String src = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/api/StatsCompareController.java")),
                StandardCharsets.UTF_8);
        // 指标全部由 metricValue 从五元组投影，禁止在循环里再查一次库
        assertTrue(src.contains("for (String metric : metricCodes)"), "多指标必须在同一份行集上循环投影");
        assertTrue(src.contains("metricValue(metric"), "指标取值必须统一走 metricValue");
        assertTrue(src.contains("new long[5]"), "五元组必须同时容纳 detect/ok/ng/defect/image");
        // 多指标时图例要带指标前缀，否则两条不同量纲的线同名无法区分
        assertTrue(src.contains("label + \" · \" + objName"), "多指标系列名必须带指标前缀");
    }

    private static Throwable rootCause(Throwable t) {        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }
}
