package com.wms.analytics.report.app;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 报表中心口径基线与共享 SQL 片段（2026-12-12 新增）。
 *
 * <p><b>这个类存在的唯一目的</b>：让「口径」只有一个定义处。旧三张表各算一套口径，
 * 页面之间对不上，根因不是一个 SQL 写错了，而是<b>根本没人知道哪份 SQL 才是口径</b>。
 * 所以这里把口径写成常量与唯一的方法，任何查询都必须引用它们，不允许就地重写。
 *
 * <h3>口径基线（caliber_version = 2，计数口径，2026-12-12 拍板）</h3>
 * <table border="1">
 *   <caption>指标定义</caption>
 *   <tr><th>指标</th><th>算法</th><th>说明</th></tr>
 *   <tr><td>检测量 detect</td><td>Σ detect_count</td>
 *       <td>REAL 相机、排除计数器伪影行。单位「张」= 工位×过件 的检测次数，
 *           不是产线过件数 —— ZK65 九工位各测一遍同一片，Σ 必然是过件数的 9 倍。</td></tr>
 *   <tr><td>NG 张数</td><td>Σ ng_count</td><td>被判 NG 的图片张数</td></tr>
 *   <tr><td>NG率</td><td>Σng ÷ Σdetect × 1000</td>
 *       <td>千分号。加权，<b>绝不</b>对各行 NG率取算术平均</td></tr>
 *   <tr><td>缺陷框数</td><td>Σ defect_count</td><td>一张图可含多个缺陷框</td></tr>
 *   <tr><td>缺陷密度</td><td>Σdefect ÷ Σimage</td><td>框/张</td></tr>
 * </table>
 *
 * <h3>为什么是「计数口径」而不是「图片口径」</h3>
 * <p>旧口径的分母用了 {@code defect_images}（缺陷图片数），分子是 {@code defect_count}
 * （缺陷框数）—— 分子分母几乎同一批数据，算出来的缺陷率常年在 1000‰ 附近，
 * 实库抽查 {@code fact_daily_line_report.defect_rate_kilo} <b>全表恒为 1000.00</b>。
 * 也就是说这个指标从上线起没有任何信息量。计数口径用识别张数作分母，
 * 才真正回答「每千张里有多少张判 NG」。
 *
 * <h3>三条不可妥协的诚实性约束</h3>
 * <ol>
 *   <li><b>无数据 ≠ 0</b>：detect=0 时所有比率返回 {@code null}，前端显示「无数据」。
 *       返回 0‰ 会被误读成「质量极好」，是比缺数更严重的错误。</li>
 *   <li><b>只统计 REAL 相机</b>：TEST 相机是调试/演示用，混进生产报表就是假数。</li>
 *   <li><b>伪影行不计入</b>：相机重启会把计数器清零，产生
 *       {@code detect_count>0 且 ok_count=0 且 ng_count=0} 的行
 *       （ok+ng≠detect，自相矛盾）。这类行的 detect 是计数器残值，不是检测量。</li>
 * </ol>
 */
public final class ReportCaliber {

    private ReportCaliber() {
    }

    /** 当前口径版本。改任何指标定义时必须 +1，历史快照保持原版本号不被覆写。 */
    public static final int CURRENT_VERSION = 2;

    public static final DateTimeFormatter FMT_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    public static final DateTimeFormatter FMT_MONTH = DateTimeFormatter.ofPattern("yyyy-MM");

    /** 单次查询区间上限（天）。与统计对比页一致，防止一条请求扫穿全部历史。 */
    public static final int MAX_RANGE_DAYS = 400;

    /**
     * REAL 相机过滤。
     *
     * <p><b>别名约定</b>：本片段假定 {@code agg_stats_*} 表的别名是 {@code q}，
     * 且 {@code agg_stats_*.camera_id} 存的是<b>数字 camera_id</b>（不是 camera_code）——
     * 这点与 {@code fact_production_30min.camera_id}（存字符串设备编码）不同，
     * 2026-12-12 实测确认：agg 表 camera_id 形如 {@code 24/31/32}，
     * 按 camera_code JOIN 会全部落空，得到「0 行数据」而不报错。
     */
    public static final String REAL_CAMERA_JOIN = realJoin("q");

    /**
     * 同 {@link #REAL_CAMERA_JOIN}，但可指定主表别名。
     *
     * <p>缺陷表用 {@code d} 别名、汇总查询用 {@code q}，硬编码别名会让调用方
     * 被迫改别名去迁就常量 —— 那正是「口径散落各处」的开始。
     */
    public static String realJoin(String alias) {
        return " JOIN dim_camera c ON c.camera_id = " + alias + ".camera_id " +
               "      AND c.camera_type = 'REAL' AND IFNULL(c.is_deleted, 0) = 0 ";
    }

    /** 同 {@link #ARTIFACT_FILTER}，可指定主表别名。 */
    public static String artifactFilter(String alias) {
        return " AND NOT (" + alias + ".detect_count > 0 AND " + alias + ".ok_count = 0 AND " +
               alias + ".ng_count = 0) ";
    }

    /**
     * 计数器伪影过滤（走 {@code q} 别名）。
     *
     * <p>判据是<b>自相矛盾</b>而不是「ok 为 0」：正常情况下 {@code ok+ng=detect} 恒等
     * （实库抽样 5 天逐行验证成立），当 detect&gt;0 而 ok、ng 同时为 0 时，
     * 这一行只能是相机重启后计数器重新开始计的残值。
     *
     * <p>不采用「ok_count=0 就排除」是因为「整天全判 NG」在数学上合法
     * （虽然现场几乎不可能），按 ok=0 排除会误伤真实故障日 —— 那才是最需要被看见的数据。
     */
    public static final String ARTIFACT_FILTER =
            " AND NOT (q.detect_count > 0 AND q.ok_count = 0 AND q.ng_count = 0) ";

