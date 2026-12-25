package com.wms.analytics.infra.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 统计对比预聚合仓储（2026-12-11 新增）。
 *
 * <p><b>为什么不用现有 {@code agg_quality_day} / {@code agg_defect_type_day}</b>：
 * 那两张表 0 行，根因是数据源 {@code agg_quality_30m} 无人写入（现场设备走
 * {@code defect-images/upload} 通道）。且它们的 {@code defect_type_id} 依赖
 * {@code dim_defect_type}，而现场 {@code defect_image_box.defect_type} 是自由文本
 * （54 种），与维表 15 条标准码 <b>100% 映射不上</b>（实测 351,262 行全部 unmatched）。
 * 因此新建 {@code agg_stats_*} 八张表，缺陷类型用<b>文本</b>作维度键。
 *
 * <p><b>数据源</b>（现场唯一在用通道）：
 * <ul>
 *   <li>检测总数 / OK / NG ← {@code fact_camera_heartbeat} 累计计数<b>相邻差分</b></li>
 *   <li>缺陷框数 / 图片数 ← {@code defect_image_file} + {@code defect_image_box}</li>
 *   <li>维度 ← {@code dim_camera}（factory/line/workstation）+ {@code dim_shift}</li>
 * </ul>
 *
 * <p><b>口径纪律</b>：
 * <ol>
 *   <li>只存<b>最细粒度</b>（相机 × 班次），上级一律 GROUP BY 上卷 ——
 *       不存厂级汇总行，避免 {@code fact_daily_line_report}「厂级行 + 产线行并存
 *       直接 SUM 翻倍」的既有坑。</li>
 *   <li>计数器回绕（相机重置）导致差分为负 → <b>该条丢弃</b>，绝不写负数。</li>
 *   <li>全部「先 DELETE 区间再 INSERT」，重复执行结果一致（幂等可重跑）。</li>
 * </ol>
 */
@Repository
public class StatsRollupRepository {

    /**
     * 归档月表白名单。
     *
     * <p>形态固定为 {@code defect_image_(file|box)_hist_YYYYMM}，与
     * {@code DefectImageArchiveRepository} 的白名单完全一致 —— 两处各自校验，
     * 不跨域引用（ArchUnit 铁律①：analytics 不得依赖 defect 的 infra）。
     */
    private static final Pattern SAFE_ARCHIVE_TABLE =
            Pattern.compile("^defect_image_(file|box)_hist_\\d{6}$");

    private final JdbcTemplate jdbcTemplate;

    public StatsRollupRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== 表存在性 ====================

