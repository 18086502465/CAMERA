package com.wms.defect.infra.task;

import com.wms.defect.infra.repository.UploadLogRepository;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 图片上传流水清理。
 *
 * <p><b>保留策略（2026-12-12 决策）：只保留最近 50 万条</b>，多出来的直接删除，
 * 不做备份（流水是旁路观测数据，不是业务凭证）。
 *
 * <p>为什么从「7 天」改成「50 万条」：
 * <ul>
 *   <li>现场日均写入 7.4 万行（4 天就 30 万行），按天保留的库容随写入速率漂移 ——
 *       速率翻倍，库就跟着翻倍，容量不可预期；</li>
 *   <li>按条数保留与速率解耦：库里恒定 50 万行（约 110MB），
 *       既能覆盖「最近 3~7 天」的失败率巡检窗口，又有一个可承诺的上限；</li>
 *   <li>与操作日志 {@code operation-log-keep-rows} 用同一套思路，运维只需要记一条规则。</li>
 * </ul>
 *
 * <p><b>为什么不放进 {@code DataCleanupTask}</b>：那个任务在 {@code system} 域，
 * 而 {@code defect_image_upload_log} 属于 defect 域私有 —— 跨域注入 Repository
 * 会直接撞 ArchUnit 铁律①。流水谁写谁清。
 */
@Component
public class UploadLogCleanupTask {

    private static final Logger log = LoggerFactory.getLogger(UploadLogCleanupTask.class);

    @Autowired
    private UploadLogRepository uploadLogRepository;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /** 保留最近多少条，默认 50 万（2026-12-12 决策）。配 0 或负数 = 不清理。 */
    @Value("${app.cleanup.upload-log-keep-rows:500000}")
    private int keepRows;

    /**
     * 每日 02:40 清理（错开 02:00 的 DataCleanupTask 与 02:30 的图片归档）。
     *
     * <p>单轮有删除量上限（见 {@code UploadLogRepository#trimToKeepRows}）：
     * 长期积压会分几天删完，而不是在某个凌晨一次删几十万行。
     */
    @Scheduled(cron = "${app.cleanup.upload-log-cron:0 40 2 * * ?}")
    public void cleanupUploadLog() {
        // 心跳放在「非正数跳过」之前：配 0 是**有意不清理**，调度本身没问题，
        // 不该因此被判成任务失联。
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("defect.upload-log-cleanup");
        }
        if (keepRows <= 0) {
            log.info("[上传流水清理] app.cleanup.upload-log-keep-rows={} 非正数，本轮跳过", keepRows);
            return;
        }
        try {
            int deleted = uploadLogRepository.trimToKeepRows(keepRows);
            log.info("[上传流水清理] 完成: 删除 {} 行（保留最近 {} 条）", deleted, keepRows);
        } catch (Exception e) {
            // 单步失败只记 ERROR，不影响其他任务，下一轮自动补齐（幂等）
            log.error("[上传流水清理] 失败（本轮跳过，下一轮自动重试）: {}", e.getMessage(), e);
        }
    }
}
