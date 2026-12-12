package com.wms.defect.infra.repository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片上传「尝试」流水仓储。
 *
 * <p><b>★ 为什么需要这张表（2026-12-08）</b>：现有 {@code defect_image_file} 只存
 * <b>成功</b>入库的图，失败的图连一行都没有 —— 因此「上传失败率」在原库结构下
 * <b>根本算不出来</b>。现场实测 14 天 4174 次解析失败全程无任何监控，
 * 正是这个结构性缺口造成的。
 *
 * <p><b>口径</b>（前后端与巡检必须一致）：
 * <pre>
 * 失败率 = SUM(status = 'FAILED') / COUNT(*)   —— 按 upload_time 滑动窗口
 * </pre>
 *
 * <p><b>容错纪律</b>：写入方法吞掉 {@code DataAccessException} 只记 WARN。
 * 流水是旁路，绝不能因为记流水失败而让上传主流程失败。
 */
@Repository
public class UploadLogRepository {

    private static final Logger log = LoggerFactory.getLogger(UploadLogRepository.class);

    /** 一次批量插入的上限（避免单条 SQL 参数过多） */
    private static final int BATCH_LIMIT = 500;

    /** 按条数清理时单批删除行数：长事务会占住 undo 与行锁，影响正在上传的相机 */
    private static final int TRIM_BATCH_SIZE = 5000;

    /** 单轮清理总量上限：积压分几天删完，避免某天一次大删把业务顶住 */
    private static final int MAX_TRIM_PER_RUN = 200000;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 记一条上传尝试。
     *
     * @param cameraId   相机编码
     * @param fileName   设备端原始文件名
     * @param uploadTime 上传尝试时间
     * @param success    是否成功
     * @param errorCode  失败分类码（成功传 {@code null}）
     * @param eventId    关联的异常事件 ID（成功传 {@code null}）
     * @param batchNo    批次号
     * @param fileSize   文件字节数
     */
    public void log(String cameraId, String fileName, LocalDateTime uploadTime, boolean success,
                    String errorCode, Long eventId, String batchNo, Long fileSize) {
        try {
            jdbcTemplate.update(
                    "INSERT INTO defect_image_upload_log "
                            + "(camera_id, file_name, upload_time, status, error_code, event_id, batch_no, file_size) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    cameraId, fileName, Timestamp.valueOf(uploadTime),
                    success ? "SUCCESS" : "FAILED", errorCode, eventId, batchNo, fileSize);
        } catch (DataAccessException e) {
            // 旁路失败绝不影响主流程
            log.warn("记录图片上传流水失败（不影响上传）: camera={} file={} err={}",
                    cameraId, fileName, e.getMessage());
        }
    }

