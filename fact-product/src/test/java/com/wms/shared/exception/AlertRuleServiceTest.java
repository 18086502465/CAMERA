package com.wms.shared.exception;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.shared.exception.infra.AlertRuleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 告警规则读取契约测试（2026-12-08 规则入表）。
 *
 * <p>重点锁两件「错了会让整个告警体系失效」的事：
 * <ol>
 *   <li>规则不存在 / JSON 非法时**用兜底值**，不能因为读不到规则就静默丢告警；</li>
 *   <li>静默窗口支持跨午夜，且非法时间一律返回 false —— 配置写错不能把告警全静默掉。</li>
 * </ol>
 */
class AlertRuleServiceTest {

    private final AlertRuleService service = new AlertRuleService();
    private final Map<String, AlertRule> rules = new HashMap<>();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(service, "repository", new AlertRuleRepository() {
            @Override
            public AlertRule findByKey(String ruleKey) {
                return rules.get(ruleKey);
            }
        });
    }

    @Test
    @DisplayName("规则不存在时视为启用并使用兜底阈值")
    void missingRuleFallsBack() {
        assertTrue(service.isEnabled("camera.heartbeat-timeout"));
        assertEquals(5, service.intValue("camera.heartbeat-timeout", "timeoutMinutes", 5));
        assertEquals(0.10, service.doubleValue("business.data-stall", "baselineRatio", 0.10));
        assertFalse(service.isSilenced("camera.heartbeat-timeout"));
    }

    @Test
    @DisplayName("阈值从 threshold_json 解析，字段缺失仍用兜底")
    void readsThresholdFromJson() {
        AlertRule r = new AlertRule();
        r.setRuleKey("camera.heartbeat-timeout");
        r.setThresholdJson("{\"timeoutMinutes\":9,\"windowMinutes\":30}");
        rules.put(r.getRuleKey(), r);
        assertEquals(9, service.intValue(r.getRuleKey(), "timeoutMinutes", 5));
        assertEquals(30, service.intValue(r.getRuleKey(), "windowMinutes", 60));
        assertEquals(0.5, service.doubleValue(r.getRuleKey(), "baselineRatio", 0.5));
    }

    @Test
    @DisplayName("非法 JSON 不抛异常，也不覆盖兜底值")
    void invalidJsonFallsBack() {
        AlertRule r = new AlertRule();
        r.setRuleKey("business.data-stall");
        r.setThresholdJson("{not-json");
        rules.put(r.getRuleKey(), r);
        assertEquals(5, service.intValue(r.getRuleKey(), "timeoutMinutes", 5));
    }

    @Test
    @DisplayName("普通静默窗口 02:00-04:00：区间内静默，区间外不静默")
    void normalSilenceWindow() {
        AlertRule r = rule("02:00", "04:00");
        assertTrue(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 2, 0)));
        assertTrue(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 3, 59)));
        assertFalse(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 4, 0)));
        assertFalse(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 1, 59)));
    }

    @Test
    @DisplayName("跨午夜静默 22:00-06:00：23 点与凌晨 3 点都静默，中午不静默")
    void overnightSilenceWindow() {
        AlertRule r = rule("22:00", "06:00");
        assertTrue(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 23, 30)));
        assertTrue(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 9, 3, 0)));
        assertFalse(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 12, 0)));
    }

    @Test
    @DisplayName("静默未启用或时间非法时不静默（配置错误不能吞掉告警）")
    void silenceDisabledOrInvalid() {
        AlertRule r = rule("02:00", "04:00");
        r.setSilenceEnabled(false);
        assertFalse(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 3, 0)));
        r.setSilenceEnabled(true);
        r.setSilenceStart("25:99");
        assertFalse(service.isSilenced(r.getRuleKey(), LocalDateTime.of(2026, 12, 8, 3, 0)));
    }

    @Test
    @DisplayName("停用规则后巡检跳过（enabled=false）")
    void disabledRule() {
        AlertRule r = rule("02:00", "04:00");
        r.setEnabled(false);
        assertFalse(service.isEnabled(r.getRuleKey()));
    }

    private AlertRule rule(String start, String end) {
        AlertRule r = new AlertRule();
        r.setRuleKey("test.rule");
        r.setEnabled(true);
        r.setSilenceEnabled(true);
        r.setSilenceStart(start);
        r.setSilenceEnd(end);
        rules.put(r.getRuleKey(), r);
        return r;
    }
}
