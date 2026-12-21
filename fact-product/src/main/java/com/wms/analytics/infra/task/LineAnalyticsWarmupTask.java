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
 * <p><b>预热什么</b>：缓存键的 end 归一化到「5 分钟桶」+ TTL 6min，每桶第一个打开统计页的
 * 用户会 miss 并独自承担整次重算。本任务用与前端默认落地视图
 * <b>完全相同的参数</b>（今天 00:00 → 当前时刻、无筛选、dim=null 与 dim=line 两条）
 * 重算并写缓存，用户打开页面即命中热缓存。</p>
 *
 * <p><b>间隔 55s 的理由</b>（2026-12-12 性能评审 P0-1）：原 45s → 25s 是为了缩短分钟切换后的
 * 冷查窗口，但代价是每 25 秒就把「产线分析」的默认视图完整重算一遍，而且
 * {@code buildSummaryCachedForWarmup} 原先<b>从不查缓存</b>。线上实测 60.1 小时里这条
 * 图片×缺陷框查询执行 15,839 次 × 2,019ms = <b>31,980 秒，占全部数据库时间的 52.2%</b>，
 * 无人打开页面时是纯浪费。
 *
 * <p>现在：定时任务 55s 一轮，且写缓存前先查缓存 —— 同一桶内只真正计算一次。
 * 桶切换由「桶最后 1 分钟起预热下一桶键」兜住，数据延迟上限 5min（现场已确认）。
 * ★ 2026-12-21 纠错：曾短暂把间隔提到 285s，但 285s > 桶切换周期会漏桶、造成空窗冷查；
 * 现改回 55s（桶内命中即返回、几乎零开销），既覆盖桶切换又不增加真实计算。
 *
 * <p><b>异常纪律</b>：预热是增强，服务内部已 catch 全部异常并记 WARN，
 * 绝不影响主流程；本类不重复 catch。
 */
@Component
public class LineAnalyticsWarmupTask {

    /** 心跳键（2026-12-13 P1-2）：产线统计默认视图预热，55s 一轮（2026-12-21 从 285s 改回） */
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
     *
     * <p>★ 2026-12-21 性能改造第 0 层纠错：间隔 285s → 55s。缓存键已改为 5min 桶，
     * 桶内每轮预热命中即返回（O(1) 空转），真正计算每桶仅一次；55s 高频用于覆盖桶切换，
     * 消除 285s 时的漏桶空窗。TTL 6min > 桶长 5min，避免桶末尾缓存过期。</p>
     */
    @Scheduled(fixedDelay = 55_000L, initialDelay = 10_000L)
    public void warmUpDefaultSummaryCache() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch(TASK_KEY);
        }
        queryService.warmUpDefaultSummaryCache();
    }
}
