package com.wms.shared.exception.infra;

import com.wms.shared.exception.AlertRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 告警规则仓储（读多写少，进程内缓存）。
 *
 * <p><b>为什么缓存</b>：巡检任务每分钟跑一次，心跳巡检遍历每台相机时都要取阈值。
 * 规则表本身极小（个位数行），缓存 5 分钟即可，也让数据库短暂不可用时巡检仍能按上次规则工作。
 *
 * <p><b>缓存失败降级</b>：查询失败时保留旧缓存并记 WARN；首次查询就失败则返回空列表，
 * 调用方按「规则不存在 = 启用 + 兜底阈值」处理 —— 不会因为读不到规则而静默丢失告警。
 */
@Repository
public class AlertRuleRepository {

    private static final Logger log = LoggerFactory.getLogger(AlertRuleRepository.class);

    private static final String COLUMNS =
            "rule_id, rule_key, category, event_type, enabled, severity, threshold_json, "
                    + "window_minutes, min_samples, silence_enabled, silence_start, silence_end, "
                    + "owner, suggested_action, description";

    private static final RowMapper<AlertRule> ROW_MAPPER = (rs, rowNum) -> {
        AlertRule r = new AlertRule();
        r.setRuleId(rs.getLong("rule_id"));
        r.setRuleKey(rs.getString("rule_key"));
        r.setCategory(rs.getString("category"));
        r.setEventType(rs.getString("event_type"));
        r.setEnabled(rs.getInt("enabled") == 1);
        r.setSeverity(rs.getString("severity"));
        r.setThresholdJson(rs.getString("threshold_json"));
        r.setWindowMinutes((Integer) rs.getObject("window_minutes"));
        r.setMinSamples((Integer) rs.getObject("min_samples"));
        r.setSilenceEnabled(rs.getInt("silence_enabled") == 1);
        r.setSilenceStart(rs.getString("silence_start"));
        r.setSilenceEnd(rs.getString("silence_end"));
        r.setOwner(rs.getString("owner"));
        r.setSuggestedAction(rs.getString("suggested_action"));
        r.setDescription(rs.getString("description"));
        return r;
    };

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Value("${app.alert-rule.cache-ttl-minutes:5}")
    private int cacheTtlMinutes;

    private volatile List<AlertRule> cached = Collections.emptyList();
    private volatile long loadedAt = 0L;

    public AlertRule findByKey(String ruleKey) {
        if (ruleKey == null || ruleKey.trim().isEmpty()) {
            return null;
        }
        for (AlertRule r : snapshot()) {
            if (ruleKey.equals(r.getRuleKey())) {
                return r;
            }
        }
        return null;
    }

    public List<AlertRule> findAll() {
        List<AlertRule> all = snapshot();
        List<AlertRule> copy = new ArrayList<>(all.size());
        copy.addAll(all);
        return copy;
    }

    /** 管理员改规则后立即失效缓存，不用等 TTL。 */
    public void invalidate() {
        loadedAt = 0L;
    }

    /**
     * 更新可治理字段。只更新白名单列，不允许调用方拼 SQL。
     *
     * @return 实际更新行数
     */
    public int update(String ruleKey, Boolean enabled, String thresholdJson,
                      Boolean silenceEnabled, String silenceStart, String silenceEnd) {
        if (ruleKey == null || ruleKey.trim().isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("UPDATE sys_alert_rule SET ");
        List<Object> args = new ArrayList<>();
        boolean first = true;
        if (enabled != null) {
            sql.append("enabled = ?");
            args.add(enabled ? 1 : 0);
            first = false;
        }
        if (thresholdJson != null) {
            if (!first) sql.append(", ");
            sql.append("threshold_json = CAST(? AS JSON)");
            args.add(thresholdJson);
            first = false;
        }
        if (silenceEnabled != null) {
            if (!first) sql.append(", ");
            sql.append("silence_enabled = ?");
            args.add(silenceEnabled ? 1 : 0);
            first = false;
        }
        if (silenceStart != null) {
            if (!first) sql.append(", ");
            sql.append("silence_start = ?");
            args.add(validHm(silenceStart) ? silenceStart : null);
            first = false;
        }
        if (silenceEnd != null) {
            if (!first) sql.append(", ");
            sql.append("silence_end = ?");
            args.add(validHm(silenceEnd) ? silenceEnd : null);
            first = false;
        }
        if (first) {
            return 0;
        }
        sql.append(" WHERE rule_key = ?");
        args.add(ruleKey);
        try {
            int n = jdbcTemplate.update(sql.toString(), args.toArray());
            if (n > 0) {
                invalidate();
            }
            return n;
        } catch (DataAccessException e) {
            log.warn("更新告警规则失败: key={} err={}", ruleKey, e.getMessage());
            return 0;
        }
    }

    private List<AlertRule> snapshot() {
        long ttl = Math.max(1, cacheTtlMinutes) * 60_000L;
        long now = System.currentTimeMillis();
        if (loadedAt > 0 && now - loadedAt < ttl) {
            return cached;
        }
        synchronized (this) {
            if (loadedAt > 0 && System.currentTimeMillis() - loadedAt < ttl) {
                return cached;
            }
            try {
                // jdbcTemplate.query(sql, rowMapper) 是无参重载；本查询确实无参
                List<AlertRule> rows = jdbcTemplate.query(
                        "SELECT " + COLUMNS + " FROM sys_alert_rule", ROW_MAPPER);
                cached = Collections.unmodifiableList(rows);
                loadedAt = System.currentTimeMillis();
            } catch (DataAccessException e) {
                log.warn("读取告警规则失败，沿用上次缓存: err={}", e.getMessage());
                loadedAt = System.currentTimeMillis();
            }
            return cached;
        }
    }

    private static boolean validHm(String v) {
        if (v == null || v.length() != 5 || v.charAt(2) != ':') {
            return false;
        }
        try {
            int h = Integer.parseInt(v.substring(0, 2));
            int m = Integer.parseInt(v.substring(3, 5));
            return h >= 0 && h <= 23 && m >= 0 && m <= 59;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
