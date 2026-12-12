package com.wms.device.infra.task;

import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 相机心跳离线巡检（2026-12-08 新增，P0 最大盲区）。
 *
 * <p><b>为什么必须独立巡检</b>：现有 5 类相机告警全部挂在心跳到达链路上 ——
 * 心跳一停，判定条件再也不计算。现场 DA6560407 / DA6560418 离线 6 天、
 * 近 30 天零心跳告警，就是这个机制必然的结果（见踩坑速查 §二十九）。
 * 本任务直接扫 {@code camera_status.last_heartbeat_at}，完全不依赖设备还活着。
 *
 * <p><b>范围</b>：只查 {@code dim_camera.is_deleted=0 AND camera_type='REAL'}。
 * TEST 相机不告警——现场 16 台 TEST 混在产线，若一起报会瞬间刷屏淹没真实风险。
 *
 * <p><b>去重</b>：靠 {@link ExceptionEventPort} 的唯一键合并，且进程内记住「已报过」的相机，
 * 只在状态翻转时写库/解除，避免每分钟一次 UPDATE。服务重启后从库里未解决事件恢复这份状态。
 *
 * <p><b>静默</b>：静默窗口内照常入库，只是标记 is_silenced=1，页面显示「静默中」。
 */
@Component
public class CameraHeartbeatWatchTask {

    private static final Logger log = LoggerFactory.getLogger(CameraHeartbeatWatchTask.class);

    /**
     * ★ 2026-12-12：改为引用 {@link com.wms.device.app.ICameraStatusService#HEARTBEAT_RULE_KEY}，
     * 与相机状态页的在线/离线判定**共用同一个规则键与阈值** ——
     * 原先是两处各自写死字面量，页面按 30s/120s 自算、本任务按 5 分钟算，
     * 同一台相机可能"页面显示离线、系统不告警"。
     */
    static final String RULE_KEY = com.wms.device.app.ICameraStatusService.HEARTBEAT_RULE_KEY;
    static final String EVENT_TYPE = "HEARTBEAT_TIMEOUT";
    private static final String SQL =
            "SELECT s.camera_code, s.camera_name, s.last_heartbeat_at, s.line_id, s.workstation_id "
                    + "FROM camera_status s JOIN dim_camera d ON d.camera_code = s.camera_code "
                    + "WHERE d.is_deleted = 0 AND d.camera_type = 'REAL' AND s.is_active = 1";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @Autowired
    private AlertRuleService ruleService;

    /** 任务心跳（P1-2）：独立巡检任务失联；旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /** 已上报离线的相机编码；心跳恢复时从此集合移除并解除事件 */
    private final Set<String> reported = ConcurrentHashMap.newKeySet();
    private volatile boolean restoredFromDb = false;

