package com.wms.analytics;

import com.wms.analytics.app.PreAggSummaryBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * line-summary 层 2 合并逻辑单测（2026-12-22）：
 * 历史预聚合段（自然日）与当日明细段（小时桶）合并后，可加量相加、
 * 相机数/工位数按合并后排行去重重算、日粒度趋势把小时桶截成日期。
 */
class PreAggSummaryMergeTest {

    private final PreAggSummaryBuilder builder = new PreAggSummaryBuilder(null, null);

    @Test
    @DisplayName("合并：KPI 相加、去重计数按合并后排行重算、小时桶截成日期")
    void mergeAddsAdditiveBlocks() {
        Map<String, Object> hist = block(
                kpi(100, 50, 30, 2, 1),
                trend(row("2026-12-01", null, 100, 50)),
                listOf(ranking("划痕", "HIGH", 50)),
                listOf(stationRankRow(10L, "工位A", 100, 50)),
                listOf(cameraRankRow(1L, "相机1", "DA1", 100, 50)),
                listOf(sev("HIGH", 50)),
                listOf(heat(9, "划痕", 50)),
                listOf(shiftCmp("划痕", 30, 20, 50)),
                "DAY");
        // 当日明细段：hour 桶、同类型、部分重叠相机
        Map<String, Object> tail = block(
                kpi(5, 3, 2, 2, 1),
                trend(row("2026-12-22 09:00:00", null, 3, 2), row("2026-12-22 10:00:00", null, 2, 1)),
                listOf(ranking("划痕", "HIGH", 2), ranking("气泡", "HIGH", 1)),
                listOf(stationRankRow(10L, "工位A", 5, 3)),
                listOf(cameraRankRow(1L, "相机1", "DA1", 3, 2), cameraRankRow(2L, "相机2", "DA2", 2, 1)),
                listOf(sev("HIGH", 2), sev("LOW", 1)),
                listOf(heat(9, "划痕", 2)),
                listOf(shiftCmp("划痕", 1, 1, 2)),
                "DAY");

        Map<String, Object> m = builder.merge(hist, tail, true);
        Map<String, Object> kpi = map(m.get("kpi"));
        assertEquals(105L, num(kpi.get("totalCount")));
        assertEquals(53L, num(kpi.get("defectCount")));
        assertEquals(105L, num(kpi.get("ngCount")));
        assertEquals(32L, num(kpi.get("highCount")));
        assertEquals(2L, num(kpi.get("cameraCount")), "相机 1 在两段都出现，去重后应为 2");
        assertEquals(1L, num(kpi.get("workstationCount")));
        assertNull(kpi.get("prevWindowCount"), "层 2 不做环比，恒 null");
        assertFalse((Boolean) kpi.get("yieldRateAvailable"));

        // 趋势：小时桶被截成日期后与历史行分离
        List<Map<String, Object>> trendRows = list(m.get("trend"));
        assertEquals(2, trendRows.size());
        assertEquals("2026-12-01", trendRows.get(0).get("timeBucket"));
        assertEquals("2026-12-22", trendRows.get(1).get("timeBucket"));
        assertEquals(5L, num(trendRows.get(1).get("totalCount")), "当日两小时桶合并为一天");
        assertEquals(3L, num(trendRows.get(1).get("defectCount")));

        // 缺陷排行：同 (类型, 严重度) 相加，新建 "气泡"
        List<Map<String, Object>> ranking = list(m.get("defectRanking"));
        assertEquals(2, ranking.size());
        assertEquals("划痕", ranking.get(0).get("defectName"));
        assertEquals(52L, num(ranking.get(0).get("defectCount")));
        assertEquals("气泡", ranking.get(1).get("defectName"));

        // 透视由合并后的排行再聚合
        List<Map<String, Object>> pivot = list(m.get("defectPivot"));
        assertEquals(52L, num(pivot.get(0).get("defectCount")));
        assertEquals("气泡", pivot.get(1).get("defectName"));

        // 工位/相机排行相加
        List<Map<String, Object>> station = list(m.get("stationRanking"));
        assertEquals(1, station.size());
        assertEquals(105L, num(station.get(0).get("totalCount")));
        List<Map<String, Object>> camera = list(m.get("cameraRanking"));
        assertEquals(2, camera.size());
        assertEquals(103L, num(camera.get(0).get("totalCount")));

        // 严重度分布相加并排序
        List<Map<String, Object>> sevRows = list(m.get("severityDistribution"));
        assertEquals(2, sevRows.size());
        assertEquals("HIGH", sevRows.get(0).get("severity"));
        assertEquals(52L, num(sevRows.get(0).get("defectCount")));

        // 热力图 / 班次对比相加
        List<Map<String, Object>> heatRows = list(m.get("hourlyHeatmap"));
        assertEquals(1, heatRows.size());
        assertEquals(52L, num(heatRows.get(0).get("defectCount")));
        List<Map<String, Object>> sc = list(m.get("shiftCompare"));
        assertEquals(1, sc.size());
        assertEquals(52L, num(sc.get(0).get("totalCount")));
        assertEquals(31L, num(sc.get(0).get("dayCount")));
        assertEquals(21L, num(sc.get(0).get("nightCount")));
        assertTrue(Boolean.FALSE.equals(m.get("hourlyHeatmapTruncated")));
        assertEquals("DAY", m.get("trendGranularity"));
    }

