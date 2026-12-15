package com.wms.system.infra.task;

import com.wms.shared.common.event.LicenseAlertEvent;
import com.wms.shared.license.LicenseState;
import com.wms.shared.task.TaskHeartbeatPort;
import com.wms.system.app.LicenseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 授权巡检：每小时复核一次，状态变化时留痕。
 *
 * <p>为什么还要定时任务：{@link LicenseService#getState()} 虽然每次调用都按
 * 「今天」重算，但**没人访问就没人发现过期**。产线夜里跑着，早上运维来看
 * 日志却发现「昨天就过期了」，等于没有告警。这里每小时落一条，保证
 * 「到期当天」一定有日志可查。
 *
 * <p>只在<b>状态变化</b>时打 INFO/WARN，避免每小时一条把日志刷成背景噪音。
 */
@Component
@Slf4j
public class LicenseCheckTask {

    @Autowired
    private LicenseService licenseService;

    /** 2026-11-23 LIC-12：状态变化时发事件，由 analytics 监听器落 fact_anomaly_alert。 */
    @Autowired
    private ApplicationEventPublisher eventPublisher;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    /** 上次记录的状态，用于抑制重复日志与重复告警。 */
    private volatile String lastLogged;

    /**
     * 上次是否需要运维关注（问题态 <b>或</b> 即将到期 EXPIRING）—— 用于识别「恢复」并关闭告警
     * （null=首次巡检）。2026-12-15：EXPIRING 也进告警（WARNING 级），到期前 30 天开始提醒。
     */
    private volatile Boolean lastLoggedAttention;

    /** 每小时 05 分执行（错开 02:00 数据清理与 03:30 图片清理）。 */
    @Scheduled(cron = "0 5 * * * ?")
    public void check() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("system.license-check");
        }
        try {
            LicenseState s = licenseService.getState();
            String now = s.getStatus().name();
            if (now.equals(lastLogged)) {
                return;
            }
            boolean wasAttention = Boolean.TRUE.equals(lastLoggedAttention);
            boolean attention = s.getStatus().needsAttention();
            lastLogged = now;
            lastLoggedAttention = attention;
            if (s.getStatus().isProblem()) {
                log.warn("授权巡检: status={}, message={}, daysLeft={}, writeBlocked={}",
                        s.getStatus(), s.getMessage(), s.getDaysLeft(), s.isWriteBlocked());
            } else {
                log.info("授权巡检: status={}, message={}, daysLeft={}",
                        s.getStatus(), s.getMessage(), s.getDaysLeft());
            }
            // LIC-12：只在「首次进入需关注态」或「从需关注态恢复」时发事件。
            // 需关注态之间切换（EXPIRING→EXPIRED、INVALID→EXPIRED）也刷新一次告警内容。
            // 2026-12-15：EXPIRING 纳入需关注态（监听器按状态给 WARNING 级），恢复条件不变。
            if (attention || wasAttention) {
                eventPublisher.publishEvent(new LicenseAlertEvent(
                        s.getStatus().name(), s.getMessage(), s.getExpireAt(),
                        s.getDaysLeft(), !attention));
            }
        } catch (Exception e) {
            // 巡检自身绝不能影响业务
            log.error("授权巡检异常: {}", e.getMessage(), e);
        }
    }
}
