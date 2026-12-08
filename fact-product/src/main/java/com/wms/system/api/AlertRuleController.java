package com.wms.system.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.shared.common.ResultVO;
import com.wms.shared.exception.AlertRule;
import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.infra.AlertRuleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警规则配置接口（2026-12-08 新增，规则入表）。
 *
 * <p><b>权限</b>：读开放给所有登录用户（现场工人也要能看到哪些规则开着），
 * 写只给管理员 —— 任意用户都能关掉告警等于把监控主权交出去。
 *
 * <p>新增端点已同步 {@code SecurityConfig}（写操作 ADMIN）与 {@code verify.sh}。
 */
@RestController
@RequestMapping("/api/v1/alert-rules")
public class AlertRuleController {

    private static final Logger log = LoggerFactory.getLogger(AlertRuleController.class);

    @Autowired
    private AlertRuleRepository repository;

    @Autowired
    private AlertRuleService ruleService;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    @GetMapping
    public ResultVO<List<Map<String, Object>>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AlertRule r : repository.findAll()) {
            Map<String, Object> one = r.toMap();
            one.put("silencedNow", ruleService.isSilenced(r.getRuleKey()));
            out.add(one);
        }
        return ResultVO.success(out);
    }

    /** 规则概览：总数 / 启用数 / 当前静默数（异常中心顶部健康度条用） */
    @GetMapping("/status")
    public ResultVO<Map<String, Object>> status() {
        List<AlertRule> all = repository.findAll();
        int enabled = 0;
        int silenced = 0;
        for (AlertRule r : all) {
            if (r.getEnabled() == null || r.getEnabled()) {
                enabled++;
            }
            if (ruleService.isSilenced(r.getRuleKey())) {
                silenced++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", all.size());
        out.put("enabled", enabled);
        out.put("silencedNow", silenced);
        return ResultVO.success(out);
    }

    @GetMapping("/{ruleKey}")
    public ResponseEntity<ResultVO<Map<String, Object>>> detail(@PathVariable("ruleKey") String ruleKey) {
        AlertRule r = repository.findByKey(ruleKey);
        if (r == null) {
            return ResponseEntity.status(404).body(ResultVO.error("规则不存在"));
        }
        Map<String, Object> one = r.toMap();
        one.put("silencedNow", ruleService.isSilenced(ruleKey));
        return ResponseEntity.ok(ResultVO.success(one));
    }

    /** 更新阈值 / 静默窗口。thresholdJson 必须是合法 JSON 对象，否则拒绝。 */
    @PutMapping("/{ruleKey}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ResultVO<Map<String, Object>>> update(
            @PathVariable("ruleKey") String ruleKey,
            @RequestBody Map<String, Object> body) {
        String thresholdJson = body == null ? null : asText(body.get("thresholdJson"));
        if (thresholdJson != null && !validJson(thresholdJson)) {
            return ResponseEntity.badRequest().body(ResultVO.error("thresholdJson 不是合法 JSON"));
        }
        Boolean silenceEnabled = parseBool(body == null ? null : body.get("silenceEnabled"));
        String silenceStart = asText(body == null ? null : body.get("silenceStart"));
        String silenceEnd = asText(body == null ? null : body.get("silenceEnd"));
        if (Boolean.TRUE.equals(silenceEnabled)
                && (silenceStart == null || silenceEnd == null)) {
            return ResponseEntity.badRequest().body(ResultVO.error("启用静默必须同时给出开始与结束时间"));
        }
        int n = repository.update(ruleKey, parseBool(body == null ? null : body.get("enabled")),
                thresholdJson, silenceEnabled,
                silenceStart == null ? null : silenceStart,
                silenceEnd == null ? null : silenceEnd);
        if (n == 0) {
            return ResponseEntity.status(404).body(ResultVO.error("规则不存在或没有可更新字段"));
        }
        log.info("管理员更新告警规则: key={} body={}", ruleKey, body);
        return ResponseEntity.ok(ResultVO.success(repository.findByKey(ruleKey).toMap()));
    }

    /** 一键启停（前端开关） */
    @PostMapping("/{ruleKey}/toggle")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ResultVO<Map<String, Object>>> toggle(
            @PathVariable("ruleKey") String ruleKey,
            @RequestBody Map<String, Object> body) {
        Boolean enabled = parseBool(body == null ? null : body.get("enabled"));
        if (enabled == null) {
            return ResponseEntity.badRequest().body(ResultVO.error("enabled 必填"));
        }
        int n = repository.update(ruleKey, enabled, null, null, null, null);
        if (n == 0) {
            return ResponseEntity.status(404).body(ResultVO.error("规则不存在"));
        }
        log.info("管理员切换告警规则启停: key={} enabled={}", ruleKey, enabled);
        return ResponseEntity.ok(ResultVO.success(repository.findByKey(ruleKey).toMap()));
    }

    private boolean validJson(String json) {
        if (objectMapper == null) {
            return json.trim().startsWith("{") && json.trim().endsWith("}");
        }
        try {
            return objectMapper.readValue(json, Map.class) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static String asText(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Boolean parseBool(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        String s = String.valueOf(v).trim();
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) {
            return Boolean.FALSE;
        }
        return null;
    }
}
