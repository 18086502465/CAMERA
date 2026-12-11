package com.wms.analytics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 心跳小时聚合（2026-12-11）SQL 契约测试。
 *
 * <p>本类不连库，只锁死「脚本与代码约定一致」这件事 —— 这些约定一旦漂移，
 * 后果都是**静默丢历史**（心跳明细 31 天后被守卫裁剪且无归档月表，
 * 聚合表是唯一历史），所以必须在测试里钉住：
 *
 * <ol>
 *   <li>小时表必须<b>开备份</b>（agg_stats_* 是 0，它必须是 1）—— 不可由明细重建；</li>
 *   <li>小时表必须进守卫配置，否则行数无人管；</li>
 *   <li>16 号脚本的任务表必须有 {@code heartbeat_rows} 列，否则结任务 SQL 直接报错；</li>
 *   <li>17 号脚本必须排在 16 之后（它往 16 建的 sys_table_row_guard 插行）。</li>
 * </ol>
 */
class HeartbeatHourRollupTest {

    private static String readSql(String name) throws Exception {
        return new String(Files.readAllBytes(
                Paths.get("src/main/resources/sql/deploy/" + name)), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("小时表存在且唯一键为 (hour_bucket, camera_id)")
    void hourTableShape() throws Exception {
        String sql = readSql("17_heartbeat_hour.sql");
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS agg_heartbeat_hour"),
                "17 号脚本必须建 agg_heartbeat_hour");
        assertTrue(sql.contains("UNIQUE KEY uk_hbh (hour_bucket, camera_id)"),
                "唯一键必须是 (hour_bucket, camera_id) —— camera_code 不能进键，否则同相机改码会撞键");
        assertFalse(sql.contains("UNIQUE KEY uk_hbh (hour_bucket, camera_id, camera_code"),
                "camera_code 进唯一键会让整轮聚合撞键失败");
    }

    @Test
    @DisplayName("小时表必须开备份（与 agg_stats_* 相反：它不可由明细重建）")
    void hourTableMustBeBackedUp() throws Exception {
        String sql = readSql("17_heartbeat_hour.sql");
        assertTrue(sql.contains("'agg_heartbeat_hour','hour_bucket',1000000,2000000,1095,180,1,1"),
                "守卫配置必须 backup_enabled=1：明细 31 天后被裁剪且无归档月表，本表是唯一历史");
        assertTrue(sql.contains("retain_days") && sql.contains("1095"),
                "保留期应为 1095 天（3 年）");
    }

    @Test
    @DisplayName("16 号任务表必须带 heartbeat_rows 列（否则结任务 SQL 报错）")
    void jobTableHasHeartbeatRows() throws Exception {
        String sql = readSql("16_stats_rollup.sql");
        assertTrue(sql.contains("heartbeat_rows"),
                "stats_rollup_job 必须有 heartbeat_rows —— StatsRollupRepository.finishJob 会写它");
    }

    @Test
    @DisplayName("小时表聚合 SQL 不得把 camera_code 放进 GROUP BY")
    void cameraCodeNotInGroupBy() throws Exception {
        String java = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/repository/StatsRollupRepository.java")),
                StandardCharsets.UTF_8);
        assertTrue(java.contains("MAX(j.camera_code)"),
                "camera_code 必须用 MAX() 聚合");
        assertFalse(java.contains("GROUP BY j.bucket, j.camera_id, j.camera_code"),
                "camera_code 放进 GROUP BY 会拆行并撞唯一键");
    }

    @Test
    @DisplayName("聚合读窗口必须向前多读 1 天（否则区间首条心跳的增量被 LAG 丢弃）")
    void leadInWindow() throws Exception {
        String java = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/repository/StatsRollupRepository.java")),
                StandardCharsets.UTF_8);
        assertTrue(java.contains("startInclusive.minusDays(1)"),
                "差分需要上一条心跳作基准，读窗口必须向前多读 1 天");
        // 现场实测：不带前读时 21 天里有 3 天各丢 169 / 398 / 456 次检测
        assertTrue(java.contains("d.bucket >= ? AND d.bucket < ?"),
                "多读的区间必须在外层按桶过滤掉，不能写进结果");
    }

    @Test
    @DisplayName("build-release 必须把 17 号脚本排在 16 之后")
    void releaseScriptOrder() throws Exception {
        String sh = new String(Files.readAllBytes(
                Paths.get("../installer/linux/build-release.sh")), StandardCharsets.UTF_8);
        int i16 = sh.indexOf("16_stats_rollup.sql");
        int i17 = sh.indexOf("17_heartbeat_hour.sql");
        assertTrue(i16 > 0, "REQUIRED_SQL 必须包含 16 号脚本");
        assertTrue(i17 > 0, "REQUIRED_SQL 必须包含 17 号脚本");
        assertTrue(i16 < i17, "17 号脚本必须排在 16 之后 —— 它往 16 建的 sys_table_row_guard 插行");
    }

    @Test
    @DisplayName("明细层必须按日分块（整月单条 SQL 实测 13.7 秒，超过 10 秒断连阈值）")
    void detailLayerMustChunkByDay() throws Exception {
        String task = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/task/StatsRollupTask.java")),
                StandardCharsets.UTF_8);
        assertTrue(task.contains("cursor.plusDays(1)"),
                "明细层必须按日循环分块 —— 整段一条 SQL 会被连接 10 秒无响应阈值断开");
        assertTrue(task.contains("rebuildHeartbeatHour(chunkFrom, chunkTo)"),
                "心跳小时层也必须在分块内（它与 30m 层同属扫明细的重操作）");
        // 现场实测：单日 1.23 秒、7 天 11.02 秒、整月 13.74 秒 —— 粒度只能是单日
        assertFalse(task.contains("rebuildHeartbeatHour(from, to)"),
                "不得整段调用：整月会超 10 秒阈值并留下写了一半的残缺数据");
    }

    @Test
    @DisplayName("归档月区间不得直接强转 Timestamp（Connector/J 8 回 LocalDateTime）")
    void archiveRangeMustNotCastTimestamp() throws Exception {
        String java = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/repository/StatsRollupRepository.java")),
                StandardCharsets.UTF_8);
        assertFalse(java.contains("(Timestamp) range.get(\"from\")"),
                "queryForList 对 DATETIME 表达式回 LocalDateTime，直接强转必抛 ClassCastException");
        assertTrue(java.contains("toTimestamp("),
                "必须走统一的 toTimestamp() 兼容 Timestamp / LocalDateTime / java.util.Date");
    }

    @Test
    @DisplayName("归档月合并写入不得让 JOIN 的 ON 与 ON DUPLICATE KEY UPDATE 相邻（Druid wall 会拦）")
    void archiveUpsertMustNotChainTwoOnClauses() throws Exception {
        String java = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/wms/analytics/infra/repository/StatsRollupRepository.java")),
                StandardCharsets.UTF_8);
        assertFalse(java.contains("JOIN dim_camera c ON c.camera_code = img.cam_code\"\n                        + \" ON DUPLICATE KEY UPDATE"),
                "两个 ON 相邻会被 Druid wall 判成 sql injection violation，整月归档回补在执行前就被拦下");
        assertTrue(java.contains(") z\"\n                        + \" ON DUPLICATE KEY UPDATE"),
                "必须把 JOIN 包进派生表 z，让 ON DUPLICATE KEY UPDATE 紧跟 FROM (...) z");
    }
}
