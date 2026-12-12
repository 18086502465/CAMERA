package com.wms.analytics.app;

/**
 * 日报缓存预热端口（2026-12-12 新增）。
 *
 * <p><b>解决什么问题</b>：{@code DailyReportController} 上有两个
 * {@code @Scheduled}（月历预热 / 当日 breakdown 预热），它们是调度基础设施，
 * 挂在 HTTP 入口上命中 ArchUnit 铁律④（规范 N1 §5.1）。</p>
 *
 * <p><b>为什么不用「下沉到 app 服务」的常规做法</b>：这两个预热的实现是
 * 「先 {@code dailyCache.invalidate(key)}，再调 {@code calendar()} / {@code computeBreakdown()}」——
 * 而这两个查询方法连同 {@code dailyCache} 共约 700 行，仍在 Controller 里。
 * 为清掉两个注解而搬 700 行查询引擎，风险远大于收益。
 * 真正的解法是「日报查询引擎整体下沉」，已列入 backlog（见
 * {@code docs/规范-后端分层职责.md} §5.1）。</p>
 *
 * <p><b>端口-适配器方向</b>：端口定义在 {@code app}，实现方是 {@code api} 层的 Controller ——
 * 依赖方向仍为 {@code api → app}，不违反任何铁律。
 * 调度触发方 {@code infra/task/DailyReportWarmupTask} 只认端口，不认 Controller。
 * 待查询引擎下沉后，实现方自然迁移到 app 服务，调用方无需改动。</p>
 *
 * <p><b>与 {@code shared/task/TaskHeartbeatPort} 同一思路</b>：用接口隔离
 * 「谁触发」与「触发什么」，避免触发方反向依赖上层。</p>
 */
public interface DailyReportWarmupPort {

    /**
     * 预热当前月份月历缓存（30s TTL 的 {@code calendar|YYYY-MM-01|all} 键）。
     *
     * <p>必须先 {@code invalidate} 再重算：否则 TTL 未过期时 {@code calendar()}
     * 直接返回旧值，预热失去意义。</p>
     */
    void warmUpCurrentMonthCalendar();

    /**
     * 预热当天厂级 breakdown 短缓存。
     *
     * <p>只预热厂级（scope=0）：产线维度由用户点选后才查，
     * 盲目预热所有产线会把 5 条明细 SQL × N 条产线压到数据库上。</p>
     */
    void warmUpTodayBreakdown();
}
