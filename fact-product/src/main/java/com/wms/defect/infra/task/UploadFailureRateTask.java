package com.wms.defect.infra.task;

import com.wms.defect.infra.repository.UploadLogRepository;
import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片上传失败率巡检（2026-12-08 新增）。
 *
 * <p><b>★ 这是本次新增的核心监控能力。</b>现场实测 14 天 4174 次图片解析失败，
 * 12-01 失败率 148%、12-05 53%、12-06 41%，<b>全程没有任何告警</b> ——
 * 因为 {@code defect_image_file} 只存成功的图，失败率在原库结构下根本算不出来。
 * 现在靠 {@code defect_image_upload_log} 记录每次尝试，本任务按滑动窗口算失败率并告警。
 *
 * <p><b>口径</b>（与 {@code DefectImageUploadRateController} 必须一致）：
 * <pre>
 * 失败率 = SUM(status='FAILED') / COUNT(*)  ，窗口默认 60 分钟
 * </pre>
 *
 * <p><b>两个防误报阈值</b>：
 * <ul>
 *   <li><b>样本量下限</b>（默认 20）：窗口内只有 3 张图、失败 1 张就是 33%，
 *       这种小样本告警会天天误报，把真实问题淹没；</li>
 *   <li><b>失败率阈值</b>（默认 5%）：现场正常运行时实测失败率约 0.34%
 *       （12-08：21428 张入库 / 73 次失败），5% 有足够安全边际。</li>
 * </ul>
 *
 * <p><b>恢复</b>：窗口失败率回落到阈值以下时自动解除事件（{@code markRecovered}），
 * 避免出现「永远不 resolve 的僵尸告警」—— 旧表里 {@code DISK_USAGE_HIGH}
 * 就因为只有告警没有解除而挂了半个月（见踩坑速查）。
 */
@Component
public class UploadFailureRateTask {

    private static final Logger log = LoggerFactory.getLogger(UploadFailureRateTask.class);

    @Autowired
    private UploadLogRepository uploadLogRepository;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    /** 统计窗口（分钟）。默认 60 —— 覆盖一个班次的零头，又不会让单次抖动触发告警。 */
    @Value("${defect-image.upload-rate.window-minutes:60}")
    private int windowMinutes;

    /** 失败率阈值（百分比）。默认 5。 */
    @Value("${defect-image.upload-rate.threshold-percent:5}")
    private double thresholdPercent;

    /** 触发告警的最小样本量。默认 20 —— 小样本失败率没有统计意义。 */
    @Value("${defect-image.upload-rate.min-samples:20}")
    private int minSamples;

    /** 事件类型常量（与 DDL 注释、前端字典保持一致） */
    private static final String EVENT_TYPE = "UPLOAD_FAILURE_RATE";
    /** 2026-12-08 规则入表：阈值优先读 sys_alert_rule，yml 值只作兜底 */
    private static final String RULE_KEY = "image.upload-failure-rate";

