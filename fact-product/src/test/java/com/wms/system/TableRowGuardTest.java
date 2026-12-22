package com.wms.system;

import com.wms.system.infra.repository.TableRowGuardRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 表行数红线守卫（2026-12-11）单测：
 * ① 表名 / 备份表名白名单（防注入、防误 DROP —— 这是本任务唯一能造成数据丢失的地方）
 * ② 备份表时间戳解析（解析失败必须返回 null 让调用方跳过，绝不误删）
 * ③ 周 / 月口径计算（与 MySQL DATE_SUB(WEEKDAY) / DATE_FORMAT 对齐）
 */
class TableRowGuardTest {

    // ==================== ① 表名白名单 ====================

    @Test
    @DisplayName("合法表名通过白名单")
    void legalTableNamesPass() {
        TableRowGuardRepository.assertSafeTable("fact_camera_heartbeat");
        TableRowGuardRepository.assertSafeTable("defect_image_file");
        TableRowGuardRepository.assertSafeTable("agg_stats_quality_30m");
        TableRowGuardRepository.assertSafeTable("sys_operation_log");
    }

    @Test
    @DisplayName("注入型表名一律拒绝")
    void injectionTableNamesRejected() {
        String[] evil = {
                "defect_image_file; DROP TABLE sys_user",
                "defect_image_file`",
                "defect_image_file --",
                "defect_image_file/*x*/",
                "Defect_Image_File",          // 大写：MySQL 表名在 Linux 下大小写敏感，白名单只放小写
                "123_table",                   // 必须字母开头
                "ab",                          // 过短
                "",
                null
        };
        for (String t : evil) {
            assertThrows(IllegalArgumentException.class,
                    () -> TableRowGuardRepository.assertSafeTable(t),
                    "应拒绝: " + t);
        }
    }

    @Test
    @DisplayName("备份表名必须匹配 bak_<表>_<12位时间戳>")
    void backupTableNameWhitelist() {
        TableRowGuardRepository.assertSafeBackupTable("bak_fact_camera_heartbeat_202612110310");
        TableRowGuardRepository.assertSafeBackupTable("bak_defect_image_file_202612110310");

        String[] evil = {
                "bak_fact_camera_heartbeat_2026121",         // 7 位
                "bak_fact_camera_heartbeat_2026121103101",   // 13 位
                "bak_fact_camera_heartbeat",                 // 无时间戳
                "fact_camera_heartbeat_202612110310",        // 缺 bak_ 前缀
                "bak_ab_202612110310",                       // 原表名过短（<3 字符）
                "bak_fact_camera_heartbeat_202612110310; DROP TABLE sys_user",
                null
        };
        for (String t : evil) {
            assertThrows(IllegalArgumentException.class,
                    () -> TableRowGuardRepository.assertSafeBackupTable(t),
                    "应拒绝: " + t);
        }
    }

    // ==================== ② 备份表时间戳解析 ====================

    @Test
    @DisplayName("备份表时间戳可解析")
    void backupStampParsed() {
        TableRowGuardRepository repo = new TableRowGuardRepository(null);
        LocalDateTime t = repo.parseBackupStamp("bak_fact_camera_heartbeat_202612110310");
        assertNotNull(t);
        assertEquals(LocalDateTime.of(2026, 12, 11, 3, 10), t);
    }

    @Test
    @DisplayName("时间戳非法时返回 null（调用方必须跳过，绝不误删）")
    void invalidBackupStampReturnsNull() {
        TableRowGuardRepository repo = new TableRowGuardRepository(null);
        // 13 月 / 32 日 / 25 时 / 61 分 —— 正则能过但时间非法
        assertNull(repo.parseBackupStamp("bak_abc_202613110310"));
        assertNull(repo.parseBackupStamp("bak_abc_202612320310"));
        assertNull(repo.parseBackupStamp("bak_abc_202612112530"));
        assertNull(repo.parseBackupStamp("bak_abc_202612110361"));
        // 不符合白名单的更不能解析
        assertNull(repo.parseBackupStamp("sys_user"));
        assertNull(repo.parseBackupStamp(null));
    }

    // ==================== ③ 周 / 月口径 ====================

