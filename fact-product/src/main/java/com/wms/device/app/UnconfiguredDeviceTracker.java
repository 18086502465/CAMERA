package com.wms.device.app;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 未建档设备持续上报告警（2026-12-08 新增，P0）。
 *
 * <p>现场证据：DA4857663 / DA8119456 在产线发心跳但 {@code dim_camera} 无记录，
 * 每次心跳都被 {@code CameraNotConfiguredException} 拒绝、状态全丢，
 * 而原来只有一条每 10 分钟节流一次的 WARN 日志 —— 没有任何告警。
 *
 * <p><b>为什么计数而不是每次都报</b>：心跳 5 秒一次，未建档设备会一直重试。
 * 直接每次上报会让异常中心被同一台设备刷爆。规则默认「1 小时内被拒 3 次」才报，
 * 之后靠 {@code occurrence_count} 累计，只在建档后（首次成功心跳）自动解除。
 *
 * <p>进程内状态、重启清零可接受 —— 与既有 {@code CameraAlertThrottle} 同一策略。
 */
@Component
public class UnconfiguredDeviceTracker {

    private static final Logger log = LoggerFactory.getLogger(UnconfiguredDeviceTracker.class);

    static final String RULE_KEY = "camera.unconfigured-device";
    static final String EVENT_TYPE = "DEVICE_NOT_CONFIGURED";

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @Autowired
    private AlertRuleService ruleService;

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    /** 心跳被 CameraNotConfiguredException 拒绝时调用 */
    public void onRejected(String deviceId) {
        if (deviceId == null || deviceId.trim().isEmpty()
                || exceptionEventPort == null || !ruleService.isEnabled(RULE_KEY)) {
            return;
        }
        int windowMinutes = Math.max(1, ruleService.intValue(RULE_KEY, "windowMinutes", 60));
        int minCount = Math.max(1, ruleService.intValue(RULE_KEY, "minCount", 3));
        long now = System.currentTimeMillis();
        Counter c = counters.computeIfAbsent(deviceId, k -> new Counter(now));
        synchronized (c) {
            if (now - c.windowStartAt > windowMinutes * 60_000L) {
                c.windowStartAt = now;
                c.count = 0;
            }
            c.count++;
            if (c.count >= minCount && reported.add(deviceId)) {
                report(deviceId, c.count, windowMinutes);
            }
        }
    }

    /** 心跳成功处理（设备已建档）时调用，自动解除告警 */
    public void onAccepted(String deviceId) {
        if (deviceId == null || !reported.remove(deviceId)) {
            return;
        }
        counters.remove(deviceId);
        int n = exceptionEventPort.markRecovered(sourceKey(deviceId), EVENT_TYPE);
        if (n > 0) {
            log.info("[未建档设备] {} 已建档，自动解除告警", deviceId);
        }
    }

    private void report(String deviceId, int count, int windowMinutes) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("rejectedCount", count);
        detail.put("windowMinutes", windowMinutes);
        exceptionEventPort.report(
                ExceptionCategory.CAMERA,
                EVENT_TYPE,
                ruleService.severityOf(RULE_KEY, ExceptionSeverity.WARNING),
                sourceKey(deviceId),
                "未登记的设备在上报：" + deviceId,
                "设备 " + deviceId + " 最近 " + windowMinutes + " 分钟里上报了 " + count
                        + " 次，但系统里没有这台相机的档案，心跳和图片都不会保存。请先在相机管理里登记这台设备。",
                detail,
                ruleService.suggestedActionOf(RULE_KEY,
                        "在相机档案里登记这个设备并选择所属工位；登记成功后这条提示会自动消失。"),
                deviceId,
                null,
                ruleService.isSilenced(RULE_KEY));
        log.warn("[未建档设备] 告警: {} 被拒 {} 次", deviceId, count);
    }

    static String sourceKey(String deviceId) {
        return "device:" + deviceId;
    }

    private static final class Counter {
        long windowStartAt;
        int count;

        Counter(long windowStartAt) {
            this.windowStartAt = windowStartAt;
        }
    }
}
