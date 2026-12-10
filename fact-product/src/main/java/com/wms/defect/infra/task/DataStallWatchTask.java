package com.wms.defect.infra.task;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据断流 / 产量骤降巡检（2026-12-08 新增，P0）。
 *
 * <p><b>补的是上传失败率监控补不到的盲区</b>：失败率靠 {@code defect_image_upload_log} 算，
 * 相机干脆不上传时一条流水都没有，失败率显示 0% 反而像「完全正常」。
 * 这里按「同相机近 7 天同一小时的图片量」做基线，判断「该有却没有」。
 *
 * <p><b>两档阈值</b>（老板 2026-12-08 拍板，实际从规则表读）：
 * <ul>
 *   <li>低于基线 10% → {@code DATA_STALL} / HIGH（数据断流）</li>
 *   <li>低于基线 50% → {@code OUTPUT_DROP} / WARNING（产量骤降）</li>
 * </ul>
 * 基线样本 &lt; 30 张不判 —— 夜班本来就没产量，不能拿 2 张当基线制造误报。
 *
 * <p><b>依赖抑制</b>：相机已报 {@code HEARTBEAT_TIMEOUT} 时跳过本任务 ——
 * 根因是设备离线，再发一条断流只是噪音（体系规范 §3.3）。
 */
@Component
public class DataStallWatchTask {

    private static final Logger log = LoggerFactory.getLogger(DataStallWatchTask.class);

    static final String RULE_STALL = "business.data-stall";
    static final String RULE_DROP = "business.output-drop";
    static final String EVENT_STALL = "DATA_STALL";
    static final String EVENT_DROP = "OUTPUT_DROP";

