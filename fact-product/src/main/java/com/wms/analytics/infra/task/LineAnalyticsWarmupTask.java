package com.wms.analytics.infra.task;

import com.wms.analytics.app.LineAnalyticsQueryService;
import com.wms.shared.task.TaskHeartbeatPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 产线统计默认视图缓存预热任务（2026-12-12 从 {@code LineAnalyticsController} 迁出）。
 *
 * <p><b>为什么必须搬出 Controller</b>（规范 N1 §5.1 铁律④）：{@code @Scheduled} 是调度基础设施。
 * 它原来以<b>全限定名</b>写在 Controller 上
 * （{@code @org.springframework.scheduling.annotation.Scheduled}），
 * 按 {@code ^import} 做文本检索会漏掉，只有 ArchUnit 的
 * {@code getDirectDependenciesFromSelf()} 能查到 —— 这类写法最难被发现。</p>
 *
 * <p><b>预热什么</b>：缓存键的 end 归一化到「分钟」+ TTL 60s，每分钟第一个打开统计页的用户
 * 会 miss 并独自承担整次重算（快速聚合冷查 ~0.5–1.1s）。本任务用与前端默认落地视图
 * <b>完全相同的参数</b>（今天 00:00 → 当前时刻、无筛选、dim=null 与 dim=line 两条）
 * 重算并写缓存，用户打开页面即命中热缓存。</p>
 *
 * <p><b>间隔 55s 的理由</b>（2026-12-12 性能评审 P0-1）：原 45s → 25s 是为了缩短分钟切换后的
 * 冷查窗口，但代价是每 25 秒就把「产线分析」的默认视图完整重算一遍，而且
 * {@code buildSummaryCachedForWarmup} 原先<b>从不查缓存</b>。线上实测 60.1 小时里这条
 * 图片×缺陷框查询执行 15,839 次 × 2,019ms = <b>31,980 秒，占全部数据库时间的 52.2%</b>，
 * 无人打开页面时是纯浪费。
 *
 * <p>现在：定时任务 55s 一轮（与 60s 缓存 TTL 对齐，不再比它密 2.4 倍），
 * 且写缓存前先查缓存 —— 同一分钟内只真正计算一次。分钟切换仍由
 * 「第 45 秒起预热下一分钟键」兜住，数据延迟上限保持 60s 不变。
 *
 * <p><b>异常纪律</b>：预热是增强，服务内部已 catch 全部异常并记 WARN，
 * 绝不影响主流程；本类不重复 catch。
 */
@Component
public class LineAnalyticsWarmupTask {

    /** 心跳键（2026-12-13 P1-2）：产线统计默认视图预热，55s 一轮 */
    private static final String TASK_KEY = "analytics.line-warmup";

    private final LineAnalyticsQueryService queryService;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    public LineAnalyticsWarmupTask(LineAnalyticsQueryService queryService) {
        this.queryService = queryService;
    }

    /**
     * 默认视图缓存预热。
     *
     * <p>首延迟 10s：等 Spring 上下文与数据源就绪（原值保持）。</p>
     */
    @Scheduled(fixedDelay = 55_000L, initialDelay = 10_000L)
    public void warmUpDefaultSummaryCache() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch(TASK_KEY);
        }
        queryService.warmUpDefaultSummaryCache();
    }
}
