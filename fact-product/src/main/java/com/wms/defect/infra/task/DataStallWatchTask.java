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

import java.sql.Timestamp;
import java.time.LocalDate;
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
    /**
     * 基线：各 REAL 相机「过去 7 天同一小时」的每小时平均张数。
     *
     * <p>★ 2026-12-22 拆批：原实现是一条 {@code WHERE ... HOUR(capture_time) = ?} 的 SQL，
     * 每 10 分钟全扫 7 天约 140 万行（{@code HOUR()} 用不上索引）。
     * 现改为「按相机 × 7 个 1 小时区间」逐台查（见 {@link #loadBaseline}）：
     * 走 {@code idx_defect_file_camera_id_capture_time (camera_id, capture_time)} 的 7 段索引范围，
     * 单台每小时只读几百行，10 分钟一轮的 IO 从 GB 级降到 MB 级，语义不变。
     */
    private static final String SQL_BASELINE_CAMERAS =
            "SELECT camera_code FROM dim_camera WHERE IFNULL(is_deleted,0) = 0 AND camera_type = 'REAL'";
    private static final String SQL_OFFLINE =
            "SELECT source_key FROM sys_exception_event "
                    + "WHERE category = 'CAMERA' AND event_type = 'HEARTBEAT_TIMEOUT' AND is_resolved = 0";

    /**
     * 各相机「距上一张图多久」（秒）—— 用相机自己的节奏判断「是真停了还是在批量间隙」。
     *
     * <p>★ 2026-12-12：口径对齐窗口后，30 分钟窗口 + 10% 阈值对**突发上传**的相机太敏感
     * （DA5443647 上传间隔 P50 40 秒但 P99 45 分钟，一次换型间隙就能让窗口内只剩 1 张，
     * 1 &lt; 22.5×10% 直接报 HIGH）。这里按相机自身 P99 卡一道闸：
     * <b>页面说「上传 离线」才允许报断流</b> —— 界面上还是黄灯（延迟）就说明在它自己的
     * 正常空档内，此时报警只会训练现场忽略告警。
     */
    /**
     * 「距上一张图多久」—— 每台 REAL 相机用相关子查询取 MAX(create_time)。
     *
     * <p>★ 2026-12-22：原实现 {@code JOIN dim_camera ... GROUP BY f.camera_id} 全表聚合，
     * 现改为按相机走 {@code idx_defect_file_cam_time_desc (camera_id, create_time, ...)} 的
     * 倒序索引取最大值（每台一次索引定位），语义等价、不再扫全表。
     */
    private static final String SQL_LAST_UPLOAD =
            "SELECT d.camera_code AS camera,"
                    + " TIMESTAMPDIFF(SECOND,"
                    + "   (SELECT MAX(f.create_time) FROM defect_image_file f WHERE f.camera_id = d.camera_code),"
                    + "   NOW()) AS gapSeconds "
                    + "FROM dim_camera d "
                    + "WHERE IFNULL(d.is_deleted,0) = 0 AND d.camera_type = 'REAL'";

    /** 各相机自身上传间隔 P99（秒），与相机状态页共用同一列 */
    private static final String SQL_CADENCE =
            "SELECT camera_code, expected_upload_p99_seconds FROM camera_status "
                    + "WHERE expected_upload_p99_seconds IS NOT NULL";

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

    /**
     * 是否已从库里恢复「未解决事件」到 {@link #reported}。
     *
     * <p>★ 2026-12-12 补：重启后 {@code reported} 是空的，如果某条事件在重启前就已存在、
     * 重启后判定又变成「不该报」，`reported.remove(key)` 返回 false → **永远不会 markRecovered**，
     * 那条假告警就永久挂在异常中心（本次上线就遇到：DA5443647 的假 DATA_STALL）。
     * 心跳巡检早已这么做（{@code CameraHeartbeatWatchTask} 从库里恢复），这里补齐。
     */
    private volatile boolean openStateLoaded = false;

    /** 未解决的断流/骤降事件（用于重启后恢复"已报过"集合） */
    private static final String SQL_OPEN_EVENTS =
            "SELECT source_key, event_type FROM sys_exception_event "
                    + "WHERE is_resolved = 0 AND event_type IN ('DATA_STALL','OUTPUT_DROP')";

    @Scheduled(cron = "${app.alert.data-stall.cron:0 */10 * * * ?}")
    public void check() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("defect.data-stall");
        }
        if (exceptionEventPort == null
                || (!ruleService.isEnabled(RULE_STALL) && !ruleService.isEnabled(RULE_DROP))) {
            return;
        }
        loadOpenEventsOnce();
        try {
            int window = ruleService.intValue(RULE_STALL, "windowMinutes", 30);
            double stallRatio = ruleService.doubleValue(RULE_STALL, "baselineRatio", 0.10);
            double dropRatio = ruleService.doubleValue(RULE_DROP, "dropRatio", 0.50);
            int minBaseline = ruleService.intValue(RULE_STALL, "minBaseline", 30);
            boolean silenced = ruleService.isSilenced(RULE_STALL);

            Map<String, Integer> current = countByCamera(SQL_CURRENT, window);
            Map<String, Integer> baseline = loadBaseline(LocalDateTime.now().getHour());
            Set<String> offline = loadOfflineCameras();

            // ★ 2026-12-12 修口径：SQL_BASELINE 算的是「同时段每**小时**平均张数」，
            //   而 SQL_CURRENT 取的是最近 window 分钟的**实际**张数。
            //   原实现直接相比 → 稳态相机的比值恒约为 window/60，window=30 时等于 0.5，
            //   正好压在 output-drop 的 0.5 阈值上：现场 8 条 OUTPUT_DROP 未解除里，
            //   DA9200623(0.34→0.68)、DA9200624(0.32→0.64)、DA6560422(0.09→0.18)
            //   都是这条口径错配造出来的假告警。
            //   正确做法：把基线按窗口等比缩放，两边都换成「同一段时间内的张数」。
            double windowScale = window / 60.0;

            List<Decision> decisions = evaluate(current, baseline, offline,
                    stallRatio, dropRatio, minBaseline, windowScale,
                    loadIntMap(SQL_LAST_UPLOAD, "camera", "gapSeconds"),
                    loadIntMap(SQL_CADENCE, "camera_code", "expected_upload_p99_seconds"));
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
        // 兼容旧调用：把传入基线当作「已与窗口对齐」的量
        return evaluate(current, baseline, offline, stallRatio, dropRatio, minBaseline, 1.0);
    }

    /**
     * 纯判定逻辑（窗口对齐版，2026-12-12）。
     *
     * @param windowScale 基线换算系数 = windowMinutes / 60.0。
     *                    {@code baseline} 是「同时段每**小时**平均张数」，
     *                    乘这个系数才与 {@code current}（最近 window 分钟张数）同量纲。
     *                    <b>样本下限 minBaseline 仍按每小时口径判</b>，不参与缩放 ——
     *                    它表达的是「这台相机是否够密集、值得监控」，与窗口无关。
     */
    static List<Decision> evaluate(Map<String, Integer> current,
                                   Map<String, Integer> baseline,
                                   Set<String> offline,
                                   double stallRatio, double dropRatio, int minBaseline,
                                   double windowScale) {
        return evaluate(current, baseline, offline, stallRatio, dropRatio, minBaseline,
                windowScale, null, null);
    }

    /**
     * 纯判定逻辑（含「按相机自身节奏」的静默闸门）。
     *
     * @param gapSeconds      各相机距上一张图的秒数（缺项表示从未上传）
     * @param cadenceP99      各相机自身上传间隔 P99（秒），与相机状态页同源；
     *                        缺项（样本不足）时退回「整个窗口都没有图」才算断流
     *
     * <p>闸门的存在理由见 {@link #SQL_LAST_UPLOAD} 注释：突发上传的相机在窗口内只剩
     * 1~2 张是正常波动，只有**超出自身上传间隔 P99** 才配得上 HIGH 级「数据断流」；
     * 不到这个程度但仍低于基线，仍按 WARNING「产量骤降」提醒。
     */
    static List<Decision> evaluate(Map<String, Integer> current,
                                   Map<String, Integer> baseline,
                                   Set<String> offline,
                                   double stallRatio, double dropRatio, int minBaseline,
                                   double windowScale,
                                   Map<String, Integer> gapSeconds,
                                   Map<String, Integer> cadenceP99) {
        List<Decision> out = new ArrayList<>();
        if (baseline == null || baseline.isEmpty()) {
            return out;
        }
        double scale = windowScale > 0 ? windowScale : 1.0;
        for (Map.Entry<String, Integer> e : baseline.entrySet()) {
            String camera = e.getKey();
            int basePerHour = e.getValue() == null ? 0 : e.getValue();
            int now = current == null || current.get(camera) == null ? 0 : current.get(camera);
            // 与 current 同量纲的基线（四舍五入到整张）
            int base = (int) Math.round(basePerHour * scale);
            boolean available = basePerHour >= minBaseline && !offline.contains(camera);
            boolean quietLongEnough = isQuietLongEnough(camera, scale, gapSeconds, cadenceP99);
            String type = null;
            ExceptionSeverity severity = null;
            if (available && quietLongEnough && now < base * stallRatio) {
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

    /**
     * 静默闸门：距上一张图是否已超出自身上传间隔 P99（无 P99 时要求整个窗口无图）。
     */
    private static boolean isQuietLongEnough(String camera, double windowScale,
                                             Map<String, Integer> gapSeconds,
                                             Map<String, Integer> cadenceP99) {
        if (gapSeconds == null || !gapSeconds.containsKey(camera)) {
            // 从未上传过：窗口里当然是空的，交给出容量判据即可
            return true;
        }
        Integer gap = gapSeconds.get(camera);
        if (gap == null) {
            return true;
        }
        Integer p99 = cadenceP99 == null ? null : cadenceP99.get(camera);
        int need = p99 != null && p99 > 0 ? p99 : (int) Math.round(windowScale * 3600);
        return gap >= need;
    }

    private void report(Decision d, int window, boolean silenced) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("windowMinutes", window);
        detail.put("current", d.current);
        detail.put("baseline", d.baseline);
        detail.put("ratio", d.ratio);
        String rule = EVENT_STALL.equals(d.eventType) ? RULE_STALL : RULE_DROP;
        String title = EVENT_STALL.equals(d.eventType) ? "相机长时间没有新图片：" + d.cameraCode : "相机上传图片明显变少：" + d.cameraCode;
        String msg = "相机 " + d.cameraCode + " 最近 " + window + " 分钟只上传了 " + d.current
                + " 张，平时同一时段大约 " + d.baseline + " 张（只有平时的 "
                + String.format("%.1f%%", d.current * 100.0 / Math.max(1, d.baseline))
                + "，低于 " + String.format("%.0f%%", d.ratio * 100) + "）。";
        exceptionEventPort.report(
                ExceptionCategory.BUSINESS,
                d.eventType,
                ruleService.severityOf(rule, d.severity),
                "camera:" + d.cameraCode,
                title,
                msg,
                detail,
                ruleService.suggestedActionOf(rule,
                        "先看相机是否在线；在线的话检查采集程序和图片上传是否卡住了。"),
                d.cameraCode,
                null,
                silenced);
        log.warn("[数据断流巡检] {} {}: 当前={} 基线={}", d.cameraCode, d.eventType, d.current, d.baseline);
    }

    /**
     * 基线：按相机 × 过去 7 天同一小时的 7 个 1 小时区间分别计数，再除以 7 取整。
     *
     * <p>与原 {@code HOUR(capture_time) = ?} 单条 SQL 的口径完全一致（同为 7 天平均、整除），
     * 只是把一条全表扫描拆成「每台相机 7 段索引范围」的小查询。
     * 查询失败时返回空表（判定退化为「无基线即不报」，与原有 countByCamera 的容错一致）。
     */
    private Map<String, Integer> loadBaseline(int hour) {
        Map<String, Integer> out = new HashMap<>();
        try {
            List<String> cameras = jdbcTemplate.queryForList(SQL_BASELINE_CAMERAS, String.class);
            if (cameras.isEmpty()) {
                return out;
            }
            LocalDate today = LocalDate.now();
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM defect_image_file f WHERE f.camera_id = ? AND (");
            List<Object> rangeArgs = new ArrayList<>();
            for (int i = 1; i <= 7; i++) {
                LocalDateTime from = today.minusDays(i).atTime(hour, 0);
                if (i > 1) {
                    sql.append(" OR ");
                }
                sql.append("(f.capture_time >= ? AND f.capture_time < ?)");
                rangeArgs.add(Timestamp.valueOf(from));
                rangeArgs.add(Timestamp.valueOf(from.plusHours(1)));
            }
            sql.append(")");
            Object[] rangeArr = rangeArgs.toArray();
            for (String camera : cameras) {
                if (camera == null || camera.isEmpty()) {
                    continue;
                }
                Object[] args = new Object[rangeArr.length + 1];
                args[0] = camera;
                System.arraycopy(rangeArr, 0, args, 1, rangeArr.length);
                Long cnt = jdbcTemplate.queryForObject(sql.toString(), Long.class, args);
                if (cnt != null && cnt > 0) {
                    // 原 SQL 是 COUNT(*) / 7（整数除法），这里保持同一口径
                    out.put(camera, (int) (cnt / 7));
                }
            }
            return out;
        } catch (DataAccessException e) {
            log.warn("[数据断流巡检] 基线查询失败: {}", e.getMessage());
            return Collections.emptyMap();
        }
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

    /**
     * 首次巡检前，把库里未解决的事件恢复进 {@link #reported}（只做一次）。
     * 失败不影响判定，只是重启后第一条「转为不报」的事件要等到下次翻转才解除。
     */
    private void loadOpenEventsOnce() {
        if (openStateLoaded) {
            return;
        }
        openStateLoaded = true;
        try {
            for (Map<String, Object> row : jdbcTemplate.queryForList(SQL_OPEN_EVENTS)) {
                Object sourceKey = row.get("source_key");
                Object eventType = row.get("event_type");
                if (sourceKey == null || eventType == null) {
                    continue;
                }
                String source = String.valueOf(sourceKey);
                String camera = source.startsWith("camera:") ? source.substring("camera:".length()) : source;
                reported.add(camera + "|" + eventType);
            }
            log.info("[数据断流巡检] 已恢复未解决事件 {} 条", reported.size());
        } catch (DataAccessException e) {
            log.warn("[数据断流巡检] 恢复未解决事件失败（不影响判定）: {}", e.getMessage());
        }
    }

    /**
     * 通用「相机 → 整数」映射查询（距上次上传时长 / 自身上传间隔 P99）。
     * 查询失败时返回空表 → 静默闸门退化为「整个窗口无图」，不改变主判据。
     */
    private Map<String, Integer> loadIntMap(String sql, String keyCol, String valCol) {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            Map<String, Integer> out = new HashMap<>();
            for (Map<String, Object> row : rows) {
                Object key = row.get(keyCol);
                Object value = row.get(valCol);
                if (key == null || value == null) {
                    continue;
                }
                out.put(String.valueOf(key), ((Number) value).intValue());
            }
            return out;
        } catch (DataAccessException e) {
            log.warn("[数据断流巡检] 节奏/空档查询失败，本次不启用静默闸门: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    private Set<String> loadOfflineCameras() {        try {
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