    @Autowired(required = false)
    private AlertRuleService ruleService;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /**
     * 每 10 分钟巡检一次。
     *
     * <p>为什么是 10 分钟而不是每小时：失败率是「正在发生的数据丢失」，
     * 早 50 分钟发现就能少丢几千张图（现场实测一天 2 万张）。10 分钟对 DB 压力可忽略
     * （流水表 7 天约 14 万行，走 {@code idx_time_status} 索引）。
     */
    @Scheduled(cron = "${defect-image.upload-rate.cron:0 */10 * * * ?}")
    public void checkFailureRate() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("defect.upload-failure-rate");
        }
        if (exceptionEventPort == null || !ruleEnabled()) {
            return;
        }
        try {
            int window = ruleInt("windowMinutes", windowMinutes > 0 ? windowMinutes : 60);
            double threshold = ruleDouble("thresholdPercent", thresholdPercent);
            int min = ruleInt("minSamples", minSamples);
            Map<String, Object> totals = uploadLogRepository.windowTotals(window);
            long total = toLong(totals.get("total"));
            long failed = toLong(totals.get("failed"));

            if (total < min) {
                // 样本不足：既不告警也不解除（避免「夜里没生产 → 解除 → 早上开工又告警」来回抖动）
                log.debug("[失败率巡检] 窗口 {} 分钟样本 {} 条不足 {} 条，跳过", window, total, min);
                return;
            }

            double rate = failed * 100.0 / total;
            if (rate < threshold) {
                int resolved = exceptionEventPort.markRecovered("upload:global", EVENT_TYPE);
                if (resolved > 0) {
                    log.info("[失败率巡检] 失败率已回落至 {}%（阈值 {}%），自动解除 {} 条事件",
                            String.format("%.2f", rate), threshold, resolved);
                }
                return;
            }

            // 找出失败最多的相机，写进 detail —— 现场要的是「哪台相机有问题」，不是「整体有问题」
            List<Map<String, Object>> topCameras = new ArrayList<>();
            for (Map<String, Object> row : uploadLogRepository.windowStatsByCamera(window)) {
                long t = toLong(row.get("total"));
                long f = toLong(row.get("failed"));
                if (f <= 0) {
                    continue;
                }
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("cameraId", row.get("cameraId"));
                one.put("total", t);
                one.put("failed", f);
                one.put("failureRate", Math.round(f * 10000.0 / t) / 100.0);
                topCameras.add(one);
                if (topCameras.size() >= 5) {
                    break;
                }
            }

            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("windowMinutes", window);
            detail.put("total", total);
            detail.put("failed", failed);
            detail.put("failureRate", Math.round(rate * 100.0) / 100.0);
            detail.put("thresholdPercent", threshold);
            detail.put("topCameras", topCameras);

            // 级别：失败率越高越严重。超过 3 倍阈值直接 CRITICAL —— 那意味着大面积丢图
            ExceptionSeverity severity = rate >= threshold * 3
                    ? ExceptionSeverity.CRITICAL
                    : ExceptionSeverity.HIGH;

            String topCameraText = topCameras.isEmpty()
                    ? ""
                    : "；失败最多的是 " + topCameras.get(0).get("cameraId")
                            + "（" + topCameras.get(0).get("failureRate") + "%）";

            exceptionEventPort.report(
                    ExceptionCategory.IMAGE,
                    EVENT_TYPE,
                    severity,
                    "upload:global",
                    "图片上传失败率超阈值",
                    "最近 " + window + " 分钟上传 " + total + " 张，失败 " + failed + " 张，失败率 "
                            + String.format("%.2f", rate) + "%，超过阈值 " + threshold + "%"
                            + topCameraText + "。",
                    detail,
                    "请到「异常告警中心 → 图片上报异常」查看具体失败原因与隔离样本；"
                            + "重点排查失败率最高的相机：网络/网线、相机输出格式、上传超时设置。",
                    null,
                    null,
                    ruleService != null && ruleService.isSilenced(RULE_KEY));

            log.warn("[失败率巡检] 失败率超阈值: 窗口={}min 总数={} 失败={} 失败率={}% 阈值={}%",
                    window, total, failed, String.format("%.2f", rate), threshold);
        } catch (Exception e) {
            // 巡检自身失败不能影响其他任务
            log.error("[失败率巡检] 执行出错: {}", e.getMessage(), e);
        }
    }

    // 规则服务在单测里可能未注入：此时直接用 yml 兜底值，保持旧行为
    private boolean ruleEnabled() {
        return ruleService == null || ruleService.isEnabled(RULE_KEY);
    }

    private int ruleInt(String property, int fallback) {
        return ruleService == null ? fallback : ruleService.intValue(RULE_KEY, property, fallback);
    }

    private double ruleDouble(String property, double fallback) {
        return ruleService == null ? fallback : ruleService.doubleValue(RULE_KEY, property, fallback);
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
