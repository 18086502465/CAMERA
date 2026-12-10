package com.wms.shared.exception;

import com.wms.shared.exception.infra.ExceptionEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 异常事件认领三态测试（2026-12-10，P1-8）。
 *
 * <p>冻结：① 未解决/处理中/已解决三态 status 正确；② acknowledge 只认领未解决事件；
 * ③ 已认领事件可改派（重复认领刷新人/时间）；④ 列缺失（11 SQL 未执行）时吞异常返回 false。
 */
class ExceptionAckTest {

    @Test
    @DisplayName("三态：未解决→OPEN，认领后→ACKNOWLEDGED，解决后→RESOLVED")
    void threeStateStatus() {
        ExceptionEvent e = new ExceptionEvent();
        e.setIsResolved(0);
        assertEquals("OPEN", e.toMap().get("status"));
        e.setAcknowledgedBy("张三");
        e.setAcknowledgedAt(LocalDateTime.of(2026, 12, 10, 9, 0));
        Map<String, Object> m = e.toMap();
        assertEquals("ACKNOWLEDGED", m.get("status"));
        assertEquals("张三", m.get("acknowledgedBy"));
        assertTrue(String.valueOf(m.get("acknowledgedAt")).startsWith("2026-12-10T09:00"));
        e.setIsResolved(1);
        assertEquals("RESOLVED", e.toMap().get("status"));
    }

    @Test
    @DisplayName("acknowledge → UPDATE 带 by + 未解决条件，返回 true")
    void acknowledgeUpdatesWithBy() {
        ExceptionEventRepository repo = new ExceptionEventRepository();
        final Object[] captured = new Object[3];
        ReflectionTestUtils.setField(repo, "jdbcTemplate", new JdbcTemplate() {
            @Override
            public int update(String sql, Object... args) {
                captured[0] = sql;
                captured[1] = args[0]; // by
                captured[2] = args[1]; // eventId
                return 1;
            }
        });
        assertTrue(repo.acknowledge(42L, "张三"));
        assertTrue(String.valueOf(captured[0]).contains("acknowledged_by"));
        assertTrue(String.valueOf(captured[0]).contains("is_resolved = 0"));
        assertEquals("张三", captured[1]);
        assertEquals(42L, captured[2]);
    }

    @Test
    @DisplayName("列不存在抛异常 → acknowledge 吞异常返回 false（不影响主流程）")
    void acknowledgeSwallowsDbError() {
        ExceptionEventRepository repo = new ExceptionEventRepository();
        ReflectionTestUtils.setField(repo, "jdbcTemplate", new JdbcTemplate() {
            @Override
            public int update(String sql, Object... args) {
                throw new org.springframework.dao.DataIntegrityViolationException("unknown column");
            }
        });
        assertFalse(repo.acknowledge(42L, "张三"));
    }
}
