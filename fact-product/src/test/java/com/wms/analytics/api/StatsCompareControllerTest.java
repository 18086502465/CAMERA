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

    /** query 的参数签名：8 个 String + Integer + 2 个 String。 */
    private static Method queryMethod() throws Exception {
        return StatsCompareController.class.getMethod("query",
                String.class, String.class, String.class, String.class, String.class,
                String.class, String.class, String.class, Integer.class,
                String.class, String.class);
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
                "TYPE", granularity, start, end, null, null, null));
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
    @DisplayName("桶数超粒度上限必须硬拒绝 —— 返回一张挤成一团的图比报错更糟")
    void rejectsTooManyBuckets() {
        // 日粒度上限 31 桶，跨 60 天必超
        Exception ex = assertThrows(Exception.class, () ->
                query("DETECT", "LINE", "1", null, "DAY", "2026-10-01", "2026-12-05"));
        assertTrue(rootCause(ex).getMessage().contains("时间桶"),
                "实际：" + rootCause(ex).getMessage());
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

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }
}
