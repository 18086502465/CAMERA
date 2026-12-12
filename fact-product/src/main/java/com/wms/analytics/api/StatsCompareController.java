package com.wms.analytics.api;

import com.wms.analytics.infra.repository.StatsCompareRepository;
import com.wms.analytics.infra.repository.StatsCompareRepository.Dimension;
import com.wms.analytics.infra.repository.StatsCompareRepository.Granularity;
import com.wms.analytics.infra.repository.StatsCompareRepository.Scope;
import com.wms.shared.common.ResultVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 统计对比查询接口（2026-12-11 新增）。
 *
 * <p><b>为什么用 GET 而不是 POST</b>：{@code SecurityConfig} 里
 * {@code POST /api/v1/analytics/**} 是 ADMIN-only（那是给回补/重算这类重操作留的）。
 * 统计对比是<b>纯只读</b>页面，页签配置里 {@code min_role=0}（所有登录用户可见）——
 * 若用 POST，普通用户点开页签会直接 403，页签就成了「只有管理员能看」的假象。
 * 改用 GET 后走 {@code authenticated()}，与页签的可见性一致。
 *
 * <p><b>口径来源</b>：全部指标读预聚合表 {@code agg_stats_*}；
 * 请求区间越过预聚合水位（02:45 调度只跑到 T-1）的部分，由
 * {@link StatsCompareRepository} 实时查明细补齐，并在响应里标 {@code dataSource}。
 *
 * <p><b>四条纪律</b>：
 * <ol>
 *   <li>对比对象与缺陷类型各最多 8 个 —— 超出后图例无法阅读，硬拒绝而不是静默截断；</li>
 *   <li>桶数超出粒度上限硬拒绝 —— 横轴挤成一团时返回错误比返回一张糊图有用；</li>
 *   <li>NG率一律「ΣNG ÷ Σ检测」加权，绝不对各行 NG率 取算术平均；</li>
 *   <li>聚合表未建（16 号脚本没跑）时明确报错，不返回空数据装正常。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/v1/analytics/stats-compare")
public class StatsCompareController {

    private static final Logger log = LoggerFactory.getLogger(StatsCompareController.class);

    /** 对比对象上限：与原型一致，超出后图例与颜色都无法阅读。 */
    private static final int MAX_OBJECTS = 8;

    /** 缺陷类型上限：同上。 */
    private static final int MAX_TYPES = 8;

    /** 区间跨度上限（天）。防一条查询扫穿所有历史。 */
    private static final int MAX_RANGE_DAYS = 400;

    /** 表格 TOP-N 缺陷类型。 */
    private static final int TOP_N = 3;

    /** 同时可选的统计维度上限：3 条以上曲线 + 双 Y 轴已经很难读，超了硬拒绝。 */
    private static final int MAX_METRICS = 3;

    /**
     * 指标目录（2026-12-11 扩充）：code → {中文名, 单位, 类别}。
     *
     * <p>全部指标都能由同一条聚合 SQL 得到的五元组
     * {@code [detect, ok, ng, defect, image]} 直接算出，<b>没有新增一次查库</b> ——
     * 这是「同时看总数和缺陷数」不牺牲响应时间的前提。
     *
     * <p>类别三档：
     * <ul>
     *   <li>{@code count} 数量类（左轴，整数）；</li>
     *   <li>{@code rate} 比率类（右轴，可能为 null）；</li>
     *   <li>{@code type} 构成类（缺陷类型，按类型分组，只能单选）。</li>
     * </ul>
     */
    private static final Map<String, String[]> METRIC_CATALOG = new LinkedHashMap<>();

    static {
        METRIC_CATALOG.put("DETECT", new String[]{"检测总数", "", "count"});
        METRIC_CATALOG.put("OK", new String[]{"良品数", "", "count"});
        METRIC_CATALOG.put("DEFECT", new String[]{"缺陷数", "", "count"});
        METRIC_CATALOG.put("IMAGE", new String[]{"缺陷图片数", "", "count"});
        METRIC_CATALOG.put("NG_RATE", new String[]{"NG率", "%", "rate"});
        METRIC_CATALOG.put("DEFECT_RATE", new String[]{"缺陷率", "%", "rate"});
        METRIC_CATALOG.put("DEFECT_DENSITY", new String[]{"缺陷密度", "框/图", "rate"});
        METRIC_CATALOG.put("DEFECT_TYPE", new String[]{"缺陷类型", "", "type"});
    }

    private static final DateTimeFormatter FMT_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter FMT_MONTH = DateTimeFormatter.ofPattern("yyyy-MM");

    private final StatsCompareRepository repository;

    @Autowired
    public StatsCompareController(StatsCompareRepository repository) {
        this.repository = repository;
    }

    // ==================== 元数据 ====================

    /**
     * 页面初始化所需的全部选项。
     *
     * @param factoryId  可选，限定工厂
     * @param lineIds    可选，限定产线（逗号分隔）
     * @param stationIds 可选，限定工位（逗号分隔）
     * @param granularity 可选，用于按该粒度统计缺陷类型数量（缺省 DAY）
     * @param start      可选，缺陷类型数量的统计区间起（缺省水位往前 31 天）
     * @param end        可选，统计区间止（缺省水位）
     */
    @GetMapping("/metadata")
    public ResultVO<Map<String, Object>> metadata(
            @RequestParam(required = false) Integer factoryId,
            @RequestParam(required = false) String lineIds,
            @RequestParam(required = false) String stationIds,
            @RequestParam(required = false) String granularity,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end) {

        // ★ 参数校验排在「查表是否就绪」之前：参数写错时报参数错，而不是「表没建」
        Granularity gran = granularity == null ? Granularity.DAY : Granularity.of(granularity);
        if (gran == null) {
            throw new IllegalArgumentException("未知时间粒度：" + granularity);
        }

        if (!repository.rollupTablesReady()) {
            throw new IllegalStateException(
                    "统计聚合表未就绪：请先在服务器执行 sql/deploy/16_stats_rollup.sql 与 17_heartbeat_hour.sql");
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("factories", repository.listFactories());
        data.put("lines", repository.listLines());
        data.put("stations", repository.listStations());
        data.put("cameras", repository.listCameras());
        data.put("shifts", repository.listShifts());

        LocalDate watermark = repository.qualityWatermark();
        LocalDate endDate = parseDate(end, watermark == null ? LocalDate.now() : watermark);
        LocalDate startDate = parseDate(start, endDate.minusDays(30));

        Scope scope = buildScope(factoryId, lineIds, stationIds);
        List<Map<String, Object>> types = repository.listDefectTypesInScope(gran, startDate, endDate, scope);
        data.put("defectTypes", types);

        List<Map<String, Object>> grans = new ArrayList<>();
        for (Granularity g : Granularity.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", g.name());
            item.put("label", g.getLabel());
            item.put("realtimeCapable", g.isRealtimeCapable());
            item.put("maxBuckets", g.maxBuckets());
            grans.add(item);
        }
        data.put("granularities", grans);

        Map<String, Object> watermarkInfo = new LinkedHashMap<>();
        watermarkInfo.put("quality", watermark == null ? null : watermark.format(FMT_DATE));
        LocalDate defectWm = repository.defectWatermark();
        watermarkInfo.put("defect", defectWm == null ? null : defectWm.format(FMT_DATE));
        watermarkInfo.put("earliestHeartbeat", fmt(repository.earliestHeartbeatDate()));
        watermarkInfo.put("earliestImage", fmt(repository.earliestImageDate()));
        data.put("watermark", watermarkInfo);

        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("maxObjects", MAX_OBJECTS);
        limits.put("maxTypes", MAX_TYPES);
        limits.put("maxMetrics", MAX_METRICS);
        data.put("limits", limits);

        // 指标目录由后端下发：前端不再维护一份可能过期的硬编码清单
        List<Map<String, Object>> metricList = new ArrayList<>();
        for (Map.Entry<String, String[]> e : METRIC_CATALOG.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", e.getKey());
            item.put("label", e.getValue()[0]);
            item.put("unit", e.getValue()[1]);
            item.put("kind", e.getValue()[2]);
            metricList.add(item);
        }
        data.put("metrics", metricList);

        List<Map<String, Object>> dimensions = new ArrayList<>();
        for (Dimension d : Dimension.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", d.name());
            item.put("label", d.getLabel());
            dimensions.add(item);
        }
        data.put("dimensions", dimensions);

        return ResultVO.success(data);
    }

    // ==================== 主查询 ====================

    /**
     * 统计对比主查询：一次返回图表系列、多指标表格（两种行视角）与汇总。
     *
     * <p>表格的「行=对象」与「行=时间」两种视角在一次请求里同时返回 ——
     * 前端切换视角不必重新查库，两次请求之间数据也不会变。
     *
     * @param metric      DETECT / DEFECT / DEFECT_TYPE / NG_RATE（旧参数，保留兼容）
     * @param metrics     多指标（逗号分隔，最多 3 个）；给了就忽略 metric
     * @param dimension   LINE / STATION / CAMERA
     * @param objectIds   对比对象 ID（逗号分隔，最多 8 个）
     * @param defectTypes 缺陷类型（逗号分隔，仅 DEFECT_TYPE 用，最多 8 个）
     * @param seriesBy    TYPE / OBJECT（仅 DEFECT_TYPE 用）
     * @param granularity HOUR / SHIFT / DAY / WEEK / MONTH / QUARTER
     * @param start       区间起（yyyy-MM-dd，含）
     * @param end         区间止（yyyy-MM-dd，含）
     */
    @GetMapping("/query")
    public ResultVO<Map<String, Object>> query(
            @RequestParam(required = false) String metric,
            @RequestParam String dimension,
            @RequestParam String objectIds,
            @RequestParam(required = false) String defectTypes,
            @RequestParam(required = false, defaultValue = "TYPE") String seriesBy,
            @RequestParam String granularity,
            @RequestParam String start,
            @RequestParam String end,
            @RequestParam(required = false) Integer factoryId,
            @RequestParam(required = false) String lineIds,
            @RequestParam(required = false) String stationIds,
            @RequestParam(required = false) String metrics) {

        // ★ 参数校验必须排在「查表是否就绪」之前：参数本身写错时，报参数错比报「表没建」有用得多
        Granularity gran = Granularity.of(granularity);
        if (gran == null) {
            throw new IllegalArgumentException("未知时间粒度：" + granularity);
        }
        Dimension dim = Dimension.of(dimension);
        if (dim == null) {
            throw new IllegalArgumentException("未知对比维度：" + dimension);
        }
        List<String> metricCodes = parseMetrics(metrics, metric);
        String metricCode = metricCodes.get(0);

        List<Long> objects = parseLongList(objectIds, "对比对象");
        if (objects.isEmpty()) {
            throw new IllegalArgumentException("至少选择 1 个对比对象");
        }
        if (objects.size() > MAX_OBJECTS) {
            throw new IllegalArgumentException("对比对象最多 " + MAX_OBJECTS + " 个，当前 " + objects.size() + " 个");
        }

        List<String> types = parseStringList(defectTypes);
        if (metricCode.equals("DEFECT_TYPE")) {
            if (types.isEmpty()) {
                throw new IllegalArgumentException("缺陷类型统计至少选择 1 个缺陷类型");
            }
            if (types.size() > MAX_TYPES) {
                throw new IllegalArgumentException("缺陷类型最多 " + MAX_TYPES + " 个，当前 " + types.size() + " 个");
            }
        }

        LocalDate startDate = parseDate(start, null);
        LocalDate endDate = parseDate(end, null);
        if (startDate == null || endDate == null) {
            throw new IllegalArgumentException("起止日期必填，格式 yyyy-MM-dd");
        }
        if (endDate.isBefore(startDate)) {
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        }
        if (startDate.plusDays(MAX_RANGE_DAYS).isBefore(endDate)) {
            throw new IllegalArgumentException("查询区间不得超过 " + MAX_RANGE_DAYS + " 天");
        }

        List<Bucket> buckets = buildBuckets(gran, startDate, endDate);
        if (buckets.isEmpty()) {
            throw new IllegalArgumentException("该区间内没有时间桶");
        }
        if (buckets.size() > gran.maxBuckets()) {
            // 提示必须可执行：只报「超了」用户还得自己猜该选哪个粒度
            String advice = "";
            for (Granularity g = gran.coarser(); g != null; g = g.coarser()) {
                if (buildBuckets(g, startDate, endDate).size() <= g.maxBuckets()) {
                    advice = "，建议改用「" + g.getLabel() + "」粒度";
                    break;
                }
            }
            if (advice.isEmpty()) {
                advice = "，请缩小查询区间";
            }
            throw new IllegalArgumentException("「" + gran.getLabel() + "」粒度最多 " + gran.maxBuckets()
                    + " 个时间桶，当前区间会产生 " + buckets.size() + " 个" + advice);
        }

        if (!repository.rollupTablesReady()) {
            throw new IllegalStateException(
                    "统计聚合表未就绪：请先在服务器执行 sql/deploy/16_stats_rollup.sql 与 17_heartbeat_hour.sql");
        }

        Scope scope = buildScope(factoryId, lineIds, stationIds);

        // ---- 预聚合段 ----
        LocalDate watermark = repository.qualityWatermark();
        LocalDate preaggEnd = endDate;
        if (watermark != null && endDate.isAfter(watermark)) {
            preaggEnd = watermark;
        }
        boolean useRealtime = false;
        String dataSource = "PREAGG";
        List<Map<String, Object>> qualityRows = new ArrayList<>();
        List<Map<String, Object>> defectRows = new ArrayList<>();

        if (preaggEnd.isBefore(startDate)) {
            // 整个区间都在水位之后：预聚合一行都没有
            useRealtime = true;
        } else {
            qualityRows.addAll(repository.queryQuality(gran, dim, startDate, preaggEnd, objects, scope));
            defectRows.addAll(repository.queryDefectTypes(gran, dim, startDate, preaggEnd, objects, null, scope));
        }

        // ---- 实时段：越过水位的部分查明细 ----
        List<String> notes = new ArrayList<>();
        if (useRealtime || preaggEnd.isBefore(endDate)) {
            LocalDate rtFrom = useRealtime ? startDate : preaggEnd.plusDays(1);
            LocalDate rtTo = endDate;
            if (!gran.isRealtimeCapable()) {
                notes.add("「" + gran.getLabel() + "」粒度跨度过大，超出水位 " + fmt(watermark)
                        + " 之后的部分无法由明细实时补齐（明细仅保留 31 天）");
            } else {
                LocalDate hbFrom = repository.earliestHeartbeatDate();
                LocalDate imgFrom = repository.earliestImageDate();
                LocalDate earliest = maxDate(hbFrom, imgFrom);
                if (earliest != null && rtFrom.isBefore(earliest)) {
                    notes.add("明细最早只到 " + fmt(earliest) + "，更早的区间无数据");
                    rtFrom = earliest;
                }
                if (!rtFrom.isAfter(rtTo)) {
                    qualityRows.addAll(repository.queryRealtimeQuality(gran, dim, rtFrom, rtTo, objects, scope));
                    defectRows.addAll(repository.queryRealtimeDefectTypes(gran, dim, rtFrom, rtTo, objects, null, scope));
                    dataSource = useRealtime ? "REALTIME" : "PARTIAL";
                }
            }
        }

        // ---- 组装 ----
        Map<Long, String> names = repository.nameMap(dim);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("granularity", gran.name());
        data.put("dimension", dim.name());
        data.put("metric", metricCode);
        data.put("metrics", metricMeta(metricCodes));
        data.put("dataSource", dataSource);
        data.put("watermark", fmt(watermark));
        data.put("notes", notes);

        List<Map<String, Object>> bucketOut = new ArrayList<>();
        for (Bucket b : buckets) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", b.key);
            item.put("label", b.label);
            bucketOut.add(item);
        }
        data.put("buckets", bucketOut);

        data.put("series", buildSeries(metricCodes, seriesBy, buckets, objects, types,
                names, qualityRows, defectRows));
        data.put("table", buildTable(metricCodes, seriesBy, buckets, objects, types,
                names, qualityRows, defectRows));

        // 汇总：每个指标各算一份，扁平字段留给主指标（第一个），旧前端不受影响
        Map<String, Object> byMetric = new LinkedHashMap<>();
        for (String code : metricCodes) {
            byMetric.put(code, buildSummary(code, buckets, objects, types, seriesBy,
                    qualityRows, defectRows));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> primary = new LinkedHashMap<>(
                (Map<String, Object>) byMetric.get(metricCode));
        primary.put("byMetric", byMetric);
        data.put("summary", primary);

        StringBuilder caliber = new StringBuilder();
        for (String code : metricCodes) {
            if (caliber.length() > 0) {
                caliber.append(" ｜ ");
            }
            caliber.append(METRIC_CATALOG.get(code)[0]).append("：").append(caliberOf(code));
        }
        data.put("caliber", caliber.toString());

        return ResultVO.success(data);
    }

    /** 指标元数据（前端据此标注坐标轴单位与图例前缀）。 */
    private List<Map<String, Object>> metricMeta(List<String> codes) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String code : codes) {
            String[] def = METRIC_CATALOG.get(code);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", code);
            item.put("label", def[0]);
            item.put("unit", def[1]);
            item.put("kind", def[2]);
            item.put("axis", "rate".equals(def[2]) ? 1 : 0);
            list.add(item);
        }
        return list;
    }

    // ==================== 时间桶 ====================

    private static class Bucket {
        final String key;
        final String label;

        Bucket(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    /** 生成完整桶序列 —— 无数据的桶也要占位，否则折线会在缺口处错位。 */
    private List<Bucket> buildBuckets(Granularity gran, LocalDate start, LocalDate end) {
        List<Bucket> list = new ArrayList<>();
        switch (gran) {
            case HOUR: {
                LocalDate cursor = start;
                while (!cursor.isAfter(end)) {
                    for (int h = 0; h < 24; h++) {
                        String hh = (h < 10 ? "0" : "") + h;
                        list.add(new Bucket(cursor.format(FMT_DATE) + " " + hh + ":00",
                                cursor.getMonthValue() + "-" + pad(cursor.getDayOfMonth()) + " " + hh + ":00"));
                    }
                    cursor = cursor.plusDays(1);
                }
                break;
            }
            case SHIFT: {
                // 班次归属日 = 时间减 8 小时后的日期；白班 shift=1、夜班 shift=2
                LocalDate cursor = start;
                while (!cursor.isAfter(end)) {
                    String date = cursor.format(FMT_DATE);
                    String md = cursor.getMonthValue() + "-" + pad(cursor.getDayOfMonth());
                    list.add(new Bucket(date + "#1", md + " 白班"));
                    list.add(new Bucket(date + "#2", md + " 夜班"));
                    cursor = cursor.plusDays(1);
                }
                break;
            }
            case DAY: {
                LocalDate cursor = start;
                while (!cursor.isAfter(end)) {
                    list.add(new Bucket(cursor.format(FMT_DATE),
                            cursor.getMonthValue() + "-" + pad(cursor.getDayOfMonth())));
                    cursor = cursor.plusDays(1);
                }
                break;
            }
            case WEEK: {
                LocalDate cursor = start.minusDays((start.getDayOfWeek().getValue() + 6) % 7);
                while (!cursor.isAfter(end)) {
                    list.add(new Bucket(cursor.format(FMT_DATE), cursor.format(FMT_DATE) + " 周"));
                    cursor = cursor.plusWeeks(1);
                }
                break;
            }
            case MONTH: {
                LocalDate cursor = start.withDayOfMonth(1);
                while (!cursor.isAfter(end)) {
                    list.add(new Bucket(cursor.format(FMT_MONTH), cursor.format(FMT_MONTH)));
                    cursor = cursor.plusMonths(1);
                }
                break;
            }
            default: {
                LocalDate cursor = start.withDayOfMonth(1);
                cursor = cursor.withMonth(((cursor.getMonthValue() - 1) / 3) * 3 + 1);
                while (!cursor.isAfter(end)) {
                    String key = cursor.getYear() + "-Q" + ((cursor.getMonthValue() - 1) / 3 + 1);
                    list.add(new Bucket(key, key));
                    cursor = cursor.plusMonths(3);
                }
                break;
            }
        }
        return list;
    }

    private static String pad(int n) {
        return n < 10 ? "0" + n : String.valueOf(n);
    }

    // ==================== 系列组装 ====================

    private List<Map<String, Object>> buildSeries(List<String> metricCodes, String seriesBy,
                                                  List<Bucket> buckets, List<Long> objects,
                                                  List<String> types, Map<Long, String> names,
                                                  List<Map<String, Object>> qualityRows,
                                                  List<Map<String, Object>> defectRows) {
        List<Map<String, Object>> series = new ArrayList<>();
        Set<String> bucketKeys = new LinkedHashSet<>();
        for (Bucket b : buckets) {
            bucketKeys.add(b.key);
        }

        boolean multiMetric = metricCodes.size() > 1;
        for (String metric : metricCodes) {

        if (metric.equals("DEFECT_TYPE")) {
            boolean byType = !"OBJECT".equalsIgnoreCase(seriesBy);
            // 桶 → (维度键 → 数量)
            Map<String, Map<String, Long>> matrix = new LinkedHashMap<>();
            for (Map<String, Object> row : defectRows) {
                String bucket = str(row.get("bucket"));
                if (!bucketKeys.contains(bucket)) {
                    continue;
                }
                String type = str(row.get("defectType"));
                long cnt = num(row.get("cnt"));
                String seriesKey = byType ? type : str(row.get("dimId"));
                if (!byType && !objects.contains(toLong(row.get("dimId")))) {
                    continue;
                }
                if (byType && !types.contains(type)) {
                    continue;
                }
                matrix.computeIfAbsent(seriesKey, k -> new LinkedHashMap<>())
                        .merge(bucket, cnt, Long::sum);
            }
            List<String> keys = byType ? types : toStrList(objects);
            for (String key : keys) {
                Map<String, Long> byBucket = matrix.get(key);
                List<Object> values = new ArrayList<>();
                for (Bucket b : buckets) {
                    values.add(byBucket == null ? 0L : byBucket.getOrDefault(b.key, 0L));
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("key", key);
                item.put("name", byType ? key : names.getOrDefault(toLong(key), key));
                item.put("metric", "DEFECT_TYPE");
                item.put("objectKey", byType ? null : key);
                item.put("axis", 0);
                item.put("values", values);
                series.add(item);
            }
            continue;
        }

        // 桶 → (对象 → 指标五元组)
        Map<String, Map<Long, long[]>> matrix = new LinkedHashMap<>();
        for (Map<String, Object> row : qualityRows) {
            String bucket = str(row.get("bucket"));
            if (!bucketKeys.contains(bucket)) {
                continue;
            }
            Long obj = toLong(row.get("dimId"));
            if (obj == null || !objects.contains(obj)) {
                continue;
            }
            long[] agg = matrix.computeIfAbsent(bucket, k -> new LinkedHashMap<>())
                    .computeIfAbsent(obj, k -> new long[5]);
            agg[0] += num(row.get("detect"));
            agg[1] += num(row.get("ok"));
            agg[2] += num(row.get("ng"));
            agg[3] += num(row.get("defect"));
            agg[4] += num(row.get("image"));
        }

        String label = METRIC_CATALOG.get(metric)[0];
        int axis = "rate".equals(METRIC_CATALOG.get(metric)[2]) ? 1 : 0;
        for (Long obj : objects) {
            List<Object> values = new ArrayList<>();
            for (Bucket b : buckets) {
                Map<Long, long[]> byObj = matrix.get(b.key);
                values.add(metricValue(metric, byObj == null ? null : byObj.get(obj)));
            }
            String objName = names.getOrDefault(obj, String.valueOf(obj));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", multiMetric ? metric + "|" + obj : String.valueOf(obj));
            // 单指标时沿用对象名（旧前端与既有验收脚本按此匹配），多指标才加指标前缀
            item.put("name", multiMetric ? label + " · " + objName : objName);
            item.put("metric", metric);
            item.put("metricLabel", label);
            item.put("objectKey", String.valueOf(obj));
            item.put("axis", axis);
            item.put("values", values);
            series.add(item);
        }

        }
        return series;
    }

    /**
     * 单个指标取值：五元组 → 标量。
     *
     * <p>比率类分母为 0 时返回 {@code null}（前端显示「—」），绝不记 0 ——
     * 记 0 会在图上画出一条「完美」的假谷底。
     */
    private static Double metricValue(String metric, long[] agg) {
        if (agg == null) {
            agg = new long[5];
        }
        switch (metric) {
            case "OK":
                return (double) agg[1];
            case "DEFECT":
                return (double) agg[3];
            case "IMAGE":
                return (double) agg[4];
            case "NG_RATE":
                return agg[0] == 0 ? null : round2(agg[2] * 100.0 / agg[0]);
            case "DEFECT_RATE":
                return agg[0] == 0 ? null : round2(agg[3] * 100.0 / agg[0]);
            case "DEFECT_DENSITY":
                return agg[4] == 0 ? null : round2(agg[3] * 1.0 / agg[4]);
            case "DETECT":
            default:
                return (double) agg[0];
        }
    }

    // ==================== 表格 ====================

    private Map<String, Object> buildTable(List<String> metricCodes, String seriesBy,
                                           List<Bucket> buckets, List<Long> objects,
                                           List<String> types, Map<Long, String> names,
                                           List<Map<String, Object>> qualityRows,
                                           List<Map<String, Object>> defectRows) {
        // 质量矩阵：桶 → 对象 → [detect, ok, ng, defect, image]
        Map<String, Map<Long, long[]>> quality = new LinkedHashMap<>();
        for (Map<String, Object> row : qualityRows) {
            String bucket = str(row.get("bucket"));
            Long obj = toLong(row.get("dimId"));
            if (obj == null) {
                continue;
            }
            long[] agg = quality.computeIfAbsent(bucket, k -> new LinkedHashMap<>())
                    .computeIfAbsent(obj, k -> new long[5]);
            agg[0] += num(row.get("detect"));
            agg[1] += num(row.get("ok"));
            agg[2] += num(row.get("ng"));
            agg[3] += num(row.get("defect"));
            agg[4] += num(row.get("image"));
        }
        // 缺陷类型矩阵：桶 → 对象 → (类型 → 数量)
        Map<String, Map<Long, Map<String, Long>>> defect = new LinkedHashMap<>();
        for (Map<String, Object> row : defectRows) {
            String bucket = str(row.get("bucket"));
            Long obj = toLong(row.get("dimId"));
            if (obj == null) {
                continue;
            }
            defect.computeIfAbsent(bucket, k -> new LinkedHashMap<>())
                    .computeIfAbsent(obj, k -> new LinkedHashMap<>())
                    .merge(str(row.get("defectType")), num(row.get("cnt")), Long::sum);
        }

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("byObject", rowsByObject(objects, names, buckets, quality, defect));
        table.put("byBucket", rowsByBucket(buckets, objects, quality, defect));
        table.put("totals", totals(objects, buckets, quality));
        return table;
    }

    private List<Map<String, Object>> rowsByObject(List<Long> objects, Map<Long, String> names,
                                                   List<Bucket> buckets,
                                                   Map<String, Map<Long, long[]>> quality,
                                                   Map<String, Map<Long, Map<String, Long>>> defect) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Long obj : objects) {
            long[] sum = new long[5];
            Map<String, Long> typeSum = new LinkedHashMap<>();
            for (Bucket b : buckets) {
                Map<Long, long[]> byObj = quality.get(b.key);
                long[] agg = byObj == null ? null : byObj.get(obj);
                if (agg != null) {
                    sum[0] += agg[0];
                    sum[1] += agg[1];
                    sum[2] += agg[2];
                    sum[3] += agg[3];
                    sum[4] += agg[4];
                }
                Map<Long, Map<String, Long>> byObjType = defect.get(b.key);
                Map<String, Long> typeMap = byObjType == null ? null : byObjType.get(obj);
                if (typeMap != null) {
                    typeMap.forEach((k, v) -> typeSum.merge(k, v, Long::sum));
                }
            }
            rows.add(rowItem(String.valueOf(obj), names.getOrDefault(obj, String.valueOf(obj)),
                    sum, topN(typeSum)));
        }
        return rows;
    }

    private List<Map<String, Object>> rowsByBucket(List<Bucket> buckets, List<Long> objects,
                                                   Map<String, Map<Long, long[]>> quality,
                                                   Map<String, Map<Long, Map<String, Long>>> defect) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Bucket b : buckets) {
            long[] sum = new long[5];
            Map<String, Long> typeSum = new LinkedHashMap<>();
            Map<Long, long[]> byObj = quality.get(b.key);
            if (byObj != null) {
                for (Long obj : objects) {
                    long[] agg = byObj.get(obj);
                    if (agg != null) {
                        sum[0] += agg[0];
                        sum[1] += agg[1];
                        sum[2] += agg[2];
                        sum[3] += agg[3];
                        sum[4] += agg[4];
                    }
                }
            }
            Map<Long, Map<String, Long>> byObjType = defect.get(b.key);
            if (byObjType != null) {
                for (Long obj : objects) {
                    Map<String, Long> typeMap = byObjType.get(obj);
                    if (typeMap != null) {
                        typeMap.forEach((k, v) -> typeSum.merge(k, v, Long::sum));
                    }
                }
            }
            rows.add(rowItem(b.key, b.label, sum, topN(typeSum)));
        }
        return rows;
    }

    private Map<String, Object> rowItem(String key, String name, long[] sum, List<Map<String, Object>> top) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("name", name);
        item.put("detect", sum[0]);
        item.put("ok", sum[1]);
        item.put("ng", sum[2]);
        item.put("defect", sum[3]);
        item.put("image", sum[4]);
        // NG率：分母 0 → null（前端显示「—」）
        item.put("ngRate", sum[0] == 0 ? null : round2(sum[2] * 100.0 / sum[0]));
        // 缺陷率（缺陷框 / 检测框）与缺陷密度（缺陷框 / 缺陷图）—— 2026-12-11 新增维度
        item.put("defectRate", sum[0] == 0 ? null : round2(sum[3] * 100.0 / sum[0]));
        item.put("density", sum[4] == 0 ? null : round2(sum[3] * 1.0 / sum[4]));
        item.put("top", top);
        return item;
    }

    private Map<String, Object> totals(List<Long> objects, List<Bucket> buckets,
                                       Map<String, Map<Long, long[]>> quality) {
        long[] sum = new long[5];
        for (Bucket b : buckets) {
            Map<Long, long[]> byObj = quality.get(b.key);
            if (byObj == null) {
                continue;
            }
            for (Long obj : objects) {
                long[] agg = byObj.get(obj);
                if (agg != null) {
                    sum[0] += agg[0];
                    sum[1] += agg[1];
                    sum[2] += agg[2];
                    sum[3] += agg[3];
                    sum[4] += agg[4];
                }
            }
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("detect", sum[0]);
        item.put("ok", sum[1]);
        item.put("ng", sum[2]);
        item.put("defect", sum[3]);
        item.put("image", sum[4]);
        item.put("ngRate", sum[0] == 0 ? null : round2(sum[2] * 100.0 / sum[0]));
        return item;
    }

    private List<Map<String, Object>> topN(Map<String, Long> typeSum) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>(typeSum.entrySet());
        entries.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        List<Map<String, Object>> top = new ArrayList<>();
        for (int i = 0; i < Math.min(TOP_N, entries.size()); i++) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", entries.get(i).getKey());
            item.put("count", entries.get(i).getValue());
            top.add(item);
        }
        return top;
    }

    // ==================== 汇总 ====================

    private Map<String, Object> buildSummary(String metric, List<Bucket> buckets,
                                             List<Long> objects, List<String> types,
                                             String seriesBy,
                                             List<Map<String, Object>> qualityRows,
                                             List<Map<String, Object>> defectRows) {
        Map<String, Object> summary = new LinkedHashMap<>();
        if (metric.equals("NG_RATE")) {
            // NG率的「合计」是加权值（ΣNG ÷ Σ检测），不是各桶 NG率 的算术平均
            long[] sum = new long[2];
            double peak = 0;
            boolean any = false;
            List<Double> lastTwo = new ArrayList<>();
            for (int i = 0; i < buckets.size(); i++) {
                long detect = 0;
                long ng = 0;
                for (Map<String, Object> row : qualityRows) {
                    if (!buckets.get(i).key.equals(str(row.get("bucket")))) {
                        continue;
                    }
                    Long obj = toLong(row.get("dimId"));
                    if (obj == null || !objects.contains(obj)) {
                        continue;
                    }
                    detect += num(row.get("detect"));
                    ng += num(row.get("ng"));
                }
                sum[0] += detect;
                sum[1] += ng;
                if (detect > 0) {
                    double rate = ng * 100.0 / detect;
                    peak = Math.max(peak, rate);
                    any = true;
                    if (i >= buckets.size() - 2) {
                        lastTwo.add(rate);
                    }
                }
            }
            summary.put("total", sum[0] == 0 ? null : round2(sum[1] * 100.0 / sum[0]));
            summary.put("peak", any ? round2(peak) : null);
            summary.put("avg", sum[0] == 0 ? null : round2(sum[1] * 100.0 / sum[0]));
            summary.put("mom", lastTwo.size() == 2 && lastTwo.get(0) != 0
                    ? round2((lastTwo.get(1) - lastTwo.get(0)) / lastTwo.get(0) * 100) : null);
            return summary;
        }

        // ★ 2026-12-11 新增两个比率指标：同样走加权（Σ分子 ÷ Σ分母），不取算术平均
        if (metric.equals("DEFECT_RATE") || metric.equals("DEFECT_DENSITY")) {
            int numIdx = 3;                                   // 缺陷框数
            int denIdx = metric.equals("DEFECT_DENSITY") ? 4 : 0; // 缺陷图片数 / 检测总数
            long numSum = 0;
            long denSum = 0;
            double peak = 0;
            boolean any = false;
            List<Double> lastTwo = new ArrayList<>();
            for (int i = 0; i < buckets.size(); i++) {
                long[] agg = bucketAgg(buckets.get(i).key, objects, qualityRows);
                numSum += agg[numIdx];
                denSum += agg[denIdx];
                if (agg[denIdx] > 0) {
                    double v = metric.equals("DEFECT_DENSITY")
                            ? agg[numIdx] * 1.0 / agg[denIdx]
                            : agg[numIdx] * 100.0 / agg[denIdx];
                    peak = Math.max(peak, v);
                    any = true;
                    if (i >= buckets.size() - 2) {
                        lastTwo.add(v);
                    }
                }
            }
            double weighted = denSum == 0 ? 0 : (metric.equals("DEFECT_DENSITY")
                    ? numSum * 1.0 / denSum : numSum * 100.0 / denSum);
            summary.put("total", denSum == 0 ? null : round2(weighted));
            summary.put("peak", any ? round2(peak) : null);
            summary.put("avg", denSum == 0 ? null : round2(weighted));
            summary.put("mom", lastTwo.size() == 2 && lastTwo.get(0) != 0
                    ? round2((lastTwo.get(1) - lastTwo.get(0)) / lastTwo.get(0) * 100) : null);
            return summary;
        }

        List<Map<String, Object>> series = buildSeries(Collections.singletonList(metric), seriesBy,
                buckets, objects, types, Collections.emptyMap(), qualityRows, defectRows);
        List<Double> all = new ArrayList<>();
        double last = 0;
        double prev = 0;
        for (Map<String, Object> s : series) {
            @SuppressWarnings("unchecked")
            List<Object> values = (List<Object>) s.get("values");
            for (int i = 0; i < values.size(); i++) {
                Object v = values.get(i);
                if (v == null) {
                    continue;
                }
                double d = ((Number) v).doubleValue();
                all.add(d);
                if (i == values.size() - 1) {
                    last += d;
                } else if (i == values.size() - 2) {
                    prev += d;
                }
            }
        }
        if (all.isEmpty()) {
            summary.put("total", null);
            summary.put("peak", null);
            summary.put("avg", null);
            summary.put("mom", null);
            return summary;
        }
        double total = 0;
        double peak = 0;
        for (double d : all) {
            total += d;
            peak = Math.max(peak, d);
        }
        summary.put("total", Math.round(total));
        summary.put("peak", Math.round(peak));
        summary.put("avg", round2(total / all.size()));
        summary.put("mom", prev != 0 ? round2((last - prev) / prev * 100) : null);
        return summary;
    }

    /** 某时间桶下所有对比对象的质量五元组合计（[detect, ok, ng, defect, image]）。 */
    private long[] bucketAgg(String bucketKey, List<Long> objects,
                             List<Map<String, Object>> qualityRows) {
        long[] agg = new long[5];
        for (Map<String, Object> row : qualityRows) {
            if (!bucketKey.equals(str(row.get("bucket")))) {
                continue;
            }
            Long obj = toLong(row.get("dimId"));
            if (obj == null || (objects != null && !objects.contains(obj))) {
                continue;
            }
            agg[0] += num(row.get("detect"));
            agg[1] += num(row.get("ok"));
            agg[2] += num(row.get("ng"));
            agg[3] += num(row.get("defect"));
            agg[4] += num(row.get("image"));
        }
        return agg;
    }

    private String caliberOf(String metric) {
        switch (metric) {
            case "DETECT":
                return "检测总数 = 心跳 recognize_count 累计计数相邻差分（与统计日报同口径）；计数器回绕导致差分为负时该条丢弃。";
            case "OK":
                return "良品数 = 心跳 correct_count 累计计数相邻差分（与检测总数同一差分口径）。";
            case "DEFECT":
                return "缺陷数 = SUM(defect_image_file.defect_count)（缺陷框数，一张图可含多个缺陷框）。";
            case "IMAGE":
                return "缺陷图片数 = 有缺陷的图片张数（COUNT defect_image_file），与缺陷框数的区别在于一张图可能多个框。";
            case "DEFECT_RATE":
                return "缺陷率 = Σ缺陷框数 ÷ Σ检测总数 × 100%（加权）；与 NG率 的区别是分子为缺陷框数而非 NG 数。";
            case "DEFECT_DENSITY":
                return "缺陷密度 = Σ缺陷框数 ÷ Σ缺陷图片数（平均每张缺陷图几个框），反映单图缺陷聚集程度。";
            case "DEFECT_TYPE":
                return "按现场实际上报的缺陷类型文本分组统计缺陷框数（现场为自由文本，与 dim_defect_type 标准码不映射）。";
            default:
                return "NG率 = ΣNG ÷ Σ检测 × 100%（加权，不是各行算术平均）；分母为 0 时显示「—」。"
                        + "现场图片通道无良品样本，本指标非终检良率。";
        }
    }

    // ==================== 参数解析 ====================

    /**
     * 解析统计维度（指标）列表。
     *
     * <p>兼容两种入参：新参数 {@code metrics}（逗号分隔，可多选）优先；
     * 只给了旧的 {@code metric} 时退化成单指标。三条硬约束：
     * <ol>
     *   <li>至少 1 个、最多 {@link #MAX_METRICS} 个 —— 再多图例与坐标轴都读不出来；</li>
     *   <li>未知 code 直接报错，不静默回落（回落会让人以为选中的指标生效了）；</li>
     *   <li>「缺陷类型」是构成口径（按类型分组），与数量/比率混选会得到两种形状的系列 —— 只能单选。</li>
     * </ol>
     */
    private List<String> parseMetrics(String metricsCsv, String metric) {
        String src = (metricsCsv == null || metricsCsv.trim().isEmpty()) ? metric : metricsCsv;
        if (src == null || src.trim().isEmpty()) {
            throw new IllegalArgumentException("至少选择 1 个统计维度");
        }
        List<String> codes = new ArrayList<>();
        for (String part : src.split(",")) {
            String code = part.trim().toUpperCase();
            if (code.isEmpty()) {
                continue;
            }
            if (!METRIC_CATALOG.containsKey(code)) {
                throw new IllegalArgumentException("未知指标：" + part.trim());
            }
            if (!codes.contains(code)) {
                codes.add(code);
            }
        }
        if (codes.isEmpty()) {
            throw new IllegalArgumentException("至少选择 1 个统计维度");
        }
        if (codes.size() > MAX_METRICS) {
            throw new IllegalArgumentException("统计维度最多同时选 " + MAX_METRICS + " 个，当前 " + codes.size() + " 个");
        }
        if (codes.contains("DEFECT_TYPE") && codes.size() > 1) {
            throw new IllegalArgumentException("「缺陷类型统计」是构成口径，不能与其他统计维度同时选择");
        }
        return codes;
    }

    private Scope buildScope(Integer factoryId, String lineIds, String stationIds) {
        Scope scope = new Scope();
        scope.factoryId = factoryId;
        List<Long> lines = parseLongList(lineIds, "产线");
        List<Integer> lineInts = new ArrayList<>();
        for (Long l : lines) {
            lineInts.add(l.intValue());
        }
        scope.lineIds = lineInts;
        List<Long> stations = parseLongList(stationIds, "工位");
        List<Integer> stationInts = new ArrayList<>();
        for (Long s : stations) {
            stationInts.add(s.intValue());
        }
        scope.stationIds = stationInts;
        return scope;
    }

    private List<Long> parseLongList(String csv, String label) {
        List<Long> list = new ArrayList<>();
        if (csv == null || csv.trim().isEmpty()) {
            return list;
        }
        for (String part : csv.split(",")) {
            String s = part.trim();
            if (s.isEmpty()) {
                continue;
            }
            try {
                list.add(Long.parseLong(s));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(label + " ID 不是数字：" + s);
            }
        }
        return list;
    }

    private List<String> parseStringList(String csv) {
        List<String> list = new ArrayList<>();
        if (csv == null || csv.trim().isEmpty()) {
            return list;
        }
        for (String part : csv.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                list.add(s);
            }
        }
        return list;
    }

    private List<String> toStrList(List<Long> ids) {
        List<String> list = new ArrayList<>();
        for (Long id : ids) {
            list.add(String.valueOf(id));
        }
        return list;
    }

    private LocalDate parseDate(String text, LocalDate fallback) {
        if (text == null || text.trim().isEmpty()) {
            return fallback;
        }
        try {
            return LocalDate.parse(text.trim(), FMT_DATE);
        } catch (Exception e) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd，实际：" + text);
        }
    }

    private static String fmt(LocalDate d) {
        return d == null ? null : d.format(FMT_DATE);
    }

    private static LocalDate maxDate(LocalDate a, LocalDate b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isAfter(b) ? a : b;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }

    private static Long toLong(Object o) {
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        if (o == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
