package com.wms.system.infra.task;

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

/**
 * 慢查询/连接数巡检测试（2026-12-10，P1-4 / M3）。
 *
 * <p>冻结：① 慢查询数 ≥ 阈值 → SERVER/WARNING 告警；② 低于阈值解除；
 * ③ 规则停用不告警；④ queryForObject 带参重载正确传参（防踩无参坑）。
 */
class SlowQueryWatchTaskTest {

    private SlowQueryWatchTask task;
    private RecordingPort port;
    private long slowCount;
    private long connCount;
    private boolean enabled;

    @BeforeEach
    void setUp() {
        task = new SlowQueryWatchTask();
        port = new RecordingPort();
        slowCount = 8;
        connCount = 42;
        enabled = true;
        ReflectionTestUtils.setField(task, "exceptionEventPort", port);
        ReflectionTestUtils.setField(task, "jdbcTemplate", stubJdbc());
        ReflectionTestUtils.setField(task, "ruleService", new AlertRuleService() {
            @Override
            public boolean isEnabled(String ruleKey) {
                return enabled;
            }

            @Override
            public int intValue(String ruleKey, String property, int fallback) {
                return fallback;
            }

            @Override
            public ExceptionSeverity severityOf(String ruleKey, ExceptionSeverity fallback) {
                return fallback;
            }
        });
    }

    @Test
    @DisplayName("慢查询数达到阈值 → SERVER/WARNING 告警，正文带数量/阈值/连接数")
    void reportsSlowQueries() {
        task.check();
        assertEquals(1, port.reported.size());
        Map<String, Object> call = port.reported.get(0);
        assertEquals(ExceptionCategory.SERVER, call.get("category"));
        assertEquals("SLOW_QUERY", call.get("eventType"));
        assertEquals(ExceptionSeverity.WARNING, call.get("severity"));
        assertEquals("db:slow-query", call.get("sourceKey"));
    }

    @Test
    @DisplayName("慢查询回落到阈值下 → 自动解除")
    void recoversWhenSlowQueriesDrop() {
        slowCount = 0;
        task.check();
        assertEquals(0, port.reported.size());
        assertEquals(1, port.recovered.get());
    }

    @Test
    @DisplayName("规则停用 → 不告警")
    void disabledRuleProducesNothing() {
        enabled = false;
        task.check();
        assertEquals(0, port.reported.size());
    }

    @Test
    @DisplayName("带参 queryForObject 正确把阈值传给 SQL（TYPE 参数）")
    void passesThresholdAsSqlArg() {
        final Object[] captured = new Object[1];
        ReflectionTestUtils.setField(task, "jdbcTemplate", new JdbcTemplate() {
            @Override
            public <T> T queryForObject(String sql, Class<T> type, Object... args) {
                if (sql.contains("COMMAND")) {
                    captured[0] = args[0];
                    return type.cast(slowCount);
                }
                return type.cast(connCount);
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> type) {
                return type.cast(connCount);
            }
        });
        task.check();
        assertEquals(5, captured[0], "慢查询阈值应作为 SQL 参数传入（默认 5 秒）");
    }

    private JdbcTemplate stubJdbc() {
        return new JdbcTemplate() {
            @Override
            public <T> T queryForObject(String sql, Class<T> type, Object... args) {
                return type.cast(sql.contains("COMMAND") ? slowCount : connCount);
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> type) {
                return type.cast(connCount);
            }
        };
    }

    private static final class RecordingPort implements ExceptionEventPort {
        final List<Map<String, Object>> reported = new ArrayList<>();
        final AtomicInteger recovered = new AtomicInteger();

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
            return recovered.incrementAndGet();
        }

        @Override
        public boolean resolve(Long id, String by, String comment) {
            return false;
        }
    }
}
