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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 令牌缺失巡检测试（2026-12-08）。锁住「汇总一条、配齐后自动解除、静默仍入库」。
 */
class TokenMissingWatchTaskTest {

    private TokenMissingWatchTask task;
    private RecordingPort port;
    private List<String> missing;
    private boolean silenced;

    @BeforeEach
    void setUp() {
        task = new TokenMissingWatchTask();
        port = new RecordingPort();
        missing = new ArrayList<>();
        ReflectionTestUtils.setField(task, "exceptionEventPort", port);
        ReflectionTestUtils.setField(task, "jdbcTemplate", new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType) {
                return (List<T>) missing;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
                return (List<T>) missing;
            }
        });
        ReflectionTestUtils.setField(task, "ruleService", new AlertRuleService() {
            @Override
            public boolean isEnabled(String ruleKey) {
                return true;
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
    @DisplayName("有缺失令牌时汇总一条 SECURITY 事件，detail 带完整名单")
    void reportsMissingTokens() {
        missing.addAll(Arrays.asList("DA0000001", "DA0000002"));
        task.check();
        assertEquals(1, port.reported.size());
        Map<String, Object> call = port.reported.get(0);
        assertEquals(ExceptionCategory.SECURITY, call.get("category"));
        assertEquals("TOKEN_MISSING", call.get("eventType"));
        assertEquals(ExceptionSeverity.HIGH, call.get("severity"));
        assertEquals("token:global", call.get("sourceKey"));
        @SuppressWarnings("unchecked")
        List<String> cameras = (List<String>) ((Map<String, Object>) call.get("detail")).get("cameras");
        assertEquals(2, cameras.size());
    }

    @Test
    @DisplayName("令牌配齐后自动解除")
    void recoversWhenAllConfigured() {
        missing.add("DA0000001");
        task.check();
        missing = Collections.emptyList();
        task.check();
        assertEquals(1, port.recovered.get());
        assertEquals("token:global", port.recoveredKey);
    }

    @Test
    @DisplayName("静默窗口内照常入库并标记")
    void silenceStillStores() {
        silenced = true;
        missing.add("DA0000001");
        task.check();
        assertEquals(1, port.reported.size());
        assertEquals(Boolean.TRUE, port.reported.get(0).get("silenced"));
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
            call.put("severity", s);
            call.put("sourceKey", k);
            call.put("detail", detail);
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
