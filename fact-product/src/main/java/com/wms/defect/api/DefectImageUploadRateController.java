package com.wms.defect.api;

import com.wms.defect.infra.repository.UploadLogRepository;
import com.wms.shared.common.ResultVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片上传成功率 / 失败率监控接口（2026-12-08 新增）。
 *
 * <p><b>为什么单独一个 Controller 而不是塞进异常中心</b>：数据源
 * {@code defect_image_upload_log} 属于 <b>defect 域私有</b>。若让
 * {@code system} 域的异常中心去读它，就构成「跨域依赖他人 infra」，
 * 直接撞 ArchUnit 铁律①。谁算谁取，不跨域。
 *
 * <p><b>口径</b>（前后端与巡检任务必须一致，改一处要同步三处）：
 * <pre>
 * 失败率 = SUM(status='FAILED') / COUNT(*)  ，按 upload_time 分桶
 * </pre>
 * 分母是「上传尝试数」而不是「入库图片数」—— 后者只含成功，会让失败率恒等于 0。
 */
@RestController
@RequestMapping("/api/v1/upload-rate")
public class DefectImageUploadRateController {

    /** 趋势时间轴格式（前端 ECharts 直接用） */
    private static final DateTimeFormatter AXIS_FORMAT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    /** 单次回溯上限（7 天，与流水表保留期一致 —— 再多也查不到数据） */
    private static final int MAX_HOURS = 168;

    @Autowired
    private UploadLogRepository uploadLogRepository;

    /**
     * 当前窗口汇总 + 各相机明细。
     *
     * @param windowMinutes 统计窗口（分钟），默认 60
     */
    @GetMapping("/window")
    public ResultVO<Map<String, Object>> window(
            @RequestParam(value = "windowMinutes", required = false, defaultValue = "60") int windowMinutes) {
        int safeWindow = clamp(windowMinutes, 1, 1440);
        Map<String, Object> totals = uploadLogRepository.windowTotals(safeWindow);
        long total = toLong(totals.get("total"));
        long failed = toLong(totals.get("failed"));

        List<Map<String, Object>> cameras = new ArrayList<>();
        for (Map<String, Object> row : uploadLogRepository.windowStatsByCamera(safeWindow)) {
            long t = toLong(row.get("total"));
            long f = toLong(row.get("failed"));
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("cameraId", row.get("cameraId"));
            one.put("total", t);
            one.put("failed", f);
            one.put("success", t - f);
            one.put("failureRate", rate(f, t));
            cameras.add(one);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("windowMinutes", safeWindow);
        data.put("total", total);
        data.put("failed", failed);
        data.put("success", total - failed);
        data.put("failureRate", rate(failed, total));
        // ★ 无数据 ≠ 0：没有样本时失败率是 null，前端显示「未接入」而不是 0%
        data.put("dataAvailable", total > 0);
        data.put("cameras", cameras);
        return ResultVO.success(data);
    }

    /**
     * 失败率趋势。
     *
     * @param hours         回溯小时数，默认 24，上限 168（7 天，与流水保留期一致）
     * @param bucketMinutes 桶宽（分钟），默认 60
     */
    @GetMapping("/trend")
    public ResultVO<Map<String, Object>> trend(
            @RequestParam(value = "hours", required = false, defaultValue = "24") int hours,
            @RequestParam(value = "bucketMinutes", required = false, defaultValue = "60") int bucketMinutes) {
        int safeHours = clamp(hours, 1, MAX_HOURS);
        int safeBucket = clamp(bucketMinutes, 1, 1440);

        List<Map<String, Object>> series = new ArrayList<>();
        for (Map<String, Object> row : uploadLogRepository.failureRateTrend(safeHours, safeBucket)) {
            long t = toLong(row.get("total"));
            long f = toLong(row.get("failed"));
            Map<String, Object> point = new LinkedHashMap<>();
            Object bucketTime = row.get("bucketTime");
            point.put("time", bucketTime == null ? null : String.valueOf(bucketTime));
            point.put("label", formatLabel(bucketTime));
            point.put("total", t);
            point.put("failed", f);
            point.put("success", t - f);
            point.put("failureRate", rate(f, t));
            series.add(point);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("hours", safeHours);
        data.put("bucketMinutes", safeBucket);
        data.put("series", series);
        return ResultVO.success(data);
    }

    /** 失败率百分比（保留两位）。样本为 0 返回 {@code null} —— 无数据不等于 0。 */
    private static Double rate(long failed, long total) {
        if (total <= 0) {
            return null;
        }
        return Math.round(failed * 10000.0 / total) / 100.0;
    }

    private static String formatLabel(Object bucketTime) {
        if (bucketTime == null) {
            return null;
        }
        try {
            if (bucketTime instanceof java.sql.Timestamp) {
                return ((java.sql.Timestamp) bucketTime).toLocalDateTime().format(AXIS_FORMAT);
            }
            if (bucketTime instanceof java.time.LocalDateTime) {
                return ((java.time.LocalDateTime) bucketTime).format(AXIS_FORMAT);
            }
        } catch (Exception ignore) {
            // 格式化失败就退回原始字符串，不影响数据本身
        }
        return String.valueOf(bucketTime);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static long toLong(Object v) {
        if (v == null) {
            return 0L;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
