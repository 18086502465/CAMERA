package com.wms.system.infra.task;

import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 旧表运维告警投影测试（2026-12-10，P1-1 / 体系规划 §0.2）。
 *
 * <p>冻结：① 旧表活跃 SERVER 运维告警 → 新表 SERVER 域（level 映射正确）；
 * ② CAMERA 类告警不投影（控制回归面）；③ LICENSE_EXPIRED 跳过（已由 P1-6 直接双写）；
 * ④ 旧表已解决的投影在恢复对账中自动解除；⑤ level 映射 HIGH/MEDIUM/LOW。
 */
class LegacyAlertProjectionTaskTest {

    private LegacyAlertProjectionTask task;
    private RecordingPort port;
    private List<Map<String, Object>> activeRows;
    private List<Map<String, Object>> projectedRows;
    private Map<Long, Integer> alertActive;

    @BeforeEach
    void setUp() {
        task = new LegacyAlertProjectionTask();
        port = new RecordingPort();
        activeRows = new ArrayList<>();
        projectedRows = new ArrayList<>();
        alertActive = new LinkedHashMap<>();
        ReflectionTestUtils.setField(task, "exceptionEventPort", port);
        ReflectionTestUtils.setField(task, "jdbcTemplate", stubJdbc());
    }

    @Test
    @DisplayName("旧表活跃运维告警 → 新表 SERVER 域，sourceKey=legacy:{id}，level 映射")
    void projectsOpsAlertsToNewTable() {
        activeRows.add(row(101, "DISK_USAGE_HIGH", "HIGH", "磁盘水位高", "根分区 92%"));
        activeRows.add(row(102, "BACKUP_FAILED", "MEDIUM", "备份失败", "zstd 校验不通过"));
        task.project();
        assertEquals(2, port.reported.size());
        Map<String, Object> first = port.reported.get(0);
        assertEquals(ExceptionCategory.SERVER, first.get("category"));
        assertEquals("DISK_USAGE_HIGH", first.get("eventType"));
        assertEquals(ExceptionSeverity.HIGH, first.get("severity"));
        assertEquals("legacy:101", first.get("sourceKey"));
        assertEquals(ExceptionSeverity.WARNING, port.reported.get(1).get("severity"));
    }

    @Test
    @DisplayName("CAMERA 类告警（温度/CPU）不投影；LICENSE_EXPIRED 跳过")
    void skipsCameraAlertsAndLicense() {
        activeRows.add(row(201, "TEMPERATURE_HIGH", "HIGH", "温度高", "71℃"));
        activeRows.add(row(202, "CPU_HIGH", "MEDIUM", "CPU高", "95%"));
        activeRows.add(row(203, "LICENSE_EXPIRED", "HIGH", "授权到期", "EXPIRED"));
        task.project();
        assertTrue(port.reported.isEmpty(), "相机告警与授权告警都不应由本任务投影");
    }

    @Test
    @DisplayName("旧表已解决的投影 → 恢复对账自动解除（带正确 eventType）")
    void recoversResolvedProjections() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("source_key", "legacy:101");
        p.put("event_type", "DISK_USAGE_HIGH");
        projectedRows.add(p);
        alertActive.put(101L, 0); // 旧表已解决
        task.project();
        assertEquals(1, port.recovered);
        assertEquals("legacy:101", port.recoveredKey);
        assertEquals("DISK_USAGE_HIGH", port.recoveredType);
    }

    @Test
    @DisplayName("旧表仍活跃的投影 → 不解除")
    void keepsActiveProjections() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("source_key", "legacy:101");
        p.put("event_type", "DISK_USAGE_HIGH");
        projectedRows.add(p);
        alertActive.put(101L, 1); // 旧表仍活跃
        task.project();
        assertEquals(0, port.recovered);
    }

    @Test
    @DisplayName("level 映射：HIGH→HIGH, MEDIUM→WARNING, LOW/未知→INFO")
    void severityMapping() {
        assertEquals(ExceptionSeverity.HIGH, LegacyAlertProjectionTask.mapSeverity("HIGH"));
        assertEquals(ExceptionSeverity.HIGH, LegacyAlertProjectionTask.mapSeverity("CRITICAL"));
        assertEquals(ExceptionSeverity.WARNING, LegacyAlertProjectionTask.mapSeverity("MEDIUM"));
        assertEquals(ExceptionSeverity.WARNING, LegacyAlertProjectionTask.mapSeverity("WARNING"));
        assertEquals(ExceptionSeverity.INFO, LegacyAlertProjectionTask.mapSeverity("LOW"));
        assertEquals(ExceptionSeverity.WARNING, LegacyAlertProjectionTask.mapSeverity(null));
    }

    private static Map<String, Object> row(long id, String type, String level, String title, String msg) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("alert_id", id);
        r.put("alert_type", type);
        r.put("alert_level", level);
        r.put("alert_title", title);
        r.put("alert_message", msg);
        return r;
    }

    private JdbcTemplate stubJdbc() {
        return new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public List<Map<String, Object>> queryForList(String sql) {
                if (sql.contains("sys_exception_event")) {
                    return projectedRows;
                }
                return activeRows;
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                Long id = (Long) args[0];
                Integer v = alertActive.get(id);
                return requiredType.cast(v == null ? 0 : v);
            }
        };
    }

    private static final class RecordingPort implements ExceptionEventPort {
        final List<Map<String, Object>> reported = new ArrayList<>();
        int recovered;
        String recoveredKey;
        String recoveredType;

        @Override
        public Long report(ExceptionCategory c, String t, ExceptionSeverity s, String k,
                           String title, String message, Map<String, Object> detail,
                           String action, String cameraCode, String refPath) {
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("category", c);
            call.put("eventType", t);
            call.put("severity", s);
            call.put("sourceKey", k);
            reported.add(call);
            return (long) reported.size();
        }

        @Override
        public int markRecovered(String sourceKey, String eventType) {
            recoveredKey = sourceKey;
            recoveredType = eventType;
            return ++recovered;
        }

        @Override
        public boolean resolve(Long id, String by, String comment) {
            return false;
        }
    }
}
