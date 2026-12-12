package com.wms.analytics.report.api;

import com.wms.analytics.report.app.ReportCaliber;
import com.wms.analytics.report.app.ReportCenterService;
import com.wms.shared.common.ResultVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报表中心接口（2026-12-12 新增）。
 *
 * <p>前缀 {@code /api/v1/report-center}，<b>不在</b> {@code SecurityConfig} 里
 * {@code POST/PUT /api/v1/analytics/** → hasRole(ADMIN)} 的规则覆盖范围内 ——
 * 那条规则会把「写操作」全段锁成管理员，而报表页签 {@code min_role=0}
 * （现场工长也要看报表）。所以：
 * <ul>
 *   <li>所有查询用 <b>GET</b>，走 {@code authenticated()}，与页签可见性一致；</li>
 *   <li>只有配置写入与手动锁版带 {@code @PreAuthorize("hasRole('ADMIN')")}，
 *       与 SecurityConfig 的「读开放、写收紧」原则一致。</li>
 * </ul>
 *
 * <p><b>参数容错一律静默回退</b>（见 {@link ReportCaliber#parseDate}）：
 * 报表页的日期来自 URL，用户手改成乱码时应该看到默认区间，而不是一个 400 错误页。
 * 但「静默回退」只用于格式问题；语义问题（如日期在未来）由 Service 返回空数据 + 说明，
 * 偷偷改成今天会让用户以为看的是自己选的那天。
 */
@RestController
@RequestMapping("/api/v1/report-center")
public class ReportCenterController {

    private static final Logger log = LoggerFactory.getLogger(ReportCenterController.class);

    private final ReportCenterService service;

    @Autowired
    public ReportCenterController(ReportCenterService service) {
        this.service = service;
    }

    // ==================== 元数据 ====================

    /**
     * 页面初始化元数据：产线、工位、配置、数据水位、口径摘要、数据健康。
     *
     * <p>首屏只发这一个请求 —— 后续所有筛选在前端完成，避免「切一次筛选重拉一次维度」。
     */
    @GetMapping("/options")
    public ResultVO<Map<String, Object>> options() {
        return ResultVO.success(service.options());
    }

    // ==================== 概览 ====================

    /**
     * 概览：KPI + 日趋势 + 产线风险排名 + 数据健康。
     *
     * @param start   区间起（缺省为水位日往前 89 天）
     * @param end     区间止（缺省为水位日）
     * @param lineIds 产线过滤，逗号分隔
     */
    @GetMapping("/overview")
    public ResultVO<Map<String, Object>> overview(
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(required = false) String lineIds) {
        LocalDate[] range = defaultRange(start, end, 90);
        return ResultVO.success(service.overview(range[0], range[1], parseIds(lineIds)));
    }

    // ==================== 日报 ====================

    /**
     * 生产日报。当日返回实时数，历史日返回已锁快照（无快照则实时算并自动落库）。
     *
     * @param date 日期 yyyy-MM-dd，缺省为水位日
     */
    @GetMapping("/daily")
    public ResultVO<Map<String, Object>> daily(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String lineIds) {
        LocalDate d = ReportCaliber.parseDate(date, LocalDate.now());
        return ResultVO.success(service.daily(d, parseIds(lineIds)));
    }

    /**
     * 月历（某月每天的检测量与 NG率）。
     *
     * @param month yyyy-MM，缺省为当月
     */
    @GetMapping("/daily/calendar")
    public ResultVO<Map<String, Object>> calendar(
            @RequestParam(required = false) String month,
            @RequestParam(required = false) String lineIds) {
        YearMonth m = ReportCaliber.parseMonth(month, YearMonth.now());
        return ResultVO.success(service.calendar(m, parseIds(lineIds)));
    }

    /**
     * 手动补锁某日（历史日无快照时，先按当前口径落库再锁）。
     *
     * <p>日常不需要调用 —— 定时任务每天 00:10 自动锁前一天。这个端点是给
     * 「某天任务失败没锁上」的补救口，写操作，仅管理员。
     */
    @PostMapping("/daily/{date}/lock")
    @PreAuthorize("hasRole('ADMIN')")
    public ResultVO<Map<String, Object>> lockDay(@PathVariable String date) {
        LocalDate d = ReportCaliber.parseDate(date, null);
        if (d == null) {
            return ResultVO.fail("日期格式应为 yyyy-MM-dd");
        }
        log.info("[report] 手动锁版 {} by {}", date, currentUser());
        return ResultVO.success(service.lockDay(d, currentUser()));
    }

    // ==================== 月报 ====================

    /**
     * 生产月报：近 N 个月趋势 + 产线×月质量矩阵 + 本月覆盖率。
     *
     * @param month      yyyy-MM，缺省当月
     * @param monthsBack 回溯月数，缺省 6，上限 24
     */
    @GetMapping("/monthly")
    public ResultVO<Map<String, Object>> monthly(
            @RequestParam(required = false) String month,
            @RequestParam(required = false, defaultValue = "6") Integer monthsBack,
            @RequestParam(required = false) String lineIds) {
        YearMonth m = ReportCaliber.parseMonth(month, YearMonth.now());
        return ResultVO.success(service.monthly(m, monthsBack == null ? 6 : monthsBack, parseIds(lineIds)));
    }

    // ==================== 产线分析 ====================

    /**
     * 单产线分析：工位 NG 贡献 + 工位×日热力 + 日趋势。
     *
     * <p>{@code lineId} 省略 = 全部产线（与顶部「全部产线」一致）。
     * 此时工位按「产线·工位」区分 —— {@code station_code} 是线内编号，
     * 6 条线都有 {@code CV-1}，不区分会把不同工序加成同一个数。
     */
    @GetMapping("/line")
    public ResultVO<Map<String, Object>> line(
            @RequestParam(required = false) Integer lineId,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end) {
        LocalDate[] range = defaultRange(start, end, 30);
        return ResultVO.success(service.lineDetail(lineId, range[0], range[1]));
    }

    // ==================== 工位横比 ====================

    /**
     * 工位横比：跨产线「同一个工位」对比 + 对齐诊断。
     *
     * <p>对齐诊断是这个接口的核心产出：{@code homologous=false} 的组说明
     * 各线同编号工位的工艺语义不同，不能直接比较。
     */
    @GetMapping("/station-compare")
    public ResultVO<Map<String, Object>> stationCompare(
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(required = false) String lineIds) {
        LocalDate[] range = defaultRange(start, end, 30);
        return ResultVO.success(service.stationCompare(range[0], range[1], parseIds(lineIds)));
    }

    // ==================== 缺陷分析 ====================

    /**
     * 缺陷分析：类型帕累托 + 类型×工位热力 + 类型×月构成。
     */
    @GetMapping("/defect")
    public ResultVO<Map<String, Object>> defect(
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(required = false) String lineIds) {
        LocalDate[] range = defaultRange(start, end, 90);
        return ResultVO.success(service.defect(range[0], range[1], parseIds(lineIds)));
    }

    // ==================== 配置与审计 ====================

    /** 产线配置 + 最近锁版审计。 */
    @GetMapping("/config")
    public ResultVO<Map<String, Object>> config() {
        return ResultVO.success(service.configs());
    }

    /**
     * 更新产线配置（差异阈值按线配置 —— 本次决策）。
     *
     * <p>只改阈值 / 最小样本 / 启用开关 / 备注。<b>不改产线名</b>：
     * 表里的 line_code/line_name 是冗余快照，以 {@code dim_production_line} 为准，
     * 在这里改会造成两处不一致。
     *
     * <p>请求体全部可选，只更新传了的字段（PATCH 语义）。
     */
    @PutMapping("/config/{lineId}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResultVO<Map<String, Object>> updateConfig(@PathVariable Integer lineId,
                                                      @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? new LinkedHashMap<>() : body;
        Double diffPct = toDoubleOrNull(b.get("diffPct"));
        if (diffPct != null && (diffPct < 0 || diffPct > 100)) {
            return ResultVO.fail("差异阈值应在 0~100 之间");
        }
        Integer minSample = toIntOrNull(b.get("minSample"));
        if (minSample != null && minSample < 0) {
            return ResultVO.fail("最小样本不能为负");
        }
        Integer enabled = toIntOrNull(b.get("enabled"));
        String remark = b.get("remark") == null ? null : String.valueOf(b.get("remark"));
        log.info("[report] 更新产线配置 lineId={} diffPct={} by {}", lineId, diffPct, currentUser());
        return ResultVO.success(service.updateConfig(lineId, diffPct, minSample, enabled, remark, currentUser()));
    }

    /** 锁版审计记录。 */
    @GetMapping("/lock-logs")
    public ResultVO<List<Map<String, Object>>> lockLogs(
            @RequestParam(required = false, defaultValue = "30") Integer limit) {
        return ResultVO.success(service.lockLogs(limit == null ? 30 : limit));
    }

    // ==================== 内部工具 ====================

    /**
     * 默认区间：以<b>数据水位</b>为终点，而不是今天。
     *
     * <p>用今天做终点会让页面在「聚合任务跑到 T-1」的常态下，永远带一个空白的今天，
     * 趋势图右端永远断一截 —— 看起来像系统坏了，实际是设计如此。
     */
    /**
     * 默认区间：用户没传日期时，收敛到「真实有数据的那一段」。
     *
     * <p><b>为什么不能直接用今天</b>：agg 表只积累 30 余天，而报表默认往回看 90 天，
     * 结果是概览首屏写着「有效天数 21 / 90 天」、趋势图左边三分之二全是空白，
     * 缺陷类型×月也只剩两根柱子。用户第一反应是"数据丢了"，
     * 实际只是区间开到了没有数据的地方 —— 这类"看起来像故障"的观感，比缺功能更劝退。
     *
     * <p>规则：终点取数据水位（无数据才退今天），起点取 {@code 终点 - backDays + 1}
     * 与「最早数据日」的<b>较晚者</b>。用户显式传了日期则完全尊重用户输入，
     * 只在超长时截尾（{@link ReportCaliber#clampRange}）。
     */
    private LocalDate[] defaultRange(String start, String end, int backDays) {
        LocalDate s = ReportCaliber.parseDate(start, null);
        LocalDate e = ReportCaliber.parseDate(end, null);
        LocalDate[] window = service.dataWindow();
        LocalDate earliest = window[0];
        LocalDate latest = window[1];
        if (e == null) {
            e = latest == null ? LocalDate.now() : latest;
        }
        if (s == null) {
            s = e.minusDays(backDays - 1L);
            // 只有「起点是自动算出来的」才允许抬到有数据的第一天；
            // 用户显式指定的起点一律尊重（他想看空白，就该看到空白 + 无数据提示）
            if (earliest != null && s.isBefore(earliest)) {
                s = earliest;
            }
        }
        return ReportCaliber.clampRange(s, e);
    }

    /** 解析逗号分隔的产线 ID，非法项静默丢弃（脏参数不应让整页失败）。 */
    private static List<Integer> parseIds(String text) {
        if (text == null || text.trim().isEmpty()) {
            return new ArrayList<>();
        }
        List<Integer> out = new ArrayList<>();
        for (String p : text.split(",")) {
            String t = p.trim();
            if (t.isEmpty()) {
                continue;
            }
            try {
                out.add(Integer.parseInt(t));
            } catch (NumberFormatException ignored) {
                // 脏参数丢弃
            }
        }
        return out;
    }

    /** 当前登录用户名；未登录（理论上不会到这里）返回 SYSTEM。 */
    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getName() == null) {
            return "SYSTEM";
        }
        return auth.getName();
    }

    private static Double toDoubleOrNull(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer toIntOrNull(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
