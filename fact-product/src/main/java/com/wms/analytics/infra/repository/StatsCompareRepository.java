package com.wms.analytics.infra.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统计对比查询仓储（2026-12-11 新增）。
 *
 * <p><b>职责边界</b>：本类只出 SQL 与行映射，参数校验、指标口径组装、桶补齐
 * 一律在 {@code StatsCompareController} 做 —— 与 {@code LineAnalyticsQueryRepository}
 * 的分工一致（DDD P3 批次④：SQL 全部下沉到 Repository）。
 *
 * <p><b>为什么表名与列名用枚举常量而不是拼字符串</b>：粒度、维度都来自前端请求，
 * 一旦拼进 SQL 就是注入面。这里把「粒度 → 表 / 时间列 / 桶表达式」与
 * 「维度 → 分组列」全部收敛成枚举常量，SQL 里只出现 {@code ?} 占位符，
 * 用户输入永远进不了标识符位置。
 *
 * <p><b>数据来源优先级</b>：预聚合表 →（区间超出水位时）明细实时计算。
 * 实时侧与 {@link StatsRollupRepository#rebuildQuality30m} 完全同口径
 * （心跳累计计数相邻差分、负值丢弃、图片侧 UNION ALL 补零），
 * 否则「预聚合段」与「实时段」拼在一条曲线上会对不上。
 */
@Repository
public class StatsCompareRepository {

    private final JdbcTemplate jdbcTemplate;

    public StatsCompareRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== 粒度与维度（枚举常量，杜绝标识符注入） ====================

    /**
     * 时间粒度。
     *
     * <p>{@code realtime} 表示该粒度能否由明细实时回补 —— 周/月/季跨度远超明细
     * 31 天保留期，即使预聚合缺数据也回补不出来，标 false 让前端直接说明。
     */
    public enum Granularity {
        HOUR("时", "agg_stats_quality_30m", "agg_stats_defect_30m", "time_bucket",
                "DATE_FORMAT(time_bucket, '%Y-%m-%d %H:00')", true),
        SHIFT("班", "agg_stats_quality_30m", "agg_stats_defect_30m", "time_bucket",
                "CONCAT(DATE_FORMAT(DATE(DATE_SUB(time_bucket, INTERVAL 8 HOUR)), '%Y-%m-%d'), '#', shift_id)", true),
        DAY("日", "agg_stats_quality_day", "agg_stats_defect_day", "date_bucket",
                "DATE_FORMAT(date_bucket, '%Y-%m-%d')", true),
        WEEK("周", "agg_stats_quality_week", "agg_stats_defect_week", "week_start",
                "DATE_FORMAT(week_start, '%Y-%m-%d')", false),
        MONTH("月", "agg_stats_quality_month", "agg_stats_defect_month", "month_start",
                "DATE_FORMAT(month_start, '%Y-%m')", false),
        QUARTER("季", "agg_stats_quality_month", "agg_stats_defect_month", "month_start",
                "CONCAT(YEAR(month_start), '-Q', QUARTER(month_start))", false);

        private final String label;
        private final String qualityTable;
        private final String defectTable;
        private final String timeColumn;
        private final String bucketExpr;
        private final boolean realtimeCapable;

        Granularity(String label, String qualityTable, String defectTable, String timeColumn,
                    String bucketExpr, boolean realtimeCapable) {
            this.label = label;
            this.qualityTable = qualityTable;
            this.defectTable = defectTable;
            this.timeColumn = timeColumn;
            this.bucketExpr = bucketExpr;
            this.realtimeCapable = realtimeCapable;
        }

        public String getLabel() {
            return label;
        }

        public String getQualityTable() {
            return qualityTable;
        }

        public String getDefectTable() {
            return defectTable;
        }

        public String getTimeColumn() {
            return timeColumn;
        }

        public String getBucketExpr() {
            return bucketExpr;
        }

        public boolean isRealtimeCapable() {
            return realtimeCapable;
        }

        /**
         * 桶数上限。
         *
         * <p>2026-12-12 调整：原值（日 31 / 周 12 / 月 12）是按「一屏能读」拍的，
         * 但**周、月是按自然周期对齐的**，起点会被前移到周一 / 月初，
         * 于是「3 个月」这样正好 12 周的区间会对齐出 **13 个桶** → 直接顶破上限。
         * 现场表现为：点「周」粒度必报「最多 12 个时间桶，当前区间产生 13 个」，
         * 而且前端切粒度时自动带的默认区间恰好就是 83 天（也是 13 桶）。
         *
         * <p>现在按「业务真实需要 + 对齐后容差」重定：
         * 日 → 四个月（124）、周 → 半年（27）、月 → 两年（24）、班 → 两个月（124 班）。
         * 留出余量：默认区间若正好压在上限上，用户随便多拉一天就会撞墙。
         * 预聚合表本来就是 GROUP BY 小表，多几十个点的查询成本可以忽略，
         * 而「只能看 31 天」对产线复盘来说确实不够用。
         */
        public int maxBuckets() {
            switch (this) {
                case HOUR:
                    return 48;
                case SHIFT:
                    return 124;
                case DAY:
                    return 124;
                case WEEK:
                    return 27;
                case MONTH:
                    return 24;
                case QUARTER:
                    return 12;
                default:
                    return 10;
            }
        }

        /** 桶数超限时推荐的更粗粒度（找不到更粗的返回 null）。 */
        public Granularity coarser() {
            switch (this) {
                case HOUR:
                    return SHIFT;
                case SHIFT:
                    return DAY;
                case DAY:
                    return WEEK;
                case WEEK:
                    return MONTH;
                case MONTH:
                    return QUARTER;
                default:
                    return null;
            }
        }

        public static Granularity of(String code) {
            if (code == null) {
                return null;
            }
            for (Granularity g : values()) {
                if (g.name().equalsIgnoreCase(code.trim())) {
                    return g;
                }
            }
            return null;
        }
    }

    /** 对比维度：决定 GROUP BY 哪一列。 */
    public enum Dimension {
        LINE("产线", "line_id"),
        STATION("工位", "workstation_id"),
        CAMERA("相机", "camera_id");

        private final String label;
        private final String column;

        Dimension(String label, String column) {
            this.label = label;
            this.column = column;
        }

        public String getLabel() {
            return label;
        }

        public String getColumn() {
            return column;
        }

        public static Dimension of(String code) {
            if (code == null) {
                return null;
            }
            for (Dimension d : values()) {
                if (d.name().equalsIgnoreCase(code.trim())) {
                    return d;
                }
            }
            return null;
        }
    }

    /** 范围筛选（顶部工厂/产线/工位），空表示不限定。 */
    public static class Scope {
        public Integer factoryId;
        public List<Integer> lineIds = Collections.emptyList();
        public List<Integer> stationIds = Collections.emptyList();

        /** 追加范围 WHERE（含前导 AND），同时把参数推进 args。 */
        public String appendWhere(StringBuilder sql, List<Object> args) {
            if (factoryId != null) {
                sql.append(" AND factory_id = ?");
                args.add(factoryId);
            }
            if (lineIds != null && !lineIds.isEmpty()) {
                sql.append(" AND line_id IN (").append(placeholders(lineIds.size())).append(")");
                args.addAll(lineIds);
            }
            if (stationIds != null && !stationIds.isEmpty()) {
                sql.append(" AND workstation_id IN (").append(placeholders(stationIds.size())).append(")");
                args.addAll(stationIds);
            }
            return sql.toString();
        }
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(i == 0 ? "?" : ",?");
        }
        return sb.toString();
    }

    // ==================== 维度选项 ====================

    /** 工厂列表（只取未删除）。 */
    public List<Map<String, Object>> listFactories() {
        return jdbcTemplate.queryForList(
                "SELECT factory_id AS id, factory_name AS name FROM dim_factory"
                        + " WHERE is_deleted = 0 ORDER BY factory_id");
    }

    /** 产线列表。 */
    public List<Map<String, Object>> listLines() {
        return jdbcTemplate.queryForList(
                "SELECT line_id AS id, factory_id AS factoryId, line_name AS name"
                        + " FROM dim_production_line WHERE is_deleted = 0 ORDER BY factory_id, sort_order, line_id");
    }

    /** 工位列表。 */
    public List<Map<String, Object>> listStations() {
        return jdbcTemplate.queryForList(
                "SELECT workstation_id AS id, line_id AS lineId, factory_id AS factoryId,"
                        + " station_name AS name FROM dim_workstation"
                        + " WHERE is_deleted = 0 ORDER BY line_id, sort_order, workstation_id");
    }

    /**
     * 相机列表。
     *
     * <p>相机是「对比对象」的最细维度，名称用 {@code camera_name}，编号用 {@code camera_code}
     * —— 前端两者都要展示（同一产线下常有重名相机，只看名字无法区分）。
     */
    public List<Map<String, Object>> listCameras() {
        return jdbcTemplate.queryForList(
                "SELECT camera_id AS id, factory_id AS factoryId, line_id AS lineId,"
                        + " workstation_id AS stationId, camera_code AS code, camera_name AS name"
                        + " FROM dim_camera WHERE is_deleted = 0"
                        + " ORDER BY factory_id, line_id, workstation_id, camera_id");
    }

    /** 班次列表（前端展示「白班/夜班」用）。 */
    public List<Map<String, Object>> listShifts() {
        return jdbcTemplate.queryForList(
                "SELECT shift_id AS id, shift_name AS name FROM dim_shift"
                        + " WHERE is_enabled = 1 ORDER BY shift_id");
    }

    /**
     * 维度名称映射：id → 显示名。前端拿来给 series / 表格行命名。
     *
     * <p>★ 2026-12-11：工位与相机一律带<b>产线前缀</b>（{@code 产线 / 工位}）。
     * 现场不同产线下存在<b>同名工位</b>（如「产品正面胶污染检测」在多条产线都有），
     * 只给工位名时图例与表格行完全无法区分是哪条产线的那一个。
     * 产线名在 Java 侧拼接（SQL 只取列），避免拼接表达式触发 Druid wall。
     */
    public Map<Long, String> nameMap(Dimension dimension) {
        String sql;
        switch (dimension) {
            case LINE:
                sql = "SELECT line_id AS id, line_name AS name, NULL AS lineName"
                        + " FROM dim_production_line WHERE is_deleted = 0";
                break;
            case STATION:
                sql = "SELECT w.workstation_id AS id, w.station_name AS name, l.line_name AS lineName"
                        + " FROM dim_workstation w"
                        + " LEFT JOIN dim_production_line l ON l.line_id = w.line_id"
                        + " WHERE w.is_deleted = 0";
                break;
            default:
                sql = "SELECT c.camera_id AS id, c.camera_name AS name, c.camera_code AS code,"
                        + " l.line_name AS lineName"
                        + " FROM dim_camera c"
                        + " LEFT JOIN dim_production_line l ON l.line_id = c.line_id"
                        + " WHERE c.is_deleted = 0";
                break;
        }
        Map<Long, String> map = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(sql)) {
            Object id = row.get("id");
            if (id == null) {
                continue;
            }
            String name = row.get("name") == null ? "" : String.valueOf(row.get("name"));
            String lineName = row.get("lineName") == null ? "" : String.valueOf(row.get("lineName")).trim();
            String display;
            if (dimension == Dimension.LINE) {
                display = name;
            } else if (dimension == Dimension.STATION) {
                display = lineName.isEmpty() ? name : lineName + " / " + name;
            } else {
                String code = row.get("code") == null ? "" : String.valueOf(row.get("code")).trim();
                String base = code.isEmpty() ? name : name + "（" + code + "）";
                display = lineName.isEmpty() ? base : lineName + " / " + base;
            }
            map.put(((Number) id).longValue(), display);
        }
        return map;
    }

    // ==================== 水位 ====================

    /**
     * 预聚合水位：质量日表已覆盖到哪一天。
     *
     * <p>02:45 调度只跑到 T-1，所以水位通常是昨天。请求区间越过水位的部分
     * 由 {@link #queryRealtimeQuality} 实时补，响应里标 {@code dataSource=REALTIME}。
     */
    public LocalDate qualityWatermark() {
        try {
            Date d = jdbcTemplate.queryForObject(
                    "SELECT MAX(date_bucket) FROM agg_stats_quality_day", Date.class);
            return d == null ? null : d.toLocalDate();
        } catch (Exception e) {
            return null;
        }
    }

    /** 缺陷类型日表水位（可能与质量表不同步，单独给）。 */
    public LocalDate defectWatermark() {
        try {
            Date d = jdbcTemplate.queryForObject(
                    "SELECT MAX(date_bucket) FROM agg_stats_defect_day", Date.class);
            return d == null ? null : d.toLocalDate();
        } catch (Exception e) {
            return null;
        }
    }

    /** 心跳明细最早时间（实时回补的可用下界）。 */
    public LocalDate earliestHeartbeatDate() {
        try {
            Timestamp t = jdbcTemplate.queryForObject(
                    "SELECT MIN(report_time) FROM fact_camera_heartbeat", Timestamp.class);
            return t == null ? null : t.toLocalDateTime().toLocalDate();
        } catch (Exception e) {
            return null;
        }
    }

    /** 图片明细最早时间。 */
    public LocalDate earliestImageDate() {
        try {
            Timestamp t = jdbcTemplate.queryForObject(
                    "SELECT MIN(capture_time) FROM defect_image_file", Timestamp.class);
            return t == null ? null : t.toLocalDateTime().toLocalDate();
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 预聚合查询 ====================

    /**
     * 质量指标查询：按「桶 × 对比维度」聚合。
     *
     * @return 每行含 {@code bucket} / {@code dimId} / {@code detect} / {@code ok} /
     *         {@code ng} / {@code defect} / {@code image}
     */
    public List<Map<String, Object>> queryQuality(Granularity gran, Dimension dim,
                                                  LocalDate start, LocalDate end,
                                                  List<Long> objectIds, Scope scope) {
        if (objectIds == null || objectIds.isEmpty()) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT ").append(gran.getBucketExpr()).append(" AS bucket,")
                .append(" ").append(dim.getColumn()).append(" AS dimId,")
                .append(" SUM(detect_count) AS detect, SUM(ok_count) AS ok,")
                .append(" SUM(ng_count) AS ng, SUM(defect_count) AS defect,")
                .append(" SUM(image_count) AS image")
                .append(" FROM ").append(gran.getQualityTable())
                .append(" WHERE ").append(gran.getTimeColumn()).append(" >= ?")
                .append(" AND ").append(gran.getTimeColumn()).append(" <= ?");
        List<Object> args = new ArrayList<>();
        args.add(rangeStart(gran, start));
        args.add(rangeEnd(gran, end));

        sql.append(" AND ").append(dim.getColumn()).append(" IN (")
                .append(placeholders(objectIds.size())).append(")");
        args.addAll(objectIds);
        scope.appendWhere(sql, args);

        // ★ 不用 GROUP BY 1, 2：Druid wall 过滤器在嵌套派生表里解析不了位置引用，
        //   会报 "syntax error, expect )" 并在执行前拦下（实测）。一律写显式表达式。
        sql.append(" GROUP BY ").append(gran.getBucketExpr())
                .append(", ").append(dim.getColumn())
                .append(" ORDER BY bucket, dimId");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 缺陷类型查询：按「桶 × 对比维度 × 缺陷类型」聚合。
     *
     * @param types 为空表示不限类型（用于 TOP3 统计）
     * @return 每行含 {@code bucket} / {@code dimId} / {@code defectType} / {@code cnt}
     */
    public List<Map<String, Object>> queryDefectTypes(Granularity gran, Dimension dim,
                                                      LocalDate start, LocalDate end,
                                                      List<Long> objectIds, List<String> types,
                                                      Scope scope) {
        if (objectIds == null || objectIds.isEmpty()) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT ").append(gran.getBucketExpr()).append(" AS bucket,")
                .append(" ").append(dim.getColumn()).append(" AS dimId,")
                .append(" defect_type AS defectType, SUM(defect_count) AS cnt")
                .append(" FROM ").append(gran.getDefectTable())
                .append(" WHERE ").append(gran.getTimeColumn()).append(" >= ?")
                .append(" AND ").append(gran.getTimeColumn()).append(" <= ?");
        List<Object> args = new ArrayList<>();
        args.add(rangeStart(gran, start));
        args.add(rangeEnd(gran, end));

        sql.append(" AND ").append(dim.getColumn()).append(" IN (")
                .append(placeholders(objectIds.size())).append(")");
        args.addAll(objectIds);
        if (types != null && !types.isEmpty()) {
            sql.append(" AND defect_type IN (").append(placeholders(types.size())).append(")");
            args.addAll(types);
        }
        scope.appendWhere(sql, args);

        sql.append(" GROUP BY ").append(gran.getBucketExpr())
                .append(", ").append(dim.getColumn())
                .append(", defect_type ORDER BY bucket, dimId, defectType");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /** 范围内缺陷类型清单与数量（选择器用），按数量降序。 */
    public List<Map<String, Object>> listDefectTypesInScope(Granularity gran, LocalDate start,
                                                            LocalDate end, Scope scope) {
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT defect_type AS defectType, SUM(defect_count) AS cnt")
                .append(" FROM ").append(gran.getDefectTable())
                .append(" WHERE ").append(gran.getTimeColumn()).append(" >= ?")
                .append(" AND ").append(gran.getTimeColumn()).append(" <= ?");
        List<Object> args = new ArrayList<>();
        args.add(rangeStart(gran, start));
        args.add(rangeEnd(gran, end));
        scope.appendWhere(sql, args);
        sql.append(" GROUP BY defect_type ORDER BY cnt DESC, defect_type");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    // ==================== 范围换算 ====================

    /**
     * 区间起点对齐到该粒度的桶边界。
     *
     * <p>周表按 ISO 周一、月表按月首存，直接用请求日期去比会漏掉「跨在边界上的那个桶」。
     * 这里把起点往前对齐到所属周/月的首日，{@link #rangeEnd} 同理往后对齐。
     */
    private Object rangeStart(Granularity gran, LocalDate start) {
        switch (gran) {
            case WEEK:
                return Date.valueOf(start.minusDays((start.getDayOfWeek().getValue() + 6) % 7));
            case MONTH:
            case QUARTER:
                return Date.valueOf(start.withDayOfMonth(1));
            default:
                return Timestamp.valueOf(start.atStartOfDay());
        }
    }

    private Object rangeEnd(Granularity gran, LocalDate end) {
        switch (gran) {
            case WEEK:
                return Date.valueOf(end.minusDays((end.getDayOfWeek().getValue() + 6) % 7));
            case MONTH:
            case QUARTER:
                return Date.valueOf(end.withDayOfMonth(1));
            case HOUR:
            case SHIFT:
                // 30m 表存的是桶起点，区间右开要取到次日零点
                return Timestamp.valueOf(end.plusDays(1).atStartOfDay());
            default:
                return Date.valueOf(end);
        }
    }

    // ==================== 实时回退（明细） ====================

    /**
     * 实时质量查询（明细），按日分块。
     *
     * <p>★ <b>为什么必须按日分块</b>：整月一条 SQL 实测 13.7 秒，会被连接 10 秒无响应阈值
     * 断开（{@code Communications link failure}）—— 那是聚合回补踩过的坑，这里同一个
     * 数据源、同一个量级，不能再踩一次。单日实测约 1.2 秒。
     *
     * <p>口径与 {@link StatsRollupRepository#rebuildQuality30m} 完全一致：
     * 心跳累计计数相邻差分、读窗口向前多读 1 天、负值丢弃、图片侧 UNION ALL 补零。
     * 否则预聚合段与实时段拼在一条曲线上会对不上。
     *
     * @return 每行含 {@code bucket} / {@code dimId} / {@code detect} / {@code ok} /
     *         {@code ng} / {@code defect} / {@code image}
     */
    public List<Map<String, Object>> queryRealtimeQuality(Granularity gran, Dimension dim,
                                                          LocalDate start, LocalDate end,
                                                          List<Long> objectIds, Scope scope) {
        if (objectIds == null || objectIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> merged = new ArrayList<>();
        LocalDate cursor = start;
        while (!cursor.isAfter(end)) {
            merged.addAll(queryRealtimeQualityChunk(gran, dim, cursor, cursor, objectIds, scope));
            cursor = cursor.plusDays(1);
        }
        return merged;
    }

    /**
     * 实时质量查询（单日一块）。
     *
     * <p>★ <b>为什么拆成两条 SQL 而不是一条 UNION ALL</b>：Druid 的 wall 过滤器解析不了
     * 「派生表内 UNION ALL + 外层 GROUP BY/ORDER BY」这种形状 —— 实测报
     * {@code syntax error, error in :'t, u.dimId', expect )}，在**执行前**就拦下，
     * 整条查询 500。拆成心跳侧、图片侧各一条简单聚合，再在 Java 里按
     * (bucket, dimId) 相加，语义与 UNION ALL 两边补 0 完全等价，且两条都过 wall。
     *
     * <p>口径与 {@link StatsRollupRepository#rebuildQuality30m} 一致：心跳累计计数相邻差分、
     * 读窗口向前多读 1 天、负值丢弃；图片侧单独算，两边互不丢行。
     */
    private List<Map<String, Object>> queryRealtimeQualityChunk(Granularity gran, Dimension dim,
                                                                LocalDate start, LocalDate end,
                                                                List<Long> objectIds, Scope scope) {
        LocalDateTime readFrom = start.atStartOfDay().minusDays(1);
        LocalDateTime to = end.plusDays(1).atStartOfDay();
        String hbBucket = realtimeBucketExpr(gran, "d");
        String imgBucket = realtimeBucketExpr(gran, "x");
        String dimCol = "IFNULL(c." + dim.getColumn() + ", 0)";
        String inClause = " IN (" + placeholders(objectIds.size()) + ")";

        // ---- 心跳侧：累计计数相邻差分 ----
        StringBuilder hbSql = new StringBuilder();
        hbSql.append("SELECT ").append(hbBucket).append(" AS bucket,")
                .append(" ").append(dimCol).append(" AS dimId,")
                .append(" SUM(d.d_detect) AS detect, SUM(d.d_ok) AS ok, SUM(d.d_ng) AS ng")
                .append(" FROM (")
                .append("   SELECT h.camera_id,")
                .append("          TIMESTAMP(DATE(h.report_time),")
                .append("                   SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(h.report_time)) / 1800) * 1800)) AS bucket30,")
                .append("          CASE WHEN HOUR(h.report_time) >= 8 AND HOUR(h.report_time) < 20 THEN 1 ELSE 2 END AS shift_id,")
                .append("          h.recognize_count - LAG(h.recognize_count) OVER (PARTITION BY h.camera_id ORDER BY h.report_time) AS d_detect,")
                .append("          h.correct_count  - LAG(h.correct_count)  OVER (PARTITION BY h.camera_id ORDER BY h.report_time) AS d_ok,")
                .append("          h.abnormal_count - LAG(h.abnormal_count) OVER (PARTITION BY h.camera_id ORDER BY h.report_time) AS d_ng")
                .append("     FROM fact_camera_heartbeat h")
                .append("    WHERE h.report_time >= ? AND h.report_time < ?")
                // ★ 2026-12-12 性能：把「对比维度」下推到心跳扫描**之前**。
                //   原实现先对窗口内全部心跳（单日 ≈ 3 天窗 ≈ 10 万行）跑 LAG 窗口函数，
                //   再在外层用 dimId IN (...) 过滤 —— 选 3 个工位也只算全部相机。
                //   现在先用 dim_camera 子查询把相机收窄（子查询走 idx_scope），
                //   窗口函数只跑这些相机的行。语义等价：外层仍按 IFNULL(c.col,0) 过滤，
                //   不在 dim_camera 里的相机本来就映射成 0、不会被选中。
                .append("      AND h.camera_id IN (SELECT dc.camera_id FROM dim_camera dc WHERE dc.")
                .append(dim.getColumn()).append(" IN (").append(placeholders(objectIds.size())).append("))")
                .append(" ) d")
                .append(" LEFT JOIN dim_camera c ON c.camera_id = d.camera_id")
                .append(" WHERE d.d_detect IS NOT NULL AND d.d_detect >= 0")
                .append("   AND d.d_ok >= 0 AND d.d_ng >= 0")
                .append("   AND d.bucket30 >= ? AND d.bucket30 < ?")
                .append("   AND ").append(dimCol).append(inClause);
        List<Object> hbArgs = new ArrayList<>();
        hbArgs.add(Timestamp.valueOf(readFrom));
        hbArgs.add(Timestamp.valueOf(to));
        // 内层相机子查询的占位符（顺序必须与 SQL 里的出现位置一致）
        hbArgs.addAll(objectIds);
        hbArgs.add(Timestamp.valueOf(start.atStartOfDay()));
        hbArgs.add(Timestamp.valueOf(to));
        hbArgs.addAll(objectIds);
        appendRealtimeScope(hbSql, hbArgs, scope, "c");
        hbSql.append(" GROUP BY ").append(hbBucket).append(", ").append(dimCol);

        // ---- 图片侧：缺陷框数与图片张数（与心跳不同源，单独算） ----
        StringBuilder imgSql = new StringBuilder();
        imgSql.append("SELECT ").append(imgBucket).append(" AS bucket,")
                .append(" ").append(dimCol).append(" AS dimId,")
                .append(" SUM(x.defect_count) AS defect, COUNT(1) AS image")
                .append(" FROM (")
                .append("   SELECT f.camera_id AS cam_code, f.defect_count,")
                .append("          TIMESTAMP(DATE(f.capture_time),")
                .append("                   SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(f.capture_time)) / 1800) * 1800)) AS bucket30,")
                .append("          CASE WHEN HOUR(f.capture_time) >= 8 AND HOUR(f.capture_time) < 20 THEN 1 ELSE 2 END AS shift_id")
                .append("     FROM defect_image_file f")
                .append("    WHERE f.capture_time >= ? AND f.capture_time < ?")
                .append(" ) x")
                .append(" JOIN dim_camera c ON c.camera_code = x.cam_code")
                .append(" WHERE ").append(dimCol).append(inClause);
        List<Object> imgArgs = new ArrayList<>();
        imgArgs.add(Timestamp.valueOf(start.atStartOfDay()));
        imgArgs.add(Timestamp.valueOf(to));
        imgArgs.addAll(objectIds);
        appendRealtimeScope(imgSql, imgArgs, scope, "c");
        imgSql.append(" GROUP BY ").append(imgBucket).append(", ").append(dimCol);

        // ---- Java 侧合并：按 (bucket, dimId) 相加，两边各自缺的字段记 0 ----
        Map<String, long[]> acc = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(hbSql.toString(), hbArgs.toArray())) {
            String key = str(row.get("bucket")) + "\u0001" + str(row.get("dimId"));
            long[] agg = acc.computeIfAbsent(key, k -> new long[5]);
            agg[0] += num(row.get("detect"));
            agg[1] += num(row.get("ok"));
            agg[2] += num(row.get("ng"));
        }
        for (Map<String, Object> row : jdbcTemplate.queryForList(imgSql.toString(), imgArgs.toArray())) {
            String key = str(row.get("bucket")) + "\u0001" + str(row.get("dimId"));
            long[] agg = acc.computeIfAbsent(key, k -> new long[5]);
            agg[3] += num(row.get("defect"));
            agg[4] += num(row.get("image"));
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, long[]> entry : acc.entrySet()) {
            int sep = entry.getKey().indexOf('\u0001');
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("bucket", entry.getKey().substring(0, sep));
            item.put("dimId", entry.getKey().substring(sep + 1));
            long[] agg = entry.getValue();
            item.put("detect", agg[0]);
            item.put("ok", agg[1]);
            item.put("ng", agg[2]);
            item.put("defect", agg[3]);
            item.put("image", agg[4]);
            rows.add(item);
        }
        return rows;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }

    /**
     * 实时缺陷类型查询（明细），按日分块。
     *
     * @return 每行含 {@code bucket} / {@code dimId} / {@code defectType} / {@code cnt}
     */
    public List<Map<String, Object>> queryRealtimeDefectTypes(Granularity gran, Dimension dim,
                                                              LocalDate start, LocalDate end,
                                                              List<Long> objectIds, List<String> types,
                                                              Scope scope) {
        if (objectIds == null || objectIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> merged = new ArrayList<>();
        LocalDate cursor = start;
        while (!cursor.isAfter(end)) {
            merged.addAll(queryRealtimeDefectChunk(gran, dim, cursor, cursor, objectIds, types, scope));
            cursor = cursor.plusDays(1);
        }
        return merged;
    }

    private List<Map<String, Object>> queryRealtimeDefectChunk(Granularity gran, Dimension dim,
                                                              LocalDate start, LocalDate end,
                                                              List<Long> objectIds, List<String> types,
                                                              Scope scope) {
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = end.plusDays(1).atStartOfDay();
        String bucketExpr = realtimeBucketExprOnColumn(gran, "f.capture_time");
        String dimCol = "IFNULL(c." + dim.getColumn() + ", 0)";

        StringBuilder sql = new StringBuilder();
        sql.append("SELECT ").append(bucketExpr).append(" AS bucket,")
                .append(" ").append(dimCol).append(" AS dimId,")
                .append(" b.defect_type AS defectType, COUNT(1) AS cnt")
                .append(" FROM defect_image_box b")
                .append(" JOIN defect_image_file f ON f.image_id = b.image_id")
                .append(" JOIN dim_camera c ON c.camera_code = f.camera_id")
                .append(" WHERE f.capture_time >= ? AND f.capture_time < ?")
                .append("   AND ").append(dimCol).append(" IN (").append(placeholders(objectIds.size())).append(")");
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.valueOf(from));
        args.add(Timestamp.valueOf(to));
        args.addAll(objectIds);
        if (types != null && !types.isEmpty()) {
            sql.append(" AND b.defect_type IN (").append(placeholders(types.size())).append(")");
            args.addAll(types);
        }
        appendRealtimeScope(sql, args, scope, "c");
        sql.append(" GROUP BY ").append(bucketExpr).append(", ").append(dimCol)
                .append(", b.defect_type ORDER BY bucket, dimId, defectType");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 实时侧的桶表达式（作用在派生表的 {@code bucket30} / {@code shift_id} 上）。
     *
     * <p>明细先归到 30 分钟桶与班次，桶表达式再在派生表上套用 ——
     * 与预聚合侧「30m 表 → 桶表达式」保持同一套口径。
     *
     * @param alias 派生表别名（心跳侧 {@code d}、图片侧 {@code x}）
     */
    private String realtimeBucketExpr(Granularity gran, String alias) {
        switch (gran) {
            case HOUR:
                return "DATE_FORMAT(" + alias + ".bucket30, '%Y-%m-%d %H:00')";
            case SHIFT:
                return "CONCAT(DATE_FORMAT(DATE(DATE_SUB(" + alias + ".bucket30, INTERVAL 8 HOUR)), '%Y-%m-%d'), '#', "
                        + alias + ".shift_id)";
            default:
                return "DATE_FORMAT(" + alias + ".bucket30, '%Y-%m-%d')";
        }
    }

    /**
     * 实时侧的桶表达式（直接作用在时间列上，用于没有 30 分钟派生表的场景）。
     *
     * <p>缺陷框查询要 JOIN 两张表，套一层派生表只为算桶不划算，这里直接按列算，
     * 班次归属仍用「减 8 小时取日期」，与派生表口径一致。
     */
    private String realtimeBucketExprOnColumn(Granularity gran, String column) {
        switch (gran) {
            case HOUR:
                return "DATE_FORMAT(" + column + ", '%Y-%m-%d %H:00')";
            case SHIFT:
                return "CONCAT(DATE_FORMAT(DATE(DATE_SUB(" + column + ", INTERVAL 8 HOUR)), '%Y-%m-%d'), '#', "
                        + "CASE WHEN HOUR(" + column + ") >= 8 AND HOUR(" + column + ") < 20 THEN 1 ELSE 2 END)";
            default:
                return "DATE_FORMAT(" + column + ", '%Y-%m-%d')";
        }
    }

    /** 实时侧的维度表别名是 c（JOIN dim_camera），范围条件要带别名。 */
    private void appendRealtimeScope(StringBuilder sql, List<Object> args, Scope scope, String alias) {
        if (scope == null) {
            return;
        }
        if (scope.factoryId != null) {
            sql.append(" AND ").append(alias).append(".factory_id = ?");
            args.add(scope.factoryId);
        }
        if (scope.lineIds != null && !scope.lineIds.isEmpty()) {
            sql.append(" AND ").append(alias).append(".line_id IN (")
                    .append(placeholders(scope.lineIds.size())).append(")");
            args.addAll(scope.lineIds);
        }
        if (scope.stationIds != null && !scope.stationIds.isEmpty()) {
            sql.append(" AND ").append(alias).append(".workstation_id IN (")
                    .append(placeholders(scope.stationIds.size())).append(")");
            args.addAll(scope.stationIds);
        }
    }

    // ==================== 表存在性 ====================

    /** 聚合表是否已建（未建时前端要提示先执行 16 号脚本，而不是白屏）。 */
    public boolean rollupTablesReady() {
        for (String t : new String[]{
                "agg_stats_quality_30m", "agg_stats_quality_day",
                "agg_stats_quality_week", "agg_stats_quality_month",
                "agg_stats_defect_30m", "agg_stats_defect_day",
                "agg_stats_defect_week", "agg_stats_defect_month"}) {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                    Integer.class, t);
            if (count == null || count == 0) {
                return false;
            }
        }
        return true;
    }
}