    /** 判断表是否真实存在（查 INFORMATION_SCHEMA，不执行 DDL） */
    public boolean tableExists(String tableName) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                    Integer.class, tableName);
            return count != null && count > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 九张聚合表是否齐备（缺任何一张都拒绝跑聚合，避免半截数据）。
     *
     * <p>含 {@code agg_heartbeat_hour}（17 号脚本）—— 它与八张 {@code agg_stats_*}
     * 由<b>同一个 02:45 任务</b>产出，缺表会让整轮聚合失败并告警，
     * 比「心跳小时表悄悄不更新」安全得多。
     */
    public boolean allRollupTablesReady() {
        for (String t : new String[]{
                "agg_stats_quality_30m", "agg_stats_quality_day",
                "agg_stats_quality_week", "agg_stats_quality_month",
                "agg_stats_defect_30m", "agg_stats_defect_day",
                "agg_stats_defect_week", "agg_stats_defect_month",
                "agg_heartbeat_hour"}) {
            if (!tableExists(t)) {
                return false;
            }
        }
        return true;
    }

    // ==================== 30 分钟层（时 / 班粒度数据源） ====================

    /**
     * 重建质量 30 分钟聚合。
     *
     * <p><b>差分口径</b>：心跳的 {@code recognize_count} 等是<b>累计值</b>，
     * 用 {@code LAG(...)} 取上一条，两者相减得本条增量，再按增量所属时间归桶。
     * 这样桶首增量不会丢（若用「桶内 MAX-MIN」会漏掉跨桶边界的那一段）。
     *
     * <p><b>负值处理</b>：相机计数器重置会让差分为负，{@code WHERE delta >= 0}
     * 直接丢弃该条，绝不写负数（沿用日报既有纪律）。
     *
     * <p><b>班次归属</b>：白班 08:00-20:00（cross_day=0）、夜班 20:00-08:00（cross_day=1）。
     * 用「时间减 8 小时后取日期」判定归属日：白班 08-20 减 8 → 00-12（当日），
     * 夜班 20-08 减 8 → 12-24 / 00-00（前一日），两种班次都落在正确的归属日。
     * 30m 层只存绝对 {@code time_bucket} + {@code shift_id}，归属日由查询侧算。
     *
     * <p><b>为什么用 UNION ALL 而不是 LEFT JOIN</b>：现场图片与心跳<b>不是同源</b> ——
     * 相机停心跳但仍在补传图片、或有心跳但该桶无图片，都会发生。用 LEFT JOIN 以心跳为主表
     * 会把「只有图片没有心跳增量」的桶整条丢掉，缺陷数统计就会缺块。UNION ALL 两边各自
     * 补 0 再 GROUP BY 合并，两侧都不丢。
     *
     * <p>★ <b>2026-12-11 评审修正：读窗口向前多读 1 天</b>。原实现把 {@code WHERE report_time}
     * 直接卡在目标区间上，于是<b>区间内每台相机的第一条心跳 {@code LAG} 为 NULL、增量被整条丢弃</b>
     * —— 每台相机每天固定少算一段（区间起点那条心跳的增量）。backfill 按月切分时，
     * 每个月边界都丢一次。改为「读窗口向前多读 1 天算差分，外层再按桶过滤回目标区间」，
     * 边界增量不再丢。实测该修正只增加约 2.4 万行扫描（1 天心跳量），可忽略。
     *
     * <p>★ <b>2026-12-11 评审修正：心跳侧改 LEFT JOIN dim_camera</b>。未建档相机
     * （现场存在，如 DA8119456）的心跳也是真实检测量，INNER JOIN 会整条丢掉；
     * 维度缺失时记 0，身份靠 {@code camera_id} 保留。现场实测当前 100% 匹配，
     * 属防御性改动，对现有结果零影响。
     *
     * @return 写入行数
     */
    public int rebuildQuality30m(LocalDateTime startInclusive, LocalDateTime endExclusive) {
        jdbcTemplate.update("DELETE FROM agg_stats_quality_30m WHERE time_bucket >= ? AND time_bucket < ?",
                Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive));

        // 差分需要「上一条心跳」作基准，读窗口向前多读 1 天；外层按桶过滤回目标区间
        LocalDateTime readFrom = startInclusive.minusDays(1);

        return jdbcTemplate.update(
                "INSERT INTO agg_stats_quality_30m"
                        + " (time_bucket, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  detect_count, ok_count, ng_count, defect_count, image_count)"
                        + " SELECT u.bucket, u.factory_id, u.line_id, u.workstation_id, u.camera_id, u.shift_id,"
                        + "        SUM(u.d_detect), SUM(u.d_ok), SUM(u.d_ng),"
                        + "        SUM(u.defect_count), SUM(u.image_count)"
                        + " FROM ("
                        // ---- 心跳侧：累计计数相邻差分 ----
                        + "   SELECT hb.bucket, IFNULL(c.factory_id, 0) AS factory_id,"
                        + "          IFNULL(c.line_id, 0) AS line_id, IFNULL(c.workstation_id, 0) AS workstation_id,"
                        + "          hb.camera_id, hb.shift_id,"
                        + "          hb.d_detect, hb.d_ok, hb.d_ng, 0 AS defect_count, 0 AS image_count"
                        + "     FROM ("
                        + "       SELECT camera_id, bucket, shift_id, d_detect, d_ok, d_ng FROM ("
                        + "         SELECT h.camera_id,"
                        + "                TIMESTAMP(DATE(h.report_time),"
                        + "                         SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(h.report_time)) / 1800) * 1800)) AS bucket,"
                        + "                CASE WHEN HOUR(h.report_time) >= 8 AND HOUR(h.report_time) < 20 THEN 1 ELSE 2 END AS shift_id,"
                        // ★ 2026-12-25 性能修复：三个 LAG 合并为命名窗口 w，共享一次
                        //   PARTITION/ORDER 排序与窗口缓冲。原三个独立 OVER (...) 会生成
                        //   三层临时表+缓冲窗口，12-23 单日心跳侧冷 IO 实测 23.91s，叠加
                        //   INSERT 即破 JDBC socketTimeout=30000 → 连续两天断链、30m 表停更。
                        //   现场只读实测结果逐值等价，热缓存 0.73s→0.40s / 0.67s→0.31s。
                        + "                h.recognize_count - LAG(h.recognize_count) OVER w AS d_detect,"
                        + "                h.correct_count  - LAG(h.correct_count)  OVER w AS d_ok,"
                        + "                h.abnormal_count - LAG(h.abnormal_count) OVER w AS d_ng"
                        + "           FROM fact_camera_heartbeat h"
                        + "          WHERE h.report_time >= ? AND h.report_time < ?"
                        + "         WINDOW w AS (PARTITION BY h.camera_id ORDER BY h.report_time)"
                        + "       ) d WHERE d.d_detect IS NOT NULL AND d.d_detect >= 0"
                        + "                    AND d.d_ok >= 0 AND d.d_ng >= 0"
                        + "                    AND d.bucket >= ? AND d.bucket < ?"
                        + "     ) hb"
                        + "     LEFT JOIN dim_camera c ON c.camera_id = hb.camera_id"
                        // ---- 图片侧：缺陷框数与图片张数 ----
                        + "   UNION ALL"
                        + "   SELECT img.bucket, c.factory_id, c.line_id, c.workstation_id, c.camera_id, img.shift_id,"
                        + "          0 AS d_detect, 0 AS d_ok, 0 AS d_ng, img.defect_count, img.image_count"
                        + "     FROM ("
                        + "       SELECT f.camera_id AS cam_code,"
                        + "              TIMESTAMP(DATE(f.capture_time),"
                        + "                       SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(f.capture_time)) / 1800) * 1800)) AS bucket,"
                        + "              CASE WHEN HOUR(f.capture_time) >= 8 AND HOUR(f.capture_time) < 20 THEN 1 ELSE 2 END AS shift_id,"
                        + "              SUM(f.defect_count) AS defect_count, COUNT(1) AS image_count"
                        + "         FROM defect_image_file f"
                        + "        WHERE f.capture_time >= ? AND f.capture_time < ?"
                        + "        GROUP BY 1, 2, 3"
                        + "     ) img"
                        + "     JOIN dim_camera c ON c.camera_code = img.cam_code"
                        + " ) u"
                        + " GROUP BY u.bucket, u.factory_id, u.line_id, u.workstation_id, u.camera_id, u.shift_id",
                Timestamp.valueOf(readFrom), Timestamp.valueOf(endExclusive),
                Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive),
                Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive));
    }

    /**
     * 重建缺陷类型 30 分钟聚合。
     *
     * <p>{@code defect_type} 用<b>原始文本</b>作维度键 —— 现场 54 种自由文本与
     * {@code dim_defect_type} 的 15 条标准码 100% 映射不上，强行映射会丢光数据。
     *
     * <p><b>孤儿框</b>：实测有 545 行 box 找不到对应 file（file 已被归档删除）。
     * 这里用 {@code INNER JOIN} 丢弃它们 —— 拿不到相机与时间就无法归桶。
     *
     * @return 写入行数
     */
    public int rebuildDefect30m(LocalDateTime startInclusive, LocalDateTime endExclusive) {
        jdbcTemplate.update("DELETE FROM agg_stats_defect_30m WHERE time_bucket >= ? AND time_bucket < ?",
                Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive));

        return jdbcTemplate.update(
                "INSERT INTO agg_stats_defect_30m"
                        + " (time_bucket, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  defect_type, severity, defect_count)"
                        + " SELECT TIMESTAMP(DATE(f.capture_time),"
                        + "               SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(f.capture_time)) / 1800) * 1800)) AS bucket,"
                        + "        c.factory_id, c.line_id, c.workstation_id, c.camera_id,"
                        + "        CASE WHEN HOUR(f.capture_time) >= 8 AND HOUR(f.capture_time) < 20 THEN 1 ELSE 2 END AS shift_id,"
                        + "        b.defect_type, b.severity, COUNT(1)"
                        + "   FROM defect_image_box b"
                        + "   JOIN defect_image_file f ON f.image_id = b.image_id"
                        + "   JOIN dim_camera c ON c.camera_code = f.camera_id"
                        + "  WHERE f.capture_time >= ? AND f.capture_time < ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6, 7, 8",
                Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive));
    }

    // ==================== 心跳小时层（承接 31 天明细裁剪后的长期历史） ====================

    /**
     * 重建心跳小时聚合（{@code agg_heartbeat_hour}，17 号脚本）。
     *
     * <p><b>为什么必须有这张表</b>：{@code fact_camera_heartbeat} 由守卫按 31 天裁剪，
     * 且心跳<b>没有归档月表</b>（与图片三表不同）—— 明细一旦删掉，31 天前的
     * 「心跳条数 / 状态分布 / 温度 / CPU / 内存」就永久消失、无从回补。
     * 本表把这些指标按整点小时压成一行长期保留（默认 3 年），是明细裁剪后<b>唯一</b>的历史。
     *
     * <p><b>与 {@code agg_stats_quality_30m} 的关系</b>：互补而非重复 ——
     * 本表独有「心跳条数 / 运行·故障·停止·待机分布 / 温度·CPU·内存均值与极值 /
     * 故障信息条数 / 首末心跳时间」；两表共有的 detect/ok/ng 口径完全一致，可交叉对账。
     *
     * <p>★ <b>差分口径与质量表的三处刻意差异</b>（不是不一致，是用途不同）：
     * <ol>
     *   <li><b>不丢行</b>：质量表把「差分为负 / 首条无 LAG」的心跳<b>整条丢弃</b>；
     *       本表<b>保留该行</b>用于心跳条数、状态分布与温度统计，只把它的
     *       detect/ok/ng 贡献记 0。设备离线、计数器重置这些「异常时刻」恰恰是
     *       健康回溯最需要看的，丢行等于把故障现场抹掉。</li>
     *   <li><b>读窗口向前多读 1 天</b>：与质量表 2026-12-11 修正同源 ——
     *       否则区间内每台相机第一条心跳的增量会被 {@code LAG} 为 NULL 而丢弃。</li>
     *   <li><b>LEFT JOIN dim_camera</b>：未建档相机（现场存在）的心跳同样是真实历史，
     *       维度缺失记 0，身份靠 {@code camera_id} + {@code camera_code} 保留。</li>
     * </ol>
     *
     * <p><b>班次</b>：班次边界 08:00 / 20:00 都落在整点上，一个小时桶必然整体落在
     * 某一个班次内，所以 {@code shift_id} 由桶唯一确定，放进唯一键不会拆行。
     *
     * <p><b>产品维度刻意不收</b>：现场实测一台相机一天内会换产品（13 种 product_name），
     * 放进唯一键会把一小时拆成多行，且「这一小时算哪种产品」没有定义。
     *
     * <p>★ <b>{@code camera_code} 用 {@code MAX()} 聚合而不是放进 GROUP BY</b>（2026-12-11 评审）：
     * 唯一键是 {@code (hour_bucket, camera_id)}，而 {@code camera_code} 来自心跳行本身 ——
     * 同一台相机一小时内若上报了不同 code，放进 GROUP BY 会拆成两行、直接撞唯一键、
     * <b>让整轮聚合失败</b>。用 {@code MAX()} 取一个代表值，维度列
     * （factory/line/workstation）来自 {@code dim_camera} 主键关联，天然每相机唯一，
     * 放进 GROUP BY 安全。
     *
     * @return 写入行数
     */
    public int rebuildHeartbeatHour(LocalDateTime startInclusive, LocalDateTime endExclusive) {
        jdbcTemplate.update("DELETE FROM agg_heartbeat_hour WHERE hour_bucket >= ? AND hour_bucket < ?",
                Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive));

        LocalDateTime readFrom = startInclusive.minusDays(1);

        return jdbcTemplate.update(
                "INSERT INTO agg_heartbeat_hour"
                        + " (hour_bucket, camera_id, camera_code, factory_id, line_id, workstation_id, shift_id,"
                        + "  heartbeat_count, run_count, fault_count, stop_count, standby_count, error_count,"
                        + "  detect_count, ok_count, ng_count,"
                        + "  temp_avg, temp_max, temp_min, cpu_avg, cpu_max, mem_avg, mem_max,"
                        + "  first_report_time, last_report_time)"
                        + " SELECT j.bucket, j.camera_id, MAX(j.camera_code),"
                        + "        j.factory_id, j.line_id, j.workstation_id, j.shift_id,"
                        + "        COUNT(1),"
                        + "        SUM(j.camera_status = 1), SUM(j.camera_status = 2),"
                        + "        SUM(j.camera_status = 0), SUM(j.camera_status = 3),"
                        + "        SUM(CASE WHEN j.error_message IS NOT NULL AND j.error_message <> '' THEN 1 ELSE 0 END),"
                        + "        SUM(CASE WHEN j.valid THEN j.d_detect ELSE 0 END),"
                        + "        SUM(CASE WHEN j.valid THEN j.d_ok ELSE 0 END),"
                        + "        SUM(CASE WHEN j.valid THEN j.d_ng ELSE 0 END),"
                        + "        AVG(j.temperature), MAX(j.temperature), MIN(j.temperature),"
                        + "        AVG(j.cpu_usage), MAX(j.cpu_usage),"
                        + "        AVG(j.memory_usage), MAX(j.memory_usage),"
                        + "        MIN(j.report_time), MAX(j.report_time)"
                        + " FROM ("
                        + "   SELECT d.*, IFNULL(c.factory_id, 0) AS factory_id,"
                        + "          IFNULL(c.line_id, 0) AS line_id,"
                        + "          IFNULL(c.workstation_id, 0) AS workstation_id"
                        + "     FROM ("
                        + "       SELECT x.*, (x.d_detect IS NOT NULL AND x.d_detect >= 0"
                        + "                    AND x.d_ok >= 0 AND x.d_ng >= 0) AS valid"
                        + "         FROM ("
                        + "           SELECT h.camera_id, h.camera_code, h.report_time, h.camera_status,"
                        + "                  h.error_message, h.temperature, h.cpu_usage, h.memory_usage,"
                        + "                  TIMESTAMP(DATE(h.report_time),"
                        + "                           SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(h.report_time)) / 3600) * 3600)) AS bucket,"
                        + "                  CASE WHEN HOUR(h.report_time) >= 8 AND HOUR(h.report_time) < 20 THEN 1 ELSE 2 END AS shift_id,"
                        // 与 rebuildQuality30m 同源：三个 LAG 共享命名窗口 w，避免三次排序/缓冲
                        + "                  h.recognize_count - LAG(h.recognize_count) OVER w AS d_detect,"
                        + "                  h.correct_count  - LAG(h.correct_count)  OVER w AS d_ok,"
                        + "                  h.abnormal_count - LAG(h.abnormal_count) OVER w AS d_ng"
                        + "             FROM fact_camera_heartbeat h"
                        + "            WHERE h.report_time >= ? AND h.report_time < ?"
                        + "           WINDOW w AS (PARTITION BY h.camera_id ORDER BY h.report_time)"
                        + "         ) x"
                        + "     ) d"
                        + "     LEFT JOIN dim_camera c ON c.camera_id = d.camera_id"
                        + " ) j"
                        + " WHERE j.bucket >= ? AND j.bucket < ?"
                        + " GROUP BY j.bucket, j.camera_id, j.factory_id, j.line_id,"
                        + "          j.workstation_id, j.shift_id",
                Timestamp.valueOf(readFrom), Timestamp.valueOf(endExclusive),
                Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive));
    }

    /** 心跳小时表水位（最大 hour_bucket），无数据返回 null */
    public LocalDateTime latestHeartbeatHour() {
        try {
            Timestamp latest = jdbcTemplate.queryForObject(
                    "SELECT MAX(hour_bucket) FROM agg_heartbeat_hour", Timestamp.class);
            return latest == null ? null : latest.toLocalDateTime();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 心跳明细最早时间，无数据返回 null。
     *
     * <p>★ <b>不能复用 {@link #earliestDetailTime()}</b>：那个方法取的是
     * 「图片主表 / 心跳 / 归档月表」三者的最小值，而归档月表可能比心跳明细早得多
     * （实测归档月起于 11-03，心跳明细起于 11-21）。心跳小时表补漏若用它当起点，
     * 会从 11-03 开始逐日扫一遍**根本没有心跳的区间**，白跑十几轮。
     */
    public LocalDateTime earliestHeartbeatTime() {
        try {
            Timestamp t = jdbcTemplate.queryForObject(
                    "SELECT MIN(report_time) FROM fact_camera_heartbeat", Timestamp.class);
            return t == null ? null : t.toLocalDateTime();
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 日 / 周 / 月上卷 ====================

    /** 由 30m 层上卷日表 */
    public int rollupQualityDay(LocalDate startDate, LocalDate endDate) {
        jdbcTemplate.update("DELETE FROM agg_stats_quality_day WHERE date_bucket >= ? AND date_bucket <= ?",
                Date.valueOf(startDate), Date.valueOf(endDate));
        return jdbcTemplate.update(
                "INSERT INTO agg_stats_quality_day"
                        + " (date_bucket, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  detect_count, ok_count, ng_count, defect_count, image_count)"
                        + " SELECT DATE(time_bucket), factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "        SUM(detect_count), SUM(ok_count), SUM(ng_count), SUM(defect_count), SUM(image_count)"
                        + "   FROM agg_stats_quality_30m"
                        + "  WHERE time_bucket >= ? AND time_bucket < ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6",
                Timestamp.valueOf(startDate.atStartOfDay()),
                Timestamp.valueOf(endDate.plusDays(1).atStartOfDay()));
    }

    /** 由 30m 层上卷缺陷类型日表 */
    public int rollupDefectDay(LocalDate startDate, LocalDate endDate) {
        jdbcTemplate.update("DELETE FROM agg_stats_defect_day WHERE date_bucket >= ? AND date_bucket <= ?",
                Date.valueOf(startDate), Date.valueOf(endDate));
        return jdbcTemplate.update(
                "INSERT INTO agg_stats_defect_day"
                        + " (date_bucket, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  defect_type, severity, defect_count)"
                        + " SELECT DATE(time_bucket), factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "        defect_type, severity, SUM(defect_count)"
                        + "   FROM agg_stats_defect_30m"
                        + "  WHERE time_bucket >= ? AND time_bucket < ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6, 7, 8",
                Timestamp.valueOf(startDate.atStartOfDay()),
                Timestamp.valueOf(endDate.plusDays(1).atStartOfDay()));
    }

    /**
     * 由日表上卷周表。
     *
     * <p>周口径：<b>ISO 周（周一为第一天）</b>，用 MySQL 的
     * {@code DATE_SUB(date, INTERVAL WEEKDAY(date) DAY)} 算周一，与 Java
     * {@code LocalDate.with(DayOfWeek.MONDAY)} 完全一致 —— 避免「周日算本周」
     * 这种跨国口径差异导致的跨周错位。
     */
    public int rollupQualityWeek(LocalDate startDate, LocalDate endDate) {
        jdbcTemplate.update("DELETE FROM agg_stats_quality_week WHERE week_start >= ? AND week_start <= ?",
                Date.valueOf(mondayOf(startDate)), Date.valueOf(mondayOf(endDate)));
        return jdbcTemplate.update(
                "INSERT INTO agg_stats_quality_week"
                        + " (week_start, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  detect_count, ok_count, ng_count, defect_count, image_count)"
                        + " SELECT DATE_SUB(date_bucket, INTERVAL WEEKDAY(date_bucket) DAY),"
                        + "        factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "        SUM(detect_count), SUM(ok_count), SUM(ng_count), SUM(defect_count), SUM(image_count)"
                        + "   FROM agg_stats_quality_day"
                        + "  WHERE date_bucket >= ? AND date_bucket <= ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6",
                Date.valueOf(startDate), Date.valueOf(endDate));
    }

    /** 由日表上卷缺陷类型周表 */
    public int rollupDefectWeek(LocalDate startDate, LocalDate endDate) {
        jdbcTemplate.update("DELETE FROM agg_stats_defect_week WHERE week_start >= ? AND week_start <= ?",
                Date.valueOf(mondayOf(startDate)), Date.valueOf(mondayOf(endDate)));
        return jdbcTemplate.update(
                "INSERT INTO agg_stats_defect_week"
                        + " (week_start, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  defect_type, severity, defect_count)"
                        + " SELECT DATE_SUB(date_bucket, INTERVAL WEEKDAY(date_bucket) DAY),"
                        + "        factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "        defect_type, severity, SUM(defect_count)"
                        + "   FROM agg_stats_defect_day"
                        + "  WHERE date_bucket >= ? AND date_bucket <= ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6, 7, 8",
                Date.valueOf(startDate), Date.valueOf(endDate));
    }

    /** 由日表上卷月表（季度由月表再上卷，不单独建季表） */
    public int rollupQualityMonth(LocalDate startDate, LocalDate endDate) {
        jdbcTemplate.update("DELETE FROM agg_stats_quality_month WHERE month_start >= ? AND month_start <= ?",
                Date.valueOf(firstOfMonth(startDate)), Date.valueOf(firstOfMonth(endDate)));
        return jdbcTemplate.update(
                "INSERT INTO agg_stats_quality_month"
                        + " (month_start, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  detect_count, ok_count, ng_count, defect_count, image_count)"
                        + " SELECT DATE_FORMAT(date_bucket, '%Y-%m-01'),"
                        + "        factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "        SUM(detect_count), SUM(ok_count), SUM(ng_count), SUM(defect_count), SUM(image_count)"
                        + "   FROM agg_stats_quality_day"
                        + "  WHERE date_bucket >= ? AND date_bucket <= ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6",
                Date.valueOf(startDate), Date.valueOf(endDate));
    }

    /** 由日表上卷缺陷类型月表 */
    public int rollupDefectMonth(LocalDate startDate, LocalDate endDate) {
        jdbcTemplate.update("DELETE FROM agg_stats_defect_month WHERE month_start >= ? AND month_start <= ?",
                Date.valueOf(firstOfMonth(startDate)), Date.valueOf(firstOfMonth(endDate)));
        return jdbcTemplate.update(
                "INSERT INTO agg_stats_defect_month"
                        + " (month_start, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  defect_type, severity, defect_count)"
                        + " SELECT DATE_FORMAT(date_bucket, '%Y-%m-01'),"
                        + "        factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "        defect_type, severity, SUM(defect_count)"
                        + "   FROM agg_stats_defect_day"
                        + "  WHERE date_bucket >= ? AND date_bucket <= ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6, 7, 8",
                Date.valueOf(startDate), Date.valueOf(endDate));
    }

    // ==================== 归档月表（历史回补） ====================

    /**
     * 列出真实存在的归档月表月份（{@code yyyyMM}，升序）。
     *
     * <p>只返回 file 与 box **都存在**的月份 —— 缺陷类型聚合要 JOIN 两者，
     * 缺任何一张都会漏数据，宁可整月跳过。
     *
     * @return 月份列表；无归档表时返回空列表
     */
    public List<String> listArchiveMonths() {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME LIKE 'defect_image_file_hist_%'"
                        + " ORDER BY TABLE_NAME", String.class);
        List<String> months = new ArrayList<>();
        for (String t : tables) {
            if (!SAFE_ARCHIVE_TABLE.matcher(t).matches()) {
                continue;
            }
            String month = t.substring(t.length() - 6);
            if (tableExists("defect_image_box_hist_" + month)) {
                months.add(month);
            }
        }
        return months;
    }

    /** 归档月表名（白名单校验，非法直接抛错） */
    private static String archiveTable(String kind, String month) {
        String table = "defect_image_" + kind + "_hist_" + month;
        if (!SAFE_ARCHIVE_TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("非法归档表名: " + table);
        }
        return table;
    }

    /**
     * 从归档月表回补**质量** 30 分钟聚合。
     *
     * <p>★ <b>口径边界（必须让使用者知道）</b>：{@code fact_camera_heartbeat}
     * <b>没有归档月表</b>，所以归档月只能补 {@code defect_count} 与
     * {@code image_count}，{@code detect_count / ok_count / ng_count} 保持原值不动。
     * 因此历史月份的「检测总数」「NG率」在页面上会是 0 / 无法计算，
     * 只有「缺陷数」「缺陷类型」两个报表有历史数据。
     *
     * <p>★ <b>为什么不能整月 DELETE 再 INSERT</b>：归档月与主表在同一个月内
     * <b>时间上是接续的</b>（实测归档月止于 11-10 02:29，主表起于 11-10 02:35）。
     * 若按自然月整段删除，会把主表已聚合的行一并删掉。这里只按归档表
     * <b>实际覆盖的桶范围</b>处理，且只改 {@code defect_count / image_count}，
     * 绝不覆盖心跳差分出来的 {@code detect/ok/ng}。
     *
     * @param month 归档月份 {@code yyyyMM}
     * @return 写入行数；该月表无数据返回 0
     */
    public int rebuildQuality30mFromArchive(String month) {
        String fileTable = archiveTable("file", month);
        Map<String, Object> range = archiveBucketRange(fileTable);
        if (range == null) {
            return 0;
        }
        Timestamp from = toTimestamp(range.get("from"));
        Timestamp to = toTimestamp(range.get("to"));

        // ① 只清掉本区间内「来自图片侧」的两个字段，保留心跳差分结果
        jdbcTemplate.update(
                "UPDATE agg_stats_quality_30m SET defect_count = 0, image_count = 0"
                        + " WHERE time_bucket >= ? AND time_bucket < ?",
                from, to);

        // ② 合并写入：已存在行只更新图片侧字段，不存在则新增（detect/ok/ng 记 0）
        //    ★ 2026-12-11 现场实测修正：原来写成 `... ) img JOIN dim_camera c ON ... ON DUPLICATE KEY UPDATE`，
        //      两个 ON 相邻，Druid 的 wall 过滤器解析不了，报
        //      "sql injection violation, syntax error: Invalid from clause : defect_count = VALUES(defect_count)"
        //      —— 整月归档回补全废（不是被 SQL 拒绝，是被 wall 拦在执行之前）。
        //      把 JOIN 整体包进一层派生表 z，让 ON DUPLICATE KEY UPDATE 紧跟 `FROM (...) z`，
        //      实测 isValidateMySql 由 false 变 true，语义完全等价。
        return jdbcTemplate.update(
                "INSERT INTO agg_stats_quality_30m"
                        + " (time_bucket, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  detect_count, ok_count, ng_count, defect_count, image_count)"
                        + " SELECT z.bucket, z.factory_id, z.line_id, z.workstation_id, z.camera_id, z.shift_id,"
                        + "        0, 0, 0,"
                        + "        z.defect_count, z.image_count"
                        + " FROM ("
                        + "   SELECT img.bucket, c.factory_id, c.line_id, c.workstation_id, c.camera_id, img.shift_id,"
                        + "          img.defect_count, img.image_count"
                        + "     FROM ("
                        + "       SELECT f.camera_id AS cam_code,"
                        + "              TIMESTAMP(DATE(f.capture_time),"
                        + "                       SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(f.capture_time)) / 1800) * 1800)) AS bucket,"
                        + "              CASE WHEN HOUR(f.capture_time) >= 8 AND HOUR(f.capture_time) < 20 THEN 1 ELSE 2 END AS shift_id,"
                        + "              SUM(f.defect_count) AS defect_count, COUNT(1) AS image_count"
                        + "         FROM " + fileTable + " f"
                        + "        WHERE f.capture_time >= ? AND f.capture_time < ?"
                        + "        GROUP BY 1, 2, 3"
                        + "     ) img"
                        + "     JOIN dim_camera c ON c.camera_code = img.cam_code"
                        + " ) z"
                        + " ON DUPLICATE KEY UPDATE"
                        + "   defect_count = VALUES(defect_count),"
                        + "   image_count  = VALUES(image_count)",
                from, to);
    }

    /**
     * 从归档月表回补**缺陷类型** 30 分钟聚合。
     *
     * <p>box 月表 JOIN file 月表取相机与拍摄时间；实测归档月内 box 与 file
     * 一一对应（4,012 / 4,012，孤儿 0 行）。
     *
     * <p>只按归档表<b>实际覆盖的桶范围</b>删除重建，不按自然月整段删 ——
     * 理由同 {@link #rebuildQuality30mFromArchive(String)}。
     *
     * @param month 归档月份 {@code yyyyMM}
     * @return 写入行数；该月表无数据返回 0
     */
    public int rebuildDefect30mFromArchive(String month) {
        String fileTable = archiveTable("file", month);
        String boxTable = archiveTable("box", month);
        Map<String, Object> range = archiveBucketRange(fileTable);
        if (range == null) {
            return 0;
        }
        Timestamp from = toTimestamp(range.get("from"));
        Timestamp to = toTimestamp(range.get("to"));

        jdbcTemplate.update("DELETE FROM agg_stats_defect_30m WHERE time_bucket >= ? AND time_bucket < ?",
                from, to);

        return jdbcTemplate.update(
                "INSERT INTO agg_stats_defect_30m"
                        + " (time_bucket, factory_id, line_id, workstation_id, camera_id, shift_id,"
                        + "  defect_type, severity, defect_count)"
                        + " SELECT TIMESTAMP(DATE(f.capture_time),"
                        + "               SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(f.capture_time)) / 1800) * 1800)) AS bucket,"
                        + "        c.factory_id, c.line_id, c.workstation_id, c.camera_id,"
                        + "        CASE WHEN HOUR(f.capture_time) >= 8 AND HOUR(f.capture_time) < 20 THEN 1 ELSE 2 END AS shift_id,"
                        + "        b.defect_type, b.severity, COUNT(1)"
                        + "   FROM " + boxTable + " b"
                        + "   JOIN " + fileTable + " f ON f.image_id = b.image_id"
                        + "   JOIN dim_camera c ON c.camera_code = f.camera_id"
                        + "  WHERE f.capture_time >= ? AND f.capture_time < ?"
                        + "  GROUP BY 1, 2, 3, 4, 5, 6, 7, 8",
                from, to);
    }

    /**
     * 归档月表实际覆盖的 30 分钟桶范围 {@code [from, to)}。
     *
     * <p>按<b>实际数据</b>而不是自然月界定，避免与主表聚合区间互相覆盖。
     * 上界取「最大桶 + 30 分钟」以完整覆盖最后一个桶。
     *
     * @return 含 {@code from} / {@code to} 两个 {@link Timestamp}；表内无数据返回 null
     */
    private Map<String, Object> archiveBucketRange(String fileTable) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TIMESTAMP(DATE(MIN(capture_time)),"
                        + "        SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(MIN(capture_time))) / 1800) * 1800)) AS from_bucket,"
                        + "       TIMESTAMP(DATE(MAX(capture_time)),"
                        + "        SEC_TO_TIME(FLOOR(TIME_TO_SEC(TIME(MAX(capture_time))) / 1800) * 1800))"
                        + "        + INTERVAL 30 MINUTE AS to_bucket"
                        + "  FROM " + fileTable);
        if (rows.isEmpty() || rows.get(0).get("from_bucket") == null) {
            return null;
        }
        // ★ 2026-12-11 现场实测修正：MySQL Connector/J 8 对 DATETIME 表达式默认回
        //   java.time.LocalDateTime（不是 java.sql.Timestamp）—— 原实现直接
        //   原来在调用侧直接强转成 Timestamp，抛 ClassCastException，整月归档回补全废。
        //   统一走 toTimestamp() 兼容两种返回类型。
        Timestamp from = toTimestamp(rows.get(0).get("from_bucket"));
        Timestamp to = toTimestamp(rows.get(0).get("to_bucket"));
        if (from == null || to == null) {
            return null;
        }
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("from", from);
        range.put("to", to);
        return range;
    }

    /**
     * 把 JDBC 返回的时间值统一转成 {@link Timestamp}。
     *
     * <p>Connector/J 8 的 {@code queryForList} 对 DATETIME/TIMESTAMP 列会返回
     * {@link LocalDateTime}（JDBC 4.2 语义），而 {@code queryForObject(..., Timestamp.class)}
     * 才返回 {@link Timestamp} —— 同一个库两种写法拿到两种类型，直接强转必炸。
     */
    private static Timestamp toTimestamp(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp) {
            return (Timestamp) value;
        }
        if (value instanceof LocalDateTime) {
            return Timestamp.valueOf((LocalDateTime) value);
        }
        if (value instanceof java.util.Date) {
            return new Timestamp(((java.util.Date) value).getTime());
        }
        return null;
    }

    // ==================== 水位与统计 ====================

    /** 质量日表水位（最大 date_bucket），无数据返回 null */
    public LocalDate latestQualityDay() {
        try {
            Date latest = jdbcTemplate.queryForObject("SELECT MAX(date_bucket) FROM agg_stats_quality_day", Date.class);
            return latest == null ? null : latest.toLocalDate();
        } catch (Exception e) {
            return null;
        }
    }

    /** 某表行数（用于「产出行数必须 > 0」的成功判定） */
    public long countRows(String tableName, String timeColumn, LocalDateTime startInclusive, LocalDateTime endExclusive) {
        Long n = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM " + tableName + " WHERE " + timeColumn + " >= ? AND " + timeColumn + " < ?",
                Long.class, Timestamp.valueOf(startInclusive), Timestamp.valueOf(endExclusive));
        return n == null ? 0L : n;
    }

    /**
     * 明细表最早时间（回补起点），无数据返回 null。
     *
     * <p>同时看主表与归档月表 —— 归档月可能比主表更早（实测归档月起于 11-03，
     * 主表起于 11-10），只看主表会漏掉更早的历史。
     */
    public LocalDateTime earliestDetailTime() {
        try {
            Timestamp t = jdbcTemplate.queryForObject(
                    "SELECT MIN(t) FROM (SELECT MIN(capture_time) t FROM defect_image_file"
                            + " UNION ALL SELECT MIN(report_time) FROM fact_camera_heartbeat) x",
                    Timestamp.class);
            LocalDateTime mainEarliest = t == null ? null : t.toLocalDateTime();

            LocalDateTime archiveEarliest = null;
            for (String month : listArchiveMonths()) {
                Timestamp a = jdbcTemplate.queryForObject(
                        "SELECT MIN(capture_time) FROM " + archiveTable("file", month), Timestamp.class);
                if (a != null && (archiveEarliest == null || a.toLocalDateTime().isBefore(archiveEarliest))) {
                    archiveEarliest = a.toLocalDateTime();
                }
            }
            if (mainEarliest == null) {
                return archiveEarliest;
            }
            if (archiveEarliest == null) {
                return mainEarliest;
            }
            return archiveEarliest.isBefore(mainEarliest) ? archiveEarliest : mainEarliest;
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 任务记录 ====================

    /**
     * 区间内源明细表是否<b>存在任何一行</b>（2026-12-22 新增）。
     *
     * <p>用途：聚合产出 0 行时区分「任务坏了」与「这段区间本来就没数据」。
     * 后者典型如 188 演示机（整库只有 12-14 的 2 条心跳、12-15 的 1 张图），
     * 每天 02:45 扫 T-1~T-3 自然 0 行 —— 这不是故障，不该报 HIGH 告警。
     * 用 {@code EXISTS ... LIMIT 1} 走时间索引，命中即返回，不扫全区间。
     */
    public boolean hasSourceDetail(LocalDateTime from, LocalDateTime to) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT (EXISTS(SELECT 1 FROM fact_camera_heartbeat"
                        + " WHERE report_time >= ? AND report_time < ? LIMIT 1)"
                        + " OR EXISTS(SELECT 1 FROM defect_image_file"
                        + " WHERE capture_time >= ? AND capture_time < ? LIMIT 1))",
                Integer.class,
                Timestamp.valueOf(from), Timestamp.valueOf(to),
                Timestamp.valueOf(from), Timestamp.valueOf(to));
        return n != null && n > 0;
    }

    /** 建任务，返回 jobId（@Transactional 由调用方保证同一连接） */
    public Long createJob(String jobType, LocalDate startDate, LocalDate endDate, String triggerSource) {
        jdbcTemplate.update(
                "INSERT INTO stats_rollup_job(job_type,status,start_date,end_date,trigger_source,start_time)"
                        + " VALUES (?, 'RUNNING', ?, ?, ?, NOW())",
                jobType, startDate == null ? null : Date.valueOf(startDate),
                endDate == null ? null : Date.valueOf(endDate), triggerSource);
        return jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    /**
     * 结任务。
     *
     * <p>★ {@code zero_rows_flag}：产出行数为 0 时由调用方置 1 且 status 传 FAILED ——
     * 现有 {@code analytics_aggregation_job} 的「SUCCESS + 0 行」假成功是本项目
     * 最危险的失败模式（任务天天跑、状态绿灯、数据永远是空的）。
     *
     * <p>{@code heartbeatRows} 单独一列（2026-12-11）：心跳为 0 说明相机全离线，
     * 质量/缺陷为 0 说明明细没数据 —— 两者排障方向完全不同，必须能一眼分开。
     */
    public int finishJob(Long jobId, String status, int qualityRows, int defectRows, int heartbeatRows,
                         boolean zeroRows, String message, String errorDetail) {
        return jdbcTemplate.update(
                "UPDATE stats_rollup_job SET status=?, quality_rows=?, defect_rows=?, heartbeat_rows=?,"
                        + " zero_rows_flag=?, message=?, error_detail=?, finish_time=NOW() WHERE job_id=?",
                status, qualityRows, defectRows, heartbeatRows, zeroRows ? 1 : 0,
                clip(message, 500), clip(errorDetail, 4000), jobId);
    }

    /** 最近 N 条任务 */
    public List<Map<String, Object>> recentJobs(int limit) {
        return jdbcTemplate.queryForList(
                "SELECT job_id AS jobId, job_type AS jobType, status, start_date AS startDate, end_date AS endDate,"
                        + " quality_rows AS qualityRows, defect_rows AS defectRows,"
                        + " heartbeat_rows AS heartbeatRows, zero_rows_flag AS zeroRowsFlag,"
                        + " message, error_detail AS errorDetail, trigger_source AS triggerSource,"
                        + " start_time AS startTime, finish_time AS finishTime"
                        + " FROM stats_rollup_job ORDER BY job_id DESC LIMIT ?", limit);
    }

    /** 某表当前行数（守卫巡检用） */
    public long tableRowCount(String tableName) {
        Long n = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM " + tableName, Long.class);
        return n == null ? 0L : n;
    }

    // ==================== 工具 ====================

    /** 所在 ISO 周的周一 */
    public static LocalDate mondayOf(LocalDate date) {
        return date.with(java.time.DayOfWeek.MONDAY);
    }

    /** 当月 1 日 */
    public static LocalDate firstOfMonth(LocalDate date) {
        return date.withDayOfMonth(1);
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 空 Map（避免调用方 NPE） */
    public static Map<String, Object> emptyRow() {
        return new LinkedHashMap<>();
    }
}
