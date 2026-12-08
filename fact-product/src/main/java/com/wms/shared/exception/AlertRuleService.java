package com.wms.shared.exception;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.shared.exception.infra.AlertRuleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.Map;

/**
 * 告警规则读取与阈值解析（共享内核，三个业务域的巡检任务共用）。
 *
 * <p><b>降级语义</b>：规则不存在 / JSON 非法 / 字段缺失时一律返回调用方给的兜底值。
 * 这是「不能因为规则读不到就静默丢告警」的落地 —— 宁可阈值不准，也不能没有告警。
 *
 * <p><b>静默语义</b>：静默只影响「是否推送」，不影响「是否入库」。事件照常写
 * {@code sys_exception_event}，只是标记 {@code is_silenced=1}，页面显示「静默中」。
 * 这样静默期结束后仍能回看发生了什么，而不是留一段空白让人误以为一切正常。
 */
@Service
public class AlertRuleService {

    private static final Logger log = LoggerFactory.getLogger(AlertRuleService.class);

    @Autowired(required = false)
    private AlertRuleRepository repository;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    /** 规则不存在时视为启用（避免漏初始化 SQL 导致告警整体失效） */
    public boolean isEnabled(String ruleKey) {
        AlertRule r = getRule(ruleKey);
        return r == null || r.getEnabled() == null || r.getEnabled();
    }

    public AlertRule getRule(String ruleKey) {
        return repository == null ? null : repository.findByKey(ruleKey);
    }

    public int intValue(String ruleKey, String property, int fallback) {
        AlertRule r = getRule(ruleKey);
        if (r == null) {
            return fallback;
        }
        Object v = props(r).get(property);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v == null) {
            return r.getWindowMinutes() != null && "windowMinutes".equals(property)
                    ? r.getWindowMinutes() : fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public double doubleValue(String ruleKey, String property, double fallback) {
        AlertRule r = getRule(ruleKey);
        if (r == null) {
            return fallback;
        }
        Object v = props(r).get(property);
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        if (v == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public ExceptionSeverity severityOf(String ruleKey, ExceptionSeverity fallback) {
        AlertRule r = getRule(ruleKey);
        return r == null || r.getSeverity() == null ? fallback : ExceptionSeverity.parse(r.getSeverity());
    }

    public String suggestedActionOf(String ruleKey, String fallback) {
        AlertRule r = getRule(ruleKey);
        return r == null || r.getSuggestedAction() == null ? fallback : r.getSuggestedAction();
    }

    /** 当前时刻是否处于静默窗口（供巡检任务决定是否标记 is_silenced） */
    public boolean isSilenced(String ruleKey) {
        return isSilenced(ruleKey, LocalDateTime.now());
    }

    /**
     * 判断给定时刻是否静默。end &lt;= start 视为跨午夜（如 22:00→06:00）。
     * 时间解析失败一律返回 false —— 配置写错不应该把告警全部静默掉。
     */
    public boolean isSilenced(String ruleKey, LocalDateTime now) {
        AlertRule r = getRule(ruleKey);
        if (r == null || !Boolean.TRUE.equals(r.getSilenceEnabled())
                || !validHm(r.getSilenceStart()) || !validHm(r.getSilenceEnd())) {
            return false;
        }
        LocalTime t = now.toLocalTime();
        LocalTime start = LocalTime.parse(r.getSilenceStart());
        LocalTime end = LocalTime.parse(r.getSilenceEnd());
        if (end.isAfter(start)) {
            return !t.isBefore(start) && t.isBefore(end);
        }
        if (end.equals(start)) {
            return false;
        }
        return !t.isBefore(start) || t.isBefore(end);
    }

    private Map<String, Object> props(AlertRule r) {
        if (r.getThresholdJson() == null || objectMapper == null) {
            return Collections.emptyMap();
        }
        try {
            Map<String, Object> m = objectMapper.readValue(r.getThresholdJson(), Map.class);
            return m == null ? Collections.emptyMap() : m;
        } catch (Exception e) {
            log.warn("告警规则 threshold_json 解析失败: key={} err={}", r.getRuleKey(), e.getMessage());
            return Collections.emptyMap();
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
