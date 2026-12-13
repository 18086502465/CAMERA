package com.wms.analytics.infra.task;

import com.wms.analytics.app.DailyAggregationService;
import com.wms.shared.task.TaskHeartbeatPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 日聚合调度触发器（2026-12-12 从 {@code LineAnalyticsController} 迁出）。
 *
 * <p><b>本类只做一件事：到点调服务。</b>判定逻辑（到点没 / 今天跑过没 / 失败要不要重试）
 * 与执行编排（异步提交、任务状态、事务原子性）都在
 * {@link DailyAggregationService}，符合规范 N1 §7「定时任务放 infra/task，
 * 业务编排放 app」。</p>
 *
 * <p><b>为什么必须搬出 Controller</b>（规范 N1 §5.1 铁律④）：
 * {@code @Scheduled} 是调度基础设施。挂在 Controller 上意味着：</p>
 * <ul>
 *   <li>Controller 依赖 {@code org.springframework.scheduling}，ArchUnit 铁律④ 违规；</li>
 *   <li>定时执行与 HTTP 请求共享同一个 Bean 的生命周期理解，运维查「这个任务在哪定义」
 *       要翻 2354 行的接口类；</li>
 *   <li>想单独测调度判定必须启动整个 MVC 栈。</li>
 * </ul>
 *
 * <p><b>两个任务的间隔与语义</b>：</p>
 * <table border="1">
 *   <tr><th>任务</th><th>间隔</th><th>语义</th></tr>
 *   <tr><td>{@link #scheduledDailyAggregation()}</td><td>60s</td>
 *       <td>看是否到了用户配置的调度时刻（默认 02:00），到点且今天没成功过就提交</td></tr>
 *   <tr><td>{@link #refreshRecentWindow()}</td><td>300s（首延迟 90s）</td>
 *       <td>滚动重算近 3 天，保证「今天/昨天」这类高频看板查询读到的是新鲜数据</td></tr>
 * </table>
 *
 * <p><b>异常处理纪律</b>：两个方法内部都由 service 捕获并记日志，本类不额外 catch ——
 * 重复 catch 只会把「任务失败」这件事埋进两层 try 里，反而更难查。
 * 但 service 保证不向外抛（{@code runScheduledIfNeeded} 兜底 catch 全部异常），
 * 因此不会终止调度线程。</p>
 */
@Component
public class DailyAggregationTask {

    /** 心跳键（2026-12-13 P1-2）：每分钟聚合检查 */
    private static final String TASK_KEY_SCHEDULED = "analytics.daily-aggregation";
    /** 心跳键：5 分钟近期窗口刷新 */
    private static final String TASK_KEY_RECENT = "analytics.daily-aggregation-recent";

    private final DailyAggregationService aggregationService;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    public DailyAggregationTask(DailyAggregationService aggregationService) {
        this.aggregationService = aggregationService;
    }

    /**
     * 每日聚合调度检查（每分钟）。
     *
     * <p>原 {@code catch (Exception ignored)} 会把「表不存在」「口令失效」这类
     * 调度侧故障完全吞掉；现在由 service 记 ERROR 级日志（这是排查当日数据缺口的唯一线索）。</p>
     */
    @Scheduled(fixedDelay = 60_000L)
    public void scheduledDailyAggregation() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch(TASK_KEY_SCHEDULED);
        }
        aggregationService.runScheduledIfNeeded();
    }

    /**
     * 近期窗口刷新（5 分钟）。
     *
     * <p>首延迟 90 秒：避开启动瞬间的建表、缓存预热与其它初始化，防止首轮任务
     * 撞上还没就绪的数据源。间隔 300s 与 service 里的
     * {@code RECENT_REFRESH_INTERVAL_MS} 保持一致（后者仅用于对外暴露说明）。</p>
     */
    @Scheduled(fixedDelay = 300_000L, initialDelay = 90_000L)
    public void refreshRecentWindow() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch(TASK_KEY_RECENT);
        }
        aggregationService.refreshRecentWindow();
    }
}