    @Scheduled(cron = "${app.alert.heartbeat-watch.cron:0 */1 * * * ?}")
    public void check() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("device.heartbeat-watch");
        }
        if (exceptionEventPort == null || !ruleService.isEnabled(RULE_KEY)) {
            return;
        }
        try {
            restoreReportedFromDb();
            int timeoutMinutes = ruleService.intValue(RULE_KEY, "timeoutMinutes", 5);
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime threshold = now.minusMinutes(Math.max(1, timeoutMinutes));
            boolean silenced = ruleService.isSilenced(RULE_KEY);

            List<CameraState> states = loadStates();
            for (CameraState s : states) {
                boolean stale = s.lastHeartbeatAt == null || s.lastHeartbeatAt.isBefore(threshold);
                if (stale) {
                    if (reported.add(s.cameraCode)) {
                        report(s, timeoutMinutes, silenced);
                    }
                } else if (reported.remove(s.cameraCode)) {
                    int n = exceptionEventPort.markRecovered(sourceKey(s.cameraCode), EVENT_TYPE);
                    if (n > 0) {
                        log.info("[心跳巡检] {} 心跳恢复，自动解除离线告警", s.cameraCode);
                    }
                }
            }
        } catch (Exception e) {
            log.error("[心跳巡检] 执行出错: {}", e.getMessage(), e);
        }
    }

    private void report(CameraState s, int timeoutMinutes, boolean silenced) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("timeoutMinutes", timeoutMinutes);
        detail.put("lastHeartbeatAt", s.lastHeartbeatAt == null ? null : s.lastHeartbeatAt.toString());
        detail.put("lineId", s.lineId);
        detail.put("workstationId", s.workstationId);

        String name = s.cameraName == null || s.cameraName.trim().isEmpty() ? s.cameraCode : s.cameraName;
        String msg = "相机 " + name + "(" + s.cameraCode + ") 心跳已超过 " + timeoutMinutes
                + " 分钟未更新" + (s.lastHeartbeatAt == null ? "（从未收到心跳）" : "，最后心跳 " + s.lastHeartbeatAt)
                + "。巡检扫 camera_status 独立判定，不依赖设备上报。";

        exceptionEventPort.report(
                ExceptionCategory.CAMERA,
                EVENT_TYPE,
                ruleService.severityOf(RULE_KEY, ExceptionSeverity.HIGH),
                sourceKey(s.cameraCode),
                "相机心跳离线",
                msg,
                detail,
                ruleService.suggestedActionOf(RULE_KEY,
                        "检查相机供电/网线与采集程序；心跳恢复后告警自动解除。"),
                s.cameraCode,
                null,
                silenced);
        log.warn("[心跳巡检] 离线告警: {} 最后心跳={}", s.cameraCode, s.lastHeartbeatAt);
    }

    private List<CameraState> loadStates() {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(SQL);
            List<CameraState> out = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                CameraState s = new CameraState();
                s.cameraCode = str(row.get("camera_code"));
                s.cameraName = str(row.get("camera_name"));
                s.lastHeartbeatAt = toLocalDateTime(row.get("last_heartbeat_at"));
                s.lineId = toInt(row.get("line_id"));
                s.workstationId = toInt(row.get("workstation_id"));
                if (s.cameraCode != null) {
                    out.add(s);
                }
            }
            return out;
        } catch (DataAccessException e) {
            log.warn("[心跳巡检] 读取相机状态失败: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /** 服务重启后从库里未解决事件恢复「已报过」状态，避免心跳恢复时不解除 */
    private void restoreReportedFromDb() {
        if (restoredFromDb) {
            return;
        }
        restoredFromDb = true;
        try {
            List<String> keys = jdbcTemplate.queryForList(
                    "SELECT source_key FROM sys_exception_event "
                            + "WHERE category = 'CAMERA' AND event_type = ? AND is_resolved = 0",
                    String.class, EVENT_TYPE);
            for (String key : keys) {
                if (key != null && key.startsWith("camera:")) {
                    reported.add(key.substring("camera:".length()));
                }
            }
        } catch (DataAccessException e) {
            log.warn("[心跳巡检] 恢复已报状态失败（首次建表前属正常）: {}", e.getMessage());
        }
    }

    static String sourceKey(String cameraCode) {
        return "camera:" + cameraCode;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    /**
     * 把 JDBC 取出的时间列统一转成 {@link LocalDateTime}。
     *
     * <p>★ 2026-12-09 现场事故：原实现只判 {@code instanceof Timestamp}，
     * 而 MySQL Connector/J 8.0 的 {@code getObject()} 对 DATETIME 列返回
     * {@code java.time.LocalDateTime}（不是 Timestamp）——条件恒为假，
     * 所有相机的心跳都被读成 null，导致 19 台在线相机被整批误报「从未收到心跳」，
     * 且心跳恢复后也无法自动解除（日志见 {@code [心跳巡检] 离线告警: xx 最后心跳=null}）。
     *
     * <p>这里按「实际可能出现的类型」逐个匹配，不再假设单一类型；
     * 认不出来时返回 null 并留 WARN，避免再次静默错判。
     */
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
        if (v instanceof java.sql.Date) {
            return ((java.sql.Date) v).toLocalDate().atStartOfDay();
        }
        if (v instanceof java.util.Date) {
            return new Timestamp(((java.util.Date) v).getTime()).toLocalDateTime();
        }
        if (v instanceof CharSequence) {
            String s = v.toString().trim();
            if (s.isEmpty()) {
                return null;
            }
            try {
                return LocalDateTime.parse(s.replace(' ', 'T'));
            } catch (RuntimeException ignored) {
                // 继续走下面的告警分支
            }
        }
        log.warn("[心跳巡检] 无法识别的心跳时间类型: {}（值={}），按无心跳处理",
                v.getClass().getName(), v);
        return null;
    }

    private static Integer toInt(Object v) {
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return v == null ? null : Integer.valueOf(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 供测试与复用：一台相机的状态快照 */
    static final class CameraState {
        String cameraCode;
        String cameraName;
        LocalDateTime lastHeartbeatAt;
        Integer lineId;
        Integer workstationId;
    }
}
