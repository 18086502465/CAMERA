package com.wms.analytics.infra.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * analytics 域后台执行器配置。
 *
 * <p><b>为什么要把线程池提到配置类</b>（规范 N1，{@code docs/规范-后端分层职责.md} §7）：
 * 原来是 {@code LineAnalyticsController} 里的
 * {@code private final ExecutorService = Executors.newSingleThreadExecutor(...)}。
 * 线程池是「基础设施」，写在 Controller 里意味着：</p>
 * <ul>
 *   <li>Controller 依赖 {@code java.util.concurrent}，命中 ArchUnit 铁律④；</li>
 *   <li>无法在测试里替换成同步执行器（测试只能靠 sleep 等后台任务，不稳定）；</li>
 *   <li>线程数、命名、守护属性散落在业务类里，运维排查线程问题时无处可查。</li>
 * </ul>
 *
 * <p><b>为什么是单线程</b>：日聚合是重写操作（DELETE + INSERT ... SELECT），
 * 并发跑同一区间会互相锁表；串行化是最简单也最安全的互斥手段。
 * 各任务自身的节流（{@code AtomicLong} 时间戳 / {@code AtomicBoolean inFlight}）
 * 保证队列不会堆积。</p>
 *
 * <p><b>为什么守护线程</b>：不能阻止 JVM 退出。服务停机时不该等一个跑了一半的聚合 ——
 * 未提交的事务会回滚，下次调度重跑即可（任务本身幂等）。</p>
 */
@Configuration
public class AnalyticsExecutorConfig {

    /**
     * 日聚合专用单线程执行器。
     *
     * <p>{@code destroyMethod = "shutdown"} 是必要的：Spring 容器关闭时会调它，
     * 允许已提交的任务跑完（{@code shutdown} 不中断正在执行的任务），
     * 之后线程自然退出。若用 {@code shutdownNow} 会中断正在写的聚合事务。</p>
     */
    @Bean(name = "analyticsAggregationExecutor", destroyMethod = "shutdown")
    public ExecutorService analyticsAggregationExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "analytics-daily-aggregation");
            thread.setDaemon(true);
            return thread;
        });
    }
}
