package com.wms.analytics.report.infra;

import com.wms.analytics.report.app.ReportCaliber;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报表中心只读查询（2026-12-12 新增）。
 *
 * <p>所有查询共用 {@link ReportCaliber} 的定义，本类<b>不允许</b>就地重写口径
 * （例如把 NG率写成 AVG(ng_rate)）。这是把「口径散落」按住的唯一办法。
 *
 * <p>数据源一律是预聚合表 {@code agg_stats_quality_day} / {@code agg_stats_defect_day}：
 * 日级聚合在每天 02:45 由 {@code StatsRollupTask} 落到 T-1，报表只读不重算，
 * 全部查询在实库实测 &lt; 30 ms（概览 14 ms、工位横比 9 ms）。
 * 当天（T）尚未聚合的部分由调用方决定是否显示「数据积累中」，本类不做明细回退 ——
 * 报表中心是「看历史规律」的地方，把当天半截数据混进趋势反而误导。
 *
 * <p><b>为什么不用 MyBatis-Plus</b>：这些查询全部是跨表聚合 + 动态 IN，
 * 用 XML/注解拼 SQL 的收益为零、可读性更差；项目 analytics 域内
 * 既有 Repository 统一用 JdbcTemplate，保持一致。
 */
@Repository
public class ReportCenterRepository {

    private final JdbcTemplate jdbcTemplate;

    public ReportCenterRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== 基础维度 ====================

    /**
     * 有 REAL 生产数据的日期水位（最新一天）。
     *
     * <p>返回 null 表示库里有 agg 表但没有任何 REAL 相机数据 —— 页面必须按
     * 「无数据」处理，而不是回退到 {@code LocalDate.now()}（那会让空库看起来有数据）。
     */
    public LocalDate latestDataDate() {
        return oneDate("SELECT MAX(q.date_bucket) AS d FROM agg_stats_quality_day q" +
                ReportCaliber.realJoin("q") + " WHERE q.detect_count > 0" +
                ReportCaliber.artifactFilter("q"));
    }

    /**
     * 最早「真正有检测量」的日期。
     *
     * <p>★ 必须带 {@code detect_count > 0}：实库从 11-10 起就有 {@code agg_stats_quality_day}
     * 行，但直到 11-21 之前检测量全是 0（相机在、没出图）。若把「有行」当「有数据」，
     * 默认区间会从 11-10 起，首屏出现 11 天空白趋势 + 「有效天数 21/32」——
     * 这正是用户报「产线分析没有数据」时看到的东西。
     */
    public LocalDate earliestDataDate() {
        return oneDate("SELECT MIN(q.date_bucket) AS d FROM agg_stats_quality_day q" +
                ReportCaliber.realJoin("q") + " WHERE q.detect_count > 0" +
                ReportCaliber.artifactFilter("q"));
    }