    /**
     * 五元组标准列（检测 / 良品 / NG / 缺陷框 / 缺陷图）。
     *
     * <p>所有聚合查询都取这五列，任何一个指标都由它们算出，<b>不额外多查一次库</b>。
     * 这是「同页同时看数量和比率」不牺牲响应时间的前提。
     */
    public static final String AGG_COLUMNS =
            " SUM(q.detect_count) AS detect, " +
            " SUM(q.ok_count)     AS ok_cnt, " +
            " SUM(q.ng_count)     AS ng, " +
            " SUM(q.defect_count) AS defect, " +
            " SUM(q.image_count)  AS img ";

    /**
     * NG率（千分号）。
     *
     * @return detect 为 0 或负数时返回 {@code null}（不是 0），由前端显示「无数据」
     */
    public static Double ngRateKilo(long ng, long detect) {
        if (detect <= 0) {
            return null;
        }
        // 保留 2 位小数（与前端 fmtRate 的默认位数一致）。
        // ★ 不能写成 round(ng*10000.0/detect)/10.0 —— 那只有 1 位小数，
        //   实库 8821/1921653 会被算成 4.6 而不是 4.59，页面与导出对不上。
        return Math.round(ng * 100000.0 / detect) / 100.0;
    }

    /**
     * 用于<b>趋势图折线</b>的最小样本门槛：检测量低于此值的日期不画比率点。
     *
     * <p>为什么要这道门槛：产线刚上线或相机刚恢复时，一天可能只有个位数检测量，
     * 1 台 NG / 1 台检测 = 1000‰。这种点<b>数值是真的</b>，但放进折线里会把
     * Y 轴顶到 1000，导致正常值 40‰ 贴在底边完全看不见 ——
     * 工位横比的跨线趋势实拍就是这样「一条线在 1000 附近闪两下，其余全贴地」。
     *
     * <p>门槛取 100，与产线差异阈值配置的 {@code min_sample} 默认值一致：
     * 同一套"样本不足就不下结论"的口径，不该两处各定一个数。
     * <b>只作用于序列点</b>，不作用于汇总/合计（合计的 detect 本来就大，
     * 而且合计漏掉小样本日会让 KPI 与明细对不上）。
     */
    public static final long MIN_RATE_SAMPLE = 100;

    /** 趋势点专用的比率：样本不足返回 {@code null}，前端据此断开折线（不连线、不计入轴范围）。 */
    public static Double ngRateKiloForTrend(long ng, long detect) {
        if (detect < MIN_RATE_SAMPLE) {
            return null;
        }
        return ngRateKilo(ng, detect);
    }

    /** 缺陷密度（框/张），image 为 0 时返回 null。 */
    public static Double defectDensity(long defect, long image) {
        if (image <= 0) {
            return null;
        }
        return Math.round(defect * 10000.0 / image) / 10000.0;
    }

    /**
     * 两数相对差异(%)。
     *
     * <p>分母取两者均值而不是其中一个 —— 差异的判定应该对称：
     * 10 与 12 的差异，和 12 与 10 的差异，必须得到同一个数。
     * 若以其中一个为分母（如 |10-12|/10=20% 而 |12-10|/12=16.7%），
     * 同一条产线换个展示方向就会一个告警一个不告警。
     *
     * @return 两端都为 0 时返回 0；仅一端为 0 时按 100% 处理（另一端确实存在）
     */
    public static Double relativeDiffPct(long a, long b) {
        if (a == 0 && b == 0) {
            return 0.0;
        }
        if (a == 0 || b == 0) {
            return 100.0;
        }
        double mean = (a + (double) b) / 2.0;
        return Math.round(Math.abs(a - b) / mean * 10000.0) / 100.0;
    }

    /**
     * 解析日期，缺失或非法时回退到 {@code fallback}。
     *
     * <p>静默回退而不是抛异常：报表页的日期来自 URL query，用户手改成乱码时
     * 应该看到「默认区间」而不是一个 400 错误页。
     */
    public static LocalDate parseDate(String text, LocalDate fallback) {
        if (text == null || text.trim().isEmpty()) {
            return fallback;
        }
        try {
            return LocalDate.parse(text.trim(), FMT_DATE);
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }

    /**
     * 解析月份（yyyy-MM），非法时回退。
     */
    public static YearMonth parseMonth(String text, YearMonth fallback) {
        if (text == null || text.trim().isEmpty()) {
            return fallback;
        }
        try {
            return YearMonth.parse(text.trim(), FMT_MONTH);
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }

    /**
     * 把区间收敛到合法范围：起止倒置则交换，跨度超限则截断到尾部。
     *
     * <p>「截断到尾部」而不是「截断到头部」：用户既然指定了 end，说明关心的是
     * 靠近 end 的近期数据，砍掉远处比砍掉近处更符合预期。
     */
    public static LocalDate[] clampRange(LocalDate start, LocalDate end) {
        LocalDate s = start, e = end;
        if (s == null) {
            s = (e == null ? LocalDate.now() : e).minusDays(29);
        }
        if (e == null) {
            e = LocalDate.now();
        }
        if (s.isAfter(e)) {
            LocalDate t = s;
            s = e;
            e = t;
        }
        if (java.time.temporal.ChronoUnit.DAYS.between(s, e) > MAX_RANGE_DAYS - 1L) {
            s = e.minusDays(MAX_RANGE_DAYS - 1L);
        }
        return new LocalDate[]{s, e};
    }

    /** 当月应有天数（自然月，含 2 月闰年）。 */
    public static int daysOfMonth(YearMonth month) {
        return month.lengthOfMonth();
    }
}
