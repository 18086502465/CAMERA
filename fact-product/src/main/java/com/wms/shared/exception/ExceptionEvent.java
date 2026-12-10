package com.wms.shared.exception;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 异常事件（被动模型）。
 *
 * <p>对应表 {@code sys_exception_event}。字段语义与 DDL 注释一一对应，
 * 这里只做「承载」，不含任何行为 —— 遵循项目既有纪律（{@code domain/model} 是被动实体）。
 *
 * <p>★ 与旧表 {@code fact_anomaly_alert} 的关键区别：
 * <ul>
 *   <li>{@code occurrenceCount} —— 同类问题重复上报<b>累加</b>而不是刷屏插新行；</li>
 *   <li>{@code detailJson} —— 结构化上下文（魔数/截断判据/阈值/实测值），
 *       详情抽屉可渲染；塞进 message 字符串就只能人眼读；</li>
 *   <li>{@code refPath} —— 关联隔离样本或日志文件，前端据此预览/下载。</li>
 * </ul>
 */
public class ExceptionEvent {

    private Long eventId;
    private ExceptionCategory category;
    private String eventType;
    private ExceptionSeverity severity;

    /** 去重键：同一对象同一类型合并为一条，如 {@code camera:DA6560407} / {@code mount:/main} */
    private String sourceKey;
    private Integer occurrenceCount;
    private java.time.LocalDateTime firstSeenAt;
    private java.time.LocalDateTime lastSeenAt;

    private String title;
    private String message;
    /** 结构化上下文 JSON 字符串（DB 列是 json 类型，Java 侧按 String 读写） */
    private String detailJson;
    private String suggestedAction;

    private String cameraCode;
    private String refPath;

    private Integer isResolved;
    private String resolvedBy;
    private java.time.LocalDateTime resolvedAt;
    private String resolveComment;
    /** 认领人（P1-8 三态：未解决 → 处理中 → 已解决） */
    private String acknowledgedBy;
    /** 认领时间 */
    private java.time.LocalDateTime acknowledgedAt;
    /** 静默窗口内产生：照常入库，页面标记「静默中」，不算漏报 */
    private boolean silenced;

    private java.time.LocalDateTime createTime;
    private java.time.LocalDateTime updateTime;

    public Long getEventId() {
        return eventId;
    }

    public void setEventId(Long eventId) {
        this.eventId = eventId;
    }

    public ExceptionCategory getCategory() {
        return category;
    }

    public void setCategory(ExceptionCategory category) {
        this.category = category;
    }

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public ExceptionSeverity getSeverity() {
        return severity;
    }

    public void setSeverity(ExceptionSeverity severity) {
        this.severity = severity;
    }

    public String getSourceKey() {
        return sourceKey;
    }

    public void setSourceKey(String sourceKey) {
        this.sourceKey = sourceKey;
    }

    public Integer getOccurrenceCount() {
        return occurrenceCount;
    }

    public void setOccurrenceCount(Integer occurrenceCount) {
        this.occurrenceCount = occurrenceCount;
    }

    public java.time.LocalDateTime getFirstSeenAt() {
        return firstSeenAt;
    }

    public void setFirstSeenAt(java.time.LocalDateTime firstSeenAt) {
        this.firstSeenAt = firstSeenAt;
    }

    public java.time.LocalDateTime getLastSeenAt() {
        return lastSeenAt;
    }

    public void setLastSeenAt(java.time.LocalDateTime lastSeenAt) {
        this.lastSeenAt = lastSeenAt;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public String getDetailJson() {
        return detailJson;
    }

    public void setDetailJson(String detailJson) {
        this.detailJson = detailJson;
    }

    public String getSuggestedAction() {
        return suggestedAction;
    }

    public void setSuggestedAction(String suggestedAction) {
        this.suggestedAction = suggestedAction;
    }

    public String getCameraCode() {
        return cameraCode;
    }

    public void setCameraCode(String cameraCode) {
        this.cameraCode = cameraCode;
    }

    public String getRefPath() {
        return refPath;
    }

    public void setRefPath(String refPath) {
        this.refPath = refPath;
    }

    public Integer getIsResolved() {
        return isResolved;
    }

    public void setIsResolved(Integer isResolved) {
        this.isResolved = isResolved;
    }

    public String getResolvedBy() {
        return resolvedBy;
    }

    public void setResolvedBy(String resolvedBy) {
        this.resolvedBy = resolvedBy;
    }

    public java.time.LocalDateTime getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(java.time.LocalDateTime resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public String getResolveComment() {
        return resolveComment;
    }

    public void setResolveComment(String resolveComment) {
        this.resolveComment = resolveComment;
    }

    public String getAcknowledgedBy() {
        return acknowledgedBy;
    }

    public void setAcknowledgedBy(String acknowledgedBy) {
        this.acknowledgedBy = acknowledgedBy;
    }

    public java.time.LocalDateTime getAcknowledgedAt() {
        return acknowledgedAt;
    }

    public void setAcknowledgedAt(java.time.LocalDateTime acknowledgedAt) {
        this.acknowledgedAt = acknowledgedAt;
    }

    public boolean isSilenced() {
        return silenced;
    }

    public void setSilenced(boolean silenced) {
        this.silenced = silenced;
    }

    public java.time.LocalDateTime getCreateTime() {
        return createTime;
    }

    public void setCreateTime(java.time.LocalDateTime createTime) {
        this.createTime = createTime;
    }

    public java.time.LocalDateTime getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(java.time.LocalDateTime updateTime) {
        this.updateTime = updateTime;
    }

    /** 转成前端友好的 Map（驼峰键，时间转字符串，null 值保留）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventId", eventId);
        m.put("category", category == null ? null : category.name());
        m.put("eventType", eventType);
        m.put("severity", severity == null ? null : severity.name());
        m.put("sourceKey", sourceKey);
        m.put("occurrenceCount", occurrenceCount);
        m.put("firstSeenAt", firstSeenAt == null ? null : firstSeenAt.toString());
        m.put("lastSeenAt", lastSeenAt == null ? null : lastSeenAt.toString());
        m.put("title", title);
        m.put("message", message);
        m.put("detailJson", detailJson);
        m.put("suggestedAction", suggestedAction);
        m.put("cameraCode", cameraCode);
        m.put("refPath", refPath);
        m.put("isResolved", isResolved);
        m.put("resolvedBy", resolvedBy);
        m.put("resolvedAt", resolvedAt == null ? null : resolvedAt.toString());
        m.put("resolveComment", resolveComment);
        m.put("acknowledgedBy", acknowledgedBy);
        m.put("acknowledgedAt", acknowledgedAt == null ? null : acknowledgedAt.toString());
        // 三态：未解决 / 处理中 / 已解决（前端据此显示状态列，无需自己推）
        m.put("status", isResolved != null && isResolved == 1 ? "RESOLVED"
                : (acknowledgedAt != null ? "ACKNOWLEDGED" : "OPEN"));
        m.put("silenced", silenced);
        m.put("createTime", createTime == null ? null : createTime.toString());
        m.put("updateTime", updateTime == null ? null : updateTime.toString());
        return Collections.unmodifiableMap(m);
    }
}