    private static final String SQL_CURRENT =
            "SELECT f.camera_id AS camera, COUNT(*) AS cnt "
                    + "FROM defect_image_file f JOIN dim_camera d ON d.camera_code = f.camera_id "
                    + "WHERE d.is_deleted = 0 AND d.camera_type = 'REAL' "
                    + "  AND f.capture_time >= DATE_SUB(NOW(), INTERVAL ? MINUTE) "
                    + "GROUP BY f.camera_id";
    private static final String SQL_BASELINE =
            "SELECT f.camera_id AS camera, COUNT(*) / 7 AS cnt "
                    + "FROM defect_image_file f JOIN dim_camera d ON d.camera_code = f.camera_id "
                    + "WHERE d.is_deleted = 0 AND d.camera_type = 'REAL' "
                    + "  AND f.capture_time >= DATE_SUB(CURDATE(), INTERVAL 7 DAY) "
                    + "  AND f.capture_time < CURDATE() AND HOUR(f.capture_time) = ? "
                    + "GROUP BY f.camera_id";
    private static final String SQL_OFFLINE =
            "SELECT source_key FROM sys_exception_event "
                    + "WHERE category = 'CAMERA' AND event_type = 'HEARTBEAT_TIMEOUT' AND is_resolved = 0";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @Autowired
    private AlertRuleService ruleService;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /** 已报过的相机+事件类型，状态翻转时才写库 */
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    @Scheduled(cron = "${app.alert.data-stall.cron:0 */10 * * * ?}")
    public void check() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("defect.data-stall");
        }
        if (exceptionEventPort == null
                || (!ruleService.isEnabled(RULE_STALL) && !ruleService.isEnabled(RULE_DROP))) {
            return;
        }
        try {
            int window = ruleService.intValue(RULE_STALL, "windowMinutes", 30);
            double stallRatio = ruleService.doubleValue(RULE_STALL, "baselineRatio", 0.10);
            double dropRatio = ruleService.doubleValue(RULE_DROP, "dropRatio", 0.50);
            int minBaseline = ruleService.intValue(RULE_STALL, "minBaseline", 30);
            boolean silenced = ruleService.isSilenced(RULE_STALL);

            Map<String, Integer> current = countByCamera(SQL_CURRENT, window);
            Map<String, Integer> baseline = countByCamera(SQL_BASELINE, LocalDateTime.now().getHour());
            Set<String> offline = loadOfflineCameras();

            List<Decision> decisions = evaluate(current, baseline, offline,
                    stallRatio, dropRatio, minBaseline);
            for (Decision d : decisions) {
                String key = d.cameraCode + "|" + d.eventType;
                if (d.active) {
                    if (reported.add(key)) {
                        report(d, window, silenced);
                    }
                } else if (reported.remove(key)) {
                    exceptionEventPort.markRecovered("camera:" + d.cameraCode, d.eventType);
                }
            }
        } catch (Exception e) {
            log.error("[数据断流巡检] 执行出错: {}", e.getMessage(), e);
        }
    }

    /**
     * 纯判定逻辑（供测试直接调用，无数据库依赖）。
     *
     * <p>对每台有基线的 REAL 相机产出一个判定：断流优先于骤降（同一时刻只发一条），
     * 已离线的相机直接跳过（依赖抑制）。基线不足的相机产出 inactive 判定用于解除旧告警。
     */
    static List<Decision> evaluate(Map<String, Integer> current,
                                   Map<String, Integer> baseline,
                                   Set<String> offline,
                                   double stallRatio, double dropRatio, int minBaseline) {
        List<Decision> out = new ArrayList<>();
        if (baseline == null || baseline.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, Integer> e : baseline.entrySet()) {
            String camera = e.getKey();
            int base = e.getValue() == null ? 0 : e.getValue();
            int now = current == null || current.get(camera) == null ? 0 : current.get(camera);
            boolean available = base >= minBaseline && !offline.contains(camera);
            String type = null;
            ExceptionSeverity severity = null;
            if (available && now < base * stallRatio) {
                type = EVENT_STALL;
                severity = ExceptionSeverity.HIGH;
            } else if (available && now < base * dropRatio) {
                type = EVENT_DROP;
                severity = ExceptionSeverity.WARNING;
            }
            // 两条判定都要覆盖：修好断流但产量仍偏低时，应把 HIGH 解除、保留 WARNING
            out.add(new Decision(camera, EVENT_STALL, ExceptionSeverity.HIGH,
                    EVENT_STALL.equals(type), base, now, stallRatio));
            out.add(new Decision(camera, EVENT_DROP, ExceptionSeverity.WARNING,
                    EVENT_DROP.equals(type), base, now, dropRatio));
        }
        return out;
    }

    private void report(Decision d, int window, boolean silenced) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("windowMinutes", window);
        detail.put("current", d.current);
        detail.put("baseline", d.baseline);
        detail.put("ratio", d.ratio);
        String rule = EVENT_STALL.equals(d.eventType) ? RULE_STALL : RULE_DROP;
        String title = EVENT_STALL.equals(d.eventType) ? "相机数据断流" : "相机产量骤降";
        String msg = "相机 " + d.cameraCode + " 最近 " + window + " 分钟上报 " + d.current
                + " 张，近 7 天同时段基线 " + d.baseline + " 张（比值 "
                + String.format("%.1f%%", d.current * 100.0 / Math.max(1, d.baseline))
                + "，阈值 " + String.format("%.0f%%", d.ratio * 100) + "）。";
        exceptionEventPort.report(
                ExceptionCategory.BUSINESS,
                d.eventType,
                ruleService.severityOf(rule, d.severity),
                "camera:" + d.cameraCode,
                title,
                msg,
                detail,
                ruleService.suggestedActionOf(rule,
                        "先确认心跳是否在线；心跳正常则检查采集程序与图片上传链路。"),
                d.cameraCode,
                null,
                silenced);
        log.warn("[数据断流巡检] {} {}: 当前={} 基线={}", d.cameraCode, d.eventType, d.current, d.baseline);
    }

    private Map<String, Integer> countByCamera(String sql, int arg) {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, arg);
            Map<String, Integer> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                Object cam = row.get("camera");
                Object cnt = row.get("cnt");
                if (cam == null || cnt == null) {
                    continue;
                }
                out.put(String.valueOf(cam), ((Number) cnt).intValue());
            }
            return out;
        } catch (DataAccessException e) {
            log.warn("[数据断流巡检] 查询失败: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    private Set<String> loadOfflineCameras() {
        try {
            Set<String> out = ConcurrentHashMap.newKeySet();
            for (String key : jdbcTemplate.queryForList(SQL_OFFLINE, String.class)) {
                if (key != null && key.startsWith("camera:")) {
                    out.add(key.substring("camera:".length()));
                }
            }
            return out;
        } catch (DataAccessException e) {
            // 表未建时视为「没有离线相机」，让本任务照常工作（不因为依赖服务不可用而静默）
            return Collections.emptySet();
        }
    }

    /** 单台相机的判定结果 */
    static final class Decision {
        final String cameraCode;
        final String eventType;
        final ExceptionSeverity severity;
        final boolean active;
        final int baseline;
        final int current;
        final double ratio;

        Decision(String cameraCode, String eventType, ExceptionSeverity severity,
                 boolean active, int baseline, int current, double ratio) {
            this.cameraCode = cameraCode;
            this.eventType = eventType;
            this.severity = severity;
            this.active = active;
            this.baseline = baseline;
            this.current = current;
            this.ratio = ratio;
        }
    }
}
