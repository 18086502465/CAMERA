package com.wms.shared.task.infra;

import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务心跳仓储（{@link TaskHeartbeatPort} 的唯一实现，2026-12-10 P1-2）。
 *
 * <p>表 {@code sys_task_heartbeat} 由 {@code 10_task_heartbeat.sql} 幂等建表。
 * 所有写方法吞 {@link DataAccessException} 只记 WARN —— 心跳是旁路。
 */
@Repository
public class TaskHeartbeatRepository implements TaskHeartbeatPort {

    private static final Logger log = LoggerFactory.getLogger(TaskHeartbeatRepository.class);

    private static final int TASK_KEY_MAX = 100;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Override
    public void touch(String taskKey) {
        if (taskKey == null || taskKey.trim().isEmpty()) {
            return;
        }
        String key = taskKey.length() > TASK_KEY_MAX ? taskKey.substring(0, TASK_KEY_MAX) : taskKey;
        try {
            // ON DUPLICATE KEY UPDATE 命中 uk_task_key 时只刷新时间，first_seen_at 不动
            jdbcTemplate.update(
                    "INSERT INTO sys_task_heartbeat (task_key, last_run_at, first_seen_at) "
                            + "VALUES (?, NOW(), NOW()) "
                            + "ON DUPLICATE KEY UPDATE last_run_at = NOW()",
                    key);
        } catch (DataAccessException e) {
            log.warn("[任务心跳] 写入 {} 失败（不影响任务）: {}", key, e.getMessage());
        }
    }

    @Override
    public Map<String, LocalDateTime> loadAll() {
        Map<String, LocalDateTime> out = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT task_key, last_run_at FROM sys_task_heartbeat");
            for (Map<String, Object> row : rows) {
                String key = row.get("task_key") == null ? null : String.valueOf(row.get("task_key"));
                if (key == null) {
                    continue;
                }
                out.put(key, toLocalDateTime(row.get("last_run_at")));
            }
        } catch (DataAccessException e) {
            log.warn("[任务心跳] 读取心跳表失败: {}", e.getMessage());
        }
        return out;
    }

    /** JDBC 时间列多类型兼容（同心跳巡检教训：Connector/J 8 返回 LocalDateTime）。 */
    static LocalDateTime toLocalDateTime(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof LocalDateTime) {
            return (LocalDateTime) v;
        }
        if (v instanceof Timestamp) {
            return ((Timestamp) v).toLocalDateTime();
        }
        if (v instanceof java.util.Date) {
            return new Timestamp(((java.util.Date) v).getTime()).toLocalDateTime();
        }
        try {
            return LocalDateTime.parse(v.toString().trim().replace(' ', 'T'));
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