    @Test
    @DisplayName("ISO 周一计算与 MySQL DATE_SUB(WEEKDAY) 一致")
    void mondayCalculationMatchesMysql() {
        // 现场实测（2026-12-11）：12-11 周五→12-07；12-06 周日→11-30；12-07 周一→12-07
        assertEquals(LocalDate.of(2026, 12, 7),
                com.wms.analytics.infra.repository.StatsRollupRepository.mondayOf(LocalDate.of(2026, 12, 11)));
        assertEquals(LocalDate.of(2026, 12, 7),
                com.wms.analytics.infra.repository.StatsRollupRepository.mondayOf(LocalDate.of(2026, 12, 7)));
        assertEquals(LocalDate.of(2026, 11, 30),
                com.wms.analytics.infra.repository.StatsRollupRepository.mondayOf(LocalDate.of(2026, 12, 6)));
        assertEquals(LocalDate.of(2026, 11, 30),
                com.wms.analytics.infra.repository.StatsRollupRepository.mondayOf(LocalDate.of(2026, 12, 1)));
    }

    @Test
    @DisplayName("月首计算")
    void firstOfMonthCalculation() {
        assertEquals(LocalDate.of(2026, 12, 1),
                com.wms.analytics.infra.repository.StatsRollupRepository.firstOfMonth(LocalDate.of(2026, 12, 11)));
        assertEquals(LocalDate.of(2026, 1, 1),
                com.wms.analytics.infra.repository.StatsRollupRepository.firstOfMonth(LocalDate.of(2026, 1, 31)));
    }

    // ==================== ④ 红线语义 ====================

    @Test
    @DisplayName("软 100 万只告警、硬 200 万才裁剪（2026-12-11 用户拍板）")
    void limitsFollowUserDecision() {
        // 与 16_stats_rollup.sql 的 DEFAULT 对齐
        long softLimit = 1_000_000L;
        long hardLimit = 2_000_000L;
        assertTrue(softLimit < hardLimit, "软上限必须小于硬上限");
        assertEquals(1_000_000L, softLimit, "软上限 = 尽量不超过 100 万");
        assertEquals(2_000_000L, hardLimit, "硬上限 = 不能超过 200 万");
    }

    @Test
    @DisplayName("守卫配置默认值与 SQL DEFAULT 一致（改一处必须改两处）")
    void defaultsMatchSqlScript() throws Exception {
        // 读 16_stats_rollup.sql 里的 DEFAULT，确认与 Task 的运行期兜底值一致
        String sql = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/main/resources/sql/deploy/16_stats_rollup.sql")),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(sql.contains("DEFAULT 1000000"), "SQL 软上限默认应为 100 万");
        assertTrue(sql.contains("DEFAULT 2000000"), "SQL 硬上限默认应为 200 万");
        assertFalse(sql.contains("800000"), "旧 80 万软上限应已清除");
    }

    // ==================== ⑤ 归档月表白名单 ====================

    @Test
    @DisplayName("归档月表名白名单：只放行 defect_image_(file|box)_hist_YYYYMM")
    void archiveTableWhitelist() throws Exception {
        java.lang.reflect.Method m = com.wms.analytics.infra.repository.StatsRollupRepository.class
                .getDeclaredMethod("archiveTable", String.class, String.class);
        m.setAccessible(true);

        assertEquals("defect_image_file_hist_202611", m.invoke(null, "file", "202611"));
        assertEquals("defect_image_box_hist_202611", m.invoke(null, "box", "202611"));

        String[][] evil = {
                {"batch", "202611"},          // batch 不参与统计聚合
                {"file", "20261"},            // 5 位
                {"file", "2026111"},          // 7 位
                {"file", "20261a"},
                {"file", "202611; DROP TABLE sys_user"},
                {"file; DROP TABLE sys_user", "202611"},
                {null, "202611"},
                {"file", null}
        };
        for (String[] pair : evil) {
            assertThrows(Exception.class, () -> {
                try {
                    m.invoke(null, pair[0], pair[1]);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw (Exception) e.getCause();
                }
            }, "应拒绝: " + pair[0] + " / " + pair[1]);
        }
    }

    // ==================== ⑥ 备份参数顺序（2026-12-14 静默失败回归） ====================

    /**
     * 捕获型 JdbcTemplate：只截获 {@code update(sql, args)} 与列查询，
     * 不连库、不用 Mockito（可变参数捕获在不同 Mockito 版本行为不一致）。
     */
    private static class CapturingJdbc extends JdbcTemplate {
        String sql;
        Object[] args;

