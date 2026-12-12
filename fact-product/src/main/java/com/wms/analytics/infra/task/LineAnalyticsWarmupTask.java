package com.wms.analytics.infra.task;

import com.wms.analytics.app.LineAnalyticsQueryService;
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
 * <p><b>间隔 25s 的理由</b>（O-2 诊断）：原 45s 一轮 → 分钟切换后最长 45s 冷查。
 * 现在 25s 一轮，由服务在每分钟第 45 秒起额外预热「下一分钟键」，
 * 让分钟切换瞬间就有热缓存。</p>
 *
 * <p><b>异常纪律</b>：预热是增强，服务内部已 catch 全部异常并记 WARN，
 * 绝不影响主流程；本类不重复 catch。</p>
 */
@Component
public class LineAnalyticsWarmupTask {

    private final LineAnalyticsQueryService queryService;

    public LineAnalyticsWarmupTask(LineAnalyticsQueryService queryService) {
        this.queryService = queryService;
    }

    /**
     * 默认视图缓存预热。
     *
     * <p>首延迟 10s：等 Spring 上下文与数据源就绪（原值保持）。</p>
     */
    @Scheduled(fixedDelay = 25_000L, initialDelay = 10_000L)
    public void warmUpDefaultSummaryCache() {
        queryService.warmUpDefaultSummaryCache();
    }
}
