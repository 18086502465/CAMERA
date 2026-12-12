package com.wms.analytics.report.infra;

import com.wms.analytics.report.app.ReportCaliber;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报表快照与配置的读写（2026-12-12 新增）。
 *
 * <p>与 {@link ReportCenterRepository} 的分工：那个只读聚合表（口径的现实来源），
 * 这个读写<b>我们自己的入库表</b>（口径的固化结果）。
 *
 * <h3>锁版语义（本次决策：日报自动保存，点开即可看到当日真实数据）</h3>
 * <ul>
 *   <li><b>当日</b> —— 每次请求实时算，不写库（一天的数据每分钟都在变，
 *       落库只会产生一堆互相矛盾的中间态）；</li>
 *   <li><b>次日 00:10</b> —— 定时任务把前一天物化成快照并 {@code locked_at=当天}，
 *       页面标「已锁」，此后读快照、不再重算；</li>
 *   <li><b>已锁不可改</b> —— 应用层第一道（本类的 {@link #replaceDraft} 只删草稿行），
 *       数据层第二道（{@code trg_report_daily_snapshot_bu} 触发器），
 *       两道都在、单道被绕过也不会写坏历史。</li>
 * </ul>
 *
 * <p><b>为什么「自动」而不是「人工点锁」</b>：现场没有专职报表管理员。
 * 要求人每天点一次「锁定」，结果一定是某天忘记点、那一天就永远停在草稿态，
 * 而草稿态的行下次重算会被覆盖 —— 历史就这样无声地变了。
 * 自动锁的唯一代价是「当天想看变动必须等到次日」，这在日报场景里是可接受的：
 * 当天数据本来就没走完。
 */
@Repository
public class ReportSnapshotRepository {

    private static final Logger log = LoggerFactory.getLogger(ReportSnapshotRepository.class);

    private static final String TBL_DAILY = "fact_report_daily_snapshot";
    private static final String TBL_MONTHLY = "fact_report_monthly_snapshot";
    private static final String TBL_CONFIG = "dim_report_line_config";
    private static final String TBL_LOCK_LOG = "sys_report_lock_log";

    private final JdbcTemplate jdbcTemplate;

    public ReportSnapshotRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== 启动期建表 ====================

    /**
     * 建四张表（幂等）。
     *
     * <p><b>为什么不建触发器</b>：{@code CREATE TRIGGER ... BEGIN ... END} 体内含分号，
     * 经 JDBC 下发会被驱动当成多语句切分（除非开 allowMultiQueries，那又扩大攻击面）。
     * 触发器只放在 {@code sql/deploy/20_report_center.sql} 里由部署脚本执行；
     * 应用层的第一道保险（{@code replaceDraft} 只删草稿）与之等价，
     * 即使触发器缺失也不会写坏已锁数据。
     */
    public void ensureTables() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TBL_CONFIG + " (" +
                "config_id BIGINT NOT NULL AUTO_INCREMENT," +
                "line_id INT NOT NULL," +
                "line_code VARCHAR(32) NULL," +
                "line_name VARCHAR(100) NULL," +
                "ng_box_diff_pct DECIMAL(10,2) NOT NULL DEFAULT 10.00," +
                "min_sample INT NOT NULL DEFAULT 100," +
                "shift_split_enabled TINYINT NOT NULL DEFAULT 1," +
                "is_enabled TINYINT NOT NULL DEFAULT 1," +
                "remark VARCHAR(200) NULL," +
                "create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                "update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                "PRIMARY KEY (config_id)," +
                "UNIQUE KEY uk_line_id (line_id)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='产线报表配置（差异阈值按线）'");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TBL_DAILY + " (" +
                "id BIGINT NOT NULL AUTO_INCREMENT," +
                "report_date DATE NOT NULL," +
                "scope VARCHAR(16) NOT NULL," +
                "line_id INT NOT NULL DEFAULT 0," +
                "line_code VARCHAR(32) NULL," +
                "line_name VARCHAR(100) NULL," +
                "workstation_id INT NOT NULL DEFAULT 0," +
                "station_code VARCHAR(32) NULL," +
                "station_name VARCHAR(100) NULL," +
                "detect_count BIGINT NOT NULL DEFAULT 0," +
                "ok_count BIGINT NOT NULL DEFAULT 0," +
                "ng_count BIGINT NOT NULL DEFAULT 0," +
                "defect_count BIGINT NOT NULL DEFAULT 0," +
                "image_count BIGINT NOT NULL DEFAULT 0," +
                "ng_rate_kilo DECIMAL(10,2) NULL," +
                "defect_density DECIMAL(10,4) NULL," +
                "ng_box_diff_pct DECIMAL(10,2) NULL," +
                "diff_threshold_pct DECIMAL(10,2) NULL," +
                "diff_alert TINYINT NOT NULL DEFAULT 0," +
                "camera_total INT NOT NULL DEFAULT 0," +
                "camera_online INT NOT NULL DEFAULT 0," +
                "caliber_version INT NOT NULL DEFAULT 2," +
                "lock_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO'," +
                "locked_at DATETIME NULL," +
                "create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                "update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                "PRIMARY KEY (id)," +
                "UNIQUE KEY uk_date_scope_line_ws (report_date, scope, line_id, workstation_id)," +
                "KEY idx_date_scope (report_date, scope)," +
                "KEY idx_line_date (line_id, report_date)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='报表中心-日报快照（计数口径）'");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TBL_MONTHLY + " (" +
                "id BIGINT NOT NULL AUTO_INCREMENT," +
                "report_month CHAR(7) NOT NULL," +
                "scope VARCHAR(16) NOT NULL," +
                "line_id INT NOT NULL DEFAULT 0," +
                "line_code VARCHAR(32) NULL," +
                "line_name VARCHAR(100) NULL," +
                "detect_count BIGINT NOT NULL DEFAULT 0," +
                "ok_count BIGINT NOT NULL DEFAULT 0," +
                "ng_count BIGINT NOT NULL DEFAULT 0," +
                "defect_count BIGINT NOT NULL DEFAULT 0," +
                "image_count BIGINT NOT NULL DEFAULT 0," +
                "ng_rate_kilo DECIMAL(10,2) NULL," +
                "defect_density DECIMAL(10,4) NULL," +
                "covered_days INT NOT NULL DEFAULT 0," +
                "expected_days INT NOT NULL DEFAULT 0," +
                "active_days INT NOT NULL DEFAULT 0," +
                "caliber_version INT NOT NULL DEFAULT 2," +
                "locked_at DATETIME NULL," +
                "create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                "update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                "PRIMARY KEY (id)," +
                "UNIQUE KEY uk_month_scope_line (report_month, scope, line_id)," +
                "KEY idx_month (report_month)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='报表中心-月报快照（含覆盖率）'");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TBL_LOCK_LOG + " (" +
                "log_id BIGINT NOT NULL AUTO_INCREMENT," +
                "report_type VARCHAR(16) NOT NULL," +
                "period_key VARCHAR(16) NOT NULL," +
                "scope VARCHAR(16) NULL," +
                "line_id INT NOT NULL DEFAULT 0," +
                "action VARCHAR(16) NOT NULL," +
                "operator VARCHAR(64) NULL," +
                "affected_rows INT NOT NULL DEFAULT 0," +
                "remark VARCHAR(255) NULL," +
                "create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                "PRIMARY KEY (log_id)," +
                "KEY idx_type_period (report_type, period_key)," +
                "KEY idx_create_time (create_time)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='报表锁版与重算审计'");

        seedConfigs();
    }

    /**
     * 为还没配置行的产线补默认配置（幂等）。
     *
     * <p>默认阈值 10%：ZK65 九工位串联，NG 与框数通常 5% 内一致；
     * ZK06/ZK22 两工位单机位判定更粗，实测差异可到 8~12%。10% 能覆盖后者
     * 又不会被前者日常波动持续触发 —— 是折中值，不是标准值，现场按线调。
     */
    private void seedConfigs() {
        try {
            jdbcTemplate.update(
                    "INSERT INTO " + TBL_CONFIG +
                            "(line_id, line_code, line_name, ng_box_diff_pct, min_sample, is_enabled, remark) " +
                            "SELECT l.line_id, l.line_code, l.line_name, 10.00, 100, 1, '默认阈值，现场按线调整' " +
                            "FROM dim_production_line l " +
                            "WHERE IFNULL(l.is_deleted, 0) = 0 " +
                            "  AND NOT EXISTS (SELECT 1 FROM " + TBL_CONFIG + " c WHERE c.line_id = l.line_id)");
            // 无 REAL 相机的线直接标为不进报表，免得页面上出现一屏 0 再去解释
            jdbcTemplate.update(
                    "UPDATE " + TBL_CONFIG + " c SET c.is_enabled = 0, " +
                            "c.remark = '全线相机均为 TEST 类型，无 REAL 生产数据' " +
                            "WHERE c.is_enabled = 1 AND NOT EXISTS (" +
                            "  SELECT 1 FROM dim_camera dc WHERE dc.line_id = c.line_id " +
                            "    AND dc.camera_type = 'REAL' AND IFNULL(dc.is_deleted, 0) = 0)");
        } catch (Exception e) {
            log.warn("[report] 产线报表配置种子写入失败（页面会回退默认阈值 10%）: {}", e.getMessage());
        }
    }

    // ==================== 配置 ====================

    /** 全部产线配置，key=line_id。 */
    public Map<Integer, Map<String, Object>> lineConfigs() {
        Map<Integer, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "SELECT line_id, line_code, line_name, ng_box_diff_pct, min_sample, " +
                        "       shift_split_enabled, is_enabled, remark, update_time " +
                        "FROM " + TBL_CONFIG + " ORDER BY line_id")) {
            Object id = row.get("line_id");
            if (id instanceof Number) {
                out.put(((Number) id).intValue(), row);
            }
        }
        return out;
    }

    /**
     * 更新单条产线配置（只改阈值与开关，不改 line_code/line_name —— 那两个是冗余快照，
     * 以 dim_production_line 为准，在这里改会造成两处不一致）。
     */
    public int updateLineConfig(int lineId, Double diffPct, Integer minSample,
                                Integer isEnabled, String remark) {
        List<String> sets = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        if (diffPct != null) {
            sets.add("ng_box_diff_pct = ?");
            args.add(diffPct);
        }
        if (minSample != null) {
            sets.add("min_sample = ?");
            args.add(minSample);
        }
        if (isEnabled != null) {
            sets.add("is_enabled = ?");
            args.add(isEnabled);
        }
        if (remark != null) {
            sets.add("remark = ?");
            args.add(remark);
        }
        if (sets.isEmpty()) {
            return 0;
        }
        args.add(lineId);
        return jdbcTemplate.update("UPDATE " + TBL_CONFIG + " SET " + String.join(", ", sets) +
                " WHERE line_id = ?", args.toArray());
    }

    // ==================== 日报快照 ====================

    /** 某日是否已有「已锁」快照。 */
    public boolean isLocked(LocalDate date) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + TBL_DAILY +
                        " WHERE report_date = ? AND locked_at IS NOT NULL AND caliber_version = ?",
                Integer.class, java.sql.Date.valueOf(date), ReportCaliber.CURRENT_VERSION);
        return n != null && n > 0;
    }

    /** 读某日某 scope 的快照。 */
    public List<Map<String, Object>> loadDaily(LocalDate date, String scope) {
        return jdbcTemplate.queryForList(
                "SELECT * FROM " + TBL_DAILY +
                        " WHERE report_date = ? AND scope = ? AND caliber_version = ?" +
                        " ORDER BY line_id, workstation_id",
                java.sql.Date.valueOf(date), scope, ReportCaliber.CURRENT_VERSION);
    }

    /** 读区间内产线级快照（概览趋势用）。 */
    public List<Map<String, Object>> loadDailyRange(LocalDate start, LocalDate end, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT * FROM " + TBL_DAILY +
                        " WHERE report_date BETWEEN ? AND ? AND scope = 'LINE' AND caliber_version = ?");
        List<Object> args = new ArrayList<>();
        args.add(java.sql.Date.valueOf(start));
        args.add(java.sql.Date.valueOf(end));
        args.add(ReportCaliber.CURRENT_VERSION);
        ReportCenterRepository.appendLineFilter(sql, args, lineIds, "line_id");
        sql.append(" ORDER BY report_date, line_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 用新算的行覆盖某日<b>草稿</b>快照，已锁行原样保留。
     *
     * <p>这是「已锁不可改」的第一道保险：删的条件里带 {@code locked_at IS NULL}，
     * 已锁行连删都删不掉，自然不会被重插覆盖。
     *
     * @return 写入行数
     */
    public int replaceDraft(LocalDate date, List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        jdbcTemplate.update("DELETE FROM " + TBL_DAILY +
                        " WHERE report_date = ? AND caliber_version = ? AND locked_at IS NULL",
                java.sql.Date.valueOf(date), ReportCaliber.CURRENT_VERSION);

        String sql = "INSERT INTO " + TBL_DAILY +
                "(report_date, scope, line_id, line_code, line_name, workstation_id, station_code, station_name," +
                " detect_count, ok_count, ng_count, defect_count, image_count, ng_rate_kilo, defect_density," +
                " ng_box_diff_pct, diff_threshold_pct, diff_alert, camera_total, camera_online," +
                " caliber_version, lock_mode, locked_at) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

        List<Object[]> batch = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            batch.add(new Object[]{
                    java.sql.Date.valueOf(date),
                    str(r.get("scope"), "LINE"),
                    ReportCenterRepository.toInt(r.get("line_id")),
                    r.get("line_code"),
                    r.get("line_name"),
                    ReportCenterRepository.toInt(r.get("workstation_id")),
                    r.get("station_code"),
                    r.get("station_name"),
                    ReportCenterRepository.toLong(r.get("detect_count")),
                    ReportCenterRepository.toLong(r.get("ok_count")),
                    ReportCenterRepository.toLong(r.get("ng_count")),
                    ReportCenterRepository.toLong(r.get("defect_count")),
                    ReportCenterRepository.toLong(r.get("image_count")),
                    r.get("ng_rate_kilo"),
                    r.get("defect_density"),
                    r.get("ng_box_diff_pct"),
                    r.get("diff_threshold_pct"),
                    ReportCenterRepository.toInt(r.get("diff_alert")),
                    ReportCenterRepository.toInt(r.get("camera_total")),
                    ReportCenterRepository.toInt(r.get("camera_online")),
                    ReportCaliber.CURRENT_VERSION,
                    r.get("lock_mode") == null ? "AUTO" : r.get("lock_mode"),
                    r.get("locked_at")
            });
        }
        jdbcTemplate.batchUpdate(sql, batch);
        return batch.size();
    }

    /** 把某日全部草稿行锁上（自动锁）。已锁行不受影响。 */
    public int lockDay(LocalDate date, String mode, String operator) {
        int n = jdbcTemplate.update(
                "UPDATE " + TBL_DAILY + " SET locked_at = NOW(), lock_mode = ? " +
                        "WHERE report_date = ? AND caliber_version = ? AND locked_at IS NULL",
                mode, java.sql.Date.valueOf(date), ReportCaliber.CURRENT_VERSION);
        if (n > 0) {
            logLock("DAILY", date.toString(), null, 0, "LOCK", operator, n,
                    "自动落库锁版（" + mode + "）");
        }
        return n;
    }

    /** 最近有快照的日期列表（升序），用于判断覆盖率与补算范围。 */
    public List<LocalDate> snapshotDates(LocalDate start, LocalDate end) {
        List<LocalDate> out = new ArrayList<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "SELECT DISTINCT report_date FROM " + TBL_DAILY +
                        " WHERE report_date BETWEEN ? AND ? AND scope = 'LINE' AND caliber_version = ? " +
                        "ORDER BY report_date",
                java.sql.Date.valueOf(start), java.sql.Date.valueOf(end), ReportCaliber.CURRENT_VERSION)) {
            Object v = row.get("report_date");
            if (v instanceof java.sql.Date) {
                out.add(((java.sql.Date) v).toLocalDate());
            } else if (v instanceof LocalDate) {
                out.add((LocalDate) v);
            }
        }
        return out;
    }

    /** 某日已锁快照的统计（页面顶部「已锁」徽标用）。 */
    public Map<String, Object> lockState(LocalDate date) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT COUNT(*) AS total, " +
                        "       SUM(CASE WHEN locked_at IS NOT NULL THEN 1 ELSE 0 END) AS locked, " +
                        "       MIN(locked_at) AS first_lock " +
                        "FROM " + TBL_DAILY + " WHERE report_date = ? AND caliber_version = ?",
                java.sql.Date.valueOf(date), ReportCaliber.CURRENT_VERSION);
        Map<String, Object> r = rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
        out.put("total_rows", ReportCenterRepository.toInt(r.get("total")));
        out.put("locked_rows", ReportCenterRepository.toInt(r.get("locked")));
        out.put("locked", ReportCenterRepository.toInt(r.get("locked")) > 0);
        out.put("first_lock_at", r.get("first_lock"));
        return out;
    }

    // ==================== 月报快照 ====================

    /** 读区间内的月报快照（产线级）。 */
    public List<Map<String, Object>> loadMonthly(String startMonth, String endMonth, List<Integer> lineIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT * FROM " + TBL_MONTHLY +
                        " WHERE report_month BETWEEN ? AND ? AND scope = 'LINE' AND caliber_version = ?");
        List<Object> args = new ArrayList<>();
        args.add(startMonth);
        args.add(endMonth);
        args.add(ReportCaliber.CURRENT_VERSION);
        ReportCenterRepository.appendLineFilter(sql, args, lineIds, "line_id");
        sql.append(" ORDER BY report_month, line_id");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /** 覆盖写入某月的月报快照（先删该月全量再插；月报可由定时任务重算）。 */
    public int replaceMonthly(String month, List<Map<String, Object>> rows) {
        jdbcTemplate.update("DELETE FROM " + TBL_MONTHLY +
                " WHERE report_month = ? AND caliber_version = ?", month, ReportCaliber.CURRENT_VERSION);
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        String sql = "INSERT INTO " + TBL_MONTHLY +
                "(report_month, scope, line_id, line_code, line_name, detect_count, ok_count, ng_count," +
                " defect_count, image_count, ng_rate_kilo, defect_density, covered_days, expected_days," +
                " active_days, caliber_version, locked_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        List<Object[]> batch = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            batch.add(new Object[]{
                    month,
                    str(r.get("scope"), "LINE"),
                    ReportCenterRepository.toInt(r.get("line_id")),
                    r.get("line_code"),
                    r.get("line_name"),
                    ReportCenterRepository.toLong(r.get("detect_count")),
                    ReportCenterRepository.toLong(r.get("ok_count")),
                    ReportCenterRepository.toLong(r.get("ng_count")),
                    ReportCenterRepository.toLong(r.get("defect_count")),
                    ReportCenterRepository.toLong(r.get("image_count")),
                    r.get("ng_rate_kilo"),
                    r.get("defect_density"),
                    ReportCenterRepository.toInt(r.get("covered_days")),
                    ReportCenterRepository.toInt(r.get("expected_days")),
                    ReportCenterRepository.toInt(r.get("active_days")),
                    ReportCaliber.CURRENT_VERSION,
                    r.get("locked_at")
            });
        }
        jdbcTemplate.batchUpdate(sql, batch);
        return batch.size();
    }

    // ==================== 审计 ====================

    /** 写一条锁版/重算审计。失败只记日志，不影响主流程。 */
    public void logLock(String type, String periodKey, String scope, int lineId,
                        String action, String operator, int affected, String remark) {
        try {
            jdbcTemplate.update(
                    "INSERT INTO " + TBL_LOCK_LOG +
                            "(report_type, period_key, scope, line_id, action, operator, affected_rows, remark) " +
                            "VALUES (?,?,?,?,?,?,?,?)",
                    type, periodKey, scope, lineId, action, operator, affected, remark);
        } catch (Exception e) {
            log.warn("[report] 锁版审计写入失败（不影响报表本身）: {}", e.getMessage());
        }
    }

    /** 最近的锁版记录。 */
    public List<Map<String, Object>> lockLogs(int limit) {
        int n = limit <= 0 ? 20 : Math.min(limit, 200);
        return jdbcTemplate.queryForList(
                "SELECT log_id, report_type, period_key, scope, line_id, action, operator, " +
                        "       affected_rows, remark, create_time " +
                        "FROM " + TBL_LOCK_LOG + " ORDER BY log_id DESC LIMIT " + n);
    }

    private static String str(Object v, String dft) {
        if (v == null) {
            return dft;
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? dft : s;
    }
}
