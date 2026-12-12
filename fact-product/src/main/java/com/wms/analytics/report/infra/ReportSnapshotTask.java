package com.wms.analytics.report.infra;

import com.wms.analytics.report.app.ReportCenterService;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.YearMonth;

/**
 * 报表快照定时任务（2026-12-12 新增）。
 *
 * <h3>为什么放在 infra/task 而不是 Controller</h3>
 * <p>ArchUnit 铁律④：Controller 不得持有 {@code org.springframework.scheduling}。
 * 定时逻辑留在 Controller 里的后果是「业务无法脱离 Spring 容器测试」——
 * analytics 域 4 个 Controller 零测试就是这么来的。
 *
 * <h3>任务设计</h3>
 * <ul>
 *   <li><b>00:10 锁前一天</b>：此时 02:45 的日聚合还没跑，为什么能锁？
 *       因为日报读的是 {@code agg_stats_*_day}，而那一批是 <b>T-1 的数据在
 *       T 日 02:45 写入</b> —— 也就是说 00:10 时 T-1 的数据确实还没进 agg 表。
 *       所以这个任务<b>不锁「昨天」</b>，而是锁「agg 已完成的最新一天」，
 *       即水位日。真正的语义是「agg 跑完之后，把新完成的那天锁上」。</li>
 *   <li><b>启动补算</b>：应用重启后把最近 7 天里「有数据但未锁」的日子补锁上。
 *       不补更久是因为 agg 表只有 30 余天历史，再往前既没有数据也不该锁。</li>
 *   <li><b>月报</b>：每月 1 日 00:20 重算上月；另外每天顺带重算当月（覆盖写），
 *       让「本月至今」的月报随时可读且覆盖天数准确。</li>
 * </ul>
 *
 * <h3>失败策略</h3>
 * <p>全程 catch + 日志，<b>绝不让异常冒出去</b>：定时任务的异常在 Spring 里
 * 只打一行日志，任务线程会继续跑下一天，但现场从页面上看到的现象是
 * 「某天的日报永远显示实时态」—— 这比任务直接报错更难查。所以这里显式记 ERROR。
 */
@Component
public class ReportSnapshotTask {

    private static final Logger log = LoggerFactory.getLogger(ReportSnapshotTask.class);

    /** 启动补算的回溯天数：agg 表实际只有 30 余天，7 天足够覆盖「周末停机 + 周一重启」 */
    private static final int BACKFILL_DAYS = 7;

    private final ReportCenterService service;
    private final TaskHeartbeatPort heartbeatPort;

    @Autowired
    public ReportSnapshotTask(ReportCenterService service,
                              @Autowired(required = false) TaskHeartbeatPort heartbeatPort) {
        this.service = service;
        this.heartbeatPort = heartbeatPort;
    }

    /**
     * 每天 00:10 把 agg 已完成的最新一天锁版，并重算当月月报。
     *
     * <p>选 00:10 而不是 02:50：日聚合 02:45 才跑完，00:10 锁到的是「前一天已完成的那天」。
     * 两者相差一天，但对日报没有影响 —— 日报永远只展示「已完成的天」，
     * 而这个任务保证「已完成的天」在 24 小时内一定会被锁上。
     */
    @Scheduled(cron = "0 10 0 * * ?")
    public void lockCompletedDay() {
        try {
            int n = service.snapshotAndLock(LocalDate.now().minusDays(1), "AUTO");
            log.info("[report] 日报锁版完成，锁定 {} 行", n);
        } catch (Exception e) {
            log.error("[report] 日报锁版失败（该日会继续以实时态展示，可在报表页手动补锁）: {}",
                    e.getMessage(), e);
        }
        try {
            int n = service.snapshotMonthly(YearMonth.now());
            log.info("[report] 当月月报快照重算完成，{} 行", n);
        } catch (Exception e) {
            log.error("[report] 月报快照重算失败: {}", e.getMessage(), e);
        }
        touch("report-snapshot-daily");
    }

    /**
     * 每月 1 日 00:20 重算上月月报（上月已完整，覆盖天数应为整月）。
     */
    @Scheduled(cron = "0 20 0 1 * ?")
    public void snapshotLastMonth() {
        try {
            int n = service.snapshotMonthly(YearMonth.now().minusMonths(1));
            log.info("[report] 上月月报快照完成，{} 行", n);
        } catch (Exception e) {
            log.error("[report] 上月月报快照失败: {}", e.getMessage(), e);
        }
        touch("report-snapshot-monthly");
    }

    /**
     * 启动后补算：把最近 7 天里「未锁」的日子补上。
     *
     * <p>用 {@code @Scheduled(initialDelay = 120000)} 而不是 {@code @PostConstruct}：
     * 启动期数据库连接池还没热、agg 表可能正在被建，立刻跑容易误判「无数据」并锁成空快照。
     * 延迟 2 分钟，等应用完全就绪。
     */
    @Scheduled(initialDelay = 120_000L, fixedDelay = 86_400_000L)
    public void backfill() {
        int lockedTotal = 0;
        for (int i = 1; i <= BACKFILL_DAYS; i++) {
            LocalDate d = LocalDate.now().minusDays(i);
            try {
                lockedTotal += service.snapshotAndLock(d, "AUTO-BACKFILL");
            } catch (Exception e) {
                log.warn("[report] 补锁 {} 失败：{}", d, e.getMessage());
            }
        }
        if (lockedTotal > 0) {
            log.info("[report] 启动补算完成，共锁定 {} 行", lockedTotal);
        }
        // 当月月报一并物化。
        // 不补这一步的后果不是报错，而是「部署完当天，月报快照表一直是 0 行，
        // 直到次日 00:10 才有第一条」—— 排查"入库到底有没有生效"时，
        // 空表本身就是最大的迷惑项。这里顺带算一次，成本只有几条 SQL。
        try {
            int m = service.snapshotMonthly(YearMonth.now());
            log.info("[report] 启动补算：当月月报快照 {} 行", m);
        } catch (Exception e) {
            log.warn("[report] 启动补算当月月报失败：{}", e.getMessage());
        }
        touch("report-snapshot-backfill");
    }

    /** 任务心跳（可选依赖：单元测试环境没有这个 bean 也不该失败）。 */
    private void touch(String taskName) {
        if (heartbeatPort == null) {
            return;
        }
        try {
            heartbeatPort.touch(taskName);
        } catch (Exception e) {
            log.debug("[report] 心跳上报失败（不影响报表）: {}", e.getMessage());
        }
    }
}
