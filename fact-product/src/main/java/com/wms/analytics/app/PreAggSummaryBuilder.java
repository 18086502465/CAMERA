package com.wms.analytics.app;

import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository.CameraDimRow;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository.LineDimRow;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository.StationDimRow;
import com.wms.analytics.infra.repository.PreAggSummaryRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * line-summary 层 2：长窗口走预聚合（2026-12-22 新增，方案见
 * {@code docs/archive/line-summary与容量优化方案-重新设计-2026-12-21.md} §4 层 2）。
 *
 * <p><b>做什么</b>：把「历史整自然日」这一段的数据源从明细表
 * {@code defect_image_file ⋈ defect_image_box} 换成预聚合表
 * {@code agg_stats_quality_30m}（图片数 / 缺陷数）+ {@code agg_stats_defect_30m}（缺陷框级：
 * 类型 / 严重度），内存聚合出与 {@link DefectImageSummaryFastAggregator} 同结构的响应块。
 * 当天 / 边界零碎时段仍由明细路径算，两者用 {@link #merge} 相加合并
 * （所有数据块都是可加量；相机数/工位数在合并后按排行去重重算）。
 *
 * <p><b>口径对齐（与明细路径逐块一致）</b>：
 * <ul>
 *   <li>KPI：{@code totalCount=Σimage_count}、{@code defectCount=Σdefect_count}、
 *       {@code high/medium/low} 取缺陷表按 severity 汇总的框数；良率恒不可用；</li>
 *   <li>趋势：无维 / line / camera / workstation 维取质量表（图片口径）；桶按 30m 桶起点归到
 *       小时或自然日（30m 桶与整点/零点对齐，归桶与按 capture_time 归桶等价）；</li>
 *   <li>缺陷排行 / 严重度 / 透视 / 热力图 / 班次对比：缺陷表按框口径汇总；
 *       排行随 dim 变化（无 dim 按类型，有 dim 按维度），透视始终按原始缺陷类型聚合；</li>
 *   <li>相机 / 工位排行：质量表按相机 / 工位汇总，排序 tie-break 与明细路径一致；</li>
 *   <li>筛选：工厂 / 产线 / 工位 / 相机筛选都在内存按 {@code dim_camera} 维表判定
 *       （与明细路径 camOk 谓词同语义，含「维表缺失行且筛选生效时排除」）。</li>
 * </ul>
 *
 * <p><b>不支持的场景（调用方回退明细路径）</b>：班次筛（按 TIME 窗口）、缺陷类型/严重度筛、
 * dim=defectType/severity/shift、窗口起点非零点或终点恰为零点、预聚合日表未覆盖整段历史日、
 * 班次边界不在 30 分钟刻度上（否则 30m 桶跨边界无法判定白/夜班）。
 * 另：环比 {@code prevWindowCount} 在 tier-2 下不做（需再扫一段等长的明细或预聚合窗口），
 * 置 {@code null}（前端显示「—」）。
 */
@Component
public class PreAggSummaryBuilder {

    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final PreAggSummaryRepository preAggRepository;
    private final LineAnalyticsQueryRepository queryRepository;

    public PreAggSummaryBuilder(PreAggSummaryRepository preAggRepository,
                                LineAnalyticsQueryRepository queryRepository) {
        this.preAggRepository = preAggRepository;
        this.queryRepository = queryRepository;
    }

    /** 预聚合日表是否完整覆盖 [firstDay, lastDay] 的每一个自然日。 */
    public boolean covers(LocalDate firstDay, LocalDate lastDay) {
        if (firstDay == null || lastDay == null || lastDay.isBefore(firstDay)) {
            return true;
        }
        long days = ChronoUnit.DAYS.between(firstDay, lastDay) + 1;
        return preAggRepository.countQualityDays(firstDay, lastDay) >= days;
    }

    /** 30m 质量表是否完整覆盖 [firstDay, lastDay]（日历预聚合只读 30m 表，单独核覆盖）。 */
    public boolean coversQuality30m(LocalDate firstDay, LocalDate lastDay) {
        if (firstDay == null || lastDay == null || lastDay.isBefore(firstDay)) {
            return true;
        }
        long days = ChronoUnit.DAYS.between(firstDay, lastDay) + 1;
        return preAggRepository.countQuality30mDays(firstDay, lastDay) >= days;
    }

    /**
     * 用预聚合表构建 [start, to)（start 须为某日 00:00、to 为某日 00:00）的统计块。
     * 过滤器与 {@link DefectImageSummaryFastAggregator#build} 同名同义。
     */
    public Map<String, Object> build(LocalDateTime start, LocalDateTime to,
                                     Long factoryId, Long lineId, List<Long> lineIds,
                                     Long workstationId, List<Long> workstationIds,
                                     Long cameraId, String dimToken, boolean dayBucket,
                                     LocalTime dayS, LocalTime dayE,
                                     Map<String, Object> shiftWindows,
                                     List<String> ignoredFilters, String ignoredFilterMessage) {

        List<Map<String, Object>> qualityRows = preAggRepository.fetchQuality30m(start, to);
        List<Map<String, Object>> defectRows = preAggRepository.fetchDefect30m(start, to);
        Map<String, CameraDimRow> cams = queryRepository.fetchCameraDims();
        Map<Long, CameraDimRow> camById = new LinkedHashMap<>();
        for (CameraDimRow c : cams.values()) {
            if (c.cameraId != null) {
                camById.putIfAbsent(c.cameraId, c);
            }
        }
        Map<Long, String> allCodes = preAggRepository.fetchCameraCodes();
        Map<Long, StationDimRow> stations = queryRepository.fetchStationDims();
        Map<Long, LineDimRow> lines = queryRepository.fetchLineDims();

        Set<Long> lineIdSet = idUnion(lineId, lineIds);
        Set<Long> wsIdSet = idUnion(workstationId, workstationIds);
        boolean camFilterActive = factoryId != null || !lineIdSet.isEmpty() || !wsIdSet.isEmpty() || cameraId != null;

        // 统计累加器
        long imageTotal = 0;
        long defectTotal = 0;
        long highCount = 0;
        long mediumCount = 0;
        long lowCount = 0;
        Set<Long> camIds = new LinkedHashSet<>();
        Set<Long> wsIds = new LinkedHashSet<>();
        Map<String, long[]> trendAgg = new LinkedHashMap<>();
        Map<String, String[]> trendKeys = new LinkedHashMap<>();
        Map<String, long[]> stationAgg = new LinkedHashMap<>();
        Map<String, StationDimRow> stationRef = new LinkedHashMap<>();
        Map<String, long[]> cameraAgg = new LinkedHashMap<>();
        Map<String, Object[]> cameraRef = new LinkedHashMap<>();

        for (Map<String, Object> row : qualityRows) {
            LocalDateTime bucket = (LocalDateTime) row.get("timeBucket");
            if (bucket == null) {
                continue;
            }
            Long cid = (Long) row.get("cameraId");
            CameraDimRow cam = cid == null ? null : camById.get(cid);
            if (!camOk(cam, camFilterActive, factoryId, lineIdSet, wsIdSet, cameraId)) {
                continue;
            }
            long imgCount = toLong(row.get("imageCount"));
            long defCount = toLong(row.get("defectCount"));
            if (imgCount <= 0) {
                continue;
            }
            imageTotal += imgCount;
            defectTotal += defCount;
            if (cam != null) {
                if (cam.cameraId != null) camIds.add(cam.cameraId);
                if (cam.workstationId != null) wsIds.add(cam.workstationId);
            }
            // 趋势
            String bucketStr = dayBucket ? DAY_FMT.format(bucket)
                    : String.format("%04d-%02d-%02d %02d:00:00",
                            bucket.getYear(), bucket.getMonthValue(), bucket.getDayOfMonth(), bucket.getHour());
            String sk = dimToken == null ? "" : dimSeriesKey(dimToken, cam, cid, allCodes, stations, lines);
            accumulate(trendAgg, trendKeys, bucketStr + "\u0001" + sk, bucketStr, sk, imgCount, defCount);
            // 工位排行
            Long wid = cam == null ? null : cam.workstationId;
            String wkey = wid == null ? "null" : String.valueOf(wid);
            long[] wa = stationAgg.get(wkey);
            if (wa == null) {
                stationAgg.put(wkey, new long[]{imgCount, defCount});
                stationRef.put(wkey, wid == null ? null : stations.get(wid));
            } else {
                wa[0] += imgCount;
                wa[1] += defCount;
            }
            // 相机排行
            String ckey = (cam == null ? "null" : String.valueOf(cam.cameraId)) + "\u0001"
                    + (cam == null ? "null" : String.valueOf(cam.cameraName)) + "\u0001"
                    + (cam == null ? "null" : String.valueOf(cam.cameraCode));
            long[] ca = cameraAgg.get(ckey);
            if (ca == null) {
                cameraAgg.put(ckey, new long[]{imgCount, defCount});
                cameraRef.put(ckey, cam == null
                        ? new Object[]{null, null, null}
                        : new Object[]{cam.cameraId, cam.cameraName, cam.cameraCode});
            } else {
                ca[0] += imgCount;
                ca[1] += defCount;
            }
        }

        Map<String, long[]> rankingAgg = new LinkedHashMap<>();
        Map<String, Object[]> rankingRef = new LinkedHashMap<>();
        // 缺陷透视：始终按「原始缺陷类型」聚合，与 dim 无关（与明细聚合器 buildPivot 一致）。
        // 2026-12-22 实测修正：原实现用 ranking 生成透视，dim != null 时 ranking 的键是
        // 产线/相机/工位名，透视块就变成了「按维度」而不是「按缺陷类型」。
        Map<String, long[]> pivotAgg = new LinkedHashMap<>();
        Map<String, long[]> sevAgg = new LinkedHashMap<>();
        Map<String, long[]> heatAgg = new LinkedHashMap<>();
        Map<String, Object[]> heatRef = new LinkedHashMap<>();
        Map<String, long[]> shiftAgg = new LinkedHashMap<>();

        for (Map<String, Object> row : defectRows) {
            LocalDateTime bucket = (LocalDateTime) row.get("timeBucket");
            Long cid = (Long) row.get("cameraId");
            CameraDimRow cam = cid == null ? null : camById.get(cid);
            if (!camOk(cam, camFilterActive, factoryId, lineIdSet, wsIdSet, cameraId)) {
                continue;
            }
            String type = (String) row.get("defectType");
            String sev = (String) row.get("severity");
            long cnt = toLong(row.get("defectCount"));
            if (cnt <= 0) {
                continue;
            }
            long[] pv = pivotAgg.get(type);
            if (pv == null) pivotAgg.put(type, new long[]{cnt});
            else pv[0] += cnt;
            if (eqCi(sev, "HIGH")) {
                highCount += cnt;
            } else if (eqCi(sev, "MEDIUM")) {
                mediumCount += cnt;
            } else if (eqCi(sev, "LOW")) {
                lowCount += cnt;
            }
            String sevUp = sev == null ? "UNKNOWN" : sev.toUpperCase(Locale.ROOT);
            long[] sv = sevAgg.get(sevUp);
            if (sv == null) sevAgg.put(sevUp, new long[]{cnt});
            else sv[0] += cnt;
            // 缺陷类型排行：无 dim → (type, severity)；有 dim → (dim名, null)
            String name;
            String sevOut;
            if (dimToken == null) {
                name = type;
                sevOut = sev;
            } else {
                name = dimSeriesKey(dimToken, cam, cid, allCodes, stations, lines);
                sevOut = null;
            }
            String rkey = String.valueOf(name) + "\u0001" + String.valueOf(sevOut);
            long[] rv = rankingAgg.get(rkey);
            if (rv == null) {
                rankingAgg.put(rkey, new long[]{cnt});
                rankingRef.put(rkey, new Object[]{name, sevOut});
            } else {
                rv[0] += cnt;
            }
            // 热力图（按小时）
            if (bucket != null) {
                int hour = bucket.getHour();
                String hkey = hour + "\u0001" + String.valueOf(type);
                long[] hv = heatAgg.get(hkey);
                if (hv == null) {
                    heatAgg.put(hkey, new long[]{cnt});
                    heatRef.put(hkey, new Object[]{hour, type});
                } else {
                    hv[0] += cnt;
                }
                // 班次对比（白/夜班按 30m 桶起点判定，调用方已保证班次边界在 30m 刻度上）
                boolean isDay = inWindow(bucket.toLocalTime(), dayS, dayE);
                String tkey = String.valueOf(type);
                long[] shv = shiftAgg.get(tkey);
                if (shv == null) {
                    shiftAgg.put(tkey, new long[]{isDay ? cnt : 0L, isDay ? 0L : cnt, cnt});
                } else {
                    if (isDay) shv[0] += cnt;
                    else shv[1] += cnt;
                    shv[2] += cnt;
                }
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ignoredFilters", ignoredFilters);
        if (ignoredFilterMessage != null) {
            data.put("ignoredFilterMessage", ignoredFilterMessage);
        }

        // ---- KPI ----
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("totalCount", imageTotal);
        kpi.put("defectCount", defectTotal);
        kpi.put("okCount", 0L);
        kpi.put("ngCount", imageTotal);
        kpi.put("highCount", highCount);
        kpi.put("mediumCount", mediumCount);
        kpi.put("lowCount", lowCount);
        kpi.put("cameraCount", (long) camIds.size());
        kpi.put("workstationCount", (long) wsIds.size());
        kpi.put("yieldRate", null);
        kpi.put("ngRate", null);
        kpi.put("yieldRateAvailable", false);
        kpi.put("prevWindowCount", null);
        kpi.put("dayOverDayRate", null);
        kpi.put("dayOverDayLabel", null);
        data.put("kpi", kpi);

        // ---- 趋势 ----
        data.put("trendGranularity", dayBucket ? "DAY" : "HOUR");
        List<Map<String, Object>> trend = new ArrayList<>();
        for (Map.Entry<String, long[]> e : trendAgg.entrySet()) {
            String[] ks = trendKeys.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("timeBucket", ks[0]);
            if (dimToken != null) row.put("seriesKey", ks[1]);
            row.put("totalCount", e.getValue()[0]);
            row.put("okCount", 0L);
            row.put("ngCount", e.getValue()[0]);
            row.put("defectCount", e.getValue()[1]);
            row.put("yieldRate", null);
            trend.add(row);
        }
        sortTrend(trend);
        data.put("trend", trend);

        // ---- 日历：恒空，由调用方（Service）走独立 SQL 注入 ----
        data.put("dailyCalendar", new ArrayList<Map<String, Object>>());

        // ---- 缺陷类型排行 ----
        List<Map<String, Object>> ranking = new ArrayList<>();
        for (Map.Entry<String, long[]> e : rankingAgg.entrySet()) {
            Object[] ref = rankingRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("defectName", ref[0]);
            row.put("defectCode", ref[0]);
            row.put("defectTypeId", 0L);
            row.put("severity", ref[1]);
            row.put("defectCount", e.getValue()[0]);
            ranking.add(row);
        }
        sortDefectRanking(ranking);
        data.put("defectRanking", ranking);

        // ---- 工位排行 ----
        List<Map<String, Object>> stationRanking = new ArrayList<>();
        for (Map.Entry<String, long[]> e : stationAgg.entrySet()) {
            StationDimRow w = stationRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("workstationId", w == null ? null : w.workstationId);
            row.put("workstationName", w == null ? null : w.stationName);
            row.put("totalCount", e.getValue()[0]);
            row.put("okCount", 0L);
            row.put("ngCount", e.getValue()[0]);
            row.put("defectCount", e.getValue()[1]);
            row.put("yieldRate", 0L);
            stationRanking.add(row);
        }
        sortRanking(stationRanking);
        data.put("stationRanking", stationRanking);

        // ---- 相机排行 ----
        List<Map<String, Object>> cameraRanking = new ArrayList<>();
        for (Map.Entry<String, long[]> e : cameraAgg.entrySet()) {
            Object[] ref = cameraRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("cameraId", ref[0]);
            row.put("cameraName", ref[1]);
            row.put("cameraCode", ref[2]);
            row.put("totalCount", e.getValue()[0]);
            row.put("okCount", 0L);
            row.put("ngCount", e.getValue()[0]);
            row.put("defectCount", e.getValue()[1]);
            row.put("yieldRate", 0L);
            cameraRanking.add(row);
        }
        sortRanking(cameraRanking);
        data.put("cameraRanking", cameraRanking);

        // ---- 缺陷透视（按原始缺陷类型聚合，TOP30）----
        data.put("defectPivot", pivotFromTypes(pivotAgg));

        // ---- 严重度分布 ----
        List<Map<String, Object>> sevDist = new ArrayList<>();
        for (Map.Entry<String, long[]> e : sevAgg.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("severity", e.getKey());
            row.put("defectCount", e.getValue()[0]);
            sevDist.add(row);
        }
        sortByDefectCount(sevDist);
        data.put("severityDistribution", sevDist);

        // ---- 热力图 ----
        List<Map<String, Object>> heat = new ArrayList<>();
        for (Map.Entry<String, long[]> e : heatAgg.entrySet()) {
            Object[] ref = heatRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("hourOfDay", ref[0]);
            row.put("defectType", ref[1]);
            row.put("defectCount", e.getValue()[0]);
            heat.add(row);
        }
        sortHeatmap(heat);
        long heatCombos = heat.size();
        data.put("hourlyHeatmap", heat);
        data.put("hourlyHeatmapTotalCombos", heatCombos);
        data.put("hourlyHeatmapTruncated", Boolean.FALSE);
        data.put("hourlyHeatmapTruncatedCount", 0L);

        // ---- 班次对比 ----
        List<Map<String, Object>> shiftCmp = new ArrayList<>();
        for (Map.Entry<String, long[]> e : shiftAgg.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("defectType", e.getKey());
            row.put("dayCount", e.getValue()[0]);
            row.put("nightCount", e.getValue()[1]);
            row.put("totalCount", e.getValue()[2]);
            shiftCmp.add(row);
        }
        sortShiftCompare(shiftCmp);
        long shiftTypes = shiftCmp.size();
        data.put("shiftCompare", shiftCmp);
        data.put("shiftCompareTotalTypes", shiftTypes);
        data.put("shiftCompareTruncated", Boolean.FALSE);
        data.put("shiftCompareTruncatedCount", 0L);
        data.put("shiftNames", shiftWindows);
        return data;
    }

    // ==================== 合并（历史预聚合段 + 当日明细段）====================

    /**
     * 合并两段同结构统计块（可为 null）。除 KPI 的相机数/工位数按合并后排行去重重算外，
     * 其余全部按可加量相加；缺陷透视与排序在合并后重算。
     *
     * @param dayBucket 趋势是否为日粒度（true 时把明细段的小时桶截成日期后合并）
     */
    public Map<String, Object> merge(Map<String, Object> a, Map<String, Object> b, boolean dayBucket) {
        if (a == null) return b;
        if (b == null) return a;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ignoredFilters", a.get("ignoredFilters"));
        if (a.get("ignoredFilterMessage") != null) {
            out.put("ignoredFilterMessage", a.get("ignoredFilterMessage"));
        } else if (b.get("ignoredFilterMessage") != null) {
            out.put("ignoredFilterMessage", b.get("ignoredFilterMessage"));
        }
        out.put("trendGranularity", dayBucket ? "DAY" : "HOUR");

        // 趋势
        Map<String, long[]> trendSum = new LinkedHashMap<>();
        Map<String, String[]> trendKeys = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("trend"), b.get("trend")}) {
            for (Map<String, Object> r : listMap(src)) {
                String bucket = String.valueOf(r.get("timeBucket"));
                if (dayBucket && bucket.length() > 10) {
                    bucket = bucket.substring(0, 10);
                }
                String sk = r.containsKey("seriesKey") ? String.valueOf(r.get("seriesKey")) : null;
                String key = bucket + "\u0001" + (sk == null ? "" : sk);
                long[] v = trendSum.get(key);
                long total = toLong(r.get("totalCount"));
                long def = toLong(r.get("defectCount"));
                if (v == null) {
                    trendSum.put(key, new long[]{total, def});
                    trendKeys.put(key, new String[]{bucket, sk});
                } else {
                    v[0] += total;
                    v[1] += def;
                }
            }
        }
        List<Map<String, Object>> trend = new ArrayList<>();
        for (Map.Entry<String, long[]> e : trendSum.entrySet()) {
            String[] ks = trendKeys.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("timeBucket", ks[0]);
            if (ks[1] != null) row.put("seriesKey", ks[1]);
            row.put("totalCount", e.getValue()[0]);
            row.put("okCount", 0L);
            row.put("ngCount", e.getValue()[0]);
            row.put("defectCount", e.getValue()[1]);
            row.put("yieldRate", null);
            trend.add(row);
        }
        sortTrend(trend);

        // 缺陷排行
        Map<String, long[]> rankSum = new LinkedHashMap<>();
        Map<String, Object[]> rankRef = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("defectRanking"), b.get("defectRanking")}) {
            for (Map<String, Object> r : listMap(src)) {
                Object name = r.get("defectName");
                Object sev = r.get("severity");
                String key = String.valueOf(name) + "\u0001" + String.valueOf(sev);
                long[] v = rankSum.get(key);
                long cnt = toLong(r.get("defectCount"));
                if (v == null) {
                    rankSum.put(key, new long[]{cnt});
                    rankRef.put(key, new Object[]{name, sev});
                } else {
                    v[0] += cnt;
                }
            }
        }
        List<Map<String, Object>> ranking = new ArrayList<>();
        for (Map.Entry<String, long[]> e : rankSum.entrySet()) {
            Object[] ref = rankRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("defectName", ref[0]);
            row.put("defectCode", ref[0]);
            row.put("defectTypeId", 0L);
            row.put("severity", ref[1]);
            row.put("defectCount", e.getValue()[0]);
            ranking.add(row);
        }
        sortDefectRanking(ranking);

        // 工位排行
        Map<String, long[]> stationSum = new LinkedHashMap<>();
        Map<String, Object[]> stationRef = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("stationRanking"), b.get("stationRanking")}) {
            for (Map<String, Object> r : listMap(src)) {
                Object wid = r.get("workstationId");
                String key = String.valueOf(wid);
                long[] v = stationSum.get(key);
                long total = toLong(r.get("totalCount"));
                long def = toLong(r.get("defectCount"));
                if (v == null) {
                    stationSum.put(key, new long[]{total, def});
                    stationRef.put(key, new Object[]{wid, r.get("workstationName")});
                } else {
                    v[0] += total;
                    v[1] += def;
                }
            }
        }
        List<Map<String, Object>> stationRanking = new ArrayList<>();
        Set<Long> wsIds = new LinkedHashSet<>();
        for (Map.Entry<String, long[]> e : stationSum.entrySet()) {
            Object[] ref = stationRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("workstationId", ref[0]);
            row.put("workstationName", ref[1]);
            row.put("totalCount", e.getValue()[0]);
            row.put("okCount", 0L);
            row.put("ngCount", e.getValue()[0]);
            row.put("defectCount", e.getValue()[1]);
            row.put("yieldRate", 0L);
            stationRanking.add(row);
            if (ref[0] instanceof Number) wsIds.add(((Number) ref[0]).longValue());
        }
        sortRanking(stationRanking);

        // 相机排行
        Map<String, long[]> cameraSum = new LinkedHashMap<>();
        Map<String, Object[]> cameraRef = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("cameraRanking"), b.get("cameraRanking")}) {
            for (Map<String, Object> r : listMap(src)) {
                Object cid = r.get("cameraId");
                Object cname = r.get("cameraName");
                Object ccode = r.get("cameraCode");
                String key = cid + "\u0001" + cname + "\u0001" + ccode;
                long[] v = cameraSum.get(key);
                long total = toLong(r.get("totalCount"));
                long def = toLong(r.get("defectCount"));
                if (v == null) {
                    cameraSum.put(key, new long[]{total, def});
                    cameraRef.put(key, new Object[]{cid, cname, ccode});
                } else {
                    v[0] += total;
                    v[1] += def;
                }
            }
        }
        List<Map<String, Object>> cameraRanking = new ArrayList<>();
        Set<Long> camIds = new LinkedHashSet<>();
        for (Map.Entry<String, long[]> e : cameraSum.entrySet()) {
            Object[] ref = cameraRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("cameraId", ref[0]);
            row.put("cameraName", ref[1]);
            row.put("cameraCode", ref[2]);
            row.put("totalCount", e.getValue()[0]);
            row.put("okCount", 0L);
            row.put("ngCount", e.getValue()[0]);
            row.put("defectCount", e.getValue()[1]);
            row.put("yieldRate", 0L);
            cameraRanking.add(row);
            if (ref[0] instanceof Number) camIds.add(((Number) ref[0]).longValue());
        }
        sortRanking(cameraRanking);

        // 严重度分布
        Map<String, long[]> sevSum = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("severityDistribution"), b.get("severityDistribution")}) {
            for (Map<String, Object> r : listMap(src)) {
                String key = String.valueOf(r.get("severity"));
                long[] v = sevSum.get(key);
                long cnt = toLong(r.get("defectCount"));
                if (v == null) sevSum.put(key, new long[]{cnt});
                else v[0] += cnt;
            }
        }
        List<Map<String, Object>> sevDist = new ArrayList<>();
        for (Map.Entry<String, long[]> e : sevSum.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("severity", e.getKey());
            row.put("defectCount", e.getValue()[0]);
            sevDist.add(row);
        }
        sortByDefectCount(sevDist);

        // 热力图
        Map<String, long[]> heatSum = new LinkedHashMap<>();
        Map<String, Object[]> heatRef = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("hourlyHeatmap"), b.get("hourlyHeatmap")}) {
            for (Map<String, Object> r : listMap(src)) {
                int hour = (int) toLong(r.get("hourOfDay"));
                Object type = r.get("defectType");
                String key = hour + "\u0001" + String.valueOf(type);
                long[] v = heatSum.get(key);
                long cnt = toLong(r.get("defectCount"));
                if (v == null) {
                    heatSum.put(key, new long[]{cnt});
                    heatRef.put(key, new Object[]{hour, type});
                } else {
                    v[0] += cnt;
                }
            }
        }
        List<Map<String, Object>> heat = new ArrayList<>();
        for (Map.Entry<String, long[]> e : heatSum.entrySet()) {
            Object[] ref = heatRef.get(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("hourOfDay", ref[0]);
            row.put("defectType", ref[1]);
            row.put("defectCount", e.getValue()[0]);
            heat.add(row);
        }
        sortHeatmap(heat);
        long heatCombos = heat.size();

        // 班次对比
        Map<String, long[]> shiftSum = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("shiftCompare"), b.get("shiftCompare")}) {
            for (Map<String, Object> r : listMap(src)) {
                String key = String.valueOf(r.get("defectType"));
                long[] v = shiftSum.get(key);
                long day = toLong(r.get("dayCount"));
                long night = toLong(r.get("nightCount"));
                long total = toLong(r.get("totalCount"));
                if (v == null) shiftSum.put(key, new long[]{day, night, total});
                else {
                    v[0] += day;
                    v[1] += night;
                    v[2] += total;
                }
            }
        }
        List<Map<String, Object>> shiftCmp = new ArrayList<>();
        for (Map.Entry<String, long[]> e : shiftSum.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("defectType", e.getKey());
            row.put("dayCount", e.getValue()[0]);
            row.put("nightCount", e.getValue()[1]);
            row.put("totalCount", e.getValue()[2]);
            shiftCmp.add(row);
        }
        sortShiftCompare(shiftCmp);
        long shiftTypes = shiftCmp.size();

        // 缺陷透视：按缺陷类型合并（每段各自 TOP30 的并集再取 TOP30 与全量合并等价）
        Map<String, long[]> pivotSum = new LinkedHashMap<>();
        for (Object src : new Object[]{a.get("defectPivot"), b.get("defectPivot")}) {
            for (Map<String, Object> r : listMap(src)) {
                String name = String.valueOf(r.get("defectName"));
                long[] v = pivotSum.get(name);
                long cnt = toLong(r.get("defectCount"));
                if (v == null) pivotSum.put(name, new long[]{cnt});
                else v[0] += cnt;
            }
        }
        // KPI
        Map<String, Object> ka = mapOf(a.get("kpi"));
        Map<String, Object> kb = mapOf(b.get("kpi"));
        long total = toLong(ka.get("totalCount")) + toLong(kb.get("totalCount"));
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("totalCount", total);
        kpi.put("defectCount", toLong(ka.get("defectCount")) + toLong(kb.get("defectCount")));
        kpi.put("okCount", 0L);
        kpi.put("ngCount", total);
        kpi.put("highCount", toLong(ka.get("highCount")) + toLong(kb.get("highCount")));
        kpi.put("mediumCount", toLong(ka.get("mediumCount")) + toLong(kb.get("mediumCount")));
        kpi.put("lowCount", toLong(ka.get("lowCount")) + toLong(kb.get("lowCount")));
        kpi.put("cameraCount", (long) camIds.size());
        kpi.put("workstationCount", (long) wsIds.size());
        kpi.put("yieldRate", null);
        kpi.put("ngRate", null);
        kpi.put("yieldRateAvailable", false);
        kpi.put("prevWindowCount", null);
        kpi.put("dayOverDayRate", null);
        kpi.put("dayOverDayLabel", null);

        // 按聚合器输出键序组装
        out.put("kpi", kpi);
        out.put("trend", trend);
        out.put("dailyCalendar", new ArrayList<Map<String, Object>>());
        out.put("defectRanking", ranking);
        out.put("stationRanking", stationRanking);
        out.put("cameraRanking", cameraRanking);
        out.put("defectPivot", pivotFromTypes(pivotSum));
        out.put("severityDistribution", sevDist);
        out.put("hourlyHeatmap", heat);
        out.put("hourlyHeatmapTotalCombos", heatCombos);
        out.put("hourlyHeatmapTruncated", Boolean.FALSE);
        out.put("hourlyHeatmapTruncatedCount", 0L);
        out.put("shiftCompare", shiftCmp);
        out.put("shiftCompareTotalTypes", shiftTypes);
        out.put("shiftCompareTruncated", Boolean.FALSE);
        out.put("shiftCompareTruncatedCount", 0L);
        out.put("shiftNames", a.get("shiftNames") != null ? a.get("shiftNames") : b.get("shiftNames"));
        return out;
    }

    // ==================== 排序 / 工具 ====================

    /**
     * 透视块：按缺陷类型聚合（与明细聚合器 buildPivot 同结构、同排序）。
     * 不在此截断 TOP30 —— 与明细段合并需要全量类型才能算准计数；
     * TOP30 截断由 {@code LineAnalyticsQueryService} 在最终响应出口统一处理。
     */
    private static List<Map<String, Object>> pivotFromTypes(Map<String, long[]> agg) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : agg.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("productId", 0L);
            row.put("defectTypeId", 0L);
            row.put("defectCode", e.getKey());
            row.put("defectName", e.getKey());
            row.put("defectCount", e.getValue()[0]);
            out.add(row);
        }
        sortByDefectCount(out);
        return out;
    }

    @SuppressWarnings("unused")
    private static List<Map<String, Object>> pivotFromRanking(List<Map<String, Object>> ranking) {
        Map<String, long[]> agg = new LinkedHashMap<>();
        for (Map<String, Object> r : ranking) {
            String name = String.valueOf(r.get("defectName"));
            long cnt = toLong(r.get("defectCount"));
            long[] v = agg.get(name);
            if (v == null) agg.put(name, new long[]{cnt});
            else v[0] += cnt;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : agg.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("productId", 0L);
            row.put("defectTypeId", 0L);
            row.put("defectCode", e.getKey());
            row.put("defectName", e.getKey());
            row.put("defectCount", e.getValue()[0]);
            out.add(row);
        }
        sortByDefectCount(out);
        return out.size() > 30 ? new ArrayList<>(out.subList(0, 30)) : out;
    }

    private static void sortByDefectCount(List<Map<String, Object>> rows) {
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> toLong(r.get("defectCount"))).reversed()
                .thenComparing(r -> String.valueOf(r.containsKey("defectName")
                        ? r.get("defectName") : r.get("defectCode"))));
    }

    private static void sortDefectRanking(List<Map<String, Object>> rows) {
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> toLong(r.get("defectCount"))).reversed()
                .thenComparing(r -> String.valueOf(r.get("defectName")))
                .thenComparing(r -> String.valueOf(r.getOrDefault("severity", ""))));
    }

    private static void sortTrend(List<Map<String, Object>> rows) {
        rows.sort(Comparator.comparing((Map<String, Object> r) -> String.valueOf(r.get("timeBucket")))
                .thenComparing(r -> String.valueOf(r.getOrDefault("seriesKey", ""))));
    }

    private static void sortRanking(List<Map<String, Object>> rows) {
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> toLong(r.get("ngCount"))).reversed()
                .thenComparing(r -> toLong(r.get("totalCount")), Comparator.reverseOrder()));
    }

    private static void sortHeatmap(List<Map<String, Object>> rows) {
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> toLong(r.get("defectCount"))).reversed()
                .thenComparing(r -> (int) toLong(r.get("hourOfDay")))
                .thenComparing(r -> String.valueOf(r.get("defectType"))));
    }

    private static void sortShiftCompare(List<Map<String, Object>> rows) {
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> toLong(r.get("totalCount"))).reversed()
                .thenComparing(r -> String.valueOf(r.get("defectType"))));
    }

    private static boolean camOk(CameraDimRow cam, boolean active, Long factoryId,
                                 Set<Long> lineIdSet, Set<Long> wsIdSet, Long cameraId) {
        if (!active) return true;
        if (cam == null) return false;
        if (factoryId != null && !factoryId.equals(cam.factoryId)) return false;
        if (!lineIdSet.isEmpty() && (cam.lineId == null || !lineIdSet.contains(cam.lineId))) return false;
        if (!wsIdSet.isEmpty() && (cam.workstationId == null || !wsIdSet.contains(cam.workstationId))) return false;
        if (cameraId != null && !cameraId.equals(cam.cameraId)) return false;
        return true;
    }

    /** 维度名与明细聚合器 dimSeriesKey 逐条对齐（仅 line / camera / workstation）。 */
    private static String dimSeriesKey(String dimToken, CameraDimRow c, Long numericCameraId,
                                       Map<Long, String> allCodes,
                                       Map<Long, StationDimRow> stations,
                                       Map<Long, LineDimRow> lines) {
        switch (dimToken) {
            case "camera":
                if (c != null && notBlank(c.cameraCode)) return c.cameraCode;
                if (c != null && notBlank(c.cameraName)) return c.cameraName;
                String code = numericCameraId == null ? null : allCodes.get(numericCameraId);
                return code == null ? String.valueOf(numericCameraId) : code;
            case "workstation": {
                Long wid = c == null ? null : c.workstationId;
                StationDimRow w = wid == null ? null : stations.get(wid);
                if (w != null && notBlank(w.stationName)) return w.stationName;
                return "工位#" + (wid == null ? 0L : wid);
            }
            case "line": {
                Long lid = c == null ? null : c.lineId;
                LineDimRow l = lid == null ? null : lines.get(lid);
                if (l != null && notBlank(l.lineName)) return l.lineName;
                if (l != null && notBlank(l.lineCode)) return l.lineCode;
                return "产线#" + (lid == null ? 0L : lid);
            }
            default:
                return "";
        }
    }

    private static boolean inWindow(LocalTime t, LocalTime s, LocalTime e) {
        return t != null && s != null && e != null && t.compareTo(s) >= 0 && t.compareTo(e) < 0;
    }

    private static boolean eqCi(String a, String b) {
        if (a == null || b == null) return a == null && b == null;
        return a.equalsIgnoreCase(b);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static Set<Long> idUnion(Long single, List<Long> multi) {
        Set<Long> set = new LinkedHashSet<>();
        if (single != null) set.add(single);
        if (multi != null) set.addAll(multi);
        return set;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listMap(Object v) {
        if (v instanceof List) {
            return (List<Map<String, Object>>) v;
        }
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object v) {
        if (v instanceof Map) {
            return (Map<String, Object>) v;
        }
        return new LinkedHashMap<>();
    }

    private static long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number) return ((Number) v).longValue();
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private static void accumulate(Map<String, long[]> agg, Map<String, String[]> keys,
                                   String key, String bucket, String seriesKey,
                                   long images, long defectCount) {
        long[] v = agg.get(key);
        if (v == null) {
            agg.put(key, new long[]{images, defectCount});
            keys.put(key, new String[]{bucket, seriesKey});
        } else {
            v[0] += images;
            v[1] += defectCount;
        }
    }
}
