package com.wms.analytics.infra.task;

import com.wms.analytics.app.DailyReportWarmupPort;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 日报缓存预热任务（2026-12-12 从 {@code DailyReportController} 迁出）。
 *
 * <p><b>为什么必须搬出 Controller</b>（规范 N1 §5.1 铁律④）：两个 {@code @Scheduled}
 * 原文以<b>全限定名</b>书写（{@code @org.springframework.scheduling.annotation.Scheduled}），
 * 按 {@code ^import} 文本检索查不到，只有 ArchUnit 的
 * {@code getDirectDependenciesFromSelf()} 能发现 —— 这类写法是最难被人工评审抓住的违规。</p>
 *
 * <p><b>只做调度，不做预热</b>：预热实现（含缓存失效、私有查询方法）仍在 Controller，
 * 通过 {@link DailyReportWarmupPort} 暴露。这是刻意的过渡设计 ——
 * 详见端口类注释「为什么不用下沉到 app 服务的常规做法」。</p>
 *
 * <p><b>两个任务的间隔都按原值保持</b>：25s 一轮，首延迟分别 15s / 20s。
 * 这个节奏是现场实测调出来的 —— 缓存 TTL 30s，25s 预热能保证绝大多数请求命中热缓存，
 * 又不至于把数据库压成持续重算。</p>
 *
 * <p><b>异常纪律</b>：预热是增强，Controller 侧已全程 catch 并只记 WARN，
 * 本类不重复 catch，避免把「预热失败」埋进两层 try。</p>
 */
@Component
public class DailyReportWarmupTask {

    private final DailyReportWarmupPort warmupPort;

    public DailyReportWarmupTask(DailyReportWarmupPort warmupPort) {
        this.warmupPort = warmupPort;
    }

    /**
     * 当前月份月历缓存预热（启动后 15s 起，每 25s）。
     *
     * <p>月历接口 30s TtlCache 且首访必 miss —— 浏览器实测冷查 1,066ms，
     * 而日报页首屏只有 ~2s。预热后用户打开日报页即命中热缓存。</p>
     */
    @Scheduled(fixedDelay = 25_000L, initialDelay = 15_000L)
    public void warmUpCurrentMonthCalendar() {
        warmupPort.warmUpCurrentMonthCalendar();
    }

    /**
     * 当天厂级 breakdown 预热（启动后 20s 起，每 25s）。
     *
     * <p>breakdown 是日报页首屏最慢接口（冷调 2.11–2.22s，命中 0.02–0.04s）。</p>
     */
    @Scheduled(fixedDelay = 25_000L, initialDelay = 20_000L)
    public void warmUpTodayBreakdown() {
        warmupPort.warmUpTodayBreakdown();
    }
}
