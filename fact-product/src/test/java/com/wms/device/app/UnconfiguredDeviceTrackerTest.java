package com.wms.device.app;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 未建档设备上报告警测试（2026-12-08）。
 *
 * <p>锁住「1 小时内被拒 3 次才报、建档后自动解除、静默仍入库」三条。
 */
class UnconfiguredDeviceTrackerTest {

    private UnconfiguredDeviceTracker tracker;
    private RecordingPort port;
    private boolean silenced;

    @BeforeEach
    void setUp() {
        tracker = new UnconfiguredDeviceTracker();
        port = new RecordingPort();
        ReflectionTestUtils.setField(tracker, "exceptionEventPort", port);
        ReflectionTestUtils.setField(tracker, "ruleService", new AlertRuleService() {
            @Override
            public boolean isEnabled(String ruleKey) {
                return true;
            }

            @Override
            public int intValue(String ruleKey, String property, int fallback) {
                if ("minCount".equals(property)) return 3;
                if ("windowMinutes".equals(property)) return 60;
                return fallback;
            }

            @Override
            public ExceptionSeverity severityOf(String ruleKey, ExceptionSeverity fallback) {
                return fallback;
            }

            @Override
            public boolean isSilenced(String ruleKey) {
                return silenced;
            }
        });
    }

    @Test
    @DisplayName("被拒 2 次不告警，第 3 次才报一条")
    void reportsOnlyAfterThreshold() {
        tracker.onRejected("DA4857663");
        tracker.onRejected("DA4857663");
        assertTrue(port.reported.isEmpty());
        tracker.onRejected("DA4857663");
        assertEquals(1, port.reported.size());
        assertEquals(ExceptionCategory.CAMERA, port.reported.get(0).get("category"));
        assertEquals("DEVICE_NOT_CONFIGURED", port.reported.get(0).get("eventType"));
        assertEquals("device:DA4857663", port.reported.get(0).get("sourceKey"));
        // 第 4、5 次不重复写库（靠 occurrence_count 累计）
        tracker.onRejected("DA4857663");
        tracker.onRejected("DA4857663");
        assertEquals(1, port.reported.size());
    }

    @Test
    @DisplayName("建档后首次成功心跳自动解除，且只解除一次")
    void autoRecoverAfterConfigured() {
        for (int i = 0; i < 3; i++) {
            tracker.onRejected("DA8119456");
        }
        tracker.onAccepted("DA8119456");
        tracker.onAccepted("DA8119456");
        assertEquals(1, port.recovered.get());
        assertEquals("device:DA8119456", port.recoveredKey);
    }

    @Test
    @DisplayName("未报过的设备建档不产生解除操作")
    void noRecoveryWithoutReport() {
        tracker.onAccepted("DA0000000");
        assertEquals(0, port.recovered.get());
    }

    @Test
    @DisplayName("静默窗口内仍入库，只是带 silenced 标记")
    void silencedEventStillStored() {
        silenced = true;
        for (int i = 0; i < 3; i++) {
            tracker.onRejected("DA9999999");
        }
        assertEquals(1, port.reported.size());
        assertTrue((Boolean) port.reported.get(0).get("silenced"));
    }

    private static final class RecordingPort implements ExceptionEventPort {
        final List<Map<String, Object>> reported = new ArrayList<>();
        final AtomicInteger recovered = new AtomicInteger();
        String recoveredKey;

        @Override
        public Long report(ExceptionCategory c, String t, ExceptionSeverity s, String k,
                           String title, String message, Map<String, Object> detail,
                           String action, String cameraCode, String refPath) {
            return report(c, t, s, k, title, message, detail, action, cameraCode, refPath, false);
        }

        @Override
        public Long report(ExceptionCategory c, String t, ExceptionSeverity s, String k,
                           String title, String message, Map<String, Object> detail,
                           String action, String cameraCode, String refPath, boolean silenced) {
            Map<String, Object> call = new java.util.LinkedHashMap<>();
            call.put("category", c);
            call.put("eventType", t);
            call.put("sourceKey", k);
            call.put("silenced", silenced);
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
