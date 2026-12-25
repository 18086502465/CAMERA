package com.wms.analytics;

import com.wms.analytics.infra.repository.AnomalyAlertRepository;
import com.wms.analytics.infra.repository.DailyReportRepository;
import com.wms.analytics.infra.repository.StatsRollupRepository;
import com.wms.analytics.infra.task.DailyReportGenerationTask;
import com.wms.analytics.infra.task.StatsRollupTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-25 预聚合 30s 断链根治与告警截断回归测试。
 *
 * <p>现场事故链：{@code rebuildQuality30m} 心跳侧三个独立 {@code LAG() OVER (...)}
 * 产生三层窗口排序/缓冲，12-23 单日冷 IO 23.91s，叠加 INSERT 击破 JDBC
 * {@code socketTimeout=30000} → 30m 表停在 12-22 → 层 2/日历全面回退；
 * 同时失败告警把整条 SQL 写进 {@code alert_message varchar(2000)}，
 * 且去重 UPDATE 分支未截断 → {@code Data truncation} 使告警静默丢失。
 */
class RollupWindowAndAlertClipTest {

    private JdbcTemplate jdbc;
    private AnomalyAlertRepository alertRepository;

    private static String content(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }

    private static String repeat(char ch, int n) {
        char[] chars = new char[n];
        java.util.Arrays.fill(chars, ch);
        return new String(chars);
    }

    private static int count(String text, String token) {
        int n = 0, from = 0;
        while ((from = text.indexOf(token, from)) >= 0) {
            n++;
            from += token.length();
        }
        return n;
    }

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setUrl("jdbc:h2:mem:rollupalert;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false");
        ds.setDriverClassName("org.h2.Driver");
        jdbc = new JdbcTemplate(ds);
        alertRepository = new AnomalyAlertRepository();
        ReflectionTestUtils.setField(alertRepository, "jdbcTemplate", jdbc);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE fact_anomaly_alert (" +
                "alert_id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "line_id INT, workstation_id INT, detection_id BIGINT, " +
                "alert_type VARCHAR(64), alert_level VARCHAR(20), " +
                "alert_title VARCHAR(200), alert_message VARCHAR(2000), message VARCHAR(2000), " +
                "detect_time TIMESTAMP, is_resolved TINYINT, resolved_by VARCHAR(32), " +
                "resolved_at TIMESTAMP, is_active TINYINT DEFAULT 1, " +
                "create_time TIMESTAMP, update_time TIMESTAMP)");
    }

    @Test
    @DisplayName("心跳侧两个 LAG 差分 SQL 均使用单个命名窗口 w，不得再出现三个独立 OVER")
    void lagUsesSharedNamedWindow() throws Exception {
        String java = content("src/main/java/com/wms/analytics/infra/repository/StatsRollupRepository.java");
        assertEquals(2, count(java, "WINDOW w AS (PARTITION BY h.camera_id ORDER BY h.report_time)"),
                "rebuildQuality30m 与 rebuildHeartbeatHour 各应有一个命名窗口 w");
        assertEquals(6, count(java, "LAG(h.") , "两支 SQL 共 6 个 LAG");
        assertEquals(6, count(java, "OVER w"), "6 个 LAG 全部复用命名窗口 w");
        assertEquals(0, count(java, "OVER (PARTITION BY h.camera_id ORDER BY h.report_time)"),
                "不得保留独立 OVER(...)，否则仍会生成多层排序与缓冲窗口");
    }

    @Test
    @DisplayName("StatsRollupTask 失败告警正文截断到 500 字且关键错误在最前")
    void statsRollupFailureAlertClipped() {
        StatsRollupTask task = new StatsRollupTask(new StatsRollupRepository(jdbc), alertRepository,
                new DataSourceTransactionManager(jdbc.getDataSource()));
        String reason = "区间 2026-12-23 聚合异常：Communications link failure "
                + repeat('S', 3000);
        ReflectionTestUtils.invokeMethod(task, "raiseFailureAlert",
                LocalDate.of(2026, 12, 23), LocalDate.of(2026, 12, 24), reason);

        Map<String, Object> row = jdbc.queryForMap("SELECT alert_message, message FROM fact_anomaly_alert");
        String body = (String) row.get("ALERT_MESSAGE");
        assertTrue(body.length() <= 500, "告警正文不得超过 500 字，实际 " + body.length());
        assertTrue(body.contains("Communications link failure"), "关键错误原因必须落在前 500 字内");
        assertEquals(body, row.get("MESSAGE"));
    }

    @Test
    @DisplayName("DailyReportGenerationTask 失败告警正文同样截断到 500 字")
    void dailyReportFailureAlertClipped() {
        DailyReportGenerationTask task = new DailyReportGenerationTask(
                new DailyReportRepository(jdbc), alertRepository,
                new DataSourceTransactionManager(jdbc.getDataSource()));
        Exception cause = new RuntimeException("Communications link failure " + repeat('S', 3000));
        ReflectionTestUtils.invokeMethod(task, "raiseFailureAlert", LocalDate.of(2026, 12, 23), cause);

        Map<String, Object> row = jdbc.queryForMap("SELECT alert_message, message FROM fact_anomaly_alert");
        String body = (String) row.get("ALERT_MESSAGE");
        assertTrue(body.length() <= 500, "告警正文不得超过 500 字，实际 " + body.length());
        assertTrue(body.contains("Communications link failure"), "关键错误原因必须落在前 500 字内");
        assertFalse(body.contains(repeat('S', 600)), "超长 SQL/堆栈尾部应被裁掉");
    }
}
