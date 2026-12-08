package com.wms.defect.infra.task;

import com.wms.defect.infra.repository.UploadLogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 图片上传流水清理（2026-12-08 新增）。
 *
 * <p><b>保留期 7 天</b>（2026-12-08 决策）。理由：
 * <ul>
 *   <li>失败率巡检窗口只需 60 分钟，趋势对比最多看 7 天；</li>
 *   <li>按现场日均 2 万张估算，7 天约 14 万行、每行 &lt; 200 字节 → 不到 30MB，
 *       对 500G 数据盘可忽略；</li>
 *   <li>更长的历史价值有限 —— 真正需要留证的是「失败样本本身」，
 *       它在隔离区按 {@code defect-image.quarantine.retain-days}（默认 14 天）单独保留。</li>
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

    /** 保留天数，默认 7（2026-12-08 决策）。配 0 或负数 = 不清理。 */
    @Value("${app.cleanup.upload-log-retain-days:7}")
    private int retainDays;

    /**
     * 每日 02:40 清理（错开 02:00 的 DataCleanupTask 与 02:30 的图片归档）。
     *
     * <p>单条 DELETE，量级小（7 天外通常只有几千到几万行），不需要分批。
     */
    @Scheduled(cron = "${app.cleanup.upload-log-cron:0 40 2 * * ?}")
    public void cleanupUploadLog() {
        if (retainDays <= 0) {
            log.info("[上传流水清理] app.cleanup.upload-log-retain-days={} 非正数，本轮跳过", retainDays);
            return;
        }
        try {
            int deleted = uploadLogRepository.deleteOlderThanDays(retainDays);
            log.info("[上传流水清理] 完成: 删除 {} 行（保留最近 {} 天）", deleted, retainDays);
        } catch (Exception e) {
            // 单步失败只记 ERROR，不影响其他任务，下一轮自动补齐（幂等）
            log.error("[上传流水清理] 失败（本轮跳过，下一轮自动重试）: {}", e.getMessage(), e);
        }
    }
}
