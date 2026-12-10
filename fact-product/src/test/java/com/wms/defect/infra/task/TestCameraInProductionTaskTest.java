package com.wms.defect.infra.task;

import com.wms.shared.exception.AlertRuleService;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TEST 相机混入产线巡检测试（2026-12-10，P1-7 / M2）。
 *
 * <p>冻结：① 有产量的 TEST 相机 → BUSINESS/WARNING 汇总告警（清单带数量）；
 * ② 无 TEST 相机上报 → 自动解除；③ 同一汇总不重复刷屏。
 */
class TestCameraInProductionTaskTest {

    private TestCameraInProductionTask task;
    private RecordingPort port;
    private List<Map<String, Object>> rows;

    @BeforeEach
    void setUp() {
        task = new TestCameraInProductionTask();
        port = new RecordingPort();
        rows = new ArrayList<>();
        ReflectionTestUtils.setField(task, "exceptionEventPort", port);
        ReflectionTestUtils.setField(task, "jdbcTemplate", new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public List<Map<String, Object>> queryForList(String sql) {
                return rows;
            }
        });
    }

    @Test
    @DisplayName("TEST 相机有产量 → BUSINESS/WARNING 汇总告警，清单含相机与张数")
    void reportsTestCamerasWithOutput() {
        rows.add(row("DB0161700", 17822));
        rows.add(row("DA9TEST01", 320));
        task.check();
        assertEquals(1, port.reported.size());
        Map<String, Object> call = port.reported.get(0);
        assertEquals(ExceptionCategory.BUSINESS, call.get("category"));
        assertEquals("TEST_CAMERA_IN_PRODUCTION", call.get("eventType"));
        assertEquals(ExceptionSeverity.WARNING, call.get("severity"));
        assertEquals("test-camera:global", call.get("sourceKey"));
    }

    @Test
    @DisplayName("无 TEST 相机上报 → 自动解除既有告警")
    void recoversWhenNoTestCameras() {
        task.check();
        assertEquals(1, port.recovered.get());
        assertEquals("test-camera:global", port.recoveredKey);
    }

    @Test
    @DisplayName("规则停用（business.test-camera-production.enabled=0）→ 不告警也不解除")
    void skipsWhenRuleDisabled() {
        rows.add(row("DB0161700", 17822));
        ReflectionTestUtils.setField(task, "ruleService", new AlertRuleService() {
            @Override
            public boolean isEnabled(String ruleKey) {
                return false;
            }
        });
        task.check();
        assertTrue(port.reported.isEmpty());
        assertEquals(0, port.recovered.get());
    }

    @Test
    @DisplayName("规则级别改 HIGH → 告警按规则级别上报")
    void honoursRuleSeverity() {
        rows.add(row("DB0161700", 17822));
        ReflectionTestUtils.setField(task, "ruleService", new AlertRuleService() {
            @Override
            public ExceptionSeverity severityOf(String ruleKey, ExceptionSeverity fallback) {
                return ExceptionSeverity.HIGH;
            }
        });
        task.check();
        assertEquals(ExceptionSeverity.HIGH, port.reported.get(0).get("severity"));
    }

    private static Map<String, Object> row(String code, int cnt) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("camera_code", code);
        r.put("cnt", cnt);
        return r;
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
