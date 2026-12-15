package com.wms.analytics.app.listener;

import com.wms.analytics.infra.repository.AnomalyAlertRepository;
import com.wms.shared.common.event.ImageContentInvalidEvent;
import com.wms.shared.common.event.ImageUploadSuccessEvent;
import com.wms.shared.exception.ExceptionEventPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 图片内容无效告警监听器（2026-12-15）。
 *
 * <p><b>补的洞</b>：相机上传的图片打不开（1 字节坏包、截断、占位图）时，此前只写
 * 异常事件表（{@code sys_exception_event}）与隔离目录 —— 告警列表和首页「实时告警」
 * 读的是 {@code fact_anomaly_alert}，完全看不到。现场 DB0161700 一夜 2400+ 次坏包，
 * 只有打开异常中心才发现。现在同一事件同时落一张告警。
 *
 * <p><b>去重</b>：落库走 {@link AnomalyAlertRepository#insertCameraAlert}，按
 * {@code (line_id, workstation_id, alert_type)} 去重 —— 同一台相机（同一工位）的坏包
 * 只刷新一条告警，正文带「最近 1 小时 N 次 / 累计 M 次」。
 *
 * <p><b>恢复</b>：相机再上传出一张正常图片（{@link ImageUploadSuccessEvent}）就关掉告警，
 * 同时把异常中心里那条未解决的事件也标记恢复。进程内只记「哪台相机开着告警」，
 * 重启后第一次收到某台相机的成功上传时补一次查询兜底。
 *
 * <p>旁路纪律：本监听器任何失败只记 WARN，绝不影响图片上传主流程。
 */
@Component
public class ImageContentInvalidAlertListener {

    /** 告警类型 —— 与异常事件类型同名（前端 EVENT_TYPE_LABELS 已有中文名） */
    public static final String ALERT_TYPE = "IMAGE_CONTENT_INVALID";

    private static final Logger log = LoggerFactory.getLogger(ImageContentInvalidAlertListener.class);

    /** 频次窗口：最近 1 小时 */
    private static final long WINDOW_MS = 60L * 60L * 1000L;
    /** 达到该次数视为「持续出现」，正文追加提醒 */
    private static final int HIGH_FREQ = 10;

    @Autowired
    private AnomalyAlertRepository anomalyAlertRepository;

    /** 异常事件端口（shared）：恢复时把异常中心那条也标记恢复 */
    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    /** 查相机所在产线/工位（dim_camera），装配缺失时按 0/0 兜底 */
    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    /** 每台相机最近 1 小时的坏包时刻 */
    private final Map<String, Deque<Long>> windows = new ConcurrentHashMap<>();
    /** 每台相机累计坏包次数（进程内，重启归零，只作趋势参考） */
    private final Map<String, AtomicInteger> totals = new ConcurrentHashMap<>();
    /** 当前对哪台相机开着告警：cameraId → alert_id */
    private final Map<String, Long> openAlertIds = new ConcurrentHashMap<>();
    /** 启动后已做过一次兜底核查的相机（每台相机最多查一次库） */
    private final Set<String> recoveryChecked = ConcurrentHashMap.newKeySet();

    @EventListener
    public void onImageContentInvalid(ImageContentInvalidEvent event) {
        try {
            String camera = trimToNull(event.getCameraId());
            if (camera == null) {
                camera = "未知相机";
            }
            WindowStats stats = recordFailure(camera);
            int[] loc = locate(camera);

            String fileName = truncate(event.getFileName(), 80);
            String reason = plainReason(event.getReason(), event.getFileSize());
            StringBuilder message = new StringBuilder()
                    .append("相机 ").append(camera).append(" 上传的 ").append(fileName)
                    .append(" 打不开：").append(reason).append("。图片没有入库，")
                    .append(event.getQuarantinePath() != null ? "原始文件已留作排查。" : "也没有留下原始文件。")
                    .append("最近 1 小时 ").append(stats.recent).append(" 次，累计 ")
                    .append(stats.total).append(" 次。");
            if (stats.recent >= HIGH_FREQ) {
                message.append("出现次数较多，请检查这台相机的网线、交换机端口和图片输出设置。");
            } else {
                message.append("偶尔一次可以不管；反复出现请检查这台相机的网线和图片输出设置。");
            }

            String title = "相机 " + camera + " 传来损坏图片";
            Long alertId = anomalyAlertRepository.insertCameraAlert(
                    loc[0], loc[1], ALERT_TYPE, "HIGH", title, message.toString());
            if (alertId != null) {
                openAlertIds.put(camera, alertId);
            }
        } catch (Exception e) {
            log.warn("写入图片损坏告警失败（不影响上传）: {}", e.getMessage());
        }
    }

    @EventListener
    public void onUploadSuccess(ImageUploadSuccessEvent event) {
        String camera = trimToNull(event.getCameraId());
        if (camera == null) {
            return;
        }
        try {
            Long alertId = openAlertIds.remove(camera);
            boolean resolvedAlert = false;
            if (alertId == null) {
                if (!recoveryChecked.add(camera)) {
                    return;
                }
                int[] loc = locate(camera);
                alertId = anomalyAlertRepository.findUnresolvedAlertId(loc[0], loc[1], ALERT_TYPE);
            }
            if (alertId != null) {
                anomalyAlertRepository.resolveCameraAlert(alertId, "AUTO_RECOVER");
                resolvedAlert = true;
            }
            // 2026-12-15：即使旧表没有对应告警（监听器上线前只写了异常事件），
            // 成功上传也把异常中心那条未解决事件标记恢复 —— 重启后每台相机只补一次。
            int recoveredEvents = 0;
            if (exceptionEventPort != null) {
                recoveredEvents = exceptionEventPort.markRecovered("camera:" + camera, ALERT_TYPE);
            }
            if (resolvedAlert || recoveredEvents > 0) {
                log.info("相机 {} 已恢复正常上传，图片损坏告警自动关闭（alert_id={}，事件解除 {} 条）",
                        camera, alertId, recoveredEvents);
            }
        } catch (Exception e) {
            log.debug("自动关闭图片损坏告警失败（下次成功上传会再试）: camera={} {}", camera, e.getMessage());
        }
    }

    /** 记录一次坏包并返回窗口统计 */
    private WindowStats recordFailure(String camera) {
        long now = System.currentTimeMillis();
        Deque<Long> queue = windows.computeIfAbsent(camera, k -> new ArrayDeque<>());
        int recent;
        int total;
        synchronized (queue) {
            queue.addLast(now);
            while (!queue.isEmpty() && now - queue.peekFirst() > WINDOW_MS) {
                queue.pollFirst();
            }
            recent = queue.size();
            total = totals.computeIfAbsent(camera, k -> new AtomicInteger()).incrementAndGet();
        }
        return new WindowStats(recent, total);
    }

    /** 查相机所在产线/工位；查不到按 0/0（与其它无产线维度的告警一致） */
    private int[] locate(String camera) {
        if (jdbcTemplate == null) {
            return new int[]{0, 0};
        }
        try {
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT line_id, workstation_id FROM dim_camera WHERE camera_code = ? LIMIT 1", camera);
            return new int[]{asInt(row.get("line_id")), asInt(row.get("workstation_id"))};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    /** 把技术性的解析异常翻成一句人话 */
    static String plainReason(String rawReason, Long fileSize) {
        String raw = rawReason == null ? "" : rawReason;
        if (fileSize != null && fileSize <= 16) {
            return "文件只有 " + fileSize + " 字节，不是有效图片";
        }
        if (raw.contains("占位") || raw.contains("尺寸过小")) {
            return "图片尺寸过小，像是占位图";
        }
        if (raw.contains("截断") || raw.contains("结束标记")) {
            return "文件不完整，可能在传输中被截断";
        }
        return "文件内容不是有效的图片";
    }

    private static int asInt(Object v) {
        if (v == null) {
            return 0;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String trimToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /** 窗口统计 */
    private static class WindowStats {
        final int recent;
        final int total;

        WindowStats(int recent, int total) {
            this.recent = recent;
            this.total = total;
        }
    }
}
