package com.wms.system.infra.task;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 定时任务失联巡检测试（2026-12-10，P1-2 / H6）。
 *
 * <p>冻结三件事：① 关键任务超过 2×周期未更新心跳必须报 TASK_STALE（SERVER 域）；
 * ② 从未运行过的任务也报（lastRunAt=null）；③ 心跳恢复后自动解除。
 * 另外验证规则停用、短周期任务用 10 分钟兜底阈值防抖动。
 *
 * <p>RecordingEventPort 模拟真实端口语义：同 sourceKey 重复 report 去重（只记一次），
 * markRecovered 仅在有活跃事件时返回 1 —— 否则"每次巡检都算恢复"会让断言失真。
 */
class TaskStaleWatchTaskTest {

    private TaskStaleWatchTask task;
    private RecordingEventPort eventPort;
    private Map<String, LocalDateTime> heartbeats;
    private boolean enabled;

    @BeforeEach
    void setUp() {
        task = new TaskStaleWatchTask();
        eventPort = new RecordingEventPort();
        heartbeats = new LinkedHashMap<>();
        // 默认所有注册任务心跳新鲜，各测试在此基础上改动
        for (String key : TaskStaleWatchTask.EXPECTED_MINUTES.keySet()) {
            heartbeats.put(key, LocalDateTime.now());
        }
        enabled = true;
        ReflectionTestUtils.setField(task, "exceptionEventPort", eventPort);
        ReflectionTestUtils.setField(task, "heartbeatPort", new TaskHeartbeatPort() {
            @Override
            public void touch(String taskKey) {
                heartbeats.put(taskKey, LocalDateTime.now());
            }

            @Override
            public Map<String, LocalDateTime> loadAll() {
                return heartbeats;
            }
        });
        ReflectionTestUtils.setField(task, "ruleService", new AlertRuleService() {
            @Override
            public boolean isEnabled(String ruleKey) {
                return enabled;
            }

            @Override
            public ExceptionSeverity severityOf(String ruleKey, ExceptionSeverity fallback) {
                return fallback;
            }

            @Override
            public boolean isSilenced(String ruleKey) {
                return false;
            }

            @Override
            public String suggestedActionOf(String ruleKey, String fallback) {
                return fallback;
            }
        });
    }

    @Test
    @DisplayName("关键任务超过 2×周期未更新 → TASK_STALE（SERVER/HIGH），sourceKey=task:xxx；重复巡检不刷屏")
    void staleTaskIsReportedOnce() {
        heartbeats.put("device.heartbeat-watch", LocalDateTime.now().minusMinutes(30));
        task.check();
        task.check();
        assertEquals(1, eventPort.reported.size());
        Map<String, Object> call = eventPort.reported.get(0);
        assertEquals(ExceptionCategory.SERVER, call.get("category"));
        assertEquals("TASK_STALE", call.get("eventType"));
        assertEquals(ExceptionSeverity.HIGH, call.get("severity"));
        assertEquals("task:device.heartbeat-watch", call.get("sourceKey"));
    }

    @Test
    @DisplayName("从未登记的任务（lastRunAt=null）也告警，不静默跳过")
    void neverRunTaskIsReported() {
        heartbeats.clear();
        task.check();
        assertEquals(TaskStaleWatchTask.EXPECTED_MINUTES.size(), eventPort.reported.size());
    }

    @Test
    @DisplayName("心跳新鲜 → 不告警；失联后恢复 → 自动解除一次")
    void freshHeartbeatsNoAlertAndRecover() {
        task.check();
        assertEquals(0, eventPort.reported.size());
        assertEquals(0, eventPort.recovered);

        heartbeats.put("system.license-check", LocalDateTime.now().minusMinutes(200));
        task.check();
        assertEquals(1, eventPort.reported.size());

        heartbeats.put("system.license-check", LocalDateTime.now());
        task.check();
        task.check();
        assertEquals(1, eventPort.recovered);
        assertEquals("task:system.license-check", eventPort.recoveredKey);
    }

    @Test
    @DisplayName("规则停用 → 不产生任何告警（巡检由规则治理）")
    void disabledRuleProducesNothing() {
        enabled = false;
        task.check();
        assertEquals(0, eventPort.reported.size());
    }

    @Test
    @DisplayName("短周期任务用 10 分钟兜底阈值：7 分钟前算新鲜（不误报）")
    void shortPeriodUsesMinThreshold() {
        heartbeats.put("device.heartbeat-watch", LocalDateTime.now().minusMinutes(7));
        task.check();
        assertTrue(eventPort.reported.isEmpty(), "10 分钟兜底阈值不该把 7 分钟前判为失联");
    }

    private static final class RecordingEventPort implements ExceptionEventPort {
        final List<Map<String, Object>> reported = new ArrayList<>();
        final Set<String> activeKeys = new HashSet<>();
        int recovered;
        String recoveredKey;

        @Override
        public Long report(ExceptionCategory c, String t, ExceptionSeverity s, String k,
                           String title, String message, Map<String, Object> detail,
                           String action, String cameraCode, String refPath) {
            if (!activeKeys.add(k)) {
                return 1L; // 去重：同 key 未恢复不新增事件行
            }
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("category", c);
            call.put("eventType", t);
            call.put("severity", s);
            call.put("sourceKey", k);
            reported.add(call);
            return (long) reported.size();
        }

        @Override
        public Long report(ExceptionCategory c, String t, ExceptionSeverity s, String k,
                           String title, String message, Map<String, Object> detail,
                           String action, String cameraCode, String refPath, boolean silenced) {
            return report(c, t, s, k, title, message, detail, action, cameraCode, refPath);
        }

        @Override
        public int markRecovered(String sourceKey, String eventType) {
            if (activeKeys.remove(sourceKey)) {
                recoveredKey = sourceKey;
                return ++recovered;
            }
            return 0;
        }

        @Override
        public boolean resolve(Long id, String by, String comment) {
            return false;
        }
    }
}