    /**
     * 批量记流水（一次上传多张图时用，减少往返）。
     *
     * @param rows 每行是 {@code [cameraId, fileName, uploadTime, status, errorCode, eventId, batchNo, fileSize]}
     */
    public void logBatch(List<Object[]> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        try {
            for (int i = 0; i < rows.size(); i += BATCH_LIMIT) {
                List<Object[]> chunk = rows.subList(i, Math.min(i + BATCH_LIMIT, rows.size()));
                jdbcTemplate.batchUpdate(
                        "INSERT INTO defect_image_upload_log "
                                + "(camera_id, file_name, upload_time, status, error_code, event_id, batch_no, file_size) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        chunk);
            }
        } catch (DataAccessException e) {
            log.warn("批量记录图片上传流水失败（不影响上传）: size={} err={}", rows.size(), e.getMessage());
        }
    }

    /**
     * 滑动窗口内各相机的成功/失败计数（失败率巡检用）。
     *
     * @param windowMinutes 窗口分钟数
     * @return 每行 {@code {cameraId, total, failed}}
     */
    public List<Map<String, Object>> windowStatsByCamera(int windowMinutes) {
        try {
            return jdbcTemplate.queryForList(
                    "SELECT camera_id AS cameraId, "
                            + " COUNT(*) AS total, "
                            + " SUM(status = 'FAILED') AS failed "
                            + "FROM defect_image_upload_log "
                            + "WHERE upload_time >= DATE_SUB(NOW(), INTERVAL ? MINUTE) "
                            + "GROUP BY camera_id ORDER BY failed DESC",
                    windowMinutes);
        } catch (DataAccessException e) {
            log.warn("查询上传流水窗口统计失败: window={}min err={}", windowMinutes, e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 窗口内全局汇总。
     *
     * @return {@code {total, failed, success}}；无数据时 total=0
     */
    public Map<String, Object> windowTotals(int windowMinutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", 0L);
        out.put("failed", 0L);
        out.put("success", 0L);
        try {
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS total, "
                            + " COALESCE(SUM(status = 'FAILED'), 0) AS failed, "
                            + " COALESCE(SUM(status = 'SUCCESS'), 0) AS success "
                            + "FROM defect_image_upload_log "
                            + "WHERE upload_time >= DATE_SUB(NOW(), INTERVAL ? MINUTE)",
                    windowMinutes);
            out.put("total", toLong(row.get("total")));
            out.put("failed", toLong(row.get("failed")));
            out.put("success", toLong(row.get("success")));
        } catch (DataAccessException e) {
            log.warn("查询上传流水汇总失败: window={}min err={}", windowMinutes, e.getMessage());
        }
        return out;
    }

    /**
     * 上传成功率趋势（前端图片 tab 的 ECharts 用）。
     *
     * <p>按固定粒度分桶。★ 用 {@code UNIX_TIMESTAMP} 整除取桶，而不是
     * {@code DATE_FORMAT} —— 后者在跨小时/跨天时格式串要跟着变，容易写错。
     *
     * @param hours       回溯小时数
     * @param bucketMinutes 桶宽（分钟）
     * @return 每行 {@code {bucketTime, total, failed, rate}}；rate 是失败率百分比（0~100）
     */
    public List<Map<String, Object>> failureRateTrend(int hours, int bucketMinutes) {
        int bucketSec = Math.max(1, bucketMinutes) * 60;
        try {
            return jdbcTemplate.queryForList(
                    "SELECT FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP(upload_time) / ?) * ?) AS bucketTime, "
                            + " COUNT(*) AS total, "
                            + " COALESCE(SUM(status = 'FAILED'), 0) AS failed "
                            + "FROM defect_image_upload_log "
                            + "WHERE upload_time >= DATE_SUB(NOW(), INTERVAL ? HOUR) "
                            + "GROUP BY bucketTime ORDER BY bucketTime ASC",
                    bucketSec, bucketSec, hours);
        } catch (DataAccessException e) {
            log.warn("查询上传失败率趋势失败: hours={} bucket={}min err={}", hours, bucketMinutes, e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 按条数裁剪流水：只保留最近 {@code keepRows} 条，其余删除（2026-12-12 决策）。
     *
     * <p><b>为什么不再按天数</b>：现场日均 7.4 万行，4 天就是 30 万行 ——
     * 按天保留的库容跟着写入速率漂移，容量不可预期；按条数则与速率解耦，
     * 库里的行数恒定（操作日志已用同一思路 {@code operation-log-keep-rows}）。
     *
     * <p>三步，与操作日志清理同款：
     * <ol>
     *   <li>按 {@code log_id} 倒序取第 {@code keepRows} 条作为水位线 —— 命中 PRIMARY，
     *       走索引倒序扫描 {@code keepRows} 行，不做全表排序；</li>
     *   <li>把 {@code log_id < 水位} 的行**分批**删除：一次删几十万行是长事务，
     *       会长时间占着 undo 与行锁，正在上传的相机会被拖慢；</li>
     *   <li>单轮删除量封顶 {@link #MAX_TRIM_PER_RUN}，剩下的留给下一轮（任务每天跑，
     *       积压会在几天内自然收敛），避免某天突然大删把业务顶住。</li>
     * </ol>
     *
     * <p>为什么不在 DELETE 里直接写子查询取水位：MySQL 不允许「删除的表同时出现在
     * 子查询里」（ERROR 1093），必须先查再删。
     *
     * @param keepRows 保留行数；{@code <= 0} 视为关闭清理，直接返回 0
     * @return 实际删除行数
     */
    public int trimToKeepRows(int keepRows) {
        if (keepRows <= 0) {
            return 0;
        }
        try {
            List<Long> watermarkRows = jdbcTemplate.queryForList(
                    "SELECT log_id FROM defect_image_upload_log ORDER BY log_id DESC LIMIT 1 OFFSET ?",
                    Long.class, keepRows - 1);
            if (watermarkRows.isEmpty() || watermarkRows.get(0) == null) {
                // 表内不足 keepRows 条：无需清理
                return 0;
            }
            long watermark = watermarkRows.get(0);

            int total = 0;
            while (total < MAX_TRIM_PER_RUN) {
                int limit = Math.min(TRIM_BATCH_SIZE, MAX_TRIM_PER_RUN - total);
                // ★ 先取 id 再按 id 删：MySQL 不允许「删除的表同时出现在子查询里」（ERROR 1093），
                //   也避免依赖 DELETE ... LIMIT（H2 与部分 MySQL 版本行为不一致，测试跑不了）。
                List<Long> ids = jdbcTemplate.queryForList(
                        "SELECT log_id FROM defect_image_upload_log WHERE log_id < ? ORDER BY log_id LIMIT ?",
                        Long.class, watermark, limit);
                if (ids.isEmpty()) {
                    break;
                }
                int deleted = jdbcTemplate.update(
                        "DELETE FROM defect_image_upload_log WHERE log_id IN (" + placeholders(ids.size()) + ")",
                        ids.toArray());
                if (deleted <= 0) {
                    // 同一批删不动还继续循环就是死循环：中止本轮，交给下一轮
                    log.warn("[上传流水清理] 批次删除 0 行（{} 行候选），中止本轮", ids.size());
                    break;
                }
                total += deleted;
                if (ids.size() < limit) {
                    // 已删到水位线以下没有记录了
                    break;
                }
            }
            log.info("[上传流水清理] 删除 {} 行，保留最近 {} 条（水位 log_id={}）", total, keepRows, watermark);
            return total;
        } catch (DataAccessException e) {
            log.warn("按条数清理上传流水失败: keepRows={} err={}", keepRows, e.getMessage());
            return 0;
        }
    }

    /** 生成 {@code ?,?,?} 形式的占位符 */
    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }

    /** 清理超过保留天数的流水，返回删除行数。 */
    public int deleteOlderThanDays(int retainDays) {
        if (retainDays <= 0) {
            return 0;
        }
        try {
            return jdbcTemplate.update(
                    "DELETE FROM defect_image_upload_log "
                            + "WHERE upload_time < DATE_SUB(NOW(), INTERVAL ? DAY)",
                    retainDays);
        } catch (DataAccessException e) {
            log.warn("清理上传流水失败: retainDays={} err={}", retainDays, e.getMessage());
            return 0;
        }
    }

    private static long toLong(Object v) {
        if (v == null) {
            return 0L;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
