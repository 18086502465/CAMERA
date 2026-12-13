package com.wms.system.infra.task;

import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 旧表运维告警 → 新表投影（2026-12-10 P1-1，体系规划 §0.2「写入口双轨」）。
 *
 * <p><b>补的洞</b>：磁盘 / 备份 / 清理 / 归档 / 上传失败 / 索引缺失 / 日报失败这类
 * 运维告警由 4 个 shell 脚本 + Java 监听器写旧表 {@code fact_anomaly_alert}，
 * 而异常中心只读新表 {@code sys_exception_event} —— 这些告警在异常中心里
 * <b>一条都看不到</b>，用户要在两个页面之间猜。
 *
 * <p><b>为什么不改 shell 脚本双写</b>：① 现场 cron 脚本「改模板≠改现场」，4 个脚本
 * 都要同步重写再重启，风险面大；② Java 投影随 jar 部署，一处改动即可。
 * 代价是投影有延迟（10 分钟），运维告警本身低频，可接受。
 *
 * <p><b>去重与恢复</b>：sourceKey 用旧表 {@code alert_id}（{@code legacy:{id}}），
 * 旧表同一告警续报只刷新内容不新增行 → 新表也只更新同一条。旧表 resolve 后，
 * 新表按 sourceKey {@code markRecovered} 自动解除。
 *
 * <p><b>跳过 LICENSE_EXPIRED</b>：授权告警已由 {@code LicenseAlertListener} 直接双写
 * 新表（P1-6），投影时跳过，避免同一事件两条。
 *
 * <p><b>范围</b>：只投影 {@link #OPS_TYPES} 里的 SERVER 类运维告警。相机温度 / CPU /
 * 内存等 CAMERA 类告警仍只在旧表展示（前端告警页），本任务不碰，控制回归面。
 */
@Component
public class LegacyAlertProjectionTask {

    private static final Logger log = LoggerFactory.getLogger(LegacyAlertProjectionTask.class);

    /** 只投影这些 SERVER 运维类型（与 FactAnomalyAlertController.OPS_ALERT_TYPES 对齐） */
    static final Set<String> OPS_TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "BACKUP_FAILED", "CLEANUP_FAILED", "ARCHIVE_FAILED",
            "DISK_USAGE_HIGH", "DISK_CAPACITY_LOW", "DISK_FULL",
            "DAILY_REPORT_FAILED", "UPLOAD_FAILED", "SCHEMA_INDEX_MISSING")));
    /** 已由 LicenseAlertListener 直接双写新表，投影跳过 */
    private static final String LICENSE_EXPIRED = "LICENSE_EXPIRED";

    private static final String SQL_ACTIVE =
            "SELECT alert_id, alert_type, alert_level, alert_title, alert_message, detect_time "
                    + "FROM fact_anomaly_alert WHERE is_resolved = 0 ORDER BY alert_id";
    /** 新表里仍活跃的投影行（反查用于恢复对账，event_type 是 markRecovered 的必要参数） */
    private static final String SQL_PROJECTED_ACTIVE =
            "SELECT source_key, event_type FROM sys_exception_event "
                    + "WHERE category = 'SERVER' AND source_key LIKE 'legacy:%' AND is_resolved = 0";
    private static final String SQL_ALERT_ACTIVE =
            "SELECT COUNT(*) FROM fact_anomaly_alert WHERE alert_id = ? AND is_resolved = 0";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    @Scheduled(cron = "${app.alert.legacy-projection.cron:0 */10 * * * ?}")
    public void project() {
        // 心跳放在 return 之前：投影端口缺失时调度仍在跑，不该被判失联
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("system.legacy-alert-projection");
        }
        if (exceptionEventPort == null) {
            return;
        }
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(SQL_ACTIVE);
            Set<String> seenKeys = new HashSet<>();
            int projected = 0;
            for (Map<String, Object> row : rows) {
                String type = str(row.get("alert_type"));
                // LICENSE_EXPIRED 由 LicenseAlertListener 直接双写，投影必须跳过（否则重复）
                if (type == null || LICENSE_EXPIRED.equals(type) || !OPS_TYPES.contains(type)) {
                    continue;
                }
                Object idObj = row.get("alert_id");
                if (idObj == null) {
                    continue;
                }
                String key = "legacy:" + idObj;
                seenKeys.add(key);
                exceptionEventPort.report(
                        ExceptionCategory.SERVER,
                        type,
                        mapSeverity(str(row.get("alert_level"))),
                        key,
                        str(row.get("alert_title")) == null ? type : str(row.get("alert_title")),
                        str(row.get("alert_message")) == null ? type : str(row.get("alert_message")),
                        null,
                        "到「异常告警」页按类型核对处置；旧表告警解决后本条自动解除。",
                        null,
                        null);
                projected++;
            }
            // 恢复对账：新表里仍活跃的 legacy 投影，若旧表对应 alert_id 已 resolve
            // （或被清理），自动 markRecovered，避免「旧表修好了新表还挂着」。
            int recovered = 0;
            List<Map<String, Object>> projectedRows = jdbcTemplate.queryForList(SQL_PROJECTED_ACTIVE);
            for (Map<String, Object> row : projectedRows) {
                String sourceKey = str(row.get("source_key"));
                String eventType = str(row.get("event_type"));
                if (sourceKey == null || !sourceKey.startsWith("legacy:") || eventType == null) {
                    continue;
                }
                String idPart = sourceKey.substring("legacy:".length());
                Long alertId = parseLong(idPart);
                if (alertId == null) {
                    continue;
                }
                Integer stillActive = jdbcTemplate.queryForObject(SQL_ALERT_ACTIVE, Integer.class, alertId);
                if (stillActive == null || stillActive == 0) {
                    exceptionEventPort.markRecovered(sourceKey, eventType);
                    recovered++;
                }
            }
            if (projected > 0 || recovered > 0) {
                log.debug("[旧表投影] 投影 {} 条、解除 {} 条 SERVER 运维告警", projected, recovered);
            }
        } catch (Exception e) {
            log.warn("[旧表投影] 执行出错: {}", e.getMessage());
        }
    }

    /** 旧表级别 → 新表级别：HIGH→HIGH，MEDIUM→WARNING，LOW/其它→INFO */
    static ExceptionSeverity mapSeverity(String raw) {
        if (raw == null) {
            return ExceptionSeverity.WARNING;
        }
        String upper = raw.trim().toUpperCase();
        if ("HIGH".equals(upper) || "CRITICAL".equals(upper)) {
            return ExceptionSeverity.HIGH;
        }
        if ("MEDIUM".equals(upper) || "WARNING".equals(upper)) {
            return ExceptionSeverity.WARNING;
        }
        return ExceptionSeverity.INFO;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Long parseLong(String s) {
        if (s == null || s.trim().isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