    @Test
    @DisplayName("透视按缺陷类型合并：dim 键控的排行不得影响透视（2026-12-22 实测修复）")
    void mergePivotByTypeIndependentOfDimRanking() {
        Map<String, Object> hist = block(
                kpi(100, 50, 30, 1, 1), new ArrayList<>(),
                listOf(ranking("产线A", null, 50)),
                new ArrayList<>(), new ArrayList<>(),
                listOf(sev("HIGH", 50)),
                new ArrayList<>(), new ArrayList<>(), "DAY");
        // dim=line 时排行键是产线名，但透视必须是缺陷类型
        hist.put("defectPivot", listOf(pivotRow("划痕", 50)));
        Map<String, Object> tail = block(
                kpi(5, 3, 2, 1, 1), new ArrayList<>(),
                listOf(ranking("产线A", null, 2), ranking("产线B", null, 1)),
                new ArrayList<>(), new ArrayList<>(),
                listOf(sev("HIGH", 2), sev("LOW", 1)),
                new ArrayList<>(), new ArrayList<>(), "DAY");
        tail.put("defectPivot", listOf(pivotRow("划痕", 2), pivotRow("气泡", 1)));

        Map<String, Object> m = builder.merge(hist, tail, true);
        List<Map<String, Object>> pivot = list(m.get("defectPivot"));
        assertEquals(2, pivot.size());
        assertEquals("划痕", pivot.get(0).get("defectName"));
        assertEquals(52L, num(pivot.get(0).get("defectCount")));
        assertEquals("气泡", pivot.get(1).get("defectName"));
        assertEquals(1L, num(pivot.get(1).get("defectCount")));
        // 排行仍保持维度键
        assertEquals("产线A", list(m.get("defectRanking")).get(0).get("defectName"));
    }

