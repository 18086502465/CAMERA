package com.wms.analytics.api;

import com.wms.analytics.infra.repository.AnomalyAlertRepository;
import com.wms.analytics.infra.repository.DailyReportRepository;
import com.wms.analytics.infra.task.DailyReportGenerationTask;
import com.wms.shared.common.ResultVO;
import com.wms.shared.common.TtlCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 产线统计日报（2026-11-17 新增，PRD 见 docs/archive/2026-11-17-产线统计日报PRD.md）。
 *
 * <p>端点全部挂 /api/v1/analytics/daily-reports 下，沿用管理端默认鉴权
 * （未在 SecurityConfig 白名单 → 必须登录）；{@code regenerate} 额外要求 ADMIN。
 *
 * <p>三个关键口径（与 PRD 一致，改口径先改文档再改这里）：
 * <ul>
 *   <li><b>dataSource=SNAPSHOT</b>：历史日读快照表；<b>REALTIME</b>：当天实时计算
 *       （当天不入库，每分钟都在变）；</li>
 *   <li><b>无数据 ≠ 0</b>：detectCount=0 的行 {@code defectRateKilo=null}，前端显示
 *       「无数据」；</li>
 *   <li><b>样本下限</b>：detectCount &lt; {@link DailyReportRepository#MIN_RANK_SAMPLE}
 *       时 {@code sampleInsufficient=true}，环比与「最差相机」仅供参考。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/analytics/daily-reports")
public class DailyReportController {

    private static final Logger log = LoggerFactory.getLogger(DailyReportController.class);

    private static final String XLSX_MEDIA_TYPE =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    /** 与 PRD D3 一致：本期不做目标值，列表只给环比不给达成率 */
    private static final Map<String, String> CALIBER = buildCaliber();

    /**
     * ★ 2026-11-21 性能 P0-3：月历 / 当日明细短缓存 30 秒。
     *
     * <p>两端点现场实测各 0.39–0.46s 且无缓存，首屏累计约 0.8s。日报数据日终物化、
     * 今天实时段靠计数差分，30 秒延迟不影响厂长阅读；复用 shared 的 TtlCache，
     * 离线部署不引三方依赖。缓存值是只读响应 Map，仅经 Jackson 序列化。
     */
    private static final long DAILY_CACHE_TTL_MS = 30 * 1000L;
    private static final int DAILY_CACHE_MAX_ENTRIES = 128;
    private final TtlCache<String, ResultVO<Map<String, Object>>> dailyCache =
            new TtlCache<>(DAILY_CACHE_TTL_MS, DAILY_CACHE_MAX_ENTRIES);

    /**
     * breakdown 冷缓存单飞锁（2026-12-08 现场复核）：缓存过期瞬间 10 并发会一起跑
     * 5 条明细 SQL。用 16 把条纹锁按 cacheKey 分流，避免为每种筛选组合留一个锁对象；
     * synchronized 可重入，预热期间嵌套请求不会死锁。
     */
    private static final Object[] BREAKDOWN_LOCKS = new Object[16];
    static {
        for (int i = 0; i < BREAKDOWN_LOCKS.length; i++) BREAKDOWN_LOCKS[i] = new Object();
    }

    private static Object breakdownLock(String cacheKey) {
        return BREAKDOWN_LOCKS[(cacheKey.hashCode() & Integer.MAX_VALUE) % BREAKDOWN_LOCKS.length];
    }

    private final DailyReportRepository dailyReportRepository;
    private final DailyReportGenerationTask generationTask;
    private final AnomalyAlertRepository anomalyAlertRepository;

    /**
     * 兼容旧测试的 2 参构造：无告警仓储时「异常全景」降级为空（不影响日报主指标）。
     * 生产由 Spring 注入 3 参构造。
     *
     * <p>★ 2026-11-21 发版事故：两个构造都不带 @Autowired 时，Spring 找不到唯一注入构造
     * → 退回无参构造 → 启动即崩「No default constructor found」。
     * MockMvc 单测手动 new controller 绕过容器，测不出这个 —— 必须显式标 @Autowired。
     */
    public DailyReportController(DailyReportRepository dailyReportRepository,
                                 DailyReportGenerationTask generationTask) {
        this(dailyReportRepository, generationTask, null);
    }

    @Autowired
    public DailyReportController(DailyReportRepository dailyReportRepository,
                                 DailyReportGenerationTask generationTask,
                                 AnomalyAlertRepository anomalyAlertRepository) {
        this.dailyReportRepository = dailyReportRepository;
        this.generationTask = generationTask;
        this.anomalyAlertRepository = anomalyAlertRepository;
    }

    private static Map<String, String> buildCaliber() {
        Map<String, String> caliber = new LinkedHashMap<>();
        caliber.put("rateFormula", "缺陷率(‰) = NG计数日增 / 检测总数日增 × 1000（计数口径，主口径）");
        caliber.put("rateDenominator", "检测总数日增（心跳累计计数差分）");
        caliber.put("counterNote", "图片通道只上报缺陷图，图片口径恒为 1000‰ 无区分度（2026-11-17 实测）；"
                + "计数口径自第二份快照起可用，计数器被重置的当天显示「待积累」");
        caliber.put("cameraType", "REAL（TEST 与未登记相机不进日报）");
        caliber.put("rankMinSample", String.valueOf(DailyReportRepository.MIN_RANK_SAMPLE));
        caliber.put("heartbeatPassNote", "直通率 = 心跳 OK 计数日增 / 检测计数日增（设备 correctCount 差分，"
                + "语义为「识别正确」而非「终检良品」，现场校准前仅供参考，不等同良率）");
        // ★ 2026-11-21 评审 G19：口径术语保留（准确性优先），另加「白话版」给厂长秒懂。
        caliber.put("ratePlain", "白话：每 1000 张被检图片里，大约有多少张被判出问题。数字越小越好。");
        caliber.put("passPlain", "白话：设备自己判「看对了」的比例。它不等于最终检验的良品率，"
                + "现场校准前只能看趋势，不能当交付良率对外报。");
        caliber.put("counterPlain", "白话：有些天数字显示「待积累」，是因为计数刚重置或当天还没攒够两天的账，"
                + "不是那天没干活。");
        return caliber;
    }

    // ==================== 列表（每天一行，厂级汇总） ====================

    /**
     * 日报列表。默认近 30 天（含今天）；今天没有快照就实时算一行补在最后
     * （响应行带 {@code dataSource=REALTIME}，其余为 SNAPSHOT）。
     */
    @GetMapping
    public ResultVO<Map<String, Object>> list(@RequestParam(required = false) String startDate,
                                              @RequestParam(required = false) String endDate,
                                              @RequestParam(required = false) Integer lineId,
                                              @RequestParam(required = false) String lineIds) {
        LocalDate end = parseDate(endDate, LocalDate.now());
        LocalDate start = parseDate(startDate, end.minusDays(29));
        // ★ 2026-11-20 复测：原来返回 `ResultVO.fail(...)` → **HTTP 200 + body.code=500**
        //   （HTTP 说成功、业务码说失败，自相矛盾），而下面的 export 端点对同一事实返回 400
        //   —— **同一语义的两个端点两种结论**，第三方接入无法统一处理。
        //   现在统一为 HTTP 400 + 可读消息（项目既有约定：参数错误用 400）。
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("开始日期不能晚于结束日期");
        }
        // scope 为空 = 全厂（只回厂级行，保持 PRD D1「每天一行」口径）；多条 = 合并成一行
        List<Integer> scope = parseScopeLines(lineIds, lineId);
        // ★ 2026-12-10 性能 P0-A：日报列表 30s 短缓存（与月历共用 dailyCache，键前缀区分）。
        //   现场实测近 30 天列表稳定 3.2–3.4s：每行 decorate 都要查前一天快照（N+1），
        //   今天还需 computeDay 跑 6 条 SQL。日报数据日终物化，30 秒延迟对厂长阅读无影响。
        String listCacheKey = "list|" + start + "|" + end + "|" + scopeKey(scope);
        ResultVO<Map<String, Object>> cachedList = dailyCache.get(listCacheKey);
        if (cachedList != null) {
            return cachedList;
        }
        LocalDate today = LocalDate.now();
        // 快照只可能有历史日；区间与今天的交集部分实时算
        LocalDate snapshotEnd = end.isBefore(today) ? end : today.minusDays(1);

        List<Map<String, Object>> rows = new ArrayList<>();
        if (!snapshotEnd.isBefore(start)) {
            // 快照行在这里统一 decorate（环比/样本标记/dataSource）；实时行在下面单独 decorate，
            // 不能最后统一 forEach —— 会把实时行的 REALTIME 覆盖成 SNAPSHOT
            // ★ 2026-11-19 评审 P0-1 仍然成立：**每天只回一行**（scope 内多产线合并成一行），
            //   绝不把厂级行与产线行一起返回 —— 下游 SUM 会翻倍。
            Map<LocalDate, List<Map<String, Object>>> grouped = new java.util.TreeMap<>();
            for (Map<String, Object> row : listRows(start, snapshotEnd, scope, true)) {
                LocalDate d = toLocalDate(row.get("reportDate"));
                if (d == null) {
                    // 现场事故（2026-11-17）：快照行缺 reportDate 时不能**丢行**，
                    // 也不能当作今天 —— 只补 dataSource，让调用方看到「有行但日期缺失」。
                    decorate(row, null, "SNAPSHOT", scope);
                    rows.add(row);
                    continue;
                }
                grouped.computeIfAbsent(d, k -> new ArrayList<>()).add(row);
            }
            grouped.forEach((d, rs) -> {
                Map<String, Object> merged = mergeScopeRows(rowsInScope(rs, scope), scope);
                if (merged != null) {
                    decorate(merged, d, "SNAPSHOT", scope);
                    rows.add(merged);
                }
            });
        }
        if (!end.isBefore(today)) {
            // 今天（或区间下界落在今天）实时算；只取需要的那天
            LocalDate liveFrom = start.isAfter(today) ? start : today;
            // ★ 2026-11-20 复测 D-8：原来实时段会一直算到 **end**，
            //   于是「查 11-01~11-30」时把 **11-21~11-30 这 10 个未来日**
            //   也算成「实时行」（detectCount=0、dataSource=REALTIME）返回。
            //   后果：① 列表多出 10 行全 0 的未来数据（用户以为那些天"检测了 0 张"）；
            //        ② **列表行数（30）≠ 导出行数（20）** → 两个端点再次分裂。
            //   现在实时段**只到今天为止**（未来日不返回行），
            //   未来日改由 missingSnapshotDates 之外的信息表达（本就无数据）。
            for (LocalDate d = liveFrom; !d.isAfter(today); d = d.plusDays(1)) {
                Map<String, Object> merged = mergeScopeRows(
                        rowsInScope(dailyReportRepository.computeDay(d, true), scope), scope);
                if (merged != null) {
                    decorate(merged, d, "REALTIME", scope);
                    rows.add(merged);
                }
            }
        }
        rows.sort((a, b) -> toLocalDate(b.get("reportDate")).compareTo(toLocalDate(a.get("reportDate"))));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("rows", rows);
        data.put("caliber", CALIBER);
        // ★ 2026-11-20 复测 D-5：原来无快照日**静默返回 0 行**，
        //   响应顶层只有 {caliber, rows} —— 调用方**无法区分**：
        //     「这一天没有数据」 vs 「这一天没生成快照」 vs 「区间超出快照范围」
        //   三种语义完全不同的状态，返回完全一样。
        //   现在把缺失日期如实列出来（不伪造 0 行数据）。
        List<String> missingDates = findMissingSnapshotDates(start, end, today, rows);
        data.put("missingSnapshotDates", missingDates);
        data.put("missingSnapshotMessage", missingDates.isEmpty() ? null
                : ("以下日期尚无日报快照（服务上线前或生成失败），未出现在 rows 中："
                        + String.join("、", missingDates)
                        + "。可用管理员「补算」生成。"));
        ResultVO<Map<String, Object>> result = ResultVO.success(data);
        // ★ 2026-12-10 P0-A：写缓存（只读响应 Map，仅经 Jackson 序列化，符合 TtlCache 的只读约定）
        dailyCache.put(listCacheKey, result);
        return result;
    }

    /**
     * 找出区间内**没有快照**的日期（排除今天 —— 今天本来就是实时算的）。
     *
     * <p>★ 2026-11-20 复测 D-5：让调用方能区分「无数据」与「无快照」。
     */
    private List<String> findMissingSnapshotDates(LocalDate start, LocalDate end, LocalDate today,
                                                  List<Map<String, Object>> rows) {
        java.util.Set<String> present = new java.util.HashSet<>();
        for (Map<String, Object> r : rows) {
            LocalDate d = toLocalDate(r.get("reportDate"));
            if (d != null) present.add(d.toString());
        }
        List<String> missing = new ArrayList<>();
        // 上限 400 天，防止有人传超大区间把内存撑爆
        LocalDate cursor = start;
        int guard = 0;
        while (!cursor.isAfter(end) && guard++ < 400) {
            if (cursor.isBefore(today) && !present.contains(cursor.toString())) {
                missing.add(cursor.toString());
            }
            cursor = cursor.plusDays(1);
        }
        return missing;
    }

    // ==================== 详情（单日：厂级 + 产线分解） ====================

    /** 单日详情：历史日读快照；当天实时算。含 TOP3 缺陷类型（解析自 JSON）与最差相机。 */
    @GetMapping("/{date}")
    public ResultVO<Map<String, Object>> detail(@PathVariable String date) {
        LocalDate day = parseDate(date, null);
        if (day == null) {
            return ResultVO.fail("日期格式应为 yyyy-MM-dd");
        }
        // ★ 2026-11-20 复测 D-8：原来返回 `ResultVO.fail("不能查询未来日期")`
        //   → **HTTP 200 + body.code=500**（HTTP 说成功、业务码说失败，自相矛盾），
        //   而同一语义的其它端点对参数错误返回 400。
        //   现在统一为 HTTP 400 + 可读消息。
        if (day.isAfter(LocalDate.now())) {
            throw new IllegalArgumentException("不能查询未来日期");
        }
        boolean realtime = day.equals(LocalDate.now());
        List<Map<String, Object>> rows;
        String dataSource;
        if (realtime) {
            rows = dailyReportRepository.computeDay(day, true);
            dataSource = "REALTIME";
        } else {
            rows = dailyReportRepository.listRange(day, day, null);
            dataSource = "SNAPSHOT";
        }
        if (rows.isEmpty()) {
            // 无快照（如服务刚上线、历史日没生成过）→ 如实返回，不伪造 0
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reportDate", day.toString());
            data.put("dataSource", "SNAPSHOT");
            data.put("missing", true);
            data.put("missingMessage", day + " 尚无日报快照（服务上线前或生成失败），可用「补算」生成");
            data.put("caliber", CALIBER);
            return ResultVO.success(data);
        }

        Map<String, Object> factory = null;
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            // 与列表同款增强：环比 + 计数口径日增/真缺陷率（快照行与实时行统一走 decorate）
            decorate(row, day, dataSource);
            int lineId = ((Number) row.get("lineId")).intValue();
            Map<String, Object> enriched = new LinkedHashMap<>(row);
            enriched.put("topDefectTypeList", parseTopTypes(row.get("topDefectTypes")));
            enriched.put("sampleInsufficient",
                    ((Number) enriched.getOrDefault("detectCount", 0)).intValue()
                            < DailyReportRepository.MIN_RANK_SAMPLE);
            if (lineId == 0) {
                factory = enriched;
            } else {
                lines.add(enriched);
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reportDate", day.toString());
        data.put("dataSource", dataSource);
        data.put("factory", factory);
        data.put("lines", lines);
        data.put("caliber", CALIBER);
        return ResultVO.success(data);
    }

    // ==================== 多产线 scope（统计日报多选产线） ====================

    /**
     * 一次最多同时对比的产线数。
     *
     * <p>月历格子里要塞「合计 + 各产线」，超过 6 条就挤成一团；而且多选的目的是
     * 「几条线一起看」，不是「全厂清单」，再多多半是误操作 —— 与其画出看不懂的图，
     * 不如直接拒绝并给出可读原因（HTTP 400）。
     */
    private static final int MAX_SCOPE_LINES = 6;

    /**
     * 解析 scope：{@code lineIds=65,19}（新，多选）或 {@code lineId=65}（旧，单选）。
     *
     * <p>返回语义：**空列表 = 全厂**；非空 = 去重后的产线 ID 列表（0 与负数代表「全厂」，
     * 直接从集合里剔除，避免出现「全厂 + 某条线」这种自相矛盾的 scope）。
     */
    private List<Integer> parseScopeLines(String lineIdsCsv, Integer lineId) {
        java.util.LinkedHashSet<Integer> set = new java.util.LinkedHashSet<>();
        if (lineIdsCsv != null && !lineIdsCsv.trim().isEmpty()) {
            for (String part : lineIdsCsv.split(",")) {
                String s = part.trim();
                if (s.isEmpty()) continue;
                try {
                    set.add(Integer.parseInt(s));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("lineIds 应为逗号分隔的产线 ID，收到：" + s);
                }
            }
        } else if (lineId != null) {
            set.add(lineId);
        }
        set.removeIf(id -> id == null || id <= 0);
        if (set.size() > MAX_SCOPE_LINES) {
            throw new IllegalArgumentException("最多同时对比 " + MAX_SCOPE_LINES + " 条产线，当前 "
                    + set.size() + " 条");
        }
        return new ArrayList<>(set);
    }

    /** 缓存键里的 scope 片段：空 = 全厂，否则逗号拼接（有序，避免 65,19 与 19,65 各占一份缓存）。 */
    private String scopeKey(List<Integer> scope) {
        return scope.isEmpty() ? "all" : String.join(",", scope.stream().map(String::valueOf).toArray(String[]::new));
    }

    /**
     * 按 scope 取日报行 —— 单产线与全厂的**唯一入口**。
     *
     * <p>刻意保留「≤1 条走旧 {@link DailyReportRepository#listRange}」的分支：
     * 全厂 / 单产线是现场 99% 的用法，让它们走改造前的同一条 SQL（连
     * {@code lineId=null} 与 {@code lineId=0} 的差别都保持原样），
     * 多选只是**新增**路径 —— 出问题时影响面被限制在多选功能本身。
     *
     * @param plantAsNull 全厂时传 null（返回厂级 + 各产线行，调用方再筛）还是传 0
     *                    （只查厂级行）。两个历史调用点语义不同，不能统一成一种。
     */
    private List<Map<String, Object>> listRows(LocalDate start, LocalDate end,
                                               List<Integer> scope, boolean plantAsNull) {
        if (scope.size() > 1) {
            return dailyReportRepository.listRangeByLines(start, end, scope);
        }
        if (scope.size() == 1) {
            return dailyReportRepository.listRange(start, end, scope.get(0));
        }
        return dailyReportRepository.listRange(start, end, plantAsNull ? null : Integer.valueOf(0));
    }

    /** 只保留 scope 内的行：空 scope → 厂级行（line_id=0）；否则按 ID 命中。 */
    private List<Map<String, Object>> rowsInScope(List<Map<String, Object>> rows, List<Integer> scope) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows == null) return out;
        for (Map<String, Object> r : rows) {
            Object v = r.get("lineId");
            if (!(v instanceof Number)) continue;
            int id = ((Number) v).intValue();
            if (scope.isEmpty() ? id == 0 : scope.contains(id)) out.add(r);
        }
        return out;
    }

    /**
     * 把多产线同一天的行合并成一行（统计日报多选产线的核心口径）。
     *
     * <p>三条硬规则：
     * <ul>
     *   <li><b>数量类直接相加</b>：检测数 / 缺陷数 / 缺陷图片数 / 相机台数 / 温度告警；</li>
     *   <li><b>缺陷率必须加权重算</b>：{@code Σ缺陷 ÷ Σ检测 × 1000}，绝不能对 6 条线的
     *       缺陷率取平均 —— 一条样本极小的产线会把平均值拉飞；</li>
     *   <li><b>跨线无法比较的字段置空</b>：TOP 缺陷类型、最差相机 / 其缺陷率都是
     *       单产线语义，合并后置 null 并在响应里说明，不伪造一个「合计最差相机」。</li>
     * </ul>
     * 计数累计量（insp/ok/ng）也相加 —— 同一时刻各产线计数器是独立的，加总后仍可做
     * 「相邻两天差分」，这正是日历左列比率用的口径。
     */
    private Map<String, Object> mergeScopeRows(List<Map<String, Object>> rows, List<Integer> scope) {
        if (rows == null || rows.isEmpty()) return null;
        if (rows.size() == 1) return rows.get(0);

        long detect = 0, defect = 0, images = 0, camTotal = 0, camOnline = 0, temp = 0;
        long insp = 0, ok = 0, ng = 0;
        long version = 0;
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (Map<String, Object> r : rows) {
            detect += longOrZero(r.get("detectCount"));
            defect += longOrZero(r.get("defectCount"));
            images += longOrZero(r.get("defectImages"));
            camTotal += longOrZero(r.get("cameraTotal"));
            camOnline += longOrZero(r.get("cameraOnline"));
            temp += longOrZero(r.get("tempAlarmCount"));
            insp += longOrZero(r.get("inspTotalCum"));
            ok += longOrZero(r.get("okTotalCum"));
            ng += longOrZero(r.get("ngTotalCum"));
            version = Math.max(version, longOrZero(r.get("snapshotVersion")));
            Object nm = r.get("lineName");
            if (nm != null && !String.valueOf(nm).trim().isEmpty()) names.add(String.valueOf(nm).trim());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lineId", 0);
        m.put("lineName", names.isEmpty() ? (scope.size() + " 条产线合计")
                : (String.join(" + ", names) + " 合计"));
        m.put("merged", true);
        m.put("mergedLineCount", rows.size());
        m.put("detectCount", (int) detect);
        m.put("defectCount", (int) defect);
        m.put("defectImages", (int) images);
        m.put("cameraTotal", (int) camTotal);
        m.put("cameraOnline", (int) camOnline);
        m.put("tempAlarmCount", (int) temp);
        // 图片口径缺陷率：无检测 → null（「无数据 ≠ 0」口径，与仓储层一致）
        m.put("defectRateKilo", detect > 0 ? Math.round(defect * 1000.0 / detect * 100.0) / 100.0 : null);
        m.put("topDefectTypes", null);
        m.put("worstCameraCode", null);
        m.put("worstCameraName", null);
        m.put("worstCameraRate", null);
        m.put("worstCameraImages", null);
        m.put("inspTotalCum", insp);
        m.put("okTotalCum", ok);
        m.put("ngTotalCum", ng);
        m.put("snapshotVersion", version);
        m.put("mergedNote", "多产线合计：数量类相加，缺陷率按 Σ缺陷 ÷ Σ检测 加权；"
                + "TOP 缺陷类型 / 最差相机为单产线语义，合计行不提供");
        return m;
    }

    /** 可读的 scope 名称：全厂 / 单产线原名 / 「A + B 合计」。找不到名字时退回 #ID，绝不显示空白。 */
    private String labelOfScope(List<Integer> scope, List<Map<String, Object>> lines) {
        if (scope.isEmpty()) return "全厂";
        List<String> names = new ArrayList<>();
        for (Integer id : scope) {
            String nm = null;
            for (Map<String, Object> l : lines) {
                Object v = l.get("lineId");
                if (v instanceof Number && ((Number) v).intValue() == id.intValue()) {
                    Object n = l.get("lineName");
                    nm = n == null ? null : String.valueOf(n).trim();
                    break;
                }
            }
            names.add(nm == null || nm.isEmpty() ? ("#" + id) : nm);
        }
        return names.size() == 1 ? names.get(0) : (String.join(" + ", names) + " 合计");
    }

    private static long longOrZero(Object v) {
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    /**
     * 取某天某 scope 的**单行**（多产线时为合并行），供环比 / 计数差分用。
     *
     * <p>必须按 scope 取，而不是按当前行的 lineId 取：合并行的 lineId 固定是 0（厂级标记），
     * 若沿用旧逻辑会去查「全厂前一天」，多选 ZK65+ZK19 时环比就成了和全厂比 —— 静默错。
     */
    private Map<String, Object> loadScopeRow(LocalDate day, List<Integer> scope) {
        List<Map<String, Object>> rows = listRows(day, day, scope, true);
        // 再按 reportDate 兜一层：仓储层已按日期过滤，但多产线合并一旦把
        // 相邻两天混进来，缺陷数会被相加 → 环比算成 -44%（比算不出更糟）。
        List<Map<String, Object>> sameDay = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            LocalDate d = toLocalDate(r.get("reportDate"));
            if (d == null || d.equals(day)) sameDay.add(r);
        }
        return mergeScopeRows(rowsInScope(sameDay, scope), scope);
    }

    // ==================== 月历（产线 → 当月每天一格） ====================

    /**
     * 月历数据：某产线（或全厂）当月每天一格。
     *
     * <p>2026-11-17 交互重构新增。为什么单独一个端点而不是让前端拿 list 自己拼：
     * <ul>
     *   <li>计数口径缺陷率需要**前一天快照做差分**，按月一次取全月（多取一天做基线）
     *       在内存里算完，避免前端对 31 天各发一次详情请求；</li>
     *   <li>月历要能显示「未来日」和「无数据日」两种空态，list 只有有快照的日期，
     *       前端补不出去（不知道是没生成还是没数据）。</li>
     * </ul>
     *
     * @param month  yyyy-MM，缺省当月
     * @param lineId 产线；不传或 0 = 全厂
     */
    @GetMapping("/calendar")
    public ResultVO<Map<String, Object>> calendar(@RequestParam(required = false) String month,
                                                 @RequestParam(required = false) Integer lineId,
                                                 @RequestParam(required = false) String lineIds) {
        LocalDate monthStart = parseMonth(month);
        LocalDate monthEnd = monthStart.withDayOfMonth(monthStart.lengthOfMonth());
        LocalDate today = LocalDate.now();
        // scope 为空 = 全厂；1 条 = 单产线（与改造前完全同路径）；多条 = 合并
        List<Integer> scope = parseScopeLines(lineIds == null ? null : lineIds, lineId);

        // ★ 2026-11-21 P0-3：月历 30s 短缓存。key = 月份 + scope（结果只依赖这两个入参）
        String cacheKey = "calendar|" + monthStart.toString() + "|" + scopeKey(scope);
        ResultVO<Map<String, Object>> cached = dailyCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        // ① 取快照：多取前一天当计数差分基线；多产线时按天合并
        Map<LocalDate, Map<String, Object>> byDate = new java.util.TreeMap<>();
        LocalDate snapEnd = monthEnd.isBefore(today) ? monthEnd : today.minusDays(1);
        if (!snapEnd.isBefore(monthStart)) {
            List<Map<String, Object>> snap = listRows(
                    monthStart.minusDays(1), snapEnd, scope, false);
            Map<LocalDate, List<Map<String, Object>>> grouped = new java.util.TreeMap<>();
            for (Map<String, Object> row : snap) {
                LocalDate d = toLocalDate(row.get("reportDate"));
                if (d != null) grouped.computeIfAbsent(d, k -> new ArrayList<>()).add(row);
            }
            grouped.forEach((d, rs) -> {
                Map<String, Object> merged = mergeScopeRows(rowsInScope(rs, scope), scope);
                if (merged != null) byDate.put(d, merged);
            });
        }

        // ② 计数口径：相邻（且恰好差 1 天）快照的累计值差分。缺日 → 差分不可信，留空
        Map<LocalDate, long[]> cumByDate = new java.util.HashMap<>();
        byDate.forEach((d, row) -> {
            Long insp = longOrNull(row.get("inspTotalCum"));
            Long ng = longOrNull(row.get("ngTotalCum"));
            if (insp != null && ng != null) cumByDate.put(d, new long[]{insp, ng});
        });

        // ③ 今天实时补一行（多产线时把各行合并成一行）
        Map<String, Object> todayRow = null;
        if (!today.isBefore(monthStart) && !today.isAfter(monthEnd)) {
            List<Map<String, Object>> live = rowsInScope(
                    dailyReportRepository.computeDay(today, true), scope);
            todayRow = mergeScopeRows(live, scope);
            if (todayRow != null) todayRow.put("reportDate", today.toString());
        }

        // ④ 组格：全月每一天都出一格（未来日 / 无数据日各有状态，前端不用猜）
        List<Map<String, Object>> days = new ArrayList<>();
        long totalDetect = 0, totalDefect = 0;
        int dataDays = 0, rateDays = 0;
        double rateSum = 0;
        String worstDate = null, bestDate = null;
        long worstDefect = -1, bestDefect = Long.MAX_VALUE;

        for (LocalDate d = monthStart; !d.isAfter(monthEnd); d = d.plusDays(1)) {
            Map<String, Object> cell = new LinkedHashMap<>();
            cell.put("date", d.toString());
            boolean future = d.isAfter(today);
            boolean isToday = d.equals(today);
            Map<String, Object> row = isToday ? todayRow : byDate.get(d);
            if (future) {
                cell.put("isFuture", true);
                cell.put("hasData", false);
                cell.put("isToday", false);
                days.add(cell);
                continue;
            }
            if (row == null) {
                // 历史日没有快照（服务上线前 / 生成失败）→ 与「有行但 0 数据」区分开
                cell.put("isFuture", false);
                cell.put("isToday", isToday);
                cell.put("hasData", false);
                cell.put("missingSnapshot", true);
                days.add(cell);
                continue;
            }
            int detect = ((Number) row.getOrDefault("detectCount", 0)).intValue();
            int defect = ((Number) row.getOrDefault("defectCount", 0)).intValue();
            cell.put("isFuture", false);
            cell.put("isToday", isToday);
            cell.put("hasData", detect > 0);
            cell.put("detectCount", detect);
            cell.put("defectCount", defect);
            cell.put("defectRateKilo", detect > 0 ? row.get("defectRateKilo") : null);
            cell.put("cameraOnline", row.get("cameraOnline"));
            cell.put("cameraTotal", row.get("cameraTotal"));
            cell.put("tempAlarmCount", row.get("tempAlarmCount"));
            cell.put("sampleInsufficient", detect > 0 && detect < DailyReportRepository.MIN_RANK_SAMPLE);
            cell.put("dataSource", isToday ? "REALTIME" : "SNAPSHOT");

            long[] cum = cumByDate.get(d);
            long[] prevCum = cumByDate.get(d.minusDays(1));
            if (cum != null && prevCum != null) {
                long inspDelta = cum[0] - prevCum[0];
                long ngDelta = cum[1] - prevCum[1];
                if (inspDelta > 0 && ngDelta >= 0) {
                    cell.put("inspDelta", inspDelta);
                    cell.put("ngDelta", ngDelta);
                    cell.put("counterRateKilo", Math.round(ngDelta * 100000.0 / inspDelta) / 100.0);
                    rateSum += ngDelta * 1000.0 / inspDelta;
                    rateDays++;
                }
            }
            // 今天还没有「明天的基线」，差分自然不可用 → 上面没写就是 null，不额外解释

            if (detect > 0) {
                dataDays++;
                totalDetect += detect;
                totalDefect += defect;
                // 「最多/最少的一天」只评已完成的历史日：今天还在涨，拿它当「最差」会让
                // 厂长每天早上看到「今天最差」，随时间推移又自我修正 —— 没有决策价值。
                if (!isToday) {
                    if (defect > worstDefect) {
                        worstDefect = defect;
                        worstDate = d.toString();
                    }
                    if (defect < bestDefect) {
                        bestDefect = defect;
                        bestDate = d.toString();
                    }
                }
            }
            days.add(cell);
        }

        // ⑤ 产线胶囊 Tab：全厂在首位，其余只列有 REAL 相机的产线
        List<Map<String, Object>> lines = new ArrayList<>();
        Map<String, Object> plant = new LinkedHashMap<>();
        plant.put("lineId", 0);
        plant.put("lineName", "全厂");
        lines.add(plant);
        lines.addAll(dailyReportRepository.listRealLines());

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("dataDays", dataDays);
        summary.put("rateDays", rateDays);
        summary.put("totalDetect", totalDetect);
        summary.put("totalDefect", totalDefect);
        summary.put("avgCounterRateKilo", rateDays > 0 ? Math.round(rateSum / rateDays * 100.0) / 100.0 : null);
        summary.put("worstDate", worstDate);
        summary.put("worstDefect", worstDefect >= 0 ? worstDefect : null);
        summary.put("bestDate", bestDate);
        summary.put("bestDefect", worstDefect >= 0 ? bestDefect : null);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("month", monthStart.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM")));
        // lineId 保留旧字段（单产线 / 0=全厂）：多选时为 0，真实口径看 lineIds + scopeLabel
        data.put("lineId", scope.isEmpty() ? 0 : (scope.size() == 1 ? scope.get(0) : 0));
        data.put("lineIds", scope);
        data.put("scopeLabel", labelOfScope(scope, lines));
        data.put("lines", lines);
        data.put("days", days);
        data.put("summary", summary);
        data.put("caliber", CALIBER);
        ResultVO<Map<String, Object>> result = ResultVO.success(data);
        dailyCache.put(cacheKey, result);
        return result;
    }

    /**
     * 当前月份月历缓存预热（2026-11-25 现场诊断 O-5）。
     *
     * <p>月历接口 30s TtlCache，但首访必 miss —— 浏览器实测冷查 1,066ms，
     * 而日报页首屏只有 ~2s。这里在启动后 15s 起每 25s 用默认参数
     * （当月 + 全厂，与页面首次进入完全一致）强制重算并覆盖缓存，
     * 用户打开日报页即命中热缓存；月度切换后自动跟到新月份。
     *
     * <p>口径不变：调用的就是正常 calendar 接口，只是由后台定时触发；
     * 异常只 WARN —— 预热是增强，绝不影响主流程。
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 25_000L, initialDelay = 15_000L)
    public void warmUpCurrentMonthCalendar() {
        long begin = System.currentTimeMillis();
        try {
            LocalDate monthStart = LocalDate.now().withDayOfMonth(1);
            String cacheKey = "calendar|" + monthStart + "|all";
            // 必须先失效：否则 30s TTL 未过期时 calendar() 直接返回旧值，预热失去意义
            dailyCache.invalidate(cacheKey);
            calendar(null, null, null);
        } catch (Exception ex) {
            log.warn("当前月月历缓存预热失败（不影响线上服务）：{}", ex.getMessage());
        } finally {
            log.debug("当前月月历缓存预热完成: cost={}ms cacheSize={}",
                    System.currentTimeMillis() - begin, dailyCache.size());
        }
    }

    /**
     * 当天厂级 breakdown 短缓存预热（2026-12-08 性能修复）。
     *
     * <p>浏览器实测日报页首屏最慢接口就是 breakdown：冷调 2.11–2.22s，命中 0.02–0.04s。
     * 它同样只有 30s TTL 且首访必 miss，但此前只有月历有预热。这里沿用同一模式：
     * 启动后 20s 起每 25s 以「今天 + 全厂」（与页面首次进入的默认参数一致）
     * 算完直接覆盖缓存（**不先失效**）；异常只 WARN，预热失败不影响任何接口。
     *
     * <p>★ 只预热厂级（scope=0）：产线维度由用户点选后才查，盲目预热所有产线
     * 会把 5 条明细 SQL × N 条产线压到数据库上，得不偿失。
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 25_000L, initialDelay = 20_000L)
    public void warmUpTodayBreakdown() {
        long begin = System.currentTimeMillis();
        try {
            LocalDate today = LocalDate.now();
            String cacheKey = breakdownCacheKey(today, java.util.Collections.emptyList(), null, null, null, null);
            synchronized (breakdownLock(cacheKey)) {
                computeBreakdown(today, java.util.Collections.emptyList(), null, null, null, null, cacheKey);
            }
        } catch (Exception ex) {
            log.warn("当日 breakdown 缓存预热失败（不影响线上服务）：{}", ex.getMessage());
        } finally {
            log.debug("当日 breakdown 缓存预热完成: cost={}ms cacheSize={}",
                    System.currentTimeMillis() - begin, dailyCache.size());
        }
    }

    /** breakdown 缓存键：与接口筛选参数一一对应，预热与请求必须共用同一构造逻辑 */
    private static String breakdownCacheKey(LocalDate day, List<Integer> scope, Integer workstationId,
                                            Integer cameraId, String defectType, Long shiftId) {
        return "breakdown|" + day + "|" + (scope == null || scope.isEmpty() ? "all"
                : String.join(",", scope.stream().map(String::valueOf).toArray(String[]::new))) + "|"
                + workstationId + "|" + cameraId + "|"
                + (defectType == null ? "" : defectType.trim()) + "|" + shiftId;
    }

    // ==================== 单日维度明细（月历下方的四宫格） ====================

    /**
     * 单日某 scope 的维度明细：缺陷类型 TOP5 / 相机 TOP10 / 24 小时分布 / 异常摘要。
     *
     * <p>汇总指标取快照（历史日）或实时算（今天），明细从图片事实表算 —— 所以历史日
     * 超过 31 天归档期后 {@code detailsAvailable=false}，页面显示「明细已归档」而不是空图。
     */
    @GetMapping("/{date}/breakdown")
    public ResultVO<Map<String, Object>> breakdown(@PathVariable String date,
                                                   @RequestParam(required = false) Integer lineId,
                                                   // 多选产线（统计日报）：逗号分隔，最多 6 条；与 lineId 二选一，lineIds 优先
                                                   @RequestParam(required = false) String lineIds,
                                                   // ★ 2026-11-19 评审 P2-4：这三个筛选参数此前**不存在**，
                                                   //   前端若传了会被 Spring **静默忽略** → 用户以为筛了、实际没筛。
                                                   //   现在显式接收并在响应里如实上报「不生效」，
                                                   //   真正支持需改 DailyReportRepository 的明细 SQL（另行排期）。
                                                   @RequestParam(required = false) Integer workstationId,
                                                   @RequestParam(required = false) Integer cameraId,
                                                   @RequestParam(required = false) String defectType,
                                                   // ★ 2026-11-21 评审 G20：班次筛选（dim_shift 时间窗，与产线统计同口径）
                                                   @RequestParam(required = false) Long shiftId) {
        LocalDate day = parseDate(date, null);
        if (day == null) {
            return ResultVO.fail("日期格式应为 yyyy-MM-dd");
        }
        // ★ D-8：与 detail 端点统一为 HTTP 400（原来 200 + code 500）
        if (day.isAfter(LocalDate.now())) {
            throw new IllegalArgumentException("不能查询未来日期");
        }
        // scope 为空 = 全厂；单条 = 该产线；多条 = 合并汇总
        List<Integer> scope = parseScopeLines(lineIds, lineId);

        // ★ 2026-11-21 P0-3：明细 30s 短缓存。key 含全部影响结果的筛选参数，
        //   避免不同工位/相机/类型/班次共用同一份响应。
        String cacheKey = breakdownCacheKey(day, scope, workstationId, cameraId, defectType, shiftId);
        ResultVO<Map<String, Object>> cached = dailyCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        synchronized (breakdownLock(cacheKey)) {
            // 双重检查：等锁期间可能已被预热线程或其他请求填好
            cached = dailyCache.get(cacheKey);
            if (cached != null) return cached;
            return computeBreakdown(day, scope, workstationId, cameraId, defectType, shiftId, cacheKey);
        }
    }

    /**
     * 真正计算并写入缓存（接口未命中与后台预热共用）。
     *
     * <p>★ 2026-12-08 现场复核：预热绝不能先 invalidate 再重算 ——
     * 那会在 2–3s 的重算窗口里留下空缓存，用户请求跟着冷查，实测出现 3.3–3.4s 尖刺。
     * 这里改为算完直接覆盖：预热期间用户读到的仍是上一份未过期缓存，不会掉进空窗。
     */
    private ResultVO<Map<String, Object>> computeBreakdown(LocalDate day, List<Integer> scope,
                                                            Integer workstationId, Integer cameraId,
                                                            String defectType, Long shiftId, String cacheKey) {
        boolean realtime = day.equals(LocalDate.now());

        // ① 汇总行：历史日优先用快照（图片可能已归档，重算会得到 0），今天实时算
        //    多产线时把 scope 内各行合并成一行（数量相加、缺陷率加权重算）
        Map<String, Object> kpi = null;
        String dataSource;
        if (realtime) {
            kpi = mergeScopeRows(rowsInScope(dailyReportRepository.computeDay(day, true), scope), scope);
            if (kpi != null) decorate(kpi, day, "REALTIME", scope);
            dataSource = "REALTIME";
        } else {
            List<Map<String, Object>> rows = rowsInScope(listRows(day, day, scope, false), scope);
            kpi = mergeScopeRows(rows, scope);
            if (kpi != null) decorate(kpi, day, "SNAPSHOT", scope);
            dataSource = "SNAPSHOT";
        }

        // ★ 2026-11-21 评审 P1-3：工位 / 相机 / 缺陷类型筛选真正落进明细 SQL。
        //   汇总 KPI 仍是 scope 级（不受这三个筛选影响），响应回 detailFilterMessage 说清楚。
        Map<String, Object> details = dailyReportRepository.computeBreakdownDetailsByLines(
                day, scope, workstationId, cameraId == null ? null : cameraId.longValue(), defectType, shiftId);

        Map<String, Object> anomalies = new LinkedHashMap<>();
        int tempAlarm = kpi == null ? 0 : ((Number) kpi.getOrDefault("tempAlarmCount", 0)).intValue();
        anomalies.put("tempAlarmCount", tempAlarm);
        Object idle = details.remove("idleHours");
        anomalies.put("idleHours", idle);
        int online = kpi == null ? 0 : ((Number) kpi.getOrDefault("cameraOnline", 0)).intValue();
        int total = kpi == null ? 0 : ((Number) kpi.getOrDefault("cameraTotal", 0)).intValue();
        // ★ 2026-11-20 复测 D-7：原来 kpi 为 null（无快照日）时 total=0 → offlineCameras=0，
        //   但实测老日期返回的是 **18（全厂相机全离线）** —— 那是把「当日无上报」
        //   当成了「18 台全部离线」，**异常摘要严重失真**：
        //   页面会显示「18 台相机离线」，而真相是「这天没有数据，无法判断在线状态」。
        //   现在：**无快照日不报离线数**（置 null + 说明），有快照但当日无上报时才报
        //   「total 台当日未上报」。
        if (kpi == null) {
            anomalies.put("offlineCameras", null);
            anomalies.put("offlineCamerasMessage", "无快照，无法判断相机在线状态");
        } else {
            // ★ 2026-11-20 复测 D-7：原来这里只给数字（18），页面显示「18 台相机离线」，
            //   但老日期的真相是「这天有快照、但**一台相机都没上报**」
            //   （心跳不在线 ≠ 相机离线，两者不是一回事）。
            //   现在措辞改成「当日未上报」并附说明，避免被误读成设备故障。
            anomalies.put("offlineCameras", Math.max(total - online, 0));
            anomalies.put("offlineCamerasMessage", online < total
                    ? (total - online) + " 台当日未上报（心跳无记录，非设备离线）" : null);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reportDate", day.toString());
        data.put("lineId", scope.isEmpty() ? 0 : (scope.size() == 1 ? scope.get(0) : 0));
        data.put("lineIds", scope);
        data.put("lineName", kpi == null ? null : kpi.get("lineName"));
        data.put("dataSource", dataSource);
        data.put("kpi", kpi);
        data.put("missing", kpi == null);
        data.putAll(details);
        data.put("anomalies", anomalies);
        // ★ 2026-11-21 评审 P0-4：异常全景（五类相机告警按天分布 + 近 7 日趋势）。
        //   只读聚合，失败只记 WARN 并给空数组 —— 日报主指标不受影响。
        Map<String, Object> alertTrend = buildAlertTrend(day, scope);
        data.put("alertTrend", alertTrend);
        // 图片通道没有设备状态上报，「这些小时 0 上传」是最接近「停线/断网」的代理指标，
        // 口径必须写清楚：0 上传 ≠ 停线（可能只是这段时间没排产）。
        data.put("idleNote", "idleHours = 当日 0 上传的小时（当天只统计到当前小时）；"
                + "0 上传可能停线/相机断网，也可能只是没排产，需现场确认");
        data.put("caliber", CALIBER);
        // ★ 2026-11-19 评审 P2-4：如实上报「哪些筛选被忽略了」。
        //   这三个参数此前**根本不存在**（Spring 会静默忽略未知参数），
        //   前端若传了，用户以为筛了、实际明细是全量的 —— 与产线统计模块的
        //   ignoredFilters 机制同一口径（诚实降级，不静默吞）。
        // ★ 2026-11-21 评审 P1-3：这三个筛选已真正生效于「四个明细块」，不再上报 ignored。
        //   但汇总 KPI 仍按 scope 统计（与筛选无关），如实说明口径边界。
        List<String> ignored = new ArrayList<>();
        data.put("ignoredFilters", ignored);
        List<String> applied = new ArrayList<>();
        if (workstationId != null && workstationId > 0) applied.add("工位");
        if (cameraId != null) applied.add("相机");
        if (defectType != null && !defectType.trim().isEmpty()) applied.add("缺陷类型");
        if (shiftId != null) applied.add("班次");
        if (!applied.isEmpty()) {
            data.put("detailFilterActive", true);
            data.put("detailFilterNames", applied);
            data.put("detailFilterMessage", "明细已按" + String.join("、", applied)
                    + "筛选（TOP 排行 / 时段分布 / 全量计数均生效）；顶部汇总 KPI 与月历仍按所选产线整体统计，未随明细筛选变化。");
        }
        ResultVO<Map<String, Object>> result = ResultVO.success(data);
        dailyCache.put(cacheKey, result);
        return result;
    }

    // ==================== 补算（管理员） ====================

    /** 手工补算/重算某天（含今天）。幂等覆盖：重跑 DELETE+INSERT，不产生重复行。 */
    @PostMapping("/{date}/regenerate")
    @PreAuthorize("hasRole('ADMIN')")
    public ResultVO<Map<String, Object>> regenerate(@PathVariable String date) {
        LocalDate day = parseDate(date, null);
        if (day == null) {
            return ResultVO.fail("日期格式应为 yyyy-MM-dd");
        }
        if (day.isAfter(LocalDate.now())) {
            return ResultVO.fail("不能补算未来日期");
        }
        // 补算历史日期不拍计数快照（当前计数≠那个日期的日终计数，拍下来差分必错）；
        // 补算当天可以拍（还没过日界，当前计数就是今天截至此刻的真值）。
        boolean ok = generationTask.generateFor(day, day.equals(LocalDate.now()));
        if (!ok) {
            return ResultVO.fail("补算失败，已落 DAILY_REPORT_FAILED 告警，请查看服务日志");
        }
        // ★ 2026-11-21 P0-3：补算改写了快照，30s 内旧缓存必须失效，否则管理员刚补完仍看到旧数字。
        dailyCache.clear();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("message", "补算完成");
        data.put("reportDate", day.toString());
        data.put("regenerated", true);
        data.put("rows", dailyReportRepository.listRange(day, day, null).size());
        return ResultVO.success(data);
    }

    // ==================== 导出 ====================

    /** 导出区间内日报（厂级 + 产线行一起导，每行标注产线名）。 */
    @GetMapping(value = "/export", produces = XLSX_MEDIA_TYPE)
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String startDate,
                                         @RequestParam(required = false) String endDate,
                                         @RequestParam(required = false) Integer lineId,
                                         @RequestParam(required = false) String lineIds) throws Exception {
        LocalDate end = parseDate(endDate, LocalDate.now());
        LocalDate start = parseDate(startDate, end.minusDays(29));
        // ★ 2026-11-20 复测：原来返回 `ResponseEntity.badRequest().build()` → **空 body**
        //   → 前端 `errorMessage(e)` 走 `e.response?.data?.message` 拿不到（undefined）
        //   → 只能显示「未知错误」，用户完全不知道哪里错了。
        //   现在返回结构化错误体（与其它端点同构：{code,message,data}）。
        // 注：这里**不能**返回 ResponseEntity.badRequest().body(ResultVO.fail(...)) ——
        //   端点返回类型是 ResponseEntity<byte[]>，body 类型被推导成 byte[] → 编译不过。
        //   而且更根本的问题是：前端导出用 responseType:'blob'，
        //   错误响应体也会被当成 blob 吞掉 → 前端拿不到 message。
        //   抛 IllegalArgumentException 走全局 handler → 标准 JSON 错误体（HTTP 400）。
        //   前端 errorMessage 对 blob 错误的兜底见 DailyReportView.vue（本次一并补）。
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("开始日期不能晚于结束日期");
        }
        LocalDate today = LocalDate.now();
        // 与 list() 端点共用同一 scope 解析（空 = 全厂，单条 = 该产线，多条 = 合并一行）
        List<Integer> scope = parseScopeLines(lineIds, lineId);
        LocalDate snapshotEnd = end.isBefore(today) ? end : today.minusDays(1);
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!snapshotEnd.isBefore(start)) {
            // ★ 2026-11-20 复测（**昨天 P0-1 修复引入的回归**）：
            //   昨天把 list() 端点改成「lineId 为 null → 只返回厂级行」，
            //   但**导出端点这一处没同步改** —— listRange 传 lineId=null 时
            //   会返回**全部行**（厂级 + 5 条产线 = 6 行/天）。
            //   结果：同一个区间，**列表 10 行 / 导出 60 行**，
            //   且导出把厂级行与产线行混在一起 → 拿去做 SUM 又会**翻倍**。
            //   也与 PRD RPT-18「7 天区间 → 8 行」的验收口径不符（每天一行 + 表头）。
            //   现在与 list() 端点**完全同口径**：每天一行 —— 全厂取厂级行，
            //   单选取该产线行，多选取所选产线的**合并行**。导出行数 == 列表行数。
            Map<LocalDate, List<Map<String, Object>>> grouped = new java.util.TreeMap<>();
            for (Map<String, Object> row : listRows(start, snapshotEnd, scope, true)) {
                LocalDate d = toLocalDate(row.get("reportDate"));
                if (d == null) {
                    // 现场事故（2026-11-17）：快照行缺 reportDate 时不能**丢行**，
                    // 也不能当作今天 —— 只补 dataSource，让调用方看到「有行但日期缺失」。
                    decorate(row, null, "SNAPSHOT", scope);
                    rows.add(row);
                    continue;
                }
                grouped.computeIfAbsent(d, k -> new ArrayList<>()).add(row);
            }
            grouped.forEach((d, rs) -> {
                Map<String, Object> merged = mergeScopeRows(rowsInScope(rs, scope), scope);
                if (merged != null) rows.add(merged);
            });
        }
        if (!end.isBefore(today)) {
            Map<String, Object> merged = mergeScopeRows(
                    rowsInScope(dailyReportRepository.computeDay(today, true), scope), scope);
            if (merged != null) {
                // ★ 2026-11-19 评审 P0-2：这里原先**漏了 decorate** —— 实时行没有
                //   reportDate 键 → 下面的 rows.sort(compareDateDesc) 取 a.get("reportDate")
                //   得到 null → db.compareTo(null) → **NPE → HTTP 500**。
                //   而「导出本月」这个区间**必然含今天** → **导出按钮 100% 失败**。
                //   修法：与 list() 端点一致 —— 实时行也走 decorate（补 reportDate / dataSource）。
                decorate(merged, today, "REALTIME", scope);
                rows.add(merged);
            }
        }
        rows.sort((a, b) -> compareDateDesc(a, b));

        List<String> headers = Arrays.asList("日期", "产线", "检测总数(日增)", "缺陷数(日增)", "缺陷率‰(计数)",
                "缺陷图片数(通道)", "缺陷框数较前日%", "在线相机", "相机总数", "温度告警", "TOP1缺陷类型", "数据源");
        List<List<Object>> table = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            // scope 必须显式传：多选产线的合并行 lineId 恒为 0，
            // 走 3 参重载会把环比基线退化成「全厂前一天」（静默算错）
            decorate(r, toLocalDate(r.get("reportDate")),
                    "REALTIME".equals(r.get("dataSource")) ? "REALTIME" : "SNAPSHOT", scope);
            table.add(Arrays.asList(
                    String.valueOf(r.get("reportDate")),
                    r.get("lineName") == null ? (Integer.valueOf(0).equals(((Number) r.get("lineId")).intValue()) ? "全厂" : "") : r.get("lineName"),
                    r.get("inspDelta") == null ? "待积累" : r.get("inspDelta"),
                    r.get("ngDelta") == null ? "待积累" : r.get("ngDelta"),
                    r.get("counterRateKilo") == null ? "待积累" : r.get("counterRateKilo"),
                    r.get("detectCount"),
                    dayOverDayPercent(r),   // ★ P1-4：口径已改为「缺陷框数环比」
                    r.get("cameraOnline"),
                    r.get("cameraTotal"),
                    r.get("tempAlarmCount"),
                    firstTopType(r.get("topDefectTypes")),
                    "REALTIME".equals(r.get("dataSource")) ? "实时" : "快照"));
        }
        byte[] bytes = writeWorkbook("产线统计日报", headers, table);
        String filename = "产线统计日报-" + start + "_" + end + ".xlsx";
        HttpHeaders httpHeaders = new HttpHeaders();
        httpHeaders.setContentType(MediaType.parseMediaType(XLSX_MEDIA_TYPE));
        httpHeaders.setContentDisposition(ContentDisposition.attachment()
                .filename(filename, StandardCharsets.UTF_8).build());
        httpHeaders.setContentLength(bytes.length);
        return ResponseEntity.ok().headers(httpHeaders).body(bytes);
    }

    // ==================== 私有 ====================

    /** 给行补展示字段：环比（vs 前一天同 scope）、计数口径日增/真缺陷率、样本不足标记、dataSource */
    private void decorate(Map<String, Object> row, LocalDate day, String dataSource) {
        Object v = row.get("lineId");
        int lineId = v instanceof Number ? ((Number) v).intValue() : 0;
        decorate(row, day, dataSource, lineId > 0
                ? java.util.Collections.singletonList(lineId) : java.util.Collections.emptyList());
    }

    /**
     * 带 scope 的环比装饰：前一天基线取**同一组产线的合并值**。
     *
     * <p>多选产线时不能按单行的 lineId 找基线（合并行 lineId 恒为 0，会退化成和全厂比），
     * 所以调用方显式传 scope。
     */
    private void decorate(Map<String, Object> row, LocalDate day, String dataSource, List<Integer> scope) {
        if (day == null) {
            // 防御：reportDate 缺失时只补 dataSource，不做依赖日期的环比/计数差分
            row.put("dataSource", dataSource);
            return;
        }
        row.put("reportDate", day.toString());
        row.put("dataSource", dataSource);
        int detect = ((Number) row.getOrDefault("detectCount", 0)).intValue();
        row.put("sampleInsufficient", detect < DailyReportRepository.MIN_RANK_SAMPLE);
        // 口径冻结：无数据（detectCount=0）→ 图片口径缺陷率强制 null，绝不显示 0‰。
        // 仓储层已按此口径计算，这里再做一道防线，防止后续改动破坏「无数据 ≠ 0」。
        if (detect == 0) {
            row.put("defectRateKilo", null);
        }
        // 计数口径：真缺陷率 = 心跳累计计数日增差分（2026-11-17 实测图片口径恒 1000‰，
        // 无区分度；计数口径从第二次快照起可用）。差分为负 = 相机计数器被重置 → 视为不可信，置 null。
        try {
            // ★ 2026-12-12 多产线：基线必须按 scope 取（同一组产线上一天合并值），
            //   不能按当前行 lineId 取 —— 合并行 lineId 固定为 0，会退化成「和全厂比」。
            boolean plantRow = scope.isEmpty();
            Map<String, Object> prevRow = loadScopeRow(day.minusDays(1), scope);
            Object prevRate = prevRow == null ? null : prevRow.get("defectRateKilo");
            row.put("prevRateKilo", prevRate);
            // ★ 2026-11-19 评审 P1-4：原来用 **defectRateKilo**（图片口径缺陷率）算环比，
            //   而图片通道「每张图必带 1 个缺陷框」→ 该口径**恒为 1000‰**
            //   → 环比**恒 0.0%**，整列毫无信息量（实测 2026-11-18 与 11-17 都是 0.0%）。
            //   改用**缺陷框数**的环比 → 反映「缺陷量在变多还是变少」，
            //   这正是厂长的关注点（与 LineAnalyticsController.buildPlantOverview 的口径一致）。
            Number curDefect = row.get("defectCount") instanceof Number ? (Number) row.get("defectCount") : null;
            Number prevDefect = (prevRow == null || !(prevRow.get("defectCount") instanceof Number))
                    ? null : (Number) prevRow.get("defectCount");
            row.put("dayOverDayRate",
                    (curDefect != null && prevDefect != null && prevDefect.doubleValue() > 0)
                            ? Math.round((curDefect.doubleValue() - prevDefect.doubleValue())
                                    * 10000.0 / prevDefect.doubleValue()) / 100.0
                            : null);

            Long inspCum = longOrNull(row.get("inspTotalCum"));
            Long ngCum = longOrNull(row.get("ngTotalCum"));
            Long prevInsp = prevRow == null ? null : longOrNull(prevRow.get("inspTotalCum"));
            Long prevNg = prevRow == null ? null : longOrNull(prevRow.get("ngTotalCum"));
            if (inspCum != null && prevInsp != null && ngCum != null && prevNg != null) {
                long inspDelta = inspCum - prevInsp;
                long ngDelta = ngCum - prevNg;
                // ★ 2026-11-20 复测 D-4：实时日（今天）的计数列**恒为 null**，
                //   原因是「今天还没有日终快照」→ 前一天基线只能取快照表的日终值，
                //   与「此刻」的累计值不同基准 → 差分无意义 → 保守置 null。
                //   这个 null 是**设计如此**（PRD RPT-05：首日/基线不可信 → NULL），
                //   但响应里**没有任何说明** → 调用方只能看到 null，
                //   页面显示「待积累」，用户会以为「这天没数据」。
                //   现在如实回传原因，让前端能显示「今日至今，率待日终」。
                if (inspDelta >= 0 && ngDelta >= 0 && inspDelta > 0) {
                    row.put("inspDelta", inspDelta);
                    row.put("ngDelta", ngDelta);
                    row.put("counterRateKilo", Math.round(ngDelta * 100000.0 / inspDelta) / 100.0);
                    row.put("counterPendingReason", null);
                    // ★ 2026-11-21 评审 P1-2：心跳口径「直通率」（ok 计数日增 / 检测日增）。
                    //   ok_total_cum 已在快照里采集（DailyReportRepository 落库），此前**从没被读**。
                    //   口径诚实：这是设备心跳 correctCount 的差分，语义「识别正确」≠「终检良品」，
                    //   现场校准前只作参考，前端必须标注「心跳口径·待现场校准」，绝不叫「良率」。
                    Long okCum = longOrNull(row.get("okTotalCum"));
                    Long prevOk = prevRow == null ? null : longOrNull(prevRow.get("okTotalCum"));
                    if (okCum != null && prevOk != null) {
                        long okDelta = okCum - prevOk;
                        if (okDelta >= 0 && okDelta <= inspDelta) {
                            row.put("okDelta", okDelta);
                            row.put("heartbeatPassRate", Math.round(okDelta * 10000.0 / inspDelta) / 100.0);
                        } else {
                            row.put("okDelta", null);
                            row.put("heartbeatPassRate", null);
                        }
                    } else {
                        row.put("okDelta", null);
                        row.put("heartbeatPassRate", null);
                    }
                } else {
                    putCounterUnavailable(row);
                    row.put("okDelta", null);
                    row.put("heartbeatPassRate", null);
                }
            } else {
                putCounterUnavailable(row);
            }
        } catch (Exception e) {
            log.warn("[产线日报] 补充环比/计数口径失败（不影响主指标）: {}", e.getMessage());
            row.put("prevRateKilo", null);
            row.put("dayOverDayRate", null);
            putCounterUnavailable(row);
        }
    }

    /**
     * 计数口径不可用时的统一处理（三个计数列置 null + 如实说明原因）。
     *
     * <p>★ 2026-11-20 复测 D-4：原来只置 null，**没有任何说明**
     * → 页面显示「待积累」，用户以为「这天没数据」；
     *   而实际是「实时日要等次日 00:05 的日终快照作差分基线」
     *   （PRD RPT-05 的既定语义，属于**设计如此**，只是没说出来）。
     *
     * <p>现在如实回传原因，前端可显示「今日至今，率待日终」这类可读文案。
     */
    private static void putCounterUnavailable(Map<String, Object> row) {
        row.put("inspDelta", null);
        row.put("ngDelta", null);
        row.put("counterRateKilo", null);
        row.put("okDelta", null);
        row.put("heartbeatPassRate", null);
        boolean realtime = "REALTIME".equals(row.get("dataSource"));
        row.put("counterPendingReason", realtime
                ? "实时日：需等次日 00:05 日终快照作为差分基线，今日至今的率待积累"
                : "计数差分不可用（首日无前日基线，或相机计数器被重置）");
    }

    /**
     * 组装近 7 日（含当日）五类相机告警的按天计数，供日报「异常全景」展示趋势。
     *
     * <p>返回 {@code days=yyyy-MM-dd[]}（升序、固定 7 天）+ {@code types=[{type,label,total,daily[]}]}
     * （按 total 降序）。无数据时空数组填 0，前端可直接画趋势。
     * <p>只读查询失败时返回空 days/types + 说明，不影响日报主流程。
     */
    private Map<String, Object> buildAlertTrend(LocalDate day, List<Integer> scope) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> days = new ArrayList<>();
        for (int i = 6; i >= 0; i--) days.add(day.minusDays(i).toString());
        result.put("days", days);
        String[] types = {"CAMERA_FAULT", "COUNT_MISMATCH", "CPU_HIGH", "MEMORY_HIGH", "TEMPERATURE_HIGH"};
        String[] labels = {"相机故障", "计数异常", "CPU 过高", "内存过高", "温度过高"};

        Map<String, Map<String, Integer>> byTypeDay = new java.util.HashMap<>();
        if (anomalyAlertRepository != null) {
            try {
                for (Map<String, Object> row : anomalyAlertRepository.countCameraAlertsByDayByLines(
                        day.minusDays(6), day.plusDays(1), scope.isEmpty() ? null : scope)) {
                    String t = row.get("alertType") == null ? "" : String.valueOf(row.get("alertType"));
                    String d = row.get("day") == null ? "" : String.valueOf(row.get("day"));
                    int cnt = ((Number) row.getOrDefault("cnt", 0)).intValue();
                    byTypeDay.computeIfAbsent(t, k -> new java.util.HashMap<>()).put(d, cnt);
                }
            } catch (Exception e) {
                log.warn("[产线日报] 异常全景聚合失败（不影响主指标）: {}", e.getMessage());
                result.put("note", "异常趋势数据暂不可用");
            }
        } else {
            result.put("note", "异常趋势数据暂不可用");
        }

        List<Map<String, Object>> typeList = new ArrayList<>();
        for (int i = 0; i < types.length; i++) {
            Map<String, Integer> dayCounts = byTypeDay.getOrDefault(types[i], java.util.Collections.emptyMap());
            List<Integer> daily = new ArrayList<>();
            int total = 0;
            for (String d : days) {
                int c = dayCounts.getOrDefault(d, 0);
                daily.add(c);
                total += c;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", types[i]);
            item.put("label", labels[i]);
            item.put("total", total);
            item.put("daily", daily);
            typeList.add(item);
        }
        typeList.sort((a, b) -> Integer.compare((Integer) b.get("total"), (Integer) a.get("total")));
        result.put("types", typeList);
        return result;
    }

    private static List<Map<String, Object>> parseTopTypes(Object json) {
        List<Map<String, Object>> list = new ArrayList<>();
        String s = json == null ? null : String.valueOf(json).trim();
        if (s == null || s.length() < 2) return list;
        try {
            com.fasterxml.jackson.databind.ObjectMapper om =
                    new com.fasterxml.jackson.databind.ObjectMapper();
            List<?> raw = om.readValue(s, List.class);
            for (Object o : raw) {
                if (o instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) o;
                    list.add(m);
                }
            }
        } catch (Exception ignore) {
            // JSON 损坏时退化为空列表，详情页少显示 TOP 类型，不影响主指标
        }
        return list;
    }

    private static String firstTopType(Object json) {
        List<Map<String, Object>> list = parseTopTypes(json);
        if (list.isEmpty()) return "";
        return list.get(0).get("type") + " (" + list.get(0).get("count") + ")";
    }

    private Object dayOverDayPercent(Map<String, Object> row) {
        Object rate = row.get("dayOverDayRate");
        return rate == null ? "" : rate + "%";
    }

    private static int compareDateDesc(Map<String, Object> a, Map<String, Object> b) {
        LocalDate da = toLocalDate(a.get("reportDate"));
        LocalDate db = toLocalDate(b.get("reportDate"));
        // ★ 2026-11-19 评审 P0-2：补 null 防御 —— 缺 reportDate 的行（异常数据）
        //   不应让整个排序抛 NPE。null 视为"最早"，排到末尾。
        if (da == null && db == null) {
            return Integer.compare(((Number) a.get("lineId")).intValue(),
                    ((Number) b.get("lineId")).intValue());
        }
        if (da == null) return 1;
        if (db == null) return -1;
        int byDate = db.compareTo(da);
        if (byDate != 0) return byDate;
        return Integer.compare(((Number) a.get("lineId")).intValue(),
                ((Number) b.get("lineId")).intValue());
    }

    /**
     * 取日期（数据库行里的 reportDate）。
     *
     * <p>★ 2026-11-19 修正越界崩溃：原实现直接 {@code String.valueOf(value).substring(0, 10)}，
     * 当 value 是长度不足 10 的字符串时抛 {@code StringIndexOutOfBoundsException}
     * → 兜底 handler → **HTTP 500**。现改为<b>先判长度</b>，长度不足按无法解析处理（返回 null）。
     */
    private static LocalDate toLocalDate(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Date) return ((java.sql.Date) value).toLocalDate();
        if (value instanceof LocalDate) return (LocalDate) value;
        String text = String.valueOf(value).trim();
        if (text.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(text.substring(0, 10));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * 解析用户传入的日期。
     *
     * <p>★ 2026-11-19 修正（统计模块全面测试发现两个 500）：
     * <ol>
     *   <li><b>越界崩溃</b>：原实现 {@code value.trim().substring(0, 10)} 写在 try 里，
     *       但长度不足 10 时抛的是 {@code StringIndexOutOfBoundsException}
     *       —— <b>不是</b> {@code DateTimeParseException} → catch 不住 → <b>HTTP 500</b>。
     *       例：{@code GET /daily-reports/abc}、{@code ?startDate=2026-1-1}。</li>
     *   <li><b>静默 null → 后续 NPE</b>：长度够但格式非法（如 {@code 2026-13-45}）时
     *       原来被 catch 住并<b>返回 fallback</b>；而 {@code parseDate(date, null)} 的
     *       fallback 就是 null → 后续用 null 当日期用 → <b>NPE → HTTP 500</b>。</li>
     * </ol>
     *
     * <p><b>现在的行为</b>：非法日期<b>抛 IllegalArgumentException</b> → 兜底
     * {@code handleIllegalArgument} → <b>HTTP 400</b> + 可读提示。
     * 这是<b>调用方的参数错误</b>，返回 500 会让用户以为是系统故障、反复重试。
     *
     * <p>参考实现：{@code LineAnalyticsController.parseDate}（1606 行）<b>先判长度</b>，
     * 没有越界问题 —— 本次按同样思路修正，并额外把「格式非法」从静默兜底改为明确报错。
     *
     * <p>注：{@code parseTime} / {@code parseMonth} 的入参（{@code month} 等）长度不足时
     * 已有保护，不受此问题影响。
     */
    private static LocalDate parseDate(String value, LocalDate fallback) {
        if (value == null || value.trim().isEmpty()) return fallback;
        String text = value.trim();
        if (text.length() < 10) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd，收到: " + value);
        }
        try {
            return LocalDate.parse(text.substring(0, 10));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd，收到: " + value);
        }
    }

    /** yyyy-MM → 该月 1 日；格式不对或缺失时返回当月 1 日（月历永远能出图） */
    private static LocalDate parseMonth(String value) {
        LocalDate today = LocalDate.now();
        if (value == null || value.trim().isEmpty()) return today.withDayOfMonth(1);
        String v = value.trim();
        try {
            if (v.length() >= 7) {
                return LocalDate.parse(v.substring(0, 7) + "-01");
            }
        } catch (DateTimeParseException ignore) {
            // 落到当月
        }
        return today.withDayOfMonth(1);
    }

    private static Long longOrNull(Object value) {
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).longValue();
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---- 与 LineAnalyticsController.writeWorkbook 同构（列数少，独立小实现，避免为 3 列差异抽公共类） ----

    private byte[] writeWorkbook(String sheetName, List<String> headers, List<List<Object>> rows) throws Exception {
        try (org.apache.poi.ss.usermodel.Workbook workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            org.apache.poi.ss.usermodel.Sheet sheet = workbook.createSheet(
                    sheetName.length() > 31 ? sheetName.substring(0, 31) : sheetName);
            org.apache.poi.ss.usermodel.Row header = sheet.createRow(0);
            for (int i = 0; i < headers.size(); i++) {
                header.createCell(i).setCellValue(headers.get(i));
            }
            for (int rIdx = 0; rIdx < rows.size(); rIdx++) {
                org.apache.poi.ss.usermodel.Row row = sheet.createRow(rIdx + 1);
                List<Object> values = rows.get(rIdx);
                for (int c = 0; c < values.size(); c++) {
                    org.apache.poi.ss.usermodel.Cell cell = row.createCell(c);
                    Object value = values.get(c);
                    if (value instanceof Number) cell.setCellValue(((Number) value).doubleValue());
                    else cell.setCellValue(value == null ? "" : String.valueOf(value));
                }
            }
            for (int i = 0; i < Math.min(headers.size(), 12); i++) sheet.autoSizeColumn(i);
            workbook.write(out);
            return out.toByteArray();
        }
    }
}
