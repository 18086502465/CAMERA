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
import java.util.Set;

/**
 * line-summary 层 2 预聚合取数仓储（2026-12-22 新增）。
 *
 * <p>只读 {@code agg_stats_quality_30m} / {@code agg_stats_defect_30m} /
 * {@code agg_stats_quality_day} 三张小表，供 {@code PreAggSummaryBuilder}
 * 在「长窗口（&gt;7 天）」时替代明细扫表。30m 表覆盖范围小（现场 39 天约 2.2 万 + 2.7 万行），
 * 一次长窗口查询只读几万行，而明细表同窗要展平 140 万+ 行。
 */
@Repository
public class PreAggSummaryRepository {

    private final JdbcTemplate jdbcTemplate;

    public PreAggSummaryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 质量 30 分钟桶：[from, to) 区间内每 (桶, 相机, 班次) 的 image_count / defect_count */
    public List<Map<String, Object>> fetchQuality30m(LocalDateTime from, LocalDateTime to) {
        return jdbcTemplate.query(
                "SELECT time_bucket, camera_id, shift_id, image_count, defect_count"
                        + " FROM agg_stats_quality_30m"
                        + " WHERE time_bucket >= ? AND time_bucket < ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    Timestamp tb = rs.getTimestamp(1);
                    m.put("timeBucket", tb == null ? null : tb.toLocalDateTime());
                    m.put("cameraId", rs.getObject(2) == null ? null : rs.getLong(2));
                    m.put("imageCount", rs.getLong(4));
                    m.put("defectCount", rs.getLong(5));
                    return m;
                },
                Timestamp.valueOf(from), Timestamp.valueOf(to));
    }

    /** 缺陷 30 分钟桶：[from, to) 区间内每 (桶, 相机, 缺陷类型, 严重度) 的缺陷框数 */
    public List<Map<String, Object>> fetchDefect30m(LocalDateTime from, LocalDateTime to) {
        return jdbcTemplate.query(
                "SELECT time_bucket, camera_id, defect_type, severity, defect_count"
                        + " FROM agg_stats_defect_30m"
                        + " WHERE time_bucket >= ? AND time_bucket < ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    Timestamp tb = rs.getTimestamp(1);
                    m.put("timeBucket", tb == null ? null : tb.toLocalDateTime());
                    m.put("cameraId", rs.getObject(2) == null ? null : rs.getLong(2));
                    m.put("defectType", rs.getString(3));
                    m.put("severity", rs.getString(4));
                    m.put("defectCount", rs.getLong(5));
                    return m;
                },
                Timestamp.valueOf(from), Timestamp.valueOf(to));
    }

    /**
     * 日表在 [firstDay, lastDay] 之间有数据的天数（用于判断预聚合是否覆盖整段历史日）。
     * 覆盖不完整（任一天缺行）时调用方回退明细路径，宁可用慢路径也不能少算。
     */
    public int countQualityDays(LocalDate firstDay, LocalDate lastDay) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT date_bucket) FROM agg_stats_quality_day"
                        + " WHERE date_bucket >= ? AND date_bucket <= ?",
                Integer.class, Date.valueOf(firstDay), Date.valueOf(lastDay));
        return n == null ? 0 : n;
    }

    /**
     * 30m 表在 [firstDay, lastDay] 之间有数据的天数（日历预聚合覆盖判定用）。
     *
     * <p>层 2 主分支用 {@link #countQualityDays}（日表）判覆盖；日历只读 30m 表，
     * 因此单独核 30m 表，避免「日表已生成但 30m 重建失败」时日历少算。
     */
    public int countQuality30mDays(LocalDate firstDay, LocalDate lastDay) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT DATE(time_bucket)) FROM agg_stats_quality_30m"
                        + " WHERE time_bucket >= ? AND time_bucket < ?",
                Integer.class, Timestamp.valueOf(firstDay.atStartOfDay()),
                Timestamp.valueOf(lastDay.plusDays(1).atStartOfDay()));
        return n == null ? 0 : n;
    }

    /**
     * 近 30 天日历的历史段：按「自然日 × 相机」汇总图片数与缺陷框数。
     *
     * <p>口径与 {@code queryDefectImageDailyCalendar} 逐字对齐：
     * {@code image_count = COUNT(defect_image_file)}、{@code defect_count = SUM(f.defect_count)}、
     * {@code camera_id = dim_camera.camera_id}（>0）。返回按日×相机的细行，
     * 由 Builder 与「当日明细段」合并后按日对 camera_id 去重求 cameraCount。
     */
    public List<Map<String, Object>> fetchCalendarByCamera(LocalDateTime from, LocalDateTime to,
                                                           Long factoryId, Set<Long> lineIds,
                                                           Set<Long> workstationIds, Long cameraId) {
        StringBuilder sql = new StringBuilder(
                "SELECT DATE(time_bucket) AS dayKey, camera_id AS cameraId, "
                        + "SUM(image_count) AS imageCount, SUM(defect_count) AS defectCount "
                        + "FROM agg_stats_quality_30m "
                        + "WHERE time_bucket >= ? AND time_bucket < ? "
                        + "AND image_count > 0 AND camera_id > 0");
        List<Object> params = new ArrayList<>();
        params.add(Timestamp.valueOf(from));
        params.add(Timestamp.valueOf(to));
        if (factoryId != null) {
            sql.append(" AND factory_id = ?");
            params.add(factoryId);
        }
        if (lineIds != null && !lineIds.isEmpty()) {
            sql.append(" AND line_id IN (").append(placeholders(lineIds.size())).append(")");
            params.addAll(lineIds);
        }
        if (workstationIds != null && !workstationIds.isEmpty()) {
            sql.append(" AND workstation_id IN (").append(placeholders(workstationIds.size())).append(")");
            params.addAll(workstationIds);
        }
        if (cameraId != null) {
            sql.append(" AND camera_id = ?");
            params.add(cameraId);
        }
        sql.append(" GROUP BY DATE(time_bucket), camera_id ORDER BY dayKey, cameraId");
        return jdbcTemplate.query(sql.toString(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            java.sql.Date d = rs.getDate(1);
            m.put("dayKey", d == null ? null : d.toLocalDate().toString());
            m.put("cameraId", rs.getLong(2));
            m.put("imageCount", rs.getLong(3));
            m.put("defectCount", rs.getLong(4));
            return m;
        }, params.toArray());
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder(n * 2 - 1);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
        }
        return sb.toString();
    }

    /** 全部相机的 camera_id → camera_code（含软删，仅用于预聚合侧「相机维缺失时回退成编号」对齐明细口径） */
    public Map<Long, String> fetchCameraCodes() {
        Map<Long, String> map = new LinkedHashMap<>();
        jdbcTemplate.query("SELECT camera_id, camera_code FROM dim_camera", rs -> {
            long id = rs.getLong(1);
            map.put(id, rs.getString(2));
        });
        return map;
    }
}