    @Test
    @DisplayName("merge(a, null) 原样返回 a；merge(null, b) 原样返回 b")
    void mergeWithNull() {
        Map<String, Object> a = block(kpi(1, 1, 1, 1, 1), new ArrayList<>(),
                new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
                new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), "DAY");
        assertEquals(a, builder.merge(a, null, true));
        assertEquals(a, builder.merge(null, a, true));
    }

    // ==================== 构造工具 ====================

    private static Map<String, Object> block(Map<String, Object> kpi,
                                             List<Map<String, Object>> trend,
                                             List<Map<String, Object>> ranking,
                                             List<Map<String, Object>> station,
                                             List<Map<String, Object>> camera,
                                             List<Map<String, Object>> sev,
                                             List<Map<String, Object>> heat,
                                             List<Map<String, Object>> shift,
                                             String granularity) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kpi", kpi);
        m.put("trend", trend);
        m.put("defectRanking", ranking);
        m.put("stationRanking", station);
        m.put("cameraRanking", camera);
        m.put("severityDistribution", sev);
        m.put("hourlyHeatmap", heat);
        m.put("shiftCompare", shift);
        m.put("defectPivot", pivotOf(ranking));
        m.put("shiftNames", new HashMap<>());
        m.put("ignoredFilters", new ArrayList<>());
        m.put("trendGranularity", granularity);
        return m;
    }

    /** 便捷重载：测试里按「kpi, trend, ranking..., station, camera, sev, heat, shift, granularity」拼装太啰嗦，改用直接 put 方式 */
    @SafeVarargs
    private static List<Map<String, Object>> listOf(Map<String, Object>... rows) {
        return new ArrayList<>(Arrays.asList(rows));
    }

    /** 透视行：按缺陷类型（与排行无关）。 */
    private static Map<String, Object> pivotRow(String type, long count) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("productId", 0L);
        r.put("defectTypeId", 0L);
        r.put("defectCode", type);
        r.put("defectName", type);
        r.put("defectCount", count);
        return r;
    }

    /** 无 dim 场景：排名键即缺陷类型，透视与排名同源。 */
    private static List<Map<String, Object>> pivotOf(List<Map<String, Object>> ranking) {
        Map<String, Long> sums = new LinkedHashMap<>();
        for (Map<String, Object> r : ranking) {
            String name = String.valueOf(r.get("defectName"));
            sums.merge(name, num(r.get("defectCount")), Long::sum);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Long> e : sums.entrySet()) {
            out.add(pivotRow(e.getKey(), e.getValue()));
        }
        out.sort((x, y) -> Long.compare(num(y.get("defectCount")), num(x.get("defectCount"))));
        return out;
    }

    private static Map<String, Object> kpi(long total, long defect, long high, long camCount, long wsCount) {
        Map<String, Object> k = new LinkedHashMap<>();
        k.put("totalCount", total);
        k.put("defectCount", defect);
        k.put("okCount", 0L);
        k.put("ngCount", total);
        k.put("highCount", high);
        k.put("mediumCount", 0L);
        k.put("lowCount", 0L);
        k.put("cameraCount", camCount);
        k.put("workstationCount", wsCount);
        k.put("yieldRate", null);
        k.put("ngRate", null);
        k.put("yieldRateAvailable", false);
        k.put("prevWindowCount", null);
        k.put("dayOverDayRate", null);
        k.put("dayOverDayLabel", null);
        return k;
    }

    private static Map<String, Object> row(String bucket, String series, long total, long defect) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("timeBucket", bucket);
        if (series != null) r.put("seriesKey", series);
        r.put("totalCount", total);
        r.put("okCount", 0L);
        r.put("ngCount", total);
        r.put("defectCount", defect);
        r.put("yieldRate", null);
        return r;
    }

    @SafeVarargs
    private static List<Map<String, Object>> trend(Map<String, Object>... rows) {
        return new ArrayList<>(Arrays.asList(rows));
    }

    private static Map<String, Object> ranking(String name, String severity, long count) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("defectName", name);
        r.put("defectCode", name);
        r.put("defectTypeId", 0L);
        r.put("severity", severity);
        r.put("defectCount", count);
        return r;
    }

    private static Map<String, Object> stationRankRow(Long id, String name, long total, long defect) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("workstationId", id);
        r.put("workstationName", name);
        r.put("totalCount", total);
        r.put("okCount", 0L);
        r.put("ngCount", total);
        r.put("defectCount", defect);
        r.put("yieldRate", 0L);
        return r;
    }

    private static Map<String, Object> cameraRankRow(Long id, String name, String code, long total, long defect) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("cameraId", id);
        r.put("cameraName", name);
        r.put("cameraCode", code);
        r.put("totalCount", total);
        r.put("okCount", 0L);
        r.put("ngCount", total);
        r.put("defectCount", defect);
        r.put("yieldRate", 0L);
        return r;
    }

    private static Map<String, Object> sev(String severity, long count) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("severity", severity);
        r.put("defectCount", count);
        return r;
    }

    private static Map<String, Object> heat(int hour, String type, long count) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("hourOfDay", hour);
        r.put("defectType", type);
        r.put("defectCount", count);
        return r;
    }

    private static Map<String, Object> shiftCmp(String type, long day, long night, long total) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("defectType", type);
        r.put("dayCount", day);
        r.put("nightCount", night);
        r.put("totalCount", total);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object v) {
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object v) {
        return (List<Map<String, Object>>) v;
    }

    private static long num(Object v) {
        return v == null ? 0L : ((Number) v).longValue();
    }
}
