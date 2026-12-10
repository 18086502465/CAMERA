package com.wms.shared.task.infra;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 任务心跳时间列类型兼容测试（2026-12-10，P1-2）。
 *
 * <p>沿用 12-09 事故教训：MySQL Connector/J 8 的 getObject() 对 DATETIME 返回
 * LocalDateTime，绝不能只判 Timestamp。这里冻结 Repository 的多类型解析。
 */
class TaskHeartbeatRepositoryTest {

    @Test
    @DisplayName("心跳时间列兼容 LocalDateTime/Timestamp/util.Date/字符串，无法识别返回 null")
    void toLocalDateTimeAcceptsCommonJdbcTypes() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 10, 9, 5, 0);
        assertEquals(base, TaskHeartbeatRepository.toLocalDateTime(base));
        assertEquals(base, TaskHeartbeatRepository.toLocalDateTime(Timestamp.valueOf(base)));
        assertEquals(base, TaskHeartbeatRepository.toLocalDateTime(
                new java.util.Date(Timestamp.valueOf(base).getTime())));
        assertEquals(base, TaskHeartbeatRepository.toLocalDateTime("2026-12-10 09:05:00"));
        assertNull(TaskHeartbeatRepository.toLocalDateTime(null));
        assertNull(TaskHeartbeatRepository.toLocalDateTime(""));
    }
}
