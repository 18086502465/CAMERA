package com.wms.shared.exception.infra;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEvent;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 异常事件仓储（{@link ExceptionEventPort} 的唯一实现）。
 *
 * <p><b>为什么在 shared 而不是业务域</b>：三类异常由三个域分别写入，
 * 放任何一域都会让另外两域撞 ArchUnit 铁律①。shared 是共享内核，
 * 各域依赖它不违规（铁律②约束的是 shared 不得反向依赖业务域）。
 *
 * <p><b>去重</b>：靠唯一键 {@code uk_source_type (source_key, event_type)}
 * + {@code INSERT ... ON DUPLICATE KEY UPDATE}。不用「SELECT 再 UPDATE」的理由见
 * {@link ExceptionEventPort} 类注释。
 *
 * <p><b>★ 2026-12-11 唯一键变更</b>：原键为 {@code (source_key, event_type, is_resolved)}，
 * 允许「一条未解决 + 一条已解决」并存 —— 结果未解决行转已解决时必然撞历史已解决行，
 * {@link #markRecovered} 永远返回 0，告警再也无法自动解除（现场 P0，10 台相机心跳已恢复
 * 告警仍挂着）。改为每键一行后，复发时由 {@code report} 的 ON DUPLICATE 子句原地重新打开。
 * 迁移见 {@code 15_exception_event_uk.sql}。
 *
 * <p><b>容错纪律</b>：所有写方法吞掉 {@code DataAccessException} 只记 WARN ——
 * 异常上报是旁路，绝不能因为写告警失败而让心跳 / 上传主流程失败。
 */
@Repository
public class ExceptionEventRepository implements ExceptionEventPort {

    private static final Logger log = LoggerFactory.getLogger(ExceptionEventRepository.class);

    /** message 列上限（与 DDL varchar(2000) 一致），超长截断并留痕 */
    private static final int MESSAGE_MAX = 2000;
    /** title 列上限（与 DDL varchar(200) 一致） */
    private static final int TITLE_MAX = 200;
    /** source_key 列上限（与 DDL varchar(200) 一致） */
    private static final int SOURCE_KEY_MAX = 200;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    // ==================== 写入 ====================

    @Override
    public Long report(ExceptionCategory category, String eventType, ExceptionSeverity severity,
                       String sourceKey, String title, String message, Map<String, Object> detail,
                       String suggestedAction, String cameraCode, String refPath) {
        return report(category, eventType, severity, sourceKey, title, message,
                detail, suggestedAction, cameraCode, refPath, false);
    }

    @Override
    public Long report(ExceptionCategory category, String eventType, ExceptionSeverity severity,
                       String sourceKey, String title, String message, Map<String, Object> detail,
                       String suggestedAction, String cameraCode, String refPath, boolean silenced) {
        if (category == null || !StringUtils.hasText(eventType) || !StringUtils.hasText(sourceKey)) {
            // 缺去重键就无法保证唯一性，宁可不写也不能写出一条无法合并的脏记录
            log.warn("异常事件上报缺必要字段，已丢弃: category={} eventType={} sourceKey={}",
                    category, eventType, sourceKey);
            return null;
        }
        String safeSourceKey = truncate(sourceKey, SOURCE_KEY_MAX);
        String safeTitle = truncate(StringUtils.hasText(title) ? title : eventType, TITLE_MAX);
        String safeMessage = truncate(StringUtils.hasText(message) ? message : safeTitle, MESSAGE_MAX);
        String detailJson = toJson(detail);
        String sev = (severity == null ? ExceptionSeverity.WARNING : severity).name();

        // ★ 2026-12-11 修复（现场 P0）：唯一键由 (source_key, event_type, is_resolved)
        //   改为 (source_key, event_type)（见 15_exception_event_uk.sql）。
        //   旧键允许「一条未解决 + 一条已解决」并存，于是未解决行要转已解决时必然与历史
        //   已解决行撞唯一键（Duplicate entry）→ markRecovered 返回 0 → 告警永远挂着，
        //   且调用方是 `if (n > 0) log.info` 才打日志 → 整个失败过程完全静默。
        //   现场实测：10 台相机心跳早已恢复，HEARTBEAT_TIMEOUT 却一直是未解决。
        //
        //   代价：不再保留「历史周期时间线」—— 同一事件源同一类型永远只有一行，
        //   「修好又坏」时原地重新打开（见下方重置子句）。
        //
        // ★ 赋值顺序至关重要：MySQL 的 ON DUPLICATE KEY UPDATE 从左到右求值，后面的表达式
        //   会看到前面已赋的新值。所以 first_seen_at / occurrence_count 必须排在
        //   `is_resolved = 0` 之前，否则 IF(is_resolved = 1, ...) 永远为假、复发永不重置。
        String sql = "INSERT INTO sys_exception_event "
                + "(category, event_type, severity, source_key, occurrence_count, first_seen_at, last_seen_at, "
                + " title, message, detail_json, suggested_action, camera_code, ref_path, is_resolved, is_silenced) "
                + "VALUES (?, ?, ?, ?, 1, NOW(), NOW(), ?, ?, ?, ?, ?, ?, 0, ?) "
                + "ON DUPLICATE KEY UPDATE "
                // ---- 复发重置（必须在前，读的是本行更新前的 is_resolved）----
                + " first_seen_at = IF(is_resolved = 1, NOW(), first_seen_at), "
                + " occurrence_count = IF(is_resolved = 1, 1, occurrence_count + 1), "
                + " is_resolved = 0, "
                + " resolved_by = NULL, "
                + " resolved_at = NULL, "
                + " resolve_comment = NULL, "
                + " acknowledged_by = NULL, "
                + " acknowledged_at = NULL, "
                // ---- 常规刷新 ----
                + " last_seen_at = NOW(), "
                + " severity = VALUES(severity), "
                + " title = VALUES(title), "
                + " message = VALUES(message), "
                + " detail_json = VALUES(detail_json), "
                + " suggested_action = VALUES(suggested_action), "
                + " ref_path = COALESCE(VALUES(ref_path), ref_path), "
                + " is_silenced = VALUES(is_silenced)";
        try {
            jdbcTemplate.update(sql, category.name(), eventType, sev, safeSourceKey,
                    safeTitle, safeMessage, detailJson, suggestedAction, cameraCode, refPath,
                    silenced ? 1 : 0);
            // ★ 2026-12-11：不再用 KeyHolder 取自增键。ON DUPLICATE KEY UPDATE 命中时
            //   MySQL 会返回多个 GENERATED_KEY，keyHolder.getKey() 直接抛
            //   InvalidDataAccessApiUsageException —— 现场 `legacy:313` 旧表投影写入失败的真因；
            //   且 UPDATE 命中时拿到的键可能是已消耗的无效自增值。一律回查真实 event_id。
            return findOpenEventId(safeSourceKey, eventType);
        } catch (DataAccessException e) {
            log.warn("异常事件写入失败（不影响主流程）: category={} type={} source={} err={}",
                    category, eventType, safeSourceKey, e.getMessage());
            return null;
        }
    }

    @Override
    public int markRecovered(String sourceKey, String eventType) {
        if (!StringUtils.hasText(sourceKey) || !StringUtils.hasText(eventType)) {
            return 0;
        }
        try {
            return jdbcTemplate.update(
                    "UPDATE sys_exception_event SET is_resolved = 1, resolved_at = NOW(), "
                            + "resolve_comment = '系统自动解除' "
                            + "WHERE source_key = ? AND event_type = ? AND is_resolved = 0",
                    sourceKey, eventType);
        } catch (DataAccessException e) {
            log.warn("异常事件自动解除失败: source={} type={} err={}", sourceKey, eventType, e.getMessage());
            return 0;
        }
    }

    @Override
    public boolean resolve(Long eventId, String by, String comment) {
        if (eventId == null) {
            return false;
        }
        try {
            int n = jdbcTemplate.update(
                    "UPDATE sys_exception_event SET is_resolved = 1, resolved_by = ?, resolved_at = NOW(), "
                            + "resolve_comment = ? WHERE event_id = ? AND is_resolved = 0",
                    by, truncate(comment, 500), eventId);
            return n > 0;
        } catch (DataAccessException e) {
            log.warn("异常事件标记解决失败: eventId={} err={}", eventId, e.getMessage());
            return false;
        }
    }

    /** 批量标记已解决（单条 SQL，避免 N 次往返）。返回实际更新条数。 */
    public int resolveBatch(List<Long> eventIds, String by, String comment) {
        if (eventIds == null || eventIds.isEmpty()) {
            return 0;
        }
        StringBuilder in = new StringBuilder();
        List<Object> args = new ArrayList<>();
        args.add(by);
        args.add(truncate(comment, 500));
        for (int i = 0; i < eventIds.size(); i++) {
            in.append(i == 0 ? "?" : ",?");
            args.add(eventIds.get(i));
        }
        try {
            return jdbcTemplate.update(
                    "UPDATE sys_exception_event SET is_resolved = 1, resolved_by = ?, resolved_at = NOW(), "
                            + "resolve_comment = ? WHERE is_resolved = 0 AND event_id IN (" + in + ")",
                    args.toArray());
        } catch (DataAccessException e) {
            log.warn("异常事件批量解决失败: size={} err={}", eventIds.size(), e.getMessage());
            return 0;
        }
    }

    /**
     * 认领事件（P1-8）：处理中三态的中间态。
     *
     * <p>只认领未解决事件（is_resolved=0），已解决的不改；
     * 重复认领会刷新 acknowledged_by/at（改派他人也算认领）。
     * 列由 {@code 11_event_ack.sql} 添加；未执行该补丁时 UPDATE 抛异常被吞、记 WARN，
     * 不影响主流程（前端认领会返回 false 并提示）。
     */
    public boolean acknowledge(Long eventId, String by) {
        if (eventId == null) {
            return false;
        }
        try {
            int n = jdbcTemplate.update(
                    "UPDATE sys_exception_event SET acknowledged_by = ?, acknowledged_at = NOW() "
                            + "WHERE event_id = ? AND is_resolved = 0",
                    truncate(by, 100), eventId);
            return n > 0;
        } catch (DataAccessException e) {
            log.warn("异常事件认领失败（11_event_ack.sql 是否已执行？）: eventId={} err={}",
                    eventId, e.getMessage());
            return false;
        }
    }

    // ==================== 查询 ====================

    /** 查未解决事件的 ID（ON DUPLICATE 命中后回查用）。 */
    public Long findOpenEventId(String sourceKey, String eventType) {
        try {
            List<Long> ids = jdbcTemplate.queryForList(
                    "SELECT event_id FROM sys_exception_event "
                            + "WHERE source_key = ? AND event_type = ? AND is_resolved = 0 LIMIT 1",
                    Long.class, sourceKey, eventType);
            return ids.isEmpty() ? null : ids.get(0);
        } catch (DataAccessException e) {
            log.warn("回查异常事件 ID 失败: source={} type={} err={}", sourceKey, eventType, e.getMessage());
            return null;
        }
    }

    public ExceptionEvent findById(Long eventId) {
        if (eventId == null) {
            return null;
        }
        try {
            List<ExceptionEvent> rows = jdbcTemplate.query(
                    "SELECT " + COLUMNS + " FROM sys_exception_event WHERE event_id = ?",
                    ROW_MAPPER, eventId);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (DataAccessException e) {
            log.warn("查询异常事件详情失败: eventId={} err={}", eventId, e.getMessage());
            return null;
        }
    }

    /**
     * 分页查询。
     *
     * @param filter 查询条件（可空字段表示不过滤）
     * @return {@code [总数, 当前页数据]}
     */
    public Object[] queryPage(ExceptionQuery filter) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        appendConditions(where, args, filter);

        long total;
        List<ExceptionEvent> rows;
        try {
            Long cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sys_exception_event" + where, Long.class, args.toArray());
            total = cnt == null ? 0L : cnt;

            int page = filter.page < 1 ? 1 : filter.page;
            int size = filter.size < 1 ? 20 : filter.size;
            int offset = (page - 1) * size;

            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(size);
            pageArgs.add(offset);
            rows = jdbcTemplate.query(
                    "SELECT " + COLUMNS + " FROM sys_exception_event" + where + ORDER_BY + " LIMIT ? OFFSET ?",
                    ROW_MAPPER, pageArgs.toArray());
        } catch (DataAccessException e) {
            log.warn("分页查询异常事件失败: err={}", e.getMessage());
            return new Object[]{0L, new ArrayList<ExceptionEvent>()};
        }
        return new Object[]{total, rows};
    }

    /** 三个 tab 的角标：每个大类的未解决数 / 总数，以及今日新增。 */
    public List<Map<String, Object>> summaryByCategory() {
        try {
            return jdbcTemplate.queryForList(
                    "SELECT category, "
                            + " SUM(is_resolved = 0) AS openCount, "
                            + " COUNT(*) AS totalCount, "
                            + " SUM(is_resolved = 0 AND severity IN ('CRITICAL','HIGH')) AS highOpenCount, "
                            + " SUM(DATE(first_seen_at) = CURDATE()) AS todayNew "
                            + "FROM sys_exception_event GROUP BY category");
        } catch (DataAccessException e) {
            log.warn("查询异常事件摘要失败: err={}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 事件类型分布（图片 tab 顶部用）。 */
    public List<Map<String, Object>> countByEventType(String category, Integer hours) {
        StringBuilder sql = new StringBuilder(
                "SELECT event_type, COUNT(*) AS cnt, SUM(is_resolved = 0) AS openCnt "
                        + "FROM sys_exception_event WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (StringUtils.hasText(category)) {
            sql.append(" AND category = ?");
            args.add(category);
        }
        if (hours != null && hours > 0) {
            sql.append(" AND last_seen_at >= DATE_SUB(NOW(), INTERVAL ? HOUR)");
            args.add(hours);
        }
        sql.append(" GROUP BY event_type ORDER BY cnt DESC LIMIT 20");
        try {
            return jdbcTemplate.queryForList(sql.toString(), args.toArray());
        } catch (DataAccessException e) {
            log.warn("查询异常事件类型分布失败: err={}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private void appendConditions(StringBuilder where, List<Object> args, ExceptionQuery f) {
        if (StringUtils.hasText(f.category)) {
            where.append(" AND category = ?");
            args.add(f.category);
        }
        if (StringUtils.hasText(f.eventType)) {
            where.append(" AND event_type = ?");
            args.add(f.eventType);
        }
        if (StringUtils.hasText(f.severity)) {
            where.append(" AND severity = ?");
            args.add(f.severity);
        }
        if (f.resolved != null) {
            where.append(" AND is_resolved = ?");
            args.add(f.resolved ? 1 : 0);
        }
        if (StringUtils.hasText(f.cameraCode)) {
            where.append(" AND camera_code = ?");
            args.add(f.cameraCode);
        }
        if (f.startTime != null) {
            where.append(" AND last_seen_at >= ?");
            args.add(Timestamp.valueOf(f.startTime));
        }
        if (f.endTime != null) {
            where.append(" AND last_seen_at <= ?");
            args.add(Timestamp.valueOf(f.endTime));
        }
        if (StringUtils.hasText(f.keyword)) {
            where.append(" AND (title LIKE ? OR message LIKE ? OR source_key LIKE ?)");
            String like = "%" + f.keyword.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
    }

    // ==================== 内部 ====================

    private static final String COLUMNS =
            "event_id, category, event_type, severity, source_key, occurrence_count, "
                    + "first_seen_at, last_seen_at, title, message, detail_json, suggested_action, "
                    + "camera_code, ref_path, is_resolved, resolved_by, resolved_at, resolve_comment, "
                    + "acknowledged_by, acknowledged_at, is_silenced, "
                    + "create_time, update_time";

    /**
     * 排序：未解决优先 → 级别优先 → 最近发生倒序。
     *
     * <p>与旧告警页「运维类永远最前」同源思路，但这里靠 {@code is_resolved} 而非类型白名单 ——
     * 新表的 category 已经是干净的大类维度，不需要再维护一份 {@code OPS_ALERT_TYPES} 清单。
     *
     * <p>{@code FIELD()} 对枚举外的值返回 0，会排在最前 —— 用 {@code NULLIF(...,0)} 转 NULL、
     * 再 {@code COALESCE} 兜到 99，避免「级别写错的记录反而置顶」。
     */
    private static final String ORDER_BY =
            " ORDER BY is_resolved ASC, "
                    + "COALESCE(NULLIF(FIELD(severity,'CRITICAL','HIGH','WARNING','INFO'),0),99) ASC, "
                    + "last_seen_at DESC, event_id DESC";

    private static final RowMapper<ExceptionEvent> ROW_MAPPER = (rs, rowNum) -> {
        ExceptionEvent e = new ExceptionEvent();
        e.setEventId(rs.getLong("event_id"));
        String cat = rs.getString("category");
        e.setCategory(StringUtils.hasText(cat) ? ExceptionCategory.valueOf(cat) : null);
        e.setEventType(rs.getString("event_type"));
        e.setSeverity(ExceptionSeverity.parse(rs.getString("severity")));
        e.setSourceKey(rs.getString("source_key"));
        e.setOccurrenceCount(rs.getInt("occurrence_count"));
        e.setFirstSeenAt(toLdt(rs.getTimestamp("first_seen_at")));
        e.setLastSeenAt(toLdt(rs.getTimestamp("last_seen_at")));
        e.setTitle(rs.getString("title"));
        e.setMessage(rs.getString("message"));
        e.setDetailJson(rs.getString("detail_json"));
        e.setSuggestedAction(rs.getString("suggested_action"));
        e.setCameraCode(rs.getString("camera_code"));
        e.setRefPath(rs.getString("ref_path"));
        e.setIsResolved(rs.getInt("is_resolved"));
        e.setResolvedBy(rs.getString("resolved_by"));
        e.setResolvedAt(toLdt(rs.getTimestamp("resolved_at")));
        e.setResolveComment(rs.getString("resolve_comment"));
        e.setAcknowledgedBy(rs.getString("acknowledged_by"));
        e.setAcknowledgedAt(toLdt(rs.getTimestamp("acknowledged_at")));
        e.setSilenced(rs.getInt("is_silenced") == 1);
        e.setCreateTime(toLdt(rs.getTimestamp("create_time")));
        e.setUpdateTime(toLdt(rs.getTimestamp("update_time")));
        return e;
    };

    private static LocalDateTime toLdt(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private String toJson(Map<String, Object> detail) {
        if (detail == null || detail.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (Exception e) {
            log.warn("异常事件 detail 序列化失败（改为不存 detail）: err={}", e.getMessage());
            return null;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 查询条件（字段全可空）。 */
    public static class ExceptionQuery {
        public String category;
        public String eventType;
        public String severity;
        public Boolean resolved;
        public String cameraCode;
        public LocalDateTime startTime;
        public LocalDateTime endTime;
        public String keyword;
        public int page = 1;
        public int size = 20;
    }
}
