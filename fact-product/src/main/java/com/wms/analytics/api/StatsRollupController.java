package com.wms.analytics.api;

import com.wms.analytics.infra.repository.StatsRollupRepository;
import com.wms.analytics.infra.task.StatsRollupTask;
import com.wms.shared.common.ResultVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统计预聚合运维接口（2026-12-11 新增）。
 *
 * <p><b>为什么需要它</b>：{@code agg_heartbeat_hour} 是本次聚合体系里<b>唯一不可由明细
 * 重建</b>的产物 —— 心跳明细 31 天后被行数守卫裁剪且<b>没有归档月表</b>。部署后若不
 * 立即回补，等 03:10 守卫裁剪时，尚未聚合的那批心跳历史会被<b>永久删除</b>。
 * 设计文档 §4.4 写的是「通过管理端接口触发」，但此前并没有这个接口，只能靠临时改 cron
 * —— 那需要重启服务、且改完还得改回来，运维很容易忘。
 *
 * <p><b>权限</b>：全部 ADMIN。回补会整段 DELETE 再重建聚合表，且逐月扫明细，
 * 属于重操作，绝不能对普通登录用户开放。方法级 {@code @PreAuthorize} 与
 * SecurityConfig 的路径规则双保险（同 {@code PageTabController} 的做法）。
 *
 * <p><b>跨域</b>：本控制器与 {@link StatsRollupTask}、{@link StatsRollupRepository}
 * 同属 analytics 域，不违反「跨域只走 app 接口」的铁律。
 */
@RestController
@RequestMapping("/api/v1/analytics/stats-rollup")
public class StatsRollupController {

    private final StatsRollupTask rollupTask;
    private final StatsRollupRepository rollupRepository;

    @Autowired
    public StatsRollupController(StatsRollupTask rollupTask, StatsRollupRepository rollupRepository) {
        this.rollupTask = rollupTask;
        this.rollupRepository = rollupRepository;
    }

    /**
     * 一次性回补历史（<b>首次部署后必须立即调用</b>）。
     *
     * <p>内部按月切分逐段回补，单次调用可能耗时数分钟 —— 这是同步接口，
     * 调用方需给足超时时间（建议 10 分钟）。回补结果同步返回，含归档月逐月明细。
     *
     * <p>★ 心跳小时表只能回补<b>心跳明细现存窗口</b>（现场实测明细起于 2026-11-21），
     * 更早的小时历史已被裁剪且无归档，<b>补不回来</b>，返回体 {@code heartbeatNote} 会说明。
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/backfill")
    public ResultVO<Map<String, Object>> backfill() {
        return ResultVO.success(rollupTask.backfill("BACKFILL"));
    }

    /**
     * 手动跑一轮聚合（指定区间）。
     *
     * <p>用于「定时任务漏跑某几天」时补数，或验证聚合链路是否正常。
     * 区间缺省 = 昨天单日。
     *
     * @param body 可选，{@code startDate} / {@code endDate}（yyyy-MM-dd，含首尾）
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/run")
    public ResultVO<Map<String, Object>> run(@RequestBody(required = false) Map<String, String> body) {
        LocalDate endDate = parseDate(body == null ? null : body.get("endDate"), LocalDate.now().minusDays(1));
        LocalDate startDate = parseDate(body == null ? null : body.get("startDate"), endDate);
        if (endDate.isBefore(startDate)) {
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        }
        // 单次区间跨度兜底：逐月回补由 backfill 负责，这里只允许小窗口，避免一条 SQL 扫全表
        if (startDate.plusDays(62).isBefore(endDate)) {
            throw new IllegalArgumentException("单次区间不得超过 62 天，历史回补请调用 /backfill");
        }
        Map<String, Object> stat = new LinkedHashMap<>(rollupTask.runRollup(startDate, endDate, "MANUAL"));
        // 心跳小时表补漏一并执行：它是唯一不可重建的产物，手动跑不该只补一半
        stat.put("heartbeatCatchUp", rollupTask.catchUpHeartbeatHour());
        return ResultVO.success(stat);
    }

    /**
     * 只补心跳小时表（从水位下一小时补到 T-1）。
     *
     * <p>紧急入口：当发现心跳小时表水位落后时，不必跑整轮聚合（会整段 DELETE 重建
     * 八张 agg_stats_*），单独把这段不可重建的历史先抢救回来。
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/heartbeat-catch-up")
    public ResultVO<Map<String, Object>> heartbeatCatchUp() {
        return ResultVO.success(rollupTask.catchUpHeartbeatHour());
    }

    /**
     * 聚合状态总览（部署验收与日常巡检用）。
     *
     * <p>返回心跳小时表水位、心跳明细最早时间、最近任务记录。
     * 运维判断「历史有没有丢」就看 {@code heartbeatWatermark} 与
     * {@code heartbeatDetailEarliest} 的差距 —— 差距超过明细保留期即意味着有历史补不回来。
     */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/status")
    public ResultVO<Map<String, Object>> status(@RequestParam(defaultValue = "10") int limit) {
        Map<String, Object> data = new LinkedHashMap<>();
        LocalDateTime watermark = rollupRepository.latestHeartbeatHour();
        LocalDateTime earliest = rollupRepository.earliestHeartbeatTime();
        data.put("heartbeatWatermark", watermark == null ? null : watermark.toString());
        data.put("heartbeatDetailEarliest", earliest == null ? null : earliest.toString());
        data.put("recentJobs", recentJobsSafe(Math.max(1, Math.min(limit, 100))));
        return ResultVO.success(data);
    }

    /** 水位查询失败不能拖垮整个状态接口 —— 返回空列表并让调用方看到水位为 null */
    private List<Map<String, Object>> recentJobsSafe(int limit) {
        try {
            return rollupRepository.recentJobs(limit);
        } catch (Exception e) {
            return java.util.Collections.emptyList();
        }
    }

    private LocalDate parseDate(String raw, LocalDate fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd，收到：" + raw);
        }
    }
}