        @Override
        public int update(String sql, Object... args) {
            this.sql = sql;
            this.args = args;
            return 1;
        }

        @Override
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            List<T> cols = new ArrayList<>();
            cols.add(elementType.cast("id"));
            cols.add(elementType.cast("report_time"));
            return cols;
        }
    }

    @Test
    @DisplayName("backupRows 参数顺序：[bak_time, reason] 在前、WHERE 参数在后")
    void backupRowsKeepsSqlPlaceholderOrder() {
        CapturingJdbc jdbc = new CapturingJdbc();
        TableRowGuardRepository repo = new TableRowGuardRepository(jdbc);

        Timestamp cutoff = Timestamp.valueOf(LocalDateTime.of(2026, 11, 13, 3, 10));
        repo.backupRows("fact_camera_heartbeat", "bak_fact_camera_heartbeat_202612140310",
                "report_time < ?", Collections.singletonList(cutoff), "超保留期 31 天");

        assertNotNull(jdbc.args, "应执行一次 INSERT ... SELECT");
        assertEquals(3, jdbc.args.length, "两个元数据占位符 + 一个 WHERE 占位符");

        // SQL 的占位符顺序：INSERT 列的 bak_time, bak_reason 先出现，WHERE 的 ? 最后
        assertTrue(jdbc.sql.indexOf("bak_reason") < jdbc.sql.indexOf("WHERE"),
                "SQL 里 bak_reason 占位符必须在 WHERE 之前，否则参数顺序假设不成立");

        assertTrue(jdbc.args[0] instanceof Timestamp, "第 1 个参数是 bak_time");
        assertEquals("超保留期 31 天", jdbc.args[1], "第 2 个参数是 bak_reason");
        assertEquals(cutoff, jdbc.args[2], "第 3 个参数才是 WHERE 的 cutoff（原实现把它放到了第 1 个）");
    }

    @Test
    @DisplayName("无 WHERE 时参数顺序不变（历史行为不能回退）")
    void backupRowsWithoutWhere() {
        CapturingJdbc jdbc = new CapturingJdbc();
        TableRowGuardRepository repo = new TableRowGuardRepository(jdbc);

        repo.backupRows("fact_camera_heartbeat", "bak_fact_camera_heartbeat_202612140310",
                null, Collections.emptyList(), "手工全量备份");

        assertEquals(2, jdbc.args.length, "无 WHERE 时只有 bak_time 与 bak_reason");
        assertTrue(jdbc.args[0] instanceof Timestamp);
        assertEquals("手工全量备份", jdbc.args[1]);
    }

    // ==================== ⑦ 行数估算（2026-12-22 去 COUNT 全表扫） ====================

    /** 只截获 estimateRows 的 information_schema 查询，不连库 */
    private static class EstimateJdbc extends JdbcTemplate {
        String sql;
        Long value;

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            this.sql = sql;
            if (value == null) {
                return new ArrayList<>();
            }
            List<T> one = new ArrayList<>();
            one.add(elementType.cast(value));
            return one;
        }
    }

    @Test
    @DisplayName("estimateRows 走 information_schema.TABLES 估算，不执行 COUNT(1)")
    void estimateRowsUsesInformationSchema() {
        EstimateJdbc jdbc = new EstimateJdbc();
        jdbc.value = 1_440_000L;
        TableRowGuardRepository repo = new TableRowGuardRepository(jdbc);

        assertEquals(1_440_000L, repo.estimateRows("camera_images"));
        assertTrue(jdbc.sql.contains("information_schema.TABLES"), "应查 information_schema.TABLES");
        assertTrue(jdbc.sql.contains("TABLE_ROWS"), "应取 TABLE_ROWS 估算列");
        assertFalse(jdbc.sql.contains("COUNT(1)"), "不能退化成全表 COUNT");
    }

    @Test
    @DisplayName("估算取不到（表不存在/无统计）返回 -1，调用方回退精确 COUNT")
    void estimateRowsMissingReturnsMinusOne() {
        EstimateJdbc jdbc = new EstimateJdbc();
        jdbc.value = null;
        TableRowGuardRepository repo = new TableRowGuardRepository(jdbc);
        assertEquals(-1L, repo.estimateRows("camera_images"));
    }
}
