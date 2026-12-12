package com.wms.defect.infra.task;

import com.wms.defect.infra.repository.DefectImageRepository;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 相机上传节奏学习任务（2026-12-12 新增）。
 *
 * <p><b>它修的是什么</b>：上传时效此前用写死的 30 秒正常 / 120 秒延迟判定，而现场相机是
 * 「按工位节拍触发上传」，不是定频 30 秒一张 —— 实测各相机 P90 间隔从 10 秒到 28 分钟，
 * 结果 19 台有图相机**全部**显示「上传 离线」。判据错，不是相机错。
 *
 * <p><b>做法</b>：每 30 分钟扫一次近 7 天相邻图片间隔，按相机算 P90 / P99，
 * 写回 {@code camera_status.expected_upload_p90_seconds / _p99_seconds}。
 * 前端只读这两个数，按「P90 内正常、P99 内延迟、超出离线」判定，
 * 读路径零成本（不查 defect_image_file）。
 *
 * <p><b>为什么落库而不是每次现算</b>：该统计是 7 天 11 万行的窗口函数，实测 0.7 秒；
 * 相机状态页 30 秒轮询一次，现算会把这个页面变成数据库常客 —— 与 2026-12-12
 * 性能优化「别把聚合放查询路径」的结论相悖。
 *
 * <p><b>为什么夹到区间里</b>：样本少时 P99 等于最大值，可能被一次跨班停机污染；
 * 同时节奏极快的相机（9 秒一张）若按 1:1 阈值算，61 秒就会被判离线。
 * 因此 P90 夹到 [60, 3600]、P99 夹到 [max(2×P90, 600), 21600]。
 */
@Component
public class CameraUploadCadenceTask {

    private static final Logger log = LoggerFactory.getLogger(CameraUploadCadenceTask.class);

    /** 任务心跳键（TaskStaleWatchTask 登记为 30 分钟周期） */
    static final String TASK_KEY = "camera.upload-cadence";

    /** 学习窗口：近 7 天。太短会被单次换型/停机带偏，太长会把旧节奏带进来。 */
    private static final int LOOKBACK_DAYS = 7;

    /** 样本下限：间隔样本不足 3 个时百分位没有意义，保留上一轮的值。 */
    private static final int MIN_SAMPLES = 3;

    private static final int P90_MIN = 60;
    private static final int P90_MAX = 3600;
    private static final int P99_MIN = 600;
    private static final int P99_MAX = 21600;

    private static final String SQL_UPDATE =
            "UPDATE camera_status SET expected_upload_p90_seconds = ?, expected_upload_p99_seconds = ? "
                    + "WHERE camera_code = ?";

    @Autowired
    private DefectImageRepository defectImageRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /**
     * 启动 45 秒后跑第一轮（等心跳/鉴权等初始化完成），之后每 30 分钟一轮。
     *
     * <p>不用 cron 对齐时间点：几台相机节奏在班次切换时变化，30 分钟延迟足够，
     * 而 fixedDelay 能保证「上一轮结束才开始计时」，不会因慢查询叠加。
     */
    @Scheduled(initialDelay = 45_000L, fixedDelay = 1_800_000L)
    public void refresh() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch(TASK_KEY);
        }
        try {
            List<Map<String, Object>> rows = defectImageRepository.listUploadCadence(LOOKBACK_DAYS);
            if (rows == null || rows.isEmpty()) {
                log.info("[上传节奏] 近 {} 天无图片数据，跳过", LOOKBACK_DAYS);
                return;
            }
            int updated = 0;
            for (Map<String, Object> row : rows) {
                String cameraCode = trim(row.get("cameraCode"));
                int samples = intOf(row.get("samples"));
                if (cameraCode.isEmpty() || samples < MIN_SAMPLES) {
                    continue;
                }
                Integer p90 = intOrNull(row.get("p90Seconds"));
                Integer p99 = intOrNull(row.get("p99Seconds"));
                if (p90 == null) {
                    continue;
                }
                int p90c = clamp(p90, P90_MIN, P90_MAX);
                int p99c = clamp(p99 == null ? p90c * 4 : p99, Math.max(p90c * 2, P99_MIN), P99_MAX);
                updated += jdbcTemplate.update(SQL_UPDATE, p90c, p99c, cameraCode);
            }
            log.info("[上传节奏] 学习完成：{} 台相机（样本 ≥{}）", updated, MIN_SAMPLES);
        } catch (Exception e) {
            // 节奏学习失败只影响「上传」这一列的措辞，不能让任务链断掉
            log.error("[上传节奏] 执行出错: {}", e.getMessage(), e);
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String trim(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static int intOf(Object value) {
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    private static Integer intOrNull(Object value) {
        return value instanceof Number ? ((Number) value).intValue() : null;
    }
}
