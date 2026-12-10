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
 * ② 从未运行过的任务在启动宽限过后也报（lastRunAt=null）；③ 心跳恢复后自动解除。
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
        // 默认模拟「已跑很久的进程」：否则新加的启动宽限会让「从未上报」类断言永远不报警
        ReflectionTestUtils.setField(task, "startedAt", LocalDateTime.now().minusDays(3));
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
    @DisplayName("刚启动且任务尚未跑首轮 → 宽限不报（否则每次重启刷一堆假告警）")
    void freshStartupIsTolerated() {
        // 现场实例：部署后 10:27 重启，10:30 巡检就把 5 个「还没到点」的任务全报成失联，
        // 其中日级任务要挂到次日 —— 这类噪声会直接把告警可信度耗光。
        ReflectionTestUtils.setField(task, "startedAt", LocalDateTime.now());
        heartbeats.clear();
        task.check();
        assertTrue(eventPort.reported.isEmpty(), "启动宽限内不该把「还没跑过」当成失联");

        // 运行超过最长阈值（日级任务 2880 分钟）仍无心跳 → 这才是真失联
        ReflectionTestUtils.setField(task, "startedAt", LocalDateTime.now().minusMinutes(2881));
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

    @Test
    @DisplayName("启动宽限期内的旧失联告警要被解除，不能挂着 OPEN 没人收尾")
    void gracePeriodClearsLegacyAlerts() {
        ReflectionTestUtils.setField(task, "startedAt", LocalDateTime.now());
        heartbeats.clear();
        // 模拟重启前留下的活跃事件
        eventPort.activeKeys.add("task:device.token-missing");
        task.check();
        assertTrue(eventPort.reported.isEmpty(), "宽限期内不该新增告警");
        assertEquals(1, eventPort.recovered);
        assertEquals("task:device.token-missing", eventPort.recoveredKey);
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
