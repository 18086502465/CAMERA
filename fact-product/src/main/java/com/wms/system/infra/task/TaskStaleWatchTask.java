package com.wms.system.infra.task;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 定时任务失联巡检（2026-12-10 P1-2，体系规划 H6）。
 *
 * <p><b>补的洞</b>：现场踩过「改脚本模板不改现场 cron，磁盘巡检一直监控错分区」——
 * 任务静默停摆无人感知。各关键任务入口 {@code touch} 写 {@code sys_task_heartbeat}，
 * 本任务独立扫表：超过 <b>2 × 预期周期</b> 未更新 → {@code TASK_STALE}（SERVER 域）。
 * 心跳恢复（下次执行 touch）后自动解除。
 *
 * <p><b>为什么 2×周期</b>：cron 有秒级抖动、任务本身可能跑几分钟，
 * 用 2 倍阈值避免偶发延迟误报。最小 10 分钟兜底，防止短周期任务抖动刷屏。
 *
 * <p><b>注册表</b>：{@link #EXPECTED_MINUTES} 是「失联了要紧」的关键任务白名单，
 * 不在此表的任务即便 touch 了也不巡检（避免低频归档任务误报）。
 */
@Component
public class TaskStaleWatchTask {

    private static final Logger log = LoggerFactory.getLogger(TaskStaleWatchTask.class);

    static final String RULE_KEY = "system.task-stale";
    static final String EVENT_TYPE = "TASK_STALE";
    static final int MIN_THRESHOLD_MINUTES = 10;

    /** 关键任务 → 预期执行周期（分钟）。失联阈值 = max(2×周期, 10 分钟)。 */
    static final Map<String, Integer> EXPECTED_MINUTES;
    static {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("device.heartbeat-watch", 1);      // 心跳离线巡检：每分钟
        m.put("defect.data-stall", 10);          // 数据断流巡检：每 10 分钟
        m.put("camera.upload-cadence", 30);      // 相机上传节奏学习：每 30 分钟（2026-12-12）
        m.put("defect.upload-failure-rate", 10); // 上传失败率：每 10 分钟
        m.put("system.license-check", 60);       // 授权巡检：每小时
        m.put("device.token-missing", 1440);     // 令牌缺失汇总：每天 03:00
        m.put("analytics.daily-report", 1440);   // 日报物化：每天 00:05
        // ---- 2026-12-13 P1-2：补齐此前完全没有心跳的 10 个调度入口 ----
        // 这些任务此前「静默停摆也无人知晓」—— 清理不跑了，磁盘涨到满才发现。
        m.put("analytics.daily-aggregation", 1);          // 每日聚合检查：每分钟
        m.put("analytics.daily-aggregation-recent", 5);   // 近期窗口刷新：每 5 分钟
        m.put("analytics.daily-report-warmup", 1);        // 日报缓存预热：每 25 秒
        m.put("analytics.line-warmup", 1);                // 产线统计预热：每 55 秒
        m.put("defect.image-archive", 1440);              // 图片归档：每天 02:30
        m.put("defect.test-camera-in-production", 1440);  // 测试相机进产线巡检：每天 07:30
        m.put("defect.upload-log-cleanup", 1440);         // 上传流水清理：每天 02:40
        m.put("system.data-cleanup", 1440);               // 数据清理：每天 02:00
        m.put("system.slow-query-watch", 5);              // 慢查询巡检：每 5 分钟
        m.put("system.legacy-alert-projection", 10);      // 旧告警投影：每 10 分钟
        EXPECTED_MINUTES = Collections.unmodifiableMap(m);
    }

    @Autowired(required = false)
    private TaskHeartbeatPort heartbeatPort;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @Autowired(required = false)
    private AlertRuleService ruleService;

    /**
     * 应用启动时刻 —— 只用于「从未上报」的宽限判定。
     *
     * <p>★ 2026-12-10 首次上线现场即暴露：部署/重启后，日级任务（令牌缺失 03:00、
     * 日报物化 00:05）要等十几个小时才会跑第一轮，此前表里根本没有它的行。
     * 若把「没有行」直接判成失联，重启一次就刷 5 条 HIGH 假告警，其中两条要挂一整天。
     * 这不叫监控，叫噪声 —— 噪声多了就没人看告警了，等于把监控废掉。
     *
     * <p>所以：没有心跳行时，只有<b>运行时长已超过该任务的失联阈值</b>才报。
     * 这不是放宽标准 —— 一个日级任务在跑满两个周期前，本来就没法区分
     * 「坏了」和「还没到点」。
     */
    LocalDateTime startedAt = LocalDateTime.now();

    @Scheduled(cron = "${app.alert.task-stale.cron:0 */10 * * * ?}")
    public void check() {
        if (heartbeatPort == null || exceptionEventPort == null) {
            return;
        }
        // 规则服务缺失时默认启用（任务失联是硬需求，不因规则表不可用而静默丢掉）
        boolean enabled = ruleService == null || ruleService.isEnabled(RULE_KEY);
        if (!enabled) {
            return;
        }
        try {
            Map<String, LocalDateTime> heartbeats = heartbeatPort.loadAll();
            LocalDateTime now = LocalDateTime.now();
            long uptimeMinutes = Math.max(0, Duration.between(startedAt, now).toMinutes());
            boolean silenced = ruleService != null && ruleService.isSilenced(RULE_KEY);
            for (Map.Entry<String, Integer> e : EXPECTED_MINUTES.entrySet()) {
                String taskKey = e.getKey();
                int period = Math.max(1, e.getValue());
                int thresholdMinutes = Math.max(MIN_THRESHOLD_MINUTES, period * 2);
                LocalDateTime last = heartbeats.get(taskKey);
                if (last == null && uptimeMinutes < thresholdMinutes) {
                    // 宽限期内不做判定 —— 但**要给旧告警收尾**：否则重启前留下的
                    // 「从未上报」事件会一直挂着 OPEN，而巡检又不再给它结论，
                    // 变成没人能解释的历史包袱（页面显示失联，实际只是还没到点）。
                    int n = exceptionEventPort.markRecovered(sourceKey(taskKey), EVENT_TYPE);
                    if (n > 0) {
                        log.info("[任务巡检] {} 处于启动宽限期，解除重启前的失联告警", taskKey);
                    }
                    log.debug("[任务巡检] {} 尚未上报，运行 {} 分钟未到阈值 {} 分钟，宽限不报",
                            taskKey, uptimeMinutes, thresholdMinutes);
                    continue;
                }
                if (last == null || last.isBefore(now.minusMinutes(thresholdMinutes))) {
                    report(taskKey, period, thresholdMinutes, last, silenced);
                } else {
                    int n = exceptionEventPort.markRecovered(sourceKey(taskKey), EVENT_TYPE);
                    if (n > 0) {
                        log.info("[任务巡检] {} 心跳恢复，自动解除失联告警", taskKey);
                    }
                }
            }
        } catch (Exception ex) {
            log.error("[任务巡检] 执行出错: {}", ex.getMessage(), ex);
        }
    }

    private void report(String taskKey, int period, int thresholdMinutes,
                        LocalDateTime last, boolean silenced) {
        ExceptionSeverity severity = (ruleService == null)
                ? ExceptionSeverity.HIGH
                : ruleService.severityOf(RULE_KEY, ExceptionSeverity.HIGH);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("taskKey", taskKey);
        detail.put("expectedPeriodMinutes", period);
        detail.put("thresholdMinutes", thresholdMinutes);
        detail.put("lastRunAt", last == null ? null : last.toString());

        String msg = "定时任务 " + taskKey + " 已超过 " + thresholdMinutes
                + " 分钟未更新心跳（预期每 " + period + " 分钟执行一次，最后执行 "
                + (last == null ? "从未" : last) + "）。任务可能已停摆：检查应用 @Scheduled 是否启用、"
                + "现场 cron 模板与实例是否一致（改模板≠改现场）、系统时间与负载。";

        String action = (ruleService == null)
                ? "检查任务是否被禁用、现场 cron 是否与模板一致；恢复后告警自动解除。"
                : ruleService.suggestedActionOf(RULE_KEY,
                        "检查任务是否被禁用、现场 cron 是否与模板一致；恢复后告警自动解除。");

        exceptionEventPort.report(
                ExceptionCategory.SERVER,
                EVENT_TYPE,
                severity,
                sourceKey(taskKey),
                "定时任务失联：" + taskKey,
                msg,
                detail,
                action,
                null,
                null,
                silenced);
        log.warn("[任务巡检] 失联告警: {} 最后心跳={}", taskKey, last);
    }

    private static String sourceKey(String taskKey) {
        return "task:" + taskKey;
    }
}
