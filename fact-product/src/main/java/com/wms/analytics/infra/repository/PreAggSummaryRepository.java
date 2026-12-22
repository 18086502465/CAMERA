package com.wms.analytics.infra.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