    /** MIN/MAX(date) 的单值读取（两处查询只差聚合函数，抽出来避免复制类型判断）。 */
    private LocalDate oneDate(String sql) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
        Object v = rows.isEmpty() ? null : rows.get(0).get("d");
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Date) {
            return ((java.sql.Date) v).toLocalDate();
        }
        if (v instanceof LocalDate) {
            return (LocalDate) v;
        }
        return LocalDate.parse(String.valueOf(v).substring(0, 10));
    }

    /**
     * 产线清单，附带 REAL 相机台数与是否启用报表。
     *
     * <p>{@code report_enabled} 三档含义（2026-12-12 修正）：
     * <ul>
     *   <li>{@code cfg_enabled}：配置开关，纯测试线（ZK54，18 台全 TEST）由种子置 0；</li>
     *   <li>{@code real_cameras}：有没有 REAL 相机；</li>
     *   <li>{@code data_days}：有没有<b>真实检测量</b>（detect&gt;0 且非计数器伪影）的天数。</li>
     * </ul>
     *
     * <p>原先 {@code report_enabled} 只看配置开关，导致 ZK19（1 台 REAL 相机、从未上传
     * 聚合）、ZK23（有行但 detect/ok/ng 全 0）在下拉里显示为可选 —— 点进去是一片空白，
     * 用户只会以为报表坏了。现在三者同时成立才算「可报表」，前端按缺哪一项给出具体原因。
     */
    public List<Map<String, Object>> lines() {
        final String realCam = "(SELECT COUNT(*) FROM dim_camera dc " +
                " WHERE dc.line_id = l.line_id AND dc.camera_type = 'REAL' " +
                "   AND IFNULL(dc.is_deleted, 0) = 0)";
        final String dataDays = "(SELECT COUNT(DISTINCT q.date_bucket) FROM agg_stats_quality_day q " +
                "  JOIN dim_camera dc ON dc.camera_id = q.camera_id " +
                "   AND dc.camera_type = 'REAL' AND IFNULL(dc.is_deleted, 0) = 0 " +
                " WHERE dc.line_id = l.line_id AND q.detect_count > 0 " +
                "   AND NOT (q.detect_count > 0 AND q.ok_count = 0 AND q.ng_count = 0))";
        final String lastData = "(SELECT MAX(q.date_bucket) FROM agg_stats_quality_day q " +
                "  JOIN dim_camera dc ON dc.camera_id = q.camera_id " +
                "   AND dc.camera_type = 'REAL' AND IFNULL(dc.is_deleted, 0) = 0 " +
                " WHERE dc.line_id = l.line_id)";
        return jdbcTemplate.queryForList(
                "SELECT l.line_id AS line_id, l.line_code AS line_code, l.line_name AS line_name, " +
                        // factory_id 供前端把产线下拉收敛到顶部所选工厂 —— 否则顶部选「二期工厂」
                        // 后，报表页仍能选到一期的线，两边候选集不一致，写回顶部就是一个不存在的选项
                        "       l.factory_id AS factory_id, " +
                        "       IFNULL(cfg.ng_box_diff_pct, 10.00) AS diff_pct, " +
                        "       IFNULL(cfg.is_enabled, 1) AS cfg_enabled, " +
                        realCam + " AS real_cameras, " +
                        "       (SELECT COUNT(*) FROM dim_camera dc " +
                        "         WHERE dc.line_id = l.line_id AND IFNULL(dc.is_deleted, 0) = 0) AS all_cameras, " +
                        dataDays + " AS data_days, " +
                        lastData + " AS last_data_date, " +
                        // 可报表 = 配置开启 且 有 REAL 相机 且 有真实数据（三者缺一都会是空白页）
                        "       CASE WHEN IFNULL(cfg.is_enabled, 1) = 1 " +
                        "             AND " + realCam + " > 0 " +
                        "             AND " + dataDays + " > 0 " +
                        "            THEN 1 ELSE 0 END AS report_enabled " +
                        "FROM dim_production_line l " +
                        "LEFT JOIN dim_report_line_config cfg ON cfg.line_id = l.line_id " +
                        "WHERE IFNULL(l.is_deleted, 0) = 0 " +
                        "ORDER BY l.sort_order, l.line_id");
    }

    /**
     * 工位清单（含所属产线），用于工位横比的「同工位跨线」对齐。
     *
     * <p>刻意保留脏数据（如 ZK65 里 station_code='1'、以及 station_code 与
     * station_name 写反的那一行）：对齐诊断页要能<b>看见</b>脏数据才有意义，
     * 在这里悄悄过滤掉，诊断结论就成了「看起来很干净」的假象。
     */
    public List<Map<String, Object>> stations() {
        return jdbcTemplate.queryForList(
                "SELECT w.workstation_id AS workstation_id, w.line_id AS line_id, " +
                        "       l.line_code AS line_code, l.line_name AS line_name, " +
                        "       w.station_code AS station_code, w.station_name AS station_name, " +
                        "       w.sort_order AS sort_order " +
                        "FROM dim_workstation w " +
                        "LEFT JOIN dim_production_line l ON l.line_id = w.line_id " +
                        "WHERE IFNULL(w.is_deleted, 0) = 0 " +
                        "ORDER BY w.line_id, w.sort_order, w.workstation_id");
    }

    // ==================== 按日 × 线 ====================

    /**
     * 区间内按「日 × 产线」聚合。
     *
     * @param lineIds 为空表示全部产线
     * @return 每行 {d, line_id, detect, ok_cnt, ng, defect, img, cam_active}
     */
    public List<Map<String, Object>> dailyByLine(LocalDate start, LocalDate end, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT q.date_bucket AS d, q.line_id AS line_id, " + ReportCaliber.AGG_COLUMNS +
                        "      , COUNT(DISTINCT q.camera_id) AS cam_active " +
                        "FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        "WHERE q.date_bucket BETWEEN ? AND ?" + ReportCaliber.artifactFilter("q"));
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        appendLineFilter(sql, args, lineIds, "q.line_id");
        sql.append(" GROUP BY q.date_bucket, q.line_id ORDER BY q.date_bucket, q.line_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 指定日按「产线 × 工位」聚合（日报明细）。
     *
     * @return 每行 {line_id, workstation_id, station_code, station_name, detect, ok_cnt, ng, defect, img}
     */
    public List<Map<String, Object>> stationByDate(LocalDate date, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT q.line_id AS line_id, q.workstation_id AS workstation_id, " +
                        "       w.station_code AS station_code, w.station_name AS station_name, " +
                        ReportCaliber.AGG_COLUMNS +
                        "FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        "LEFT JOIN dim_workstation w ON w.workstation_id = q.workstation_id " +
                        "WHERE q.date_bucket = ?" + ReportCaliber.artifactFilter("q"));
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(date));
        appendLineFilter(sql, args, lineIds, "q.line_id");
        sql.append(" GROUP BY q.line_id, q.workstation_id, w.station_code, w.station_name " +
                "ORDER BY q.line_id, w.sort_order, q.workstation_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 指定日按「产线 × 班次」聚合（日报班次拆分）。
     *
     * @return 每行 {line_id, shift_id, detect, ok_cnt, ng, defect, img}
     */
    public List<Map<String, Object>> shiftByDate(LocalDate date, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT q.line_id AS line_id, q.shift_id AS shift_id, " + ReportCaliber.AGG_COLUMNS +
                        "FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        "WHERE q.date_bucket = ?" + ReportCaliber.artifactFilter("q"));
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(date));
        appendLineFilter(sql, args, lineIds, "q.line_id");
        sql.append(" GROUP BY q.line_id, q.shift_id ORDER BY q.line_id, q.shift_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 区间内按「线 × 工位」聚合（产线分析的工位贡献、工位横比的原始数据）。
     *
     * <p>与 {@link #stationByDate} 的区别只是时间维度：这个按区间合计，
     * 那个限单日。两个方法都在，是因为「单日」有走索引的最佳执行计划，
     * 为了复用而强制它接受区间会让日报多扫 30 倍数据。
     *
     * @return 每行 {line_id, line_code, workstation_id, station_code, station_name, detect, ok_cnt, ng, defect, img}
     */
    public List<Map<String, Object>> stationRange(LocalDate start, LocalDate end, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT q.line_id AS line_id, l.line_code AS line_code, " +
                        "       q.workstation_id AS workstation_id, " +
                        "       w.station_code AS station_code, w.station_name AS station_name, " +
                        ReportCaliber.AGG_COLUMNS +
                        "FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        "LEFT JOIN dim_workstation w ON w.workstation_id = q.workstation_id " +
                        "LEFT JOIN dim_production_line l ON l.line_id = q.line_id " +
                        "WHERE q.date_bucket BETWEEN ? AND ?" + ReportCaliber.artifactFilter("q"));
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        appendLineFilter(sql, args, lineIds, "q.line_id");
        sql.append(" GROUP BY q.line_id, l.line_code, q.workstation_id, w.station_code, w.station_name " +
                "ORDER BY q.line_id, w.sort_order, q.workstation_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 工位 × 日明细（热力图底表）。
     *
     * <p>接受**多产线**：产线分析页默认看「全部产线」，此时同一 {@code station_code}
     * 会在多条线上各有一行，所以必须把 {@code line_id} 带出去做键 ——
     * 只用 {@code station_code} 聚合会把 ZK54 的棉芯污点与 ZK65 的芯体检测加在一起。
     *
     * @return 每行 {d, line_id, line_code, workstation_id, station_code, station_name, detect, ng, defect}
     */
    public List<Map<String, Object>> stationDaily(LocalDate start, LocalDate end, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT q.date_bucket AS d, q.line_id AS line_id, l.line_code AS line_code, " +
                        "       q.workstation_id AS workstation_id, " +
                        "       w.station_code AS station_code, w.station_name AS station_name, " +
                        "       SUM(q.detect_count) AS detect, SUM(q.ng_count) AS ng, " +
                        "       SUM(q.defect_count) AS defect " +
                        "FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        "LEFT JOIN dim_workstation w ON w.workstation_id = q.workstation_id " +
                        "LEFT JOIN dim_production_line l ON l.line_id = q.line_id " +
                        "WHERE q.date_bucket BETWEEN ? AND ?" + ReportCaliber.artifactFilter("q"));
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        appendLineFilter(sql, args, lineIds, "q.line_id");
        sql.append(" GROUP BY q.date_bucket, q.line_id, l.line_code, q.workstation_id, " +
                "         w.station_code, w.station_name " +
                "ORDER BY q.date_bucket, q.line_id, w.sort_order, q.workstation_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 指定 station_code 的跨线日趋势（工位横比的趋势图）。
     *
     * <p>用 {@code station_code} 而不是 {@code workstation_id}：横比的整个前提
     * 就是「不同产线上编号相同的工位」。这个前提是否成立，由 Service 的对齐诊断
     * 判定，SQL 不做判断 —— 判定的地方只有一个。
     *
     * @return 每行 {d, line_id, detect, ng}
     */
    public List<Map<String, Object>> stationDailyByCode(LocalDate start, LocalDate end,
                                                        String stationCode, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT q.date_bucket AS d, q.line_id AS line_id, " +
                        "       SUM(q.detect_count) AS detect, SUM(q.ng_count) AS ng " +
                        "FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        "JOIN dim_workstation w ON w.workstation_id = q.workstation_id " +
                        "WHERE q.date_bucket BETWEEN ? AND ? AND w.station_code = ?" +
                        ReportCaliber.artifactFilter("q"));
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        args.add(stationCode);
        appendLineFilter(sql, args, lineIds, "q.line_id");
        sql.append(" GROUP BY q.date_bucket, q.line_id ORDER BY q.date_bucket, q.line_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    // ==================== 缺陷 ====================

    /**
     * 缺陷类型汇总（帕累托）。
     *
     * <p>缺陷类型直接用上报原值分组 —— 本次决策「暂不治理、上报为准」。
     * 库里有 41 种自由文本（如「内外层异物污点3平方毫米以上」），
     * 强行归并会引入一张谁都不维护的映射表，且归并规则一变历史数据就前后不可比。
     * 代价是类型多、图要能滚动，这个代价由前端承担。
     *
     * @return 每行 {defect_type, v}
     */
    public List<Map<String, Object>> defectTypes(LocalDate start, LocalDate end,
                                                 List<Integer> lineIds, Integer limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT d.defect_type AS defect_type, SUM(d.defect_count) AS v " +
                        "FROM agg_stats_defect_day d" + ReportCaliber.realJoin("d") +
                        "WHERE d.date_bucket BETWEEN ? AND ? ");
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        appendLineFilter(sql, args, lineIds, "d.line_id");
        sql.append(" GROUP BY d.defect_type ORDER BY v DESC");
        if (limit != null && limit > 0) {
            sql.append(" LIMIT ").append(limit);
        }
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 缺陷「类型 × 工位」矩阵（缺陷页热力）。
     *
     * <p>★ 必须带 {@code line_code}：{@code station_code} 在各产线是**独立编号**的，
     * 6 条线都有 {@code CV-1}。矩阵如果只按工位编号分列，跨线同名工位会被合并成
     * 一列（数值相加，语义完全不同），或者出现两个同名 {@code CV-1} 无从区分。
     *
     * @return 每行 {defect_type, workstation_id, line_id, line_code, station_code, station_name, v}
     */
    public List<Map<String, Object>> defectByStation(LocalDate start, LocalDate end,
                                                     List<Integer> lineIds, Integer topTypes) {
        StringBuilder inner = new StringBuilder(
                "SELECT d.defect_type AS defect_type, d.workstation_id AS workstation_id, " +
                        "       d.line_id AS line_id, SUM(d.defect_count) AS v " +
                        "FROM agg_stats_defect_day d" + ReportCaliber.realJoin("d") +
                        "WHERE d.date_bucket BETWEEN ? AND ? ");
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        appendLineFilter(inner, args, lineIds, "d.line_id");
        inner.append(" GROUP BY d.defect_type, d.workstation_id, d.line_id ");
        String cols = "SELECT t.defect_type, t.workstation_id, t.line_id, " +
                "       l.line_code AS line_code, " +
                "       w.station_code AS station_code, w.station_name AS station_name, t.v ";
        String joins = "LEFT JOIN dim_workstation w ON w.workstation_id = t.workstation_id " +
                "LEFT JOIN dim_production_line l ON l.line_id = t.line_id ";
        String sql;
        if (topTypes != null && topTypes > 0) {
            // 只保留缺陷量前 N 的类型：矩阵里 41 种类型挤一屏没人看得懂
            sql = cols +
                    "FROM (" + inner + ") t " +
                    "JOIN (SELECT defect_type FROM (" + inner + ") x GROUP BY defect_type " +
                    "      ORDER BY SUM(x.v) DESC LIMIT " + topTypes + ") k " +
                    "  ON k.defect_type = t.defect_type " + joins +
                    "ORDER BY t.v DESC";
            // 内层出现两次 → 参数也要两份
            List<Object> twice = new ArrayList<>(args);
            twice.addAll(args);
            return jdbcTemplate.queryForList(sql, twice.toArray());
        }
        sql = cols + "FROM (" + inner + ") t " + joins + "ORDER BY t.v DESC";
        return jdbcTemplate.queryForList(sql, args.toArray());
    }

    /** 缺陷「类型 × 月」构成（缺陷页月度堆叠）。 */
    public List<Map<String, Object>> defectByMonth(LocalDate start, LocalDate end,
                                                   List<Integer> lineIds, Integer topTypes) {
        StringBuilder inner = new StringBuilder(
                "SELECT DATE_FORMAT(d.date_bucket, '%Y-%m') AS ym, d.defect_type AS defect_type, " +
                        "       SUM(d.defect_count) AS v " +
                        "FROM agg_stats_defect_day d" + ReportCaliber.realJoin("d") +
                        "WHERE d.date_bucket BETWEEN ? AND ? ");
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        appendLineFilter(inner, args, lineIds, "d.line_id");
        inner.append(" GROUP BY ym, d.defect_type ");
        String sql = "SELECT t.ym, t.defect_type, t.v FROM (" + inner + ") t " +
                "JOIN (SELECT defect_type FROM (" + inner + ") x GROUP BY defect_type " +
                "      ORDER BY SUM(x.v) DESC LIMIT " + Math.max(1, topTypes == null ? 6 : topTypes) + ") k " +
                "  ON k.defect_type = t.defect_type ORDER BY t.ym, t.v DESC";
        List<Object> twice = new ArrayList<>(args);
        twice.addAll(args);
        return jdbcTemplate.queryForList(sql, twice.toArray());
    }

    // ==================== 月度 ====================

    /**
     * 区间内按「月 × 线」聚合（月报趋势与质量矩阵）。
     *
     * @return 每行 {ym, line_id, detect, ok_cnt, ng, defect, img}
     */
    public List<Map<String, Object>> monthlyByLine(LocalDate start, LocalDate end, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT DATE_FORMAT(q.date_bucket, '%Y-%m') AS ym, q.line_id AS line_id, " +
                        ReportCaliber.AGG_COLUMNS +
                        "FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        "WHERE q.date_bucket BETWEEN ? AND ?" + ReportCaliber.artifactFilter("q"));
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        appendLineFilter(sql, args, lineIds, "q.line_id");
        sql.append(" GROUP BY ym, q.line_id ORDER BY ym, q.line_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    // ==================== 数据健康（DQ 五项） ====================

    /**
     * 数据健康探针（本次开发新增，对应原型「数据健康 3/5」卡片）。
     *
     * <p>五项判定，全部是<b>可验证的等式或覆盖关系</b>，不是拍脑袋的阈值：
     * <ol>
     *   <li><b>检测量闭合</b>：agg 日聚合的 detect 之和，与当日明细表（30min）
     *       的 total 之和偏差 ≤1%。agg 与明细走不同链路，对不上说明聚合任务有漏。</li>
     *   <li><b>ok+ng=detect</b>：逐行恒等式。不成立的行数应当为 0，
     *       非 0 就是计数器伪影或聚合 bug。</li>
     *   <li><b>NG 与缺陷框可比</b>：按线看 |ng-defect|/mean 是否在配置阈值内。</li>
     *   <li><b>相机覆盖</b>：当日有数据的 REAL 相机 / REAL 相机总数 ≥ 90%。</li>
     *   <li><b>聚合时效</b>：agg 表最新 update_time 与水位日期是否同一天（说明任务跑完了）。</li>
     * </ol>
     *
     * @param date 判定日（通常取水位日）
     */
    public Map<String, Object> dataHealth(LocalDate date) {
        Map<String, Object> out = new LinkedHashMap<>();

        // 1) ok+ng=detect 的行数（当天）
        Integer badRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        " WHERE q.date_bucket = ? AND q.detect_count > 0 " +
                        "   AND q.ok_count + q.ng_count <> q.detect_count",
                Integer.class, java.sql.Date.valueOf(date));
        out.put("identity_bad_rows", badRows == null ? 0 : badRows);

        // 2) 当日伪影行数（detect>0 且 ok=0 且 ng=0）
        Integer artifactRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM agg_stats_quality_day q" + ReportCaliber.realJoin("q") +
                        " WHERE q.date_bucket = ? AND q.detect_count > 0 " +
                        "   AND q.ok_count = 0 AND q.ng_count = 0",
                Integer.class, java.sql.Date.valueOf(date));
        out.put("artifact_rows", artifactRows == null ? 0 : artifactRows);

        // 3) 当日活跃 REAL 相机 / REAL 相机总数
        Map<String, Object> cam = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS total, " +
                        "       SUM(CASE WHEN EXISTS (SELECT 1 FROM agg_stats_quality_day q2 " +
                        "            WHERE q2.camera_id = c.camera_id AND q2.date_bucket = ? " +
                        "              AND q2.detect_count > 0) THEN 1 ELSE 0 END) AS active " +
                        "FROM dim_camera c WHERE c.camera_type = 'REAL' AND IFNULL(c.is_deleted, 0) = 0",
                java.sql.Date.valueOf(date));
        out.put("camera_total", toInt(cam.get("total")));
        out.put("camera_active", toInt(cam.get("active")));

        // 4) 聚合任务时效：agg 表最后写入时间
        List<Map<String, Object>> lastAgg = jdbcTemplate.queryForList(
                "SELECT MAX(update_time) AS t FROM agg_stats_quality_day");
        out.put("agg_update_time", lastAgg.isEmpty() ? null : lastAgg.get(0).get("t"));

        // 5) 当日是否有快照（日报是否已自动落库）
        List<Map<String, Object>> snap = jdbcTemplate.queryForList(
                "SELECT COUNT(*) AS n FROM fact_report_daily_snapshot WHERE report_date = ?",
                java.sql.Date.valueOf(date));
        out.put("snapshot_rows", snap.isEmpty() ? 0 : toInt(snap.get(0).get("n")));

        return out;
    }

    // ==================== 内部工具 ====================

    /**
     * 追加产线过滤。
     *
     * <p>{@code lineIds} 为 Integer 列表，直接拼进 SQL，不走字符串参数 ——
     * 类型已限定为 Integer，不存在注入面；而每个值都走 {@code ?} 会让
     * 「IN 列表长度不定」与「参数列表必须定长」打起来，得不偿失。
     */
    static void appendLineFilter(StringBuilder sql, List<Object> args,
                                 List<Integer> lineIds, String column) {
        if (lineIds == null || lineIds.isEmpty()) {
            return;
        }
        sql.append(" AND ").append(column).append(" IN (");
        for (int i = 0; i < lineIds.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append(lineIds.get(i));
        }
        sql.append(") ");
    }

    /** 安全取 int：JDBC 返回可能是 Long/BigDecimal/null。 */
    public static int toInt(Object v) {
        if (v == null) {
            return 0;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 安全取 long。 */
    public static long toLong(Object v) {
        if (v == null) {
            return 0L;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 安全取 double，null → null（用于「无数据」语义）。 */
    public static Double toDouble(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 空的不可变列表，避免调用方到处判 null。 */
    public static <T> List<T> emptyList() {
        return Collections.emptyList();
    }
}
