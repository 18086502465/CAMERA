package com.wms.device.infra.task;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 心跳离线巡检测试（2026-12-08，P0 最大盲区）。
 *
 * <p>锁住「超时告警、恢复自动解除、同一故障只报一次」——
 * 现场 6 天离线零告警的根因是判定挂在心跳链路上，本任务必须独立扫表。
 */
class CameraHeartbeatWatchTaskTest {

    private CameraHeartbeatWatchTask task;
    private RecordingPort port;
    private List<Map<String, Object>> states;

    @BeforeEach
    void setUp() {
        task = new CameraHeartbeatWatchTask();
        port = new RecordingPort();
        states = new ArrayList<>();
        ReflectionTestUtils.setField(task, "exceptionEventPort", port);
        ReflectionTestUtils.setField(task, "jdbcTemplate", stubJdbc());
        ReflectionTestUtils.setField(task, "ruleService", new AlertRuleService() {
            @Override
            public boolean isEnabled(String ruleKey) {
                return true;
            }

            @Override
            public int intValue(String ruleKey, String property, int fallback) {
                return "timeoutMinutes".equals(property) ? 5 : fallback;
            }

            @Override
            public ExceptionSeverity severityOf(String ruleKey, ExceptionSeverity fallback) {
                return fallback;
            }

            @Override
            public boolean isSilenced(String ruleKey) {
                return false;
            }
        });
    }

    @Test
    @DisplayName("最后心跳超过 5 分钟 → HIGH 告警，重复巡检不刷屏")
    void reportsStaleHeartbeatOnce() {
        states.add(state("DA6560407", LocalDateTime.now().minusMinutes(10)));
        task.check();
        task.check();
        assertEquals(1, port.reported.size());
        Map<String, Object> call = port.reported.get(0);
        assertEquals(ExceptionCategory.CAMERA, call.get("category"));
        assertEquals("HEARTBEAT_TIMEOUT", call.get("eventType"));
        assertEquals(ExceptionSeverity.HIGH, call.get("severity"));
        assertEquals("camera:DA6560407", call.get("sourceKey"));
    }

    @Test
    @DisplayName("从未收到心跳也告警（新相机从未上线）")
    void reportsNullHeartbeat() {
        states.add(state("DA6560418", null));
        task.check();
        assertEquals(1, port.reported.size());
    }

    @Test
    @DisplayName("心跳新鲜不告警；恢复后自动解除一次")
    void recoversWhenHeartbeatReturns() {
        states.add(state("DA6560407", LocalDateTime.now().minusMinutes(10)));
        task.check();
        assertEquals(0, port.recovered.get());

        states.clear();
        states.add(state("DA6560407", LocalDateTime.now().minusSeconds(10)));
        task.check();
        task.check();
        assertEquals(1, port.recovered.get());
        assertEquals("camera:DA6560407", port.recoveredKey);
    }

    @Test
    @DisplayName("多台相机独立判定，一台恢复不影响另一台")
    void multipleCamerasAreIndependent() {
        states.add(state("DA0000001", LocalDateTime.now().minusMinutes(10)));
        states.add(state("DA0000002", LocalDateTime.now().minusMinutes(10)));
        task.check();
        assertEquals(2, port.reported.size());
        states.clear();
        states.add(state("DA0000001", LocalDateTime.now()));
        states.add(state("DA0000002", LocalDateTime.now().minusMinutes(10)));
        task.check();
        assertEquals(1, port.recovered.get());
        assertEquals(2, port.reported.size());
    }

    private JdbcTemplate stubJdbc() {
        return new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public List<Map<String, Object>> queryForList(String sql) {
                return states;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType) {
                return (List<T>) Collections.emptyList();
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
                return (List<T>) Collections.emptyList();
            }
        };
    }

    private static Map<String, Object> state(String code, LocalDateTime heartbeat) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("camera_code", code);
        row.put("camera_name", "相机-" + code);
        row.put("last_heartbeat_at", heartbeat == null ? null : Timestamp.valueOf(heartbeat));
        row.put("line_id", 1);
        row.put("workstation_id", 10);
        return row;
    }

    private static final class RecordingPort implements ExceptionEventPort {
        final List<Map<String, Object>> reported = new ArrayList<>();
        final AtomicInteger recovered = new AtomicInteger();
        String recoveredKey;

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
            return recovered.incrementAndGet();
        }

        @Override
        public boolean resolve(Long id, String by, String comment) {
            return false;
        }
    }
}
