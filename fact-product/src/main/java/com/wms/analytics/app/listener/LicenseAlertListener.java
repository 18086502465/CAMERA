package com.wms.analytics.app.listener;

import com.wms.analytics.infra.repository.AnomalyAlertRepository;
import com.wms.shared.common.event.LicenseAlertEvent;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 授权状态告警监听器（2026-11-23 决策 #7 / LIC-12）。
 *
 * <p>{@code LicenseCheckTask}（system 域）巡检到状态变化时发布 {@link LicenseAlertEvent}，
 * 本监听器负责落库 {@code fact_anomaly_alert}。此前授权到期/无效只打 WARN 日志，
 * 无人盯着 journald 就发现不了 —— 产线夜里跑着，早上才发现"昨天就过期了"。
 *
 * <p><b>去重与恢复</b>：落库走 {@link AnomalyAlertRepository#insertCameraAlert}，
 * 按 {@code (0,0,LICENSE_EXPIRED)} 去重 —— 同类型未恢复行只刷新内容不新增；
 * 授权恢复正常时按同一键找活跃行并 resolve，不产生新告警。
 *
 * <p>告警类型 {@code LICENSE_EXPIRED} 必须同步
 * {@code FactAnomalyAlertController.OPS_ALERT_TYPES}，否则会被当业务告警按级别排序、
 * 在相机告警密集时沉底（运维类告警永远最前的约定）。
 */
@Component
public class LicenseAlertListener {

    /** 告警类型 —— 必须同步 FactAnomalyAlertController.OPS_ALERT_TYPES */
    public static final String ALERT_TYPE = "LICENSE_EXPIRED";
    /** 新表去重键 —— 旧表固定 0/0，新表沿用同一口径（授权是服务器级，无相机维度） */
    public static final String SOURCE_KEY = "license:server";

    private static final Logger log = LoggerFactory.getLogger(LicenseAlertListener.class);

    @Autowired
    private AnomalyAlertRepository anomalyAlertRepository;

    /** 新表写入端口（2026-12-10 P1-6）：旧表写异常中心看不到，双写新表 */
    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @EventListener
    public void onLicenseAlert(LicenseAlertEvent event) {
        try {
            if (event.isRecovered()) {
                Long id = anomalyAlertRepository.findUnresolvedAlertId(0, 0, ALERT_TYPE);
                if (id != null) {
                    anomalyAlertRepository.resolveCameraAlert(id, "AUTO_RECOVER");
                    log.info("授权恢复正常，已自动关闭 {} 告警: id={}", ALERT_TYPE, id);
                }
                reportNewTableRecovered();
                return;
            }

            String status = event.getStatus() == null ? "UNKNOWN" : event.getStatus();
            String statusLabel = statusLabel(status);
            // 2026-12-15：EXPIRING（剩余 ≤ warn-days，默认 30 天）也进告警，但只算「提醒」——
            // 旧表 WARNING、新表 WARNING；问题态维持 HIGH。
            boolean expiring = "EXPIRING".equals(status);
            String level = expiring ? "WARNING" : "HIGH";
            String title = expiring ? "服务器授权即将到期" : "服务器授权异常：" + statusLabel;
            // 关键信息（状态/到期日/处置）放前 500 字 —— alert_message varchar(2000)，
            // Repository 会自动截断，但现场约定关键信息必须在前 500 字内可见。
            StringBuilder message = new StringBuilder()
                    .append(expiring ? "服务器授权即将到期，到期日 " : "服务器" + statusLabel + "，到期日 ")
                    .append(event.getExpireAt() == null ? "未知" : event.getExpireAt())
                    .append("，剩余 ").append(event.getDaysLeft() == null ? "未知" : event.getDaysLeft()).append(" 天。")
                    .append(truncate(event.getMessage(), 300));
            if (expiring) {
                message.append("。到期后管理页面将锁定（设备上报是否暂停由过期策略决定），请尽快联系供应商续期。");
            } else {
                message.append("。请到「服务器授权」页核对授权文件和机器码，到期请联系供应商续期。");
            }

            anomalyAlertRepository.insertCameraAlert(0, 0, ALERT_TYPE, level, title, message.toString());
            reportNewTable(event, status, title, message.toString(),
                    expiring ? ExceptionSeverity.WARNING : ExceptionSeverity.HIGH);
        } catch (Exception e) {
            // 告警本身失败不能掩盖原始巡检日志（已在 LicenseCheckTask 落盘）
            log.warn("写入 {} 告警失败: {}", ALERT_TYPE, e.getMessage());
        }
    }

    /**
     * 双写新表 sys_exception_event（P1-6）。
     *
     * <p>异常中心（{@code /v1/exceptions}）只读新表，授权告警此前只写旧表
     * {@code fact_anomaly_alert} → 新中心的 SERVER 域永远看不到授权到期。
     * 这里补一次写入；端口内部吞异常，写失败只记 WARN，绝不影响旧表主流程。
     */
    private void reportNewTable(LicenseAlertEvent event, String status, String title, String message,
                                ExceptionSeverity severity) {
        if (exceptionEventPort == null) {
            return;
        }
        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("status", status);
            detail.put("expireAt", event.getExpireAt());
            detail.put("daysLeft", event.getDaysLeft());
            exceptionEventPort.report(
                    ExceptionCategory.SERVER,
                    ALERT_TYPE,
                    severity,
                    SOURCE_KEY,
                    title,
                    message,
                    detail,
                    "到「服务器授权」页核对授权文件与机器码；到期续期请联系供应商重新签发。",
                    null,
                    null);
        } catch (Exception e) {
            log.warn("双写新表 {} 告警失败（不影响旧表）: {}", ALERT_TYPE, e.getMessage());
        }
    }

    /** 恢复时同步解除新表事件（与旧表 resolve 配对） */
    private void reportNewTableRecovered() {
        if (exceptionEventPort == null) {
            return;
        }
        try {
            exceptionEventPort.markRecovered(SOURCE_KEY, ALERT_TYPE);
        } catch (Exception e) {
            log.warn("解除新表 {} 告警失败（不影响旧表）: {}", ALERT_TYPE, e.getMessage());
        }
    }

    private static String statusLabel(String status) {
        switch (status) {
            case "EXPIRED": return "已过期";
            case "EXPIRING": return "即将到期";
            case "INVALID": return "授权文件无效";
            case "MACHINE_MISMATCH": return "授权与本机不匹配";
            case "MISSING": return "未安装授权文件";
            case "NOT_YET": return "授权尚未生效";
            case "TRIAL": return "试用中";
            case "VALID": return "正常";
            default: return status;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
