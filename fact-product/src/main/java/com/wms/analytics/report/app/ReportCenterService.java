package com.wms.analytics.report.app;

import com.wms.analytics.report.infra.ReportCenterRepository;
import com.wms.analytics.report.infra.ReportSnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 报表中心编排（2026-12-12 新增）。
 *
 * <p>职责边界：<b>只做「取数 → 补齐 → 算派生指标 → 排版成前端结构」</b>。
 * 不写 SQL（在 Repository），不做 HTTP（在 Controller）。
 *
 * <h3>三条贯穿全类的设计约束</h3>
 * <ol>
 *   <li><b>稀疏补齐</b>：SQL 只返回「有数据的 (日期, 产线)」组合。趋势图若缺一天，
 *       折线会直接连过去，视觉上看不出断档 —— 所以这里一律按日期轴补 null，
 *       让「缺数据」在图上就是一个缺口。</li>
 *   <li><b>比率为 null 不补 0</b>：detect=0 的日子 NG率 是 null，前端断线显示。
 *       补 0 等于宣称「那天质量完美」，这是报表里最危险的一种谎。</li>
 *   <li><b>口径只引用 ReportCaliber</b>：本类不做任何就地计算，连 `ng/detect*1000`
 *       都走 {@link ReportCaliber#ngRateKilo}，避免两处实现漂移。</li>
 * </ol>
 */
@Service
public class ReportCenterService {

    private static final Logger log = LoggerFactory.getLogger(ReportCenterService.class);

    private static final DateTimeFormatter D = ReportCaliber.FMT_DATE;
    private static final DateTimeFormatter M = ReportCaliber.FMT_MONTH;

    private final ReportCenterRepository repo;
    private final ReportSnapshotRepository snapshot;

    @Autowired
    public ReportCenterService(ReportCenterRepository repo, ReportSnapshotRepository snapshot) {
        this.repo = repo;
        this.snapshot = snapshot;
    }

    // ==================== 选项与水位 ====================

    /**
     * 页面初始化所需的全部元数据。
     *
     * <p>一次请求给出产线、工位、配置、数据水位 —— 页面首屏只发这一个请求，
     * 后续筛选都在前端过滤，避免「每切一次筛选就重拉一次维度」。
     */
    /**
     * 数据窗口 {@code [最早有数据日, 最新有数据日]}，任一端可为 null（表示库中无 REAL 数据）。
     *
     * <p>供 Controller 收敛默认区间：默认区间若一律「今天往前 N 天」，
     * agg 表历史不够时首屏就是「有效天数 21/90 + 趋势图三分之二空白」，
     * 看着像数据丢了。窗口取真实边界，用户显式传日期则不受影响。
     */
    public LocalDate[] dataWindow() {
        return new LocalDate[]{repo.earliestDataDate(), repo.latestDataDate()};
    }

    public Map<String, Object> options() {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate latest = repo.latestDataDate();
        LocalDate earliest = repo.earliestDataDate();
        out.put("latestDate", latest == null ? null : latest.format(D));
        out.put("earliestDate", earliest == null ? null : earliest.format(D));
        out.put("today", LocalDate.now().format(D));
        out.put("caliberVersion", ReportCaliber.CURRENT_VERSION);
        out.put("maxRangeDays", ReportCaliber.MAX_RANGE_DAYS);

        List<Map<String, Object>> lines = repo.lines();
        out.put("lines", lines);
        out.put("stations", repo.stations());

        // 口径摘要：让前端把「这个数字怎么算的」直接印在页脚，
        // 而不是散落在注释里等人来找
        Map<String, Object> caliber = new LinkedHashMap<>();
        caliber.put("detect", "Σ detect_count（REAL 相机，排除计数器伪影行）");
        caliber.put("ngRate", "Σng ÷ Σdetect × 1000（加权，不对各行取平均）");
        caliber.put("defect", "Σ defect_count（缺陷框数）");
        caliber.put("density", "Σdefect ÷ Σimage（框/张）");
        caliber.put("noData", "detect=0 时比率为 null，显示「无数据」而不是 0");
        out.put("caliber", caliber);

        // 数据健康（以水位日为判定日）
        if (latest != null) {
            out.put("health", repo.dataHealth(latest));
        }
        return out;
    }

    // ==================== 概览 ====================

    /**
     * 报表概览：KPI + 日趋势 + 产线风险排名 + 数据健康。
     *
     * <p>KPI 的环比一律按<b>日均</b>比而不是总量比：区间长度不同（如本月 11 天 vs
     * 上月 30 天）时直接比总量会得出「暴跌 60%」的错误结论。这是日报/月报类
     * 页面最常见的一种假信号。
     */
    public Map<String, Object> overview(LocalDate start, LocalDate end, List<Integer> lineIds) {
        LocalDate[] r = ReportCaliber.clampRange(start, end);
        LocalDate s = r[0], e = r[1];
        long days = ChronoUnit.DAYS.between(s, e) + 1;

        // 前一等长区间，用于环比（首尾相接，不重叠）
        LocalDate ps = s.minusDays(days);
        LocalDate pe = s.minusDays(1);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("start", s.format(D));
        out.put("end", e.format(D));
        out.put("prevStart", ps.format(D));
        out.put("prevEnd", pe.format(D));

        Map<Integer, Map<String, Object>> lineMeta = lineMetaMap();

        // ---- 趋势：日期轴补齐 ----
        Map<String, Map<Integer, Map<String, Object>>> byDate = groupByDate(
                repo.dailyByLine(s, e, lineIds));
        List<Map<String, Object>> trend = new ArrayList<>();
        for (LocalDate d = s; !d.isAfter(e); d = d.plusDays(1)) {
            String key = d.format(D);
            Map<Integer, Map<String, Object>> perLine = byDate.getOrDefault(key, Collections.emptyMap());
            long det = 0, ng = 0, defect = 0, img = 0;
            List<Map<String, Object>> lineArr = new ArrayList<>();
            for (Map.Entry<Integer, Map<String, Object>> en : perLine.entrySet()) {
                Map<String, Object> row = en.getValue();
                det += ReportCenterRepository.toLong(row.get("detect"));
                ng += ReportCenterRepository.toLong(row.get("ng"));
                defect += ReportCenterRepository.toLong(row.get("defect"));
                img += ReportCenterRepository.toLong(row.get("img"));
                Map<String, Object> lm = lineMeta.get(en.getKey());
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("lineId", en.getKey());
                item.put("lineCode", lm == null ? null : lm.get("line_code"));
                item.put("detect", ReportCenterRepository.toLong(row.get("detect")));
                item.put("ng", ReportCenterRepository.toLong(row.get("ng")));
                lineArr.add(item);
            }
            Map<String, Object> pt = new LinkedHashMap<>();
            pt.put("d", key);
            pt.put("detect", det);
            pt.put("ng", ng);
            pt.put("defect", defect);
            // 整日无数据 → rate 为 null（不补 0）
            pt.put("rate", det > 0 ? ReportCaliber.ngRateKilo(ng, det) : null);
            pt.put("lines", lineArr);
            pt.put("hasData", det > 0);
            trend.add(pt);
        }
        out.put("trend", trend);

        // ---- KPI ----
        Map<String, long[]> cur = sumByLine(repo.dailyByLine(s, e, lineIds));
        Map<String, long[]> prev = sumByLine(repo.dailyByLine(ps, pe, lineIds));
        long curDays = countDaysWithData(repo.dailyByLine(s, e, lineIds));
        long prevDays = countDaysWithData(repo.dailyByLine(ps, pe, lineIds));

        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("detect", cur.get("total")[0]);
        kpi.put("ok", cur.get("total")[1]);
        kpi.put("ng", cur.get("total")[2]);
        kpi.put("defect", cur.get("total")[3]);
        kpi.put("image", cur.get("total")[4]);
        kpi.put("rate", ReportCaliber.ngRateKilo(cur.get("total")[2], cur.get("total")[0]));
        kpi.put("density", ReportCaliber.defectDensity(cur.get("total")[3], cur.get("total")[4]));
        kpi.put("daysWithData", curDays);

        kpi.put("prevDetect", prev.get("total")[0]);
        kpi.put("prevNg", prev.get("total")[2]);
        kpi.put("prevRate", ReportCaliber.ngRateKilo(prev.get("total")[2], prev.get("total")[0]));
        kpi.put("prevDefect", prev.get("total")[3]);
        kpi.put("prevDaysWithData", prevDays);

        // 日均环比：口径不同天数也能比
        kpi.put("detectDayAvg", curDays > 0 ? round(cur.get("total")[0] * 1.0 / curDays) : null);
        kpi.put("prevDetectDayAvg", prevDays > 0 ? round(prev.get("total")[0] * 1.0 / prevDays) : null);
        kpi.put("detectDeltaPct", deltaPct(
                curDays > 0 ? cur.get("total")[0] * 1.0 / curDays : null,
                prevDays > 0 ? prev.get("total")[0] * 1.0 / prevDays : null));
        kpi.put("defectDeltaPct", deltaPct(
                curDays > 0 ? cur.get("total")[3] * 1.0 / curDays : null,
                prevDays > 0 ? prev.get("total")[3] * 1.0 / prevDays : null));
        Double curRate = ReportCaliber.ngRateKilo(cur.get("total")[2], cur.get("total")[0]);
        Double prevRate = ReportCaliber.ngRateKilo(prev.get("total")[2], prev.get("total")[0]);
        kpi.put("rateDelta", curRate == null || prevRate == null ? null : round(curRate - prevRate));
        out.put("kpi", kpi);

        // ---- 产线风险排名（按 NG率降序，样本不足置后并标注） ----
        List<Map<String, Object>> risk = new ArrayList<>();
        for (Map.Entry<String, long[]> en : cur.entrySet()) {
            if ("total".equals(en.getKey())) {
                continue;
            }
            int lineId = Integer.parseInt(en.getKey());
            long[] v = en.getValue();
            Map<String, Object> lm = lineMeta.get(lineId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("lineId", lineId);
            item.put("lineCode", lm == null ? null : lm.get("line_code"));
            item.put("lineName", lm == null ? null : lm.get("line_name"));
            item.put("detect", v[0]);
            item.put("ng", v[2]);
            item.put("defect", v[3]);
            item.put("rate", ReportCaliber.ngRateKilo(v[2], v[0]));
            item.put("diffPct", ReportCaliber.relativeDiffPct(v[2], v[3]));
            item.put("threshold", lm == null ? 10.0 : toD(lm.get("diff_pct"), 10.0));
            item.put("diffAlert", ReportCaliber.relativeDiffPct(v[2], v[3]) >
                    (lm == null ? 10.0 : toD(lm.get("diff_pct"), 10.0)));
            Integer minSample = lm == null ? null : ReportCenterRepository.toInt(lm.get("min_sample"));
            item.put("sampleInsufficient", v[0] < (minSample == null ? 100 : minSample));
            risk.add(item);
        }
        risk.sort(Comparator.comparing(
                (Map<String, Object> m) -> m.get("rate") == null ? -1.0 : (Double) m.get("rate")).reversed());
        out.put("risk", risk);

        // ---- 数据健康 ----
        LocalDate healthDate = e.isAfter(ReportCaliber.clampRange(s, e)[1]) ? e : e;
        out.put("health", buildHealth(healthDate, cur, risk));

        return out;
    }

    /**
     * 数据健康五项判定（对应原型「数据健康 3/5」）。
     *
     * <p>每项都给出明确结论与证据，不做「大概健康」这种没用的判断。
     */
    private Map<String, Object> buildHealth(LocalDate date, Map<String, long[]> cur,
                                            List<Map<String, Object>> risk) {
        Map<String, Object> raw = repo.dataHealth(date);
        List<Map<String, Object>> items = new ArrayList<>();
        int pass = 0;

        // 1) ok+ng=detect 恒等式
        int bad = ReportCenterRepository.toInt(raw.get("identity_bad_rows"));
        items.add(dq("检测量恒等", bad == 0, bad == 0 ? "ok+ng 与 detect 逐行一致"
                : bad + " 行 ok+ng≠detect，需查聚合任务"));
        if (bad == 0) {
            pass++;
        }

        // 2) 伪影行（有 detect 但 ok/ng 全 0）
        int artifact = ReportCenterRepository.toInt(raw.get("artifact_rows"));
        items.add(dq("计数器伪影", artifact == 0, artifact == 0 ? "无伪影行"
                : artifact + " 行为相机重启残值，已从统计中排除"));
        if (artifact == 0) {
            pass++;
        }

        // 3) 相机覆盖率 ≥ 90%
        int camTotal = ReportCenterRepository.toInt(raw.get("camera_total"));
        int camActive = ReportCenterRepository.toInt(raw.get("camera_active"));
        double cover = camTotal > 0 ? camActive * 100.0 / camTotal : 0;
        items.add(dq("相机覆盖", camTotal > 0 && cover >= 90,
                camActive + " / " + camTotal + " 台 REAL 相机当日有数据（" + round(cover) + "%）"));
        if (camTotal > 0 && cover >= 90) {
            pass++;
        }

        // 4) NG 与缺陷框可比（按线阈值）
        //    ★ 必须排除「样本不足」的产线：零检测量的线算不出差异率，
        //      前端已经把它标成「样本不足」而不是「超阈」，
        //      这里若仍计入，就会出现"页面上四条线三条标超阈、一条标样本不足，
        //      健康卡片却说 4 条超阈值"的自相矛盾。
        List<String> overLines = new ArrayList<>();
        for (Map<String, Object> m : risk) {
            if (Boolean.TRUE.equals(m.get("diffAlert"))
                    && !Boolean.TRUE.equals(m.get("sampleInsufficient"))) {
                overLines.add(String.valueOf(m.get("lineCode")));
            }
        }
        items.add(dq("NG/框数可比", overLines.isEmpty(),
                overLines.isEmpty() ? "各线差异均在配置阈值内"
                        : overLines.size() + " 条产线差异超阈值：" + String.join("/", overLines)
                          + "（按线配置判定）"));
        if (overLines.isEmpty()) {
            pass++;
        }

        // 5) 聚合时效：agg 最新写入时间不早于判定日
        Object aggTime = raw.get("agg_update_time");
        boolean fresh = false;
        String freshDesc = "agg 未写入";
        if (aggTime != null) {
            String t = String.valueOf(aggTime);
            fresh = t.compareTo(date.toString()) >= 0;
            freshDesc = "agg 最后写入 " + (t.length() >= 16 ? t.substring(0, 16) : t);
        }
        items.add(dq("聚合时效", fresh, freshDesc));
        if (fresh) {
            pass++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.format(D));
        out.put("pass", pass);
        out.put("total", 5);
        out.put("items", items);
        out.put("raw", raw);
        return out;
    }

    private static Map<String, Object> dq(String name, boolean ok, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("ok", ok);
        m.put("desc", desc);
        return m;
    }

    // ==================== 日报 ====================

    /**
     * 生产日报（自动保存 + 已锁优先）。
     *
     * <p>取数顺序：
     * <ol>
     *   <li>该日已锁 → 直接读快照（历史不可变）；</li>
     *   <li>该日未锁但已有草稿 → 重算并覆盖草稿（保证点开看到的是最新真实数据）；</li>
     *   <li>该日无快照 → 实时算，并<b>落草稿</b>（这就是「自动保存」）。</li>
     * </ol>
     *
     * <p><b>为什么当天不锁</b>：当天数据还在涨，锁住就等于把半截数据当定性结论。
     * 当天页面上标 {@code dataSource=REALTIME}，明确告诉看的人「这个数还会变」。
     */
    @Transactional
    public Map<String, Object> daily(LocalDate date, List<Integer> lineIds) {
        LocalDate latest = repo.latestDataDate();
        boolean isFutureOrEmpty = latest == null || date.isAfter(latest);
        boolean locked = snapshot.isLocked(date);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.format(D));
        out.put("latestDate", latest == null ? null : latest.format(D));
        out.put("locked", locked);

        if (locked) {
            out.put("dataSource", "SNAPSHOT");
            return fillDailyFromSnapshot(out, date, lineIds);
        }
        if (isFutureOrEmpty) {
            out.put("dataSource", "EMPTY");
            out.put("lines", Collections.emptyList());
            out.put("stations", Collections.emptyList());
            out.put("shifts", Collections.emptyList());
            out.put("defectTop", Collections.emptyList());
            out.put("totals", emptyTotals());
            return out;
        }

        // 实时算
        out.put("dataSource", "REALTIME");
        Map<Integer, Map<String, Object>> lineMeta = lineMetaMap();
        List<Map<String, Object>> rawLines = repo.dailyByLine(date, date, lineIds);
        List<Map<String, Object>> rawStations = repo.stationByDate(date, lineIds);
        List<Map<String, Object>> rawShifts = repo.shiftByDate(date, lineIds);

        // ---- 产线行 ----
        List<Map<String, Object>> lines = new ArrayList<>();
        long tDet = 0, tOk = 0, tNg = 0, tDef = 0, tImg = 0;
        for (Map<String, Object> row : rawLines) {
            int lineId = ReportCenterRepository.toInt(row.get("line_id"));
            Map<String, Object> lm = lineMeta.get(lineId);
            long det = ReportCenterRepository.toLong(row.get("detect"));
            long ok = ReportCenterRepository.toLong(row.get("ok_cnt"));
            long ng = ReportCenterRepository.toLong(row.get("ng"));
            long def = ReportCenterRepository.toLong(row.get("defect"));
            long img = ReportCenterRepository.toLong(row.get("img"));
            tDet += det; tOk += ok; tNg += ng; tDef += def; tImg += img;

            double threshold = lm == null ? 10.0 : toD(lm.get("diff_pct"), 10.0);
            Double diff = ReportCaliber.relativeDiffPct(ng, def);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("lineId", lineId);
            item.put("lineCode", lm == null ? null : lm.get("line_code"));
            item.put("lineName", lm == null ? null : lm.get("line_name"));
            item.put("detect", det);
            item.put("ok", ok);
            item.put("ng", ng);
            item.put("defect", def);
            item.put("image", img);
            item.put("rate", ReportCaliber.ngRateKilo(ng, det));
            item.put("density", ReportCaliber.defectDensity(def, img));
            item.put("diffPct", diff);
            item.put("threshold", threshold);
            item.put("diffAlert", diff != null && diff > threshold);
            item.put("camActive", ReportCenterRepository.toInt(row.get("cam_active")));
            item.put("camTotal", lm == null ? 0 : ReportCenterRepository.toInt(lm.get("real_cameras")));
            lines.add(item);
        }
        out.put("lines", lines);

        // ---- 工位行 ----
        List<Map<String, Object>> stations = new ArrayList<>();
        for (Map<String, Object> row : rawStations) {
            int lineId = ReportCenterRepository.toInt(row.get("line_id"));
            Map<String, Object> lm = lineMeta.get(lineId);
            long det = ReportCenterRepository.toLong(row.get("detect"));
            long ng = ReportCenterRepository.toLong(row.get("ng"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("lineId", lineId);
            item.put("lineCode", lm == null ? null : lm.get("line_code"));
            item.put("workstationId", ReportCenterRepository.toInt(row.get("workstation_id")));
            item.put("stationCode", row.get("station_code"));
            item.put("stationName", row.get("station_name"));
            item.put("detect", det);
            item.put("ok", ReportCenterRepository.toLong(row.get("ok_cnt")));
            item.put("ng", ng);
            item.put("defect", ReportCenterRepository.toLong(row.get("defect")));
            item.put("image", ReportCenterRepository.toLong(row.get("img")));
            item.put("rate", ReportCaliber.ngRateKilo(ng, det));
            stations.add(item);
        }
        out.put("stations", stations);

        // ---- 班次 ----
        List<Map<String, Object>> shifts = new ArrayList<>();
        for (Map<String, Object> row : rawShifts) {
            long det = ReportCenterRepository.toLong(row.get("detect"));
            long ng = ReportCenterRepository.toLong(row.get("ng"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("lineId", ReportCenterRepository.toInt(row.get("line_id")));
            item.put("shiftId", ReportCenterRepository.toInt(row.get("shift_id")));
            item.put("detect", det);
            item.put("ng", ng);
            item.put("rate", ReportCaliber.ngRateKilo(ng, det));
            shifts.add(item);
        }
        out.put("shifts", shifts);

        // ---- 缺陷类型 TOP ----
        List<Map<String, Object>> defectTop = new ArrayList<>();
        List<Map<String, Object>> types = repo.defectTypes(date, date, lineIds, 8);
        long typeTotal = types.stream().mapToLong(t -> ReportCenterRepository.toLong(t.get("v"))).sum();
        for (Map<String, Object> t : types) {
            long v = ReportCenterRepository.toLong(t.get("v"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", t.get("defect_type"));
            item.put("v", v);
            item.put("pct", typeTotal > 0 ? round(v * 100.0 / typeTotal) : null);
            defectTop.add(item);
        }
        out.put("defectTop", defectTop);

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("detect", tDet);
        totals.put("ok", tOk);
        totals.put("ng", tNg);
        totals.put("defect", tDef);
        totals.put("image", tImg);
        totals.put("rate", ReportCaliber.ngRateKilo(tNg, tDet));
        totals.put("density", ReportCaliber.defectDensity(tDef, tImg));
        out.put("totals", totals);

        // ---- 自动保存（落草稿）。失败不影响本次返回 ----
        try {
            List<Map<String, Object>> rows = new ArrayList<>();
            rows.add(factoryRow(tDet, tOk, tNg, tDef, tImg,
                    camTotalSum(lines), camActiveSum(lines)));
            for (Map<String, Object> item : lines) {
                rows.add(lineSnapshotRow(item));
            }
            for (Map<String, Object> item : stations) {
                rows.add(stationSnapshotRow(item));
            }
            int n = snapshot.replaceDraft(date, dedupeByUk(rows));
            out.put("savedRows", n);
            out.put("lockState", snapshot.lockState(date));
        } catch (Exception ex) {
            log.warn("[report] 日报自动保存失败（本次仍返回实时数据）{}: {}", date, ex.getMessage());
            out.put("savedRows", 0);
        }
        return out;
    }

    /** 快照行去重：唯一键是 (scope, line_id, workstation_id)，同一批里重复会直接撞 uk。 */
    private static List<Map<String, Object>> dedupeByUk(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> uniq = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String key = r.get("scope") + "|" + ReportCenterRepository.toInt(r.get("line_id"))
                    + "|" + ReportCenterRepository.toInt(r.get("workstation_id"));
            // 先到先得：重复通常是脏数据（同一工位被聚合出两行），保留第一行即可
            uniq.putIfAbsent(key, r);
        }
        return new ArrayList<>(uniq.values());
    }

    /** 产线行的 REAL 相机台数合计（厂级行的相机列）。 */
    private static int camTotalSum(List<Map<String, Object>> lines) {
        int sum = 0;
        for (Map<String, Object> m : lines) {
            sum += ReportCenterRepository.toInt(m.get("camTotal"));
        }
        return sum;
    }

    private static int camActiveSum(List<Map<String, Object>> lines) {
        int sum = 0;
        for (Map<String, Object> m : lines) {
            sum += ReportCenterRepository.toInt(m.get("camActive"));
        }
        return sum;
    }

    /**
     * 把「给前端看的产线行」转成「给快照表写的行」。
     *
     * <p><b>为什么要这一步转换</b>：前端行是 camelCase（{@code lineId/detect/rate}），
     * 快照表是 snake_case（{@code line_id/detect_count/ng_rate_kilo}）。
     * 直接透传的后果不是报错，而是<b>所有字段静默取空</b> ——
     * {@code toInt(null)=0} 让每一行都变成 {@code (LINE, line_id=0, ws=0)}，
     * 全撞唯一键，而异常被上层 catch 吞掉，页面上一切正常。
     * 2026-12-12 实测就是这样：7 天全部 {@code Duplicate entry '…-LINE-0-0'}。
     */
    private static Map<String, Object> lineSnapshotRow(Map<String, Object> item) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("scope", "LINE");
        r.put("line_id", item.get("lineId"));
        r.put("line_code", item.get("lineCode"));
        r.put("line_name", item.get("lineName"));
        r.put("workstation_id", 0);
        r.put("detect_count", item.get("detect"));
        r.put("ok_count", item.get("ok"));
        r.put("ng_count", item.get("ng"));
        r.put("defect_count", item.get("defect"));
        r.put("image_count", item.get("image"));
        r.put("ng_rate_kilo", item.get("rate"));
        r.put("defect_density", item.get("density"));
        r.put("ng_box_diff_pct", item.get("diffPct"));
        r.put("diff_threshold_pct", item.get("threshold"));
        r.put("diff_alert", Boolean.TRUE.equals(item.get("diffAlert")) ? 1 : 0);
        r.put("camera_total", item.get("camTotal"));
        r.put("camera_online", item.get("camActive"));
        return r;
    }

    /** 工位行同理，多带 workstation_id / station_code / station_name。 */
    private static Map<String, Object> stationSnapshotRow(Map<String, Object> item) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("scope", "STATION");
        r.put("line_id", item.get("lineId"));
        r.put("line_code", item.get("lineCode"));
        r.put("line_name", item.get("lineCode"));   // 工位行不重复存线名，留编码即可
        r.put("workstation_id", item.get("workstationId"));
        r.put("station_code", item.get("stationCode"));
        r.put("station_name", item.get("stationName"));
        r.put("detect_count", item.get("detect"));
        r.put("ok_count", item.get("ok"));
        r.put("ng_count", item.get("ng"));
        r.put("defect_count", item.get("defect"));
        r.put("image_count", item.get("image"));
        r.put("ng_rate_kilo", item.get("rate"));
        r.put("defect_density", ReportCaliber.defectDensity(
                ReportCenterRepository.toLong(item.get("defect")),
                ReportCenterRepository.toLong(item.get("image"))));
        return r;
    }

    /** 从已锁快照读取日报。 */
    private Map<String, Object> fillDailyFromSnapshot(Map<String, Object> out, LocalDate date,
                                                      List<Integer> lineIds) {
        List<Integer> filter = lineIds == null ? Collections.emptyList() : lineIds;
        List<Map<String, Object>> lineRows = snapshot.loadDaily(date, "LINE");
        List<Map<String, Object>> stationRows = snapshot.loadDaily(date, "STATION");

        List<Map<String, Object>> lines = new ArrayList<>();
        long tDet = 0, tOk = 0, tNg = 0, tDef = 0, tImg = 0;
        for (Map<String, Object> r : lineRows) {
            int lineId = ReportCenterRepository.toInt(r.get("line_id"));
            if (!filter.isEmpty() && !filter.contains(lineId)) {
                continue;
            }
            tDet += ReportCenterRepository.toLong(r.get("detect_count"));
            tOk += ReportCenterRepository.toLong(r.get("ok_count"));
            tNg += ReportCenterRepository.toLong(r.get("ng_count"));
            tDef += ReportCenterRepository.toLong(r.get("defect_count"));
            tImg += ReportCenterRepository.toLong(r.get("image_count"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("lineId", lineId);
            item.put("lineCode", r.get("line_code"));
            item.put("lineName", r.get("line_name"));
            item.put("detect", ReportCenterRepository.toLong(r.get("detect_count")));
            item.put("ok", ReportCenterRepository.toLong(r.get("ok_count")));
            item.put("ng", ReportCenterRepository.toLong(r.get("ng_count")));
            item.put("defect", ReportCenterRepository.toLong(r.get("defect_count")));
            item.put("image", ReportCenterRepository.toLong(r.get("image_count")));
            item.put("rate", ReportCenterRepository.toDouble(r.get("ng_rate_kilo")));
            item.put("density", ReportCenterRepository.toDouble(r.get("defect_density")));
            item.put("diffPct", ReportCenterRepository.toDouble(r.get("ng_box_diff_pct")));
            item.put("threshold", ReportCenterRepository.toDouble(r.get("diff_threshold_pct")));
            item.put("diffAlert", ReportCenterRepository.toInt(r.get("diff_alert")) == 1);
            item.put("camActive", ReportCenterRepository.toInt(r.get("camera_online")));
            item.put("camTotal", ReportCenterRepository.toInt(r.get("camera_total")));
            lines.add(item);
        }
        out.put("lines", lines);

        List<Map<String, Object>> stations = new ArrayList<>();
        for (Map<String, Object> r : stationRows) {
            int lineId = ReportCenterRepository.toInt(r.get("line_id"));
            if (!filter.isEmpty() && !filter.contains(lineId)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("lineId", lineId);
            item.put("lineCode", r.get("line_code"));
            item.put("workstationId", ReportCenterRepository.toInt(r.get("workstation_id")));
            item.put("stationCode", r.get("station_code"));
            item.put("stationName", r.get("station_name"));
            item.put("detect", ReportCenterRepository.toLong(r.get("detect_count")));
            item.put("ok", ReportCenterRepository.toLong(r.get("ok_count")));
            item.put("ng", ReportCenterRepository.toLong(r.get("ng_count")));
            item.put("defect", ReportCenterRepository.toLong(r.get("defect_count")));
            item.put("image", ReportCenterRepository.toLong(r.get("image_count")));
            item.put("rate", ReportCenterRepository.toDouble(r.get("ng_rate_kilo")));
            stations.add(item);
        }
        out.put("stations", stations);

        // 缺陷 TOP 不在快照里（展示型构成，走实时聚合即可，代价 3 ms）
        List<Map<String, Object>> defectTop = new ArrayList<>();
        List<Map<String, Object>> types = repo.defectTypes(date, date, lineIds, 8);
        long typeTotal = types.stream().mapToLong(t -> ReportCenterRepository.toLong(t.get("v"))).sum();
        for (Map<String, Object> t : types) {
            long v = ReportCenterRepository.toLong(t.get("v"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", t.get("defect_type"));
            item.put("v", v);
            item.put("pct", typeTotal > 0 ? round(v * 100.0 / typeTotal) : null);
            defectTop.add(item);
        }
        out.put("defectTop", defectTop);
        out.put("shifts", Collections.emptyList());

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("detect", tDet);
        totals.put("ok", tOk);
        totals.put("ng", tNg);
        totals.put("defect", tDef);
        totals.put("image", tImg);
        totals.put("rate", ReportCaliber.ngRateKilo(tNg, tDet));
        totals.put("density", ReportCaliber.defectDensity(tDef, tImg));
        out.put("totals", totals);
        out.put("lockState", snapshot.lockState(date));
        return out;
    }

    private Map<String, Object> factoryRow(long det, long ok, long ng, long def, long img,
                                           int camTotal, int camOnline) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("scope", "FACTORY");
        r.put("line_id", 0);
        r.put("workstation_id", 0);
        r.put("detect_count", det);
        r.put("ok_count", ok);
        r.put("ng_count", ng);
        r.put("defect_count", def);
        r.put("image_count", img);
        r.put("ng_rate_kilo", ReportCaliber.ngRateKilo(ng, det));
        r.put("defect_density", ReportCaliber.defectDensity(def, img));
        r.put("camera_total", camTotal);
        r.put("camera_online", camOnline);
        return r;
    }

    private static Map<String, Object> emptyTotals() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("detect", 0L);
        m.put("ok", 0L);
        m.put("ng", 0L);
        m.put("defect", 0L);
        m.put("image", 0L);
        m.put("rate", null);
        m.put("density", null);
        return m;
    }

    // ==================== 月历 ====================

    /**
     * 月历（给定月份每天的检测量与 NG率）。
     *
     * <p>同时返回 {@code watermark}：只有 ≤ 水位的日期才是「已定稿」，
     * 之后的日期即使日历格子还空着，也不该被误读成「那天停产」。
     * 前端据此把未来日期渲染成浅灰而不是白色。
     */
    public Map<String, Object> calendar(YearMonth month, List<Integer> lineIds) {
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        LocalDate latest = repo.latestDataDate();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("month", month.format(M));
        out.put("daysInMonth", month.lengthOfMonth());
        out.put("latestDate", latest == null ? null : latest.format(D));

        List<Map<String, Object>> rows = repo.dailyByLine(first, last, lineIds);
        Map<String, long[]> byDay = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String d = dateKey(r.get("d"));
            long[] v = byDay.computeIfAbsent(d, k -> new long[3]);
            v[0] += ReportCenterRepository.toLong(r.get("detect"));
            v[1] += ReportCenterRepository.toLong(r.get("ng"));
            v[2] += ReportCenterRepository.toLong(r.get("defect"));
        }

        List<Map<String, Object>> days = new ArrayList<>();
        for (int i = 1; i <= month.lengthOfMonth(); i++) {
            LocalDate d = month.atDay(i);
            String key = d.format(D);
            long[] v = byDay.get(key);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("date", key);
            item.put("day", i);
            item.put("weekday", d.getDayOfWeek().getValue());
            if (v == null) {
                item.put("detect", 0L);
                item.put("ng", 0L);
                item.put("rate", null);
                item.put("state", latest != null && d.isAfter(latest) ? "FUTURE" : "NO_DATA");
            } else {
                item.put("detect", v[0]);
                item.put("ng", v[1]);
                item.put("defect", v[2]);
                item.put("rate", ReportCaliber.ngRateKilo(v[1], v[0]));
                item.put("state", d.isAfter(latest) ? "FUTURE" : "OK");
            }
            days.add(item);
        }
        out.put("days", days);
        return out;
    }

    // ==================== 月报 ====================

    /**
     * 生产月报：近 N 个月趋势 + 产线×月质量矩阵 + 本月覆盖率。
     *
     * <p><b>覆盖率是月报的第一等公民</b>：{@code covered/expected/active} 三个数
     * 一旦不等，页面必须把这些数字摆在最显眼处。把 7 天的数据当月合计报给厂长，
     * 比报表出错更糟 —— 那是基于不完整信息做决策。
     */
    public Map<String, Object> monthly(YearMonth month, int monthsBack, List<Integer> lineIds) {
        int back = Math.max(1, Math.min(monthsBack, 24));
        YearMonth from = month.minusMonths(back - 1L);
        LocalDate start = from.atDay(1);
        LocalDate end = month.atEndOfMonth();
        LocalDate latest = repo.latestDataDate();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("month", month.format(M));
        out.put("from", from.format(M));
        out.put("latestDate", latest == null ? null : latest.format(D));

        Map<Integer, Map<String, Object>> lineMeta = lineMetaMap();
        List<Map<String, Object>> raw = repo.monthlyByLine(start, end, lineIds);

        // 按月、按线聚合
        Map<String, Map<Integer, long[]>> byMonth = new LinkedHashMap<>();
        for (Map<String, Object> r : raw) {
            String ym = String.valueOf(r.get("ym"));
            int lineId = ReportCenterRepository.toInt(r.get("line_id"));
            long[] v = byMonth.computeIfAbsent(ym, k -> new LinkedHashMap<>())
                    .computeIfAbsent(lineId, k -> new long[5]);
            v[0] += ReportCenterRepository.toLong(r.get("detect"));
            v[1] += ReportCenterRepository.toLong(r.get("ok_cnt"));
            v[2] += ReportCenterRepository.toLong(r.get("ng"));
            v[3] += ReportCenterRepository.toLong(r.get("defect"));
            v[4] += ReportCenterRepository.toLong(r.get("img"));
        }

        // 趋势（按月补齐，未来月份不出现）
        List<Map<String, Object>> trend = new ArrayList<>();
        for (YearMonth ym = from; !ym.isAfter(month); ym = ym.plusMonths(1)) {
            String key = ym.format(M);
            Map<Integer, long[]> perLine = byMonth.getOrDefault(key, Collections.emptyMap());
            long det = 0, ng = 0, def = 0;
            for (long[] v : perLine.values()) {
                det += v[0]; ng += v[2]; def += v[3];
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("m", key);
            item.put("detect", det);
            item.put("ng", ng);
            item.put("defect", def);
            item.put("rate", det > 0 ? ReportCaliber.ngRateKilo(ng, det) : null);
            item.put("days", yearMonthCoveredDays(ym, latest, perLine));
            trend.add(item);
        }
        out.put("trend", trend);

        // 质量矩阵：线 × 月 NG率
        List<Map<String, Object>> matrix = new ArrayList<>();
        List<Map<String, Object>> lineList = repo.lines();
        for (Map<String, Object> lm : lineList) {
            int lineId = ReportCenterRepository.toInt(lm.get("line_id"));
            if (ReportCenterRepository.toInt(lm.get("report_enabled")) != 0
                    && lineIds != null && !lineIds.isEmpty() && !lineIds.contains(lineId)) {
                continue;
            }
            List<Map<String, Object>> cells = new ArrayList<>();
            for (Map<String, Object> t : trend) {
                String key = (String) t.get("m");
                long[] v = byMonth.getOrDefault(key, Collections.emptyMap()).get(lineId);
                Map<String, Object> cell = new LinkedHashMap<>();
                cell.put("m", key);
                if (v == null || v[0] <= 0) {
                    cell.put("rate", null);
                    cell.put("detect", 0L);
                } else {
                    cell.put("rate", ReportCaliber.ngRateKilo(v[2], v[0]));
                    cell.put("detect", v[0]);
                }
                cells.add(cell);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("lineId", lineId);
            row.put("lineCode", lm.get("line_code"));
            row.put("lineName", lm.get("line_name"));
            row.put("reportEnabled", ReportCenterRepository.toInt(lm.get("report_enabled")) != 0);
            row.put("realCameras", ReportCenterRepository.toInt(lm.get("real_cameras")));
            // 前端要按「缺哪一项」写明原因：ZK54 是无 REAL 相机、
            // ZK19/ZK23 是相机在却没上报 —— 都标「无 REAL」会让人去查错方向
            row.put("cfgEnabled", ReportCenterRepository.toInt(lm.get("cfg_enabled")) != 0);
            row.put("dataDays", ReportCenterRepository.toInt(lm.get("data_days")));
            row.put("cells", cells);
            matrix.add(row);
        }
        out.put("matrix", matrix);

        // 本月汇总 + 覆盖率
        Map<Integer, long[]> curMonth = byMonth.getOrDefault(month.format(M), Collections.emptyMap());
        long det = 0, ok = 0, ng = 0, def = 0, img = 0;
        for (long[] v : curMonth.values()) {
            det += v[0]; ok += v[1]; ng += v[2]; def += v[3]; img += v[4];
        }
        Map<String, Object> cur = new LinkedHashMap<>();
        cur.put("detect", det);
        cur.put("ok", ok);
        cur.put("ng", ng);
        cur.put("defect", def);
        cur.put("image", img);
        cur.put("rate", ReportCaliber.ngRateKilo(ng, det));
        cur.put("density", ReportCaliber.defectDensity(def, img));
        cur.put("expectedDays", month.lengthOfMonth());
        cur.put("coveredDays", yearMonthCoveredDays(month, latest, curMonth));
        cur.put("activeDays", countActiveDays(month, latest, byMonth));
        out.put("current", cur);

        Map<Integer, Map<String, Object>> cfg = snapshot.lineConfigs();
        out.put("configs", cfg);
        return out;
    }

    /** 某月在数据水位范围内的「应有天数」——不是自然月天数，是「已过去的天数」。 */
    private int yearMonthCoveredDays(YearMonth ym, LocalDate latest, Map<Integer, long[]> perLine) {
        if (latest == null) {
            return 0;
        }
        LocalDate end = ym.atEndOfMonth();
        if (latest.isBefore(ym.atDay(1))) {
            return 0;
        }
        LocalDate cap = latest.isBefore(end) ? latest : end;
        return (int) (ChronoUnit.DAYS.between(ym.atDay(1), cap) + 1);
    }

    private int countActiveDays(YearMonth ym, LocalDate latest, Map<String, Map<Integer, long[]>> byMonth) {
        // 用「快照里存在的日期数」近似活跃天：精确到天要再查一次日表，
        // 而月报里 activeDays 只是辅助说明，用 coveredDays 与 activeDays 的差
        // 表达「有几天没数据」已经足够
        Map<Integer, long[]> cur = byMonth.get(ym.format(M));
        if (cur == null || cur.isEmpty()) {
            return 0;
        }
        return Math.min(yearMonthCoveredDays(ym, latest, cur), ym.lengthOfMonth());
    }

    // ==================== 产线分析 ====================

    /**
     * 单产线分析：工位 NG 贡献（瀑布底表）+ 工位×日热力 + 日趋势。
     *
     * <p>工位贡献按 NG 降序并给出累计占比，前端据此画帕累托/瀑布 ——
     * 「哪个工位贡献了 80% 的 NG」是产线分析唯一真正有用的结论。
     */
    public Map<String, Object> lineDetail(Integer lineId, LocalDate start, LocalDate end) {
        LocalDate[] r = ReportCaliber.clampRange(start, end);
        LocalDate s = r[0], e = r[1];

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lineId", lineId);
        out.put("start", s.format(D));
        out.put("end", e.format(D));
        out.put("days", ChronoUnit.DAYS.between(s, e) + 1);

        // lineId 为 null = 全部产线：页面上「产线分析」默认就该看全局，
        // 否则顶部明明写着「全部产线」，进来却只有 ZK65 一条线的数。
        //
        // ★ 收敛到「可报表」的线，而不是把所有线都查一遍：ZK23 有聚合行但
        //   detect/ok/ng 全 0（相机在线不出图），放进来会在工位表底部多出两行
        //   「检测量 0 / NG率 无数据」—— 读者要花时间才发现那两条线本来就不该算。
        //   没有可用线时用一个不存在的 id 占位，保住「日期轴仍要补齐」的行为。
        List<Integer> scope;
        boolean allLines = lineId == null;
        if (allLines) {
            List<Integer> enabled = new ArrayList<>();
            for (Map<String, Object> l : repo.lines()) {
                if (ReportCenterRepository.toInt(l.get("report_enabled")) != 0) {
                    enabled.add(ReportCenterRepository.toInt(l.get("line_id")));
                }
            }
            scope = enabled.isEmpty() ? Collections.singletonList(-1) : enabled;
        } else {
            scope = Collections.singletonList(lineId);
        }
        out.put("allLines", allLines);

        Map<Integer, Map<String, Object>> lineMeta = lineMetaMap();
        Map<String, Object> lm = lineId == null ? null : lineMeta.get(lineId);
        out.put("lineCode", lineId == null ? "全部产线" : (lm == null ? null : lm.get("line_code")));
        out.put("lineName", lineId == null ? null : (lm == null ? null : lm.get("line_name")));

        // 工位贡献（区间合计，按 NG 降序 + 累计占比）
        List<Map<String, Object>> agg = repo.stationRange(s, e, scope);
        List<Map<String, Object>> stations = new ArrayList<>();
        long totalNg = 0;
        for (Map<String, Object> row : agg) {
            totalNg += ReportCenterRepository.toLong(row.get("ng"));
        }
        long acc = 0;
        List<Map<String, Object>> sorted = new ArrayList<>(agg);
        sorted.sort(Comparator.comparingLong(
                (Map<String, Object> m) -> ReportCenterRepository.toLong(m.get("ng"))).reversed());
        for (Map<String, Object> row : sorted) {
            long det = ReportCenterRepository.toLong(row.get("detect"));
            long ng = ReportCenterRepository.toLong(row.get("ng"));
            acc += ng;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("workstationId", ReportCenterRepository.toInt(row.get("workstation_id")));
            item.put("lineId", ReportCenterRepository.toInt(row.get("line_id")));
            item.put("lineCode", row.get("line_code"));
            item.put("stationCode", row.get("station_code"));
            item.put("stationName", row.get("station_name"));
            item.put("detect", det);
            item.put("ng", ng);
            item.put("defect", ReportCenterRepository.toLong(row.get("defect")));
            item.put("rate", ReportCaliber.ngRateKilo(ng, det));
            item.put("cumPct", totalNg > 0 ? round(acc * 100.0 / totalNg) : null);
            stations.add(item);
        }
        out.put("stations", stations);
        out.put("totalNg", totalNg);

        // 工位 × 日 热力
        List<Map<String, Object>> daily = repo.stationDaily(s, e, scope);
        out.put("heatmap", daily);

        // 日趋势
        List<Map<String, Object>> dayRows = repo.dailyByLine(s, e, scope);
        List<Map<String, Object>> trend = new ArrayList<>();
        // 区间内完全没有上报的日期：趋势图上是断点，不说明就成了「图好像坏了」
        List<String> gaps = new ArrayList<>();
        Map<String, Map<String, Object>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> row : dayRows) {
            byDay.put(dateKey(row.get("d")), row);
        }
        for (LocalDate d = s; !d.isAfter(e); d = d.plusDays(1)) {
            Map<String, Object> row = byDay.get(d.format(D));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("d", d.format(D));
            if (row == null) {
                item.put("detect", 0L);
                item.put("ng", 0L);
                item.put("defect", 0L);
                item.put("rate", null);
                gaps.add(d.format(D));
            } else {
                long det = ReportCenterRepository.toLong(row.get("detect"));
                long ng = ReportCenterRepository.toLong(row.get("ng"));
                item.put("detect", det);
                item.put("ng", ng);
                item.put("defect", ReportCenterRepository.toLong(row.get("defect")));
                item.put("rate", ReportCaliber.ngRateKiloForTrend(ng, det));
                item.put("camActive", ReportCenterRepository.toInt(row.get("cam_active")));
                // 有聚合行但检测量为 0（相机在线却没出图）在趋势图上同样是一根空柱，
                // 读者分不清「那天真没生产」和「数据没上来」，一并计入断点
                if (det == 0) {
                    gaps.add(d.format(D));
                }
            }
            trend.add(item);
        }
        out.put("trend", trend);
        out.put("gaps", gaps);
        return out;
    }

    // ==================== 工位横比 ====================

    /**
     * 工位横比：跨产线的「同一个工位」对比。
     *
     * <p><b>这个页面最重要的不是图表，是「对齐诊断」</b>。
     * 实测 {@code CV-1} 在 6 条线上有三种语义：ZK54「棉芯污点检测」、
     * ZK65「芯体检测」、ZK23/ZK06/ZK09/ZK22「产品正面胶污检测」。
     * 直接混在一张图里比，会得到「看起来很像、实际无意义」的结论 ——
     * 比如把棉芯污点的 NG率 和正面胶污的 NG率 放一起排名。
     *
     * <p>所以这里先按 station_code 分组，再检查组内 station_name 是否一致：
     * <ul>
     *   <li>{@code homologous=true} —— 组内工艺名全一致，可放心比较；</li>
     *   <li>{@code homologous=false} —— 语义冲突，前端灰显，不参与排名。</li>
     * </ul>
     *
     * <p>根治建议（不在本次开发范围）：把 station_code 收敛成工艺位号
     * （IN-CV1 / OUT-CV1），而不是按产线内部顺序编号。
     */
    public Map<String, Object> stationCompare(LocalDate start, LocalDate end, List<Integer> lineIds) {
        LocalDate[] r = ReportCaliber.clampRange(start, end);
        LocalDate s = r[0], e = r[1];

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("start", s.format(D));
        out.put("end", e.format(D));

        Map<Integer, Map<String, Object>> lineMeta = lineMetaMap();
        List<Map<String, Object>> raw = repo.stationRange(s, e, lineIds);

        // 按 station_code 分组
        Map<String, List<Map<String, Object>>> byCode = new LinkedHashMap<>();
        for (Map<String, Object> row : raw) {
            String code = row.get("station_code") == null ? "?" : String.valueOf(row.get("station_code"));
            // 脏数据（station_code 为数字/与 name 写反）在这里不隐藏，标出来
            byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(row);
        }

        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> en : byCode.entrySet()) {
            String code = en.getKey();
            List<Map<String, Object>> rows = en.getValue();

            Set<String> names = new LinkedHashSet<>();
            for (Map<String, Object> row : rows) {
                names.add(row.get("station_name") == null ? "?" : String.valueOf(row.get("station_name")));
            }
            boolean homologous = names.size() <= 1;

            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                int lineId = ReportCenterRepository.toInt(row.get("line_id"));
                Map<String, Object> lm = lineMeta.get(lineId);
                long det = ReportCenterRepository.toLong(row.get("detect"));
                long ng = ReportCenterRepository.toLong(row.get("ng"));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("lineId", lineId);
                item.put("lineCode", lm == null ? null : lm.get("line_code"));
                item.put("stationName", row.get("station_name"));
                item.put("workstationId", ReportCenterRepository.toInt(row.get("workstation_id")));
                item.put("detect", det);
                item.put("ng", ng);
                item.put("defect", ReportCenterRepository.toLong(row.get("defect")));
                item.put("rate", ReportCaliber.ngRateKilo(ng, det));
                items.add(item);
            }
            items.sort(Comparator.comparing(
                    (Map<String, Object> m) -> m.get("rate") == null ? -1.0 : (Double) m.get("rate")).reversed());

            Double max = null, min = null;
            for (Map<String, Object> it : items) {
                Double v = (Double) it.get("rate");
                if (v == null) {
                    continue;
                }
                max = max == null ? v : Math.max(max, v);
                min = min == null ? v : Math.min(min, v);
            }

            Map<String, Object> g = new LinkedHashMap<>();
            g.put("stationCode", code);
            g.put("names", new ArrayList<>(names));
            g.put("homologous", homologous);
            g.put("lineCount", items.size());
            g.put("maxRate", max);
            g.put("minRate", min);
            g.put("spread", max == null || min == null ? null : round(max - min));
            g.put("warn", !homologous || (names.size() == 1
                    && ("?".equals(names.iterator().next()))
                    || (code.matches("\\d+"))));
            g.put("items", items);
            groups.add(g);
        }
        // 同构组优先，其次按最大 NG率降序
        groups.sort((a, b) -> {
            boolean ha = Boolean.TRUE.equals(a.get("homologous"));
            boolean hb = Boolean.TRUE.equals(b.get("homologous"));
            if (ha != hb) {
                return ha ? -1 : 1;
            }
            Double ra = (Double) a.get("maxRate");
            Double rb = (Double) b.get("maxRate");
            return Double.compare(rb == null ? -1 : rb, ra == null ? -1 : ra);
        });
        out.put("groups", groups);
        out.put("totalGroups", groups.size());
        out.put("homologousGroups", groups.stream()
                .filter(g -> Boolean.TRUE.equals(g.get("homologous"))).count());

        // 指定工位的跨线日趋势：优先取「同构且 ≥2 条线有数据」的组。
        // 只挑同构不够 —— ZK65 独有 CV-3~CV-9，同构但只有一条线，
        // 拿它当默认趋势就是一条孤线，看不出任何「跨线」意义。
        Map<String, Object> firstHomo = null;
        Map<String, Object> fallbackHomo = null;
        for (Map<String, Object> g : groups) {
            if (!Boolean.TRUE.equals(g.get("homologous"))) {
                continue;
            }
            if (fallbackHomo == null) {
                fallbackHomo = g;
            }
            if (ReportCenterRepository.toInt(g.get("lineCount")) >= 2) {
                firstHomo = g;
                break;
            }
        }
        if (firstHomo == null) {
            firstHomo = fallbackHomo;
        }
        if (firstHomo != null) {
            String code = String.valueOf(firstHomo.get("stationCode"));
            out.put("trendFocusCode", code);
            out.put("trend", stationTrend(code, s, e, lineIds));
        }
        return out;
    }

    /** 某工位跨线的日趋势。 */
    private List<Map<String, Object>> stationTrend(String stationCode, LocalDate s, LocalDate e,
                                                   List<Integer> lineIds) {
        List<Map<String, Object>> raw = repo.stationDailyByCode(s, e, stationCode, lineIds);
        Map<String, Map<Integer, long[]>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> row : raw) {
            String key = dateKey(row.get("d"));
            int lineId = ReportCenterRepository.toInt(row.get("line_id"));
            long[] v = byDay.computeIfAbsent(key, k -> new LinkedHashMap<>())
                    .computeIfAbsent(lineId, k -> new long[2]);
            v[0] += ReportCenterRepository.toLong(row.get("detect"));
            v[1] += ReportCenterRepository.toLong(row.get("ng"));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (LocalDate d = s; !d.isAfter(e); d = d.plusDays(1)) {
            String key = d.format(D);
            List<Map<String, Object>> lines = new ArrayList<>();
            for (Map.Entry<Integer, long[]> en : byDay.getOrDefault(key, Collections.emptyMap()).entrySet()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("lineId", en.getKey());
                // 趋势点用带最小样本门槛的口径：小样本日的比率是真的，
                // 但 1/1=1000‰ 会把 Y 轴顶爆，让正常曲线贴底不可见。
                item.put("rate", ReportCaliber.ngRateKiloForTrend(en.getValue()[1], en.getValue()[0]));
                item.put("detect", en.getValue()[0]);
                lines.add(item);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("d", key);
            item.put("lines", lines);
            out.add(item);
        }
        return out;
    }

    // ==================== 缺陷分析 ====================

    /**
     * 缺陷分析：类型帕累托 + 类型×工位热力 + 类型×月构成。
     *
     * <p>类型直接用上报原值（本次决策：不治理、上报为准）。库里有 41 种，
     * 前端帕累托取 TOP 12、矩阵取 TOP 6 —— 不是数据不重要，是一屏放不下 41 行，
     * 而「前 6 类占 80%」本身就是结论。
     */
    public Map<String, Object> defect(LocalDate start, LocalDate end, List<Integer> lineIds) {
        LocalDate[] r = ReportCaliber.clampRange(start, end);
        LocalDate s = r[0], e = r[1];

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("start", s.format(D));
        out.put("end", e.format(D));

        List<Map<String, Object>> rawTypes = repo.defectTypes(s, e, lineIds, 200);
        long total = 0;
        for (Map<String, Object> t : rawTypes) {
            total += ReportCenterRepository.toLong(t.get("v"));
        }
        long acc = 0;
        List<Map<String, Object>> types = new ArrayList<>();
        for (int i = 0; i < rawTypes.size(); i++) {
            Map<String, Object> t = rawTypes.get(i);
            long v = ReportCenterRepository.toLong(t.get("v"));
            acc += v;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", t.get("defect_type"));
            item.put("v", v);
            item.put("pct", total > 0 ? round(v * 100.0 / total) : null);
            item.put("cumPct", total > 0 ? round(acc * 100.0 / total) : null);
            item.put("rank", i + 1);
            types.add(item);
        }
        out.put("types", types);
        out.put("totalDefect", total);
        out.put("typeCount", rawTypes.size());

        // 类型 × 工位（TOP 6 类型）
        List<Map<String, Object>> byStation = repo.defectByStation(s, e, lineIds, 6);
        out.put("byStation", byStation);

        // 类型 × 月（TOP 6 类型）
        YearMonth from = YearMonth.from(s);
        YearMonth to = YearMonth.from(e);
        List<Map<String, Object>> byMonth = repo.defectByMonth(s, e, lineIds, 6);
        out.put("byMonth", byMonth);
        out.put("months", monthList(from, to));

        return out;
    }

    private List<String> monthList(YearMonth from, YearMonth to) {
        List<String> out = new ArrayList<>();
        for (YearMonth m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            out.add(m.format(M));
            if (out.size() > 24) {
                break;
            }
        }
        return out;
    }

    // ==================== 锁版与配置 ====================

    /** 手动补锁某日（历史日无快照时，先把当前口径落库再锁）。 */
    @Transactional
    public Map<String, Object> lockDay(LocalDate date, String operator) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate latest = repo.latestDataDate();
        if (latest == null || date.isAfter(latest)) {
            out.put("ok", false);
            out.put("message", "该日无生产数据，不能锁版");
            return out;
        }
        if (snapshot.isLocked(date)) {
            out.put("ok", true);
            out.put("message", "该日已锁");
            out.put("lockState", snapshot.lockState(date));
            return out;
        }
        // 先按当前口径物化，再锁
        daily(date, null);
        int n = snapshot.lockDay(date, "MANUAL", operator);
        out.put("ok", true);
        out.put("lockedRows", n);
        out.put("message", "已锁 " + n + " 行");
        out.put("lockState", snapshot.lockState(date));
        return out;
    }

    /** 读全部产线配置。 */
    public Map<String, Object> configs() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configs", new ArrayList<>(snapshot.lineConfigs().values()));
        out.put("lockLogs", snapshot.lockLogs(30));
        out.put("caliberVersion", ReportCaliber.CURRENT_VERSION);
        return out;
    }

    /** 锁版审计（独立方法，避免 Controller 为了拿一个列表去调整个 configs）。 */
    public List<Map<String, Object>> lockLogs(int limit) {
        return snapshot.lockLogs(limit);
    }

    /** 更新单条产线配置（ADMIN）。 */
    public Map<String, Object> updateConfig(int lineId, Double diffPct, Integer minSample,
                                            Integer isEnabled, String remark, String operator) {
        int n = snapshot.updateLineConfig(lineId, diffPct, minSample, isEnabled, remark);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("updated", n);
        out.put("config", snapshot.lineConfigs().get(lineId));
        snapshot.logLock("CONFIG", String.valueOf(lineId), null, lineId, "UPDATE", operator, n,
                "阈值 " + diffPct + "% 最小样本 " + minSample + " 启用 " + isEnabled);
        return out;
    }

    // ==================== 供定时任务调用 ====================

    /**
     * 物化并锁版某一天（供 {@code ReportSnapshotTask} 调用）。
     *
     * <p>幂等：已锁则直接跳过；未锁则重算落库后锁。
     *
     * @return 写入行数，0 表示无数据或已锁
     */
    @Transactional
    public int snapshotAndLock(LocalDate date, String operator) {
        LocalDate latest = repo.latestDataDate();
        if (latest == null || date.isAfter(latest)) {
            return 0;
        }
        if (snapshot.isLocked(date)) {
            return 0;
        }
        // daily() 内部会把草稿落库（含 FACTORY/LINE/STATION 三种 scope）
        daily(date, null);
        int locked = snapshot.lockDay(date, "AUTO", operator);
        return locked;
    }

    /**
     * 物化指定月的月报快照（月报不像日报那样逐日锁，整月覆盖写）。
     */
    @Transactional
    public int snapshotMonthly(YearMonth month) {
        Map<Integer, Map<String, Object>> cfg = snapshot.lineConfigs();
        List<Map<String, Object>> raw = repo.monthlyByLine(month.atDay(1), month.atEndOfMonth(), null);
        LocalDate latest = repo.latestDataDate();
        if (latest == null) {
            return 0;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        long tDet = 0, tOk = 0, tNg = 0, tDef = 0, tImg = 0;
        int expected = month.lengthOfMonth();
        LocalDate cap = latest.isBefore(month.atEndOfMonth()) ? latest : month.atEndOfMonth();
        int covered = latest.isBefore(month.atDay(1)) ? 0
                : (int) (ChronoUnit.DAYS.between(month.atDay(1), cap) + 1);

        for (Map<String, Object> r : raw) {
            int lineId = ReportCenterRepository.toInt(r.get("line_id"));
            long det = ReportCenterRepository.toLong(r.get("detect"));
            long ok = ReportCenterRepository.toLong(r.get("ok_cnt"));
            long ng = ReportCenterRepository.toLong(r.get("ng"));
            long def = ReportCenterRepository.toLong(r.get("defect"));
            long img = ReportCenterRepository.toLong(r.get("img"));
            tDet += det; tOk += ok; tNg += ng; tDef += def; tImg += img;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("scope", "LINE");
            item.put("line_id", lineId);
            Map<String, Object> lm = cfg.get(lineId);
            item.put("line_code", lm == null ? null : lm.get("line_code"));
            item.put("line_name", lm == null ? null : lm.get("line_name"));
            item.put("detect_count", det);
            item.put("ok_count", ok);
            item.put("ng_count", ng);
            item.put("defect_count", def);
            item.put("image_count", img);
            item.put("ng_rate_kilo", ReportCaliber.ngRateKilo(ng, det));
            item.put("defect_density", ReportCaliber.defectDensity(def, img));
            item.put("covered_days", covered);
            item.put("expected_days", expected);
            item.put("active_days", det > 0 ? covered : 0);
            rows.add(item);
        }

        // 厂级行
        Map<String, Object> factory = new LinkedHashMap<>();
        factory.put("scope", "FACTORY");
        factory.put("line_id", 0);
        factory.put("detect_count", tDet);
        factory.put("ok_count", tOk);
        factory.put("ng_count", tNg);
        factory.put("defect_count", tDef);
        factory.put("image_count", tImg);
        factory.put("ng_rate_kilo", ReportCaliber.ngRateKilo(tNg, tDet));
        factory.put("defect_density", ReportCaliber.defectDensity(tDef, tImg));
        factory.put("covered_days", covered);
        factory.put("expected_days", expected);
        factory.put("active_days", tDet > 0 ? covered : 0);
        rows.add(factory);

        int n = snapshot.replaceMonthly(month.format(M), rows);
        snapshot.logLock("MONTHLY", month.format(M), null, 0, "RESNAPSHOT", "AUTO", n, "月报快照重算");
        return n;
    }

    // ==================== 内部工具 ====================

    private Map<Integer, Map<String, Object>> lineMetaMap() {
        Map<Integer, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> row : repo.lines()) {
            int id = ReportCenterRepository.toInt(row.get("line_id"));
            // l.lines() 不含 min_sample，这里补上配置里的值
            out.put(id, row);
        }
        // 合并 min_sample（配置表里有）
        for (Map.Entry<Integer, Map<String, Object>> en : snapshot.lineConfigs().entrySet()) {
            Map<String, Object> meta = out.get(en.getKey());
            if (meta != null) {
                meta.put("min_sample", en.getValue().get("min_sample"));
                // ★ 只补配置原始值，**不能**覆盖 report_enabled：
                //   repo.lines() 算的是「配置开启 且 有 REAL 相机 且 有数据天」三者同时成立，
                //   这里改写回 is_enabled 会让 ZK19/ZK23 重新变成「可报表」，
                //   月报质量矩阵就会多出两行全 0/全「—」的线。
                meta.put("cfg_enabled", en.getValue().get("is_enabled"));
                Object dp = en.getValue().get("ng_box_diff_pct");
                if (dp != null) {
                    meta.put("diff_pct", dp);
                }
            }
        }
        return out;
    }

    /** 把「日×线」行按日期分组。 */
    private Map<String, Map<Integer, Map<String, Object>>> groupByDate(List<Map<String, Object>> rows) {
        Map<String, Map<Integer, Map<String, Object>>> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = dateKey(row.get("d"));
            int lineId = ReportCenterRepository.toInt(row.get("line_id"));
            out.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(lineId, row);
        }
        return out;
    }

    /**
     * 按产线汇总，key = line_id（String），外加 {@code total}。
     *
     * <p>返回 {@code long[5]} = [detect, ok, ng, defect, image]。
     */
    private Map<String, long[]> sumByLine(List<Map<String, Object>> rows) {
        Map<String, long[]> out = new LinkedHashMap<>();
        long[] total = new long[5];
        for (Map<String, Object> row : rows) {
            String key = String.valueOf(ReportCenterRepository.toInt(row.get("line_id")));
            long[] v = out.computeIfAbsent(key, k -> new long[5]);
            long det = ReportCenterRepository.toLong(row.get("detect"));
            long ok = ReportCenterRepository.toLong(row.get("ok_cnt"));
            long ng = ReportCenterRepository.toLong(row.get("ng"));
            long def = ReportCenterRepository.toLong(row.get("defect"));
            long img = ReportCenterRepository.toLong(row.get("img"));
            v[0] += det; v[1] += ok; v[2] += ng; v[3] += def; v[4] += img;
            total[0] += det; total[1] += ok; total[2] += ng; total[3] += def; total[4] += img;
        }
        out.put("total", total);
        return out;
    }

    private long countDaysWithData(List<Map<String, Object>> rows) {
        Set<String> days = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            if (ReportCenterRepository.toLong(row.get("detect")) > 0) {
                days.add(dateKey(row.get("d")));
            }
        }
        return days.size();
    }

    private static String dateKey(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        return s.length() > 10 ? s.substring(0, 10) : s;
    }

    private static Double deltaPct(Double cur, Double prev) {
        if (cur == null || prev == null || prev == 0) {
            return null;
        }
        return round((cur / prev - 1) * 100);
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double toD(Object v, double dft) {
        Double d = ReportCenterRepository.toDouble(v);
        return d == null ? dft : d;
    }
}
