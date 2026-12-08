package com.wms.shared.exception;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 告警规则（对应 {@code sys_alert_rule}）。
 *
 * <p>放在 shared 的理由与 {@link ExceptionEvent} 相同：device / defect / system 三个域的
 * 巡检任务都要读阈值，放任一业务域都会让另外两个域撞 ArchUnit 铁律①。
 *
 * <p><b>规则不存在时的语义</b>：视为「启用 + 使用任务内兜底阈值」——
 * 宁可按默认阈值多报一条，也不能因为漏执行初始化 SQL 就静默丢失告警。
 */
public class AlertRule {

    private Long ruleId;
    private String ruleKey;
    private String category;
    private String eventType;
    private Boolean enabled;
    private String severity;
    /** 原始 JSON 文本；解析由 {@link AlertRuleService} 负责 */
    private String thresholdJson;
    private Integer windowMinutes;
    private Integer minSamples;
    private Boolean silenceEnabled;
    private String silenceStart;
    private String silenceEnd;
    private String owner;
    private String suggestedAction;
    private String description;

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleId", ruleId);
        m.put("ruleKey", ruleKey);
        m.put("category", category);
        m.put("eventType", eventType);
        m.put("enabled", enabled == null || enabled);
        m.put("severity", severity);
        m.put("thresholdJson", thresholdJson);
        m.put("windowMinutes", windowMinutes);
        m.put("minSamples", minSamples);
        m.put("silenceEnabled", Boolean.TRUE.equals(silenceEnabled));
        m.put("silenceStart", silenceStart);
        m.put("silenceEnd", silenceEnd);
        m.put("owner", owner);
        m.put("suggestedAction", suggestedAction);
        m.put("description", description);
        return m;
    }

    public Long getRuleId() { return ruleId; }
    public void setRuleId(Long ruleId) { this.ruleId = ruleId; }
    public String getRuleKey() { return ruleKey; }
    public void setRuleKey(String ruleKey) { this.ruleKey = ruleKey; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getEventType() { return eventType; }
    public void setEventType(String eventType) { this.eventType = eventType; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getSeverity() { return severity; }
    public void setSeverity(String severity) { this.severity = severity; }
    public String getThresholdJson() { return thresholdJson; }
    public void setThresholdJson(String thresholdJson) { this.thresholdJson = thresholdJson; }
    public Integer getWindowMinutes() { return windowMinutes; }
    public void setWindowMinutes(Integer windowMinutes) { this.windowMinutes = windowMinutes; }
    public Integer getMinSamples() { return minSamples; }
    public void setMinSamples(Integer minSamples) { this.minSamples = minSamples; }
    public Boolean getSilenceEnabled() { return silenceEnabled; }
    public void setSilenceEnabled(Boolean silenceEnabled) { this.silenceEnabled = silenceEnabled; }
    public String getSilenceStart() { return silenceStart; }
    public void setSilenceStart(String silenceStart) { this.silenceStart = silenceStart; }
    public String getSilenceEnd() { return silenceEnd; }
    public void setSilenceEnd(String silenceEnd) { this.silenceEnd = silenceEnd; }
    public String getOwner() { return owner; }
    public void setOwner(String owner) { this.owner = owner; }
    public String getSuggestedAction() { return suggestedAction; }
    public void setSuggestedAction(String suggestedAction) { this.suggestedAction = suggestedAction; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
}
