package com.wms.system.infra.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 表行数红线守卫仓储（2026-12-11 新增）。
 *
 * <p><b>需求（2026-12-11 用户拍板）</b>：各表数据<b>尽量</b>不超过 100 万行（软上限只告警），
 * <b>不能</b>超过 200 万行（硬上限，备份后裁剪最旧）；明细表保留期维持 31 天。
 *
 * <p><b>为什么放 system 域</b>：被守卫的表横跨 device（心跳）、defect（图片/框/批次/流水）、
 * iam（操作日志）、analytics（聚合表）四个域。守卫只做「读配置 + COUNT + 备份 + DELETE」，
 * 全部走 {@link JdbcTemplate} 原生 SQL，<b>不注入任何其他域的 Repository/Mapper</b> ——
 * 因此不触发 ArchUnit 铁律①（跨域不得依赖他人 infra）。表名来自
 * {@code sys_table_row_guard} 配置表，写入前必须过 {@link #SAFE_TABLE} 白名单。
 *
 * <p><b>备份表命名</b>：{@code bak_<原表名>_<yyyyMMddHHmm>}（12 位时间戳），
 * 结构用 {@code CREATE TABLE … LIKE} 复制（含全部索引），另加两列
 * {@code bak_time} / {@code bak_reason} 记录「什么时候、为什么」被备份。
 * 备份表同样受红线约束：超过 {@code backup_retain_days} 天整表 DROP。
 *
 * <p><b>裁剪顺序（不可颠倒）</b>：① 按 {@code retain_days} 删超期行（备份后）→
 * ② 若仍超 {@code hard_limit}，按时间列删最旧的行直到回到上限以下。
 * 两步都先备份再删，删的是「最旧」而不是「最多」，避免把高价值新数据裁掉。
 */
@Repository
public class TableRowGuardRepository {

    /**
     * 表名白名单。
     *
     * <p>只允许「被守卫的表」与「按规则生成的备份表」两种形态，杜绝拼接注入与误 DROP。
     * 备份表名里的时间戳固定 10 位（yyyyMMddHH）。
     */
    private static final Pattern SAFE_TABLE =
            Pattern.compile("^[a-z][a-z0-9_]{2,99}$");

    /**
     * 备份表名白名单。
     *
     * <p>形态固定为 {@code bak_<原表名>_<yyyyMMddHHmm>}，时间戳 <b>12 位</b>
     * （4 位年 + 2 位月 + 2 位日 + 2 位时 + 2 位分）。
     * 原表名部分至少 3 个字符，杜绝 {@code bak_a_...} 这类过短名。
     */
    private static final Pattern SAFE_BACKUP_TABLE =
            Pattern.compile("^bak_[a-z][a-z0-9_]{2,80}_\\d{12}$");

    private final JdbcTemplate jdbcTemplate;

    public TableRowGuardRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== 配置读取 ====================

    /** 读取所有启用的守卫配置 */
    public List<Map<String, Object>> listGuards() {
        return jdbcTemplate.queryForList(
                "SELECT guard_id AS guardId, table_name AS tableName, time_column AS timeColumn,"
                        + " soft_limit AS softLimit, hard_limit AS hardLimit, retain_days AS retainDays,"
                        + " backup_retain_days AS backupRetainDays, backup_enabled AS backupEnabled,"
                        + " is_enabled AS isEnabled, remark, last_check_time AS lastCheckTime,"
                        + " last_check_rows AS lastCheckRows"
                        + " FROM sys_table_row_guard WHERE is_enabled = 1 ORDER BY guard_id");
    }

    /** 更新巡检结果（下次巡检可据此判断趋势） */
    public int updateCheckResult(long guardId, long rows) {
        return jdbcTemplate.update(
                "UPDATE sys_table_row_guard SET last_check_time = NOW(), last_check_rows = ? WHERE guard_id = ?",
                rows, guardId);
    }

    // ==================== 行数与存在性 ====================

    /** 表是否真实存在（查 INFORMATION_SCHEMA，不执行 DDL） */
    public boolean tableExists(String tableName) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                Integer.class, tableName);
        return n != null && n > 0;
    }

    /**
     * 精确行数（{@code COUNT(1)}）。
     *
     * <p>★ 2026-12-22：日常巡检<b>不再调用本方法</b>（见 {@link #estimateRows}）——
     * 现场 12-22 03:10 守卫在 {@code defect_image_box}/{@code camera_images} 上
     * {@code COUNT(1)} 全表扫 148 万/144 万行，与凌晨灌图争 IO 超时失败。
     * 现在只在两种低频场合做精确计数：① 估算超过硬上限需裁剪前复核；② 备份裁剪前判定待删 0 行。
     */
    public long countRows(String tableName) {
        assertSafeTable(tableName);
        Long n = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM " + tableName, Long.class);
        return n == null ? 0L : n;
    }

    /**
     * 估算行数（2026-12-22 新增）：读 {@code information_schema.TABLES.TABLE_ROWS}，<b>不扫表</b>。
     *
     * <p>InnoDB 的 TABLE_ROWS 是采样统计值，误差通常在 ±10%~20%（且 DDL/大删后可能滞后），
     * 因此只用于「远离红线时的日常巡检」与「软上限告警」；估算超过硬上限（200 万）时
     * 调用方会用 {@link #countRows} 精确复核后再决定是否裁剪，估算偏高不会误删数据。
     *
     * @return 估算行数；表不存在或取不到统计值时返回 {@code -1}（调用方回退精确 COUNT）
     */
    public long estimateRows(String tableName) {
        assertSafeTable(tableName);
        List<Long> rows = jdbcTemplate.queryForList(
                "SELECT CAST(TABLE_ROWS AS SIGNED) FROM information_schema.TABLES"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                Long.class, tableName);
        if (rows.isEmpty() || rows.get(0) == null) {
            return -1L;
        }
        return rows.get(0);
    }

    // ==================== 备份 ====================

    /**
     * 创建备份表（结构同源表 + 两列元数据），幂等。
     *
     * <p>表名 {@code bak_<源表>_<yyyyMMddHHmm>}，时间戳精确到分钟 ——
     * 守卫任务每天跑一次，分钟级足以区分同一天的多轮（手动触发 + 定时）。
     *
     * @return 备份表名
     */
    public String ensureBackupTable(String sourceTable, LocalDateTime stamp) {
        assertSafeTable(sourceTable);
        String backup = "bak_" + sourceTable + "_"
                + stamp.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmm"));
        assertSafeBackupTable(backup);
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + backup + " LIKE " + sourceTable);
        addColumnQuiet(backup, "bak_time", "ALTER TABLE " + backup + " ADD COLUMN bak_time DATETIME NULL");
        addColumnQuiet(backup, "bak_reason", "ALTER TABLE " + backup + " ADD COLUMN bak_reason VARCHAR(200) NULL");
        return backup;
    }

    /**
     * 把「将被删除的行」备份进备份表。
     *
     * <p>用 {@code INSERT … SELECT} 一条语句搬移，不在 Java 里逐行读 ——
     * 一次可能涉及几十万行，逐行会撑爆内存并拖长事务。
     *
     * @param whereClause 形如 {@code "capture_time < ?"}，由调用方拼装（参数化）
     * @return 备份行数
     */
    public int backupRows(String sourceTable, String backupTable, String whereClause,
                          List<Object> params, String reason) {
        assertSafeTable(sourceTable);
        assertSafeBackupTable(backupTable);

        // 显式列清单：源表未来补列时，SELECT * 会与备份表列序错位
        List<String> cols = listColumns(sourceTable);
        if (cols.isEmpty()) {
            return 0;
        }
        String colList = String.join(", ", cols);

        // ★ 2026-12-14 修复（P0，长期静默失败）：
        //   SQL 的占位符顺序是「INSERT 的 bak_time, bak_reason」在前、「WHERE 的 ?」在后
        //   （见下方 INSERT ... SELECT colList, ?, ? FROM ... WHERE ...），
        //   所以 args 必须按同一顺序拼装：[bak_time, reason] + whereParams。
        //
        //   原实现写成 `new ArrayList<>(params)` 再 add —— 即 whereParams 在最前，
        //   于是 WHERE `report_time < ?` 收到的是中文字符串「超保留期 31 天」，
        //   MySQL 报 "Incorrect datetime value" → 事务回滚 → 备份与裁剪全部不执行。
        //   而 CREATE TABLE 是 DDL（隐式提交、不可回滚），结果每天留下一张 0 行空表，
        //   日志里只有一行 ERROR，从 12-11 上线起从未成功备份过（现场 bak_* 表全 0 行）。
        //   无 WHERE 时 params 为空，新旧写法等价 —— 这正是原有测试没拦住它的原因。
        List<Object> args = new ArrayList<>(params == null ? 0 : params.size() + 2);
        args.add(Timestamp.valueOf(LocalDateTime.now()));
        args.add(reason);
        if (params != null) {
            args.addAll(params);
        }

        return jdbcTemplate.update(
                "INSERT INTO " + backupTable + " (" + colList + ", bak_time, bak_reason)"
                        + " SELECT " + colList + ", ?, ? FROM " + sourceTable
                        + (whereClause == null || whereClause.isEmpty() ? "" : " WHERE " + whereClause),
                args.toArray());
    }

    /**
     * 按条件统计行数（备份前「有没有东西要备」的判定）。
     *
     * <p>2026-12-14 新增：{@code backupThenDelete} 在 0 行时<b>不应该</b>创建备份表 ——
     * 否则每天都会累积一张 0 行 {@code bak_*} 表（DDL 不可回滚，删不掉也裁不掉）。
     */
    public long countWhere(String sourceTable, String whereClause, List<Object> params) {
        assertSafeTable(sourceTable);
        Long n = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM " + sourceTable
                        + (whereClause == null || whereClause.isEmpty() ? "" : " WHERE " + whereClause),
                Long.class, params == null ? new Object[0] : params.toArray());
        return n == null ? 0L : n;
    }

    /** 按条件删除（调用方必须先备份） */
    public int deleteRows(String sourceTable, String whereClause, List<Object> params) {
        assertSafeTable(sourceTable);
        return jdbcTemplate.update(
                "DELETE FROM " + sourceTable
                        + (whereClause == null || whereClause.isEmpty() ? "" : " WHERE " + whereClause),
                params.toArray());
    }

    /**
     * 取「按时间倒序第 offset 行」的时间值，作为裁剪水位。
     *
     * <p>调用方拿到水位后用 {@code WHERE time_col < 水位} 删 ——
     * <b>不能</b>把「子查询取水位」直接写进 DELETE：MySQL 不允许
     * 「删除的表同时出现在子查询里」（ERROR 1093），必须先查再删。
     *
     * @param offset 从新到旧跳过的行数（保留 offset+1 行）
     * @return 水位时间；表行数不足 offset+1 时返回 {@code null}（无需裁剪）
     */
    public Object watermarkAtOffset(String sourceTable, String timeColumn, long offset) {
        assertSafeTable(sourceTable);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT " + timeColumn + " AS t FROM " + sourceTable
                        + " WHERE " + timeColumn + " IS NOT NULL"
                        + " ORDER BY " + timeColumn + " DESC LIMIT 1 OFFSET ?",
                Math.max(0L, offset));
        return rows.isEmpty() ? null : rows.get(0).get("t");
    }

    /** 取「最旧一行」的时间（裁剪前的备份范围判定用） */
    public Object oldestTime(String sourceTable, String timeColumn) {
        assertSafeTable(sourceTable);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT MIN(" + timeColumn + ") AS t FROM " + sourceTable);
        return rows.isEmpty() ? null : rows.get(0).get("t");
    }

    // ==================== 备份表清理 ====================

    /** 列出某源表的所有备份表（按名字升序，名字里的时间戳天然有序） */
    public List<String> listBackupTables(String sourceTable) {
        assertSafeTable(sourceTable);
        String prefix = "bak_" + sourceTable + "_";
        List<String> all = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM information_schema.TABLES"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME LIKE ?"
                        + " ORDER BY TABLE_NAME", String.class, prefix + "%");
        List<String> result = new ArrayList<>();
        for (String t : all) {
            if (SAFE_BACKUP_TABLE.matcher(t).matches()) {
                result.add(t);
            }
        }
        return result;
    }

    /**
     * 解析备份表名里的时间戳，解析失败返回 null（调用方跳过，绝不误删）。
     *
     * <p>入参为 null 或不符合白名单时<b>必须</b>返回 null 而不是抛异常 ——
     * 调用方（清理超期备份表）是循环处理，抛异常会中断整张表的清理。
     */
    public LocalDateTime parseBackupStamp(String backupTable) {
        if (backupTable == null || !SAFE_BACKUP_TABLE.matcher(backupTable).matches()) {
            return null;
        }
        String stamp = backupTable.substring(backupTable.length() - 12);
        try {
            return LocalDateTime.parse(stamp, java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmm"));
        } catch (Exception e) {
            return null;
        }
    }

    /** DROP 备份表（白名单校验后执行） */
    public void dropBackupTable(String backupTable) {
        assertSafeBackupTable(backupTable);
        jdbcTemplate.execute("DROP TABLE IF EXISTS " + backupTable);
    }

    // ==================== 工具 ====================

    /** 源表列清单（排除备份元数据列） */
    public List<String> listColumns(String tableName) {
        assertSafeTable(tableName);
        return jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?"
                        + " AND COLUMN_NAME NOT IN ('bak_time','bak_reason')"
                        + " ORDER BY ORDINAL_POSITION",
                String.class, tableName);
    }

    /** 补列（失败静默，由后续 SQL 暴露真实错误） */
    private void addColumnQuiet(String tableName, String columnName, String ddl) {
        try {
            Integer n = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM information_schema.COLUMNS"
                            + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                    Integer.class, tableName, columnName);
            if (n == null || n == 0) {
                jdbcTemplate.execute(ddl);
            }
        } catch (Exception ignored) {
            // 兼容老库补齐，失败时由后续 SQL 暴露真实错误
        }
    }

    /** 表名白名单校验，非法直接抛错（绝不静默放过） */
    public static void assertSafeTable(String tableName) {
        if (tableName == null || !SAFE_TABLE.matcher(tableName).matches()) {
            throw new IllegalArgumentException("非法表名（未通过白名单）: " + tableName);
        }
    }

    /** 备份表名白名单校验 */
    public static void assertSafeBackupTable(String tableName) {
        if (tableName == null || !SAFE_BACKUP_TABLE.matcher(tableName).matches()) {
            throw new IllegalArgumentException("非法备份表名（未通过白名单）: " + tableName);
        }
    }

    /** 巡检结果汇总（供任务日志与接口回显） */
    public static Map<String, Object> newStat() {
        return new LinkedHashMap<>();
    }
}
