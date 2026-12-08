package com.wms.shared.exception;

/**
 * 异常级别。
 *
 * <p>排序语义（列表默认按「级别优先 + 时间倒序」）：
 * {@code CRITICAL} &gt; {@code HIGH} &gt; {@code WARNING} &gt; {@code INFO}。
 *
 * <p>★ 与旧表 {@code fact_anomaly_alert} 的差异：旧表用 CRITICAL/HIGH/MEDIUM/WARNING/LOW/INFO
 * 六档且混用 {@code severity} / {@code alert_level} 两个列。新表收敛为四档，
 * 迁移映射见 {@code 08_exception_event.sql} 末尾注释。
 */
public enum ExceptionSeverity {

    /** 正在造成数据丢失或产线停摆，必须立刻处理 */
    CRITICAL,

    /** 高危：功能不可用或风险迫近 */
    HIGH,

    /** 警告：需要关注但暂不影响生产 */
    WARNING,

    /** 提示：仅记录 */
    INFO;

    /**
     * 级别排序权重（数值越小越靠前）。
     *
     * <p>SQL 侧用 {@code FIELD(severity,'CRITICAL','HIGH','WARNING','INFO')}，
     * 与本方法语义一致；改枚举顺序时两边都要改。
     */
    public int weight() {
        switch (this) {
            case CRITICAL:
                return 0;
            case HIGH:
                return 1;
            case WARNING:
                return 2;
            default:
                return 3;
        }
    }

    /** 宽松解析：未知值一律兜到 {@link #WARNING}（避免「级别写错反而置顶」）。 */
    public static ExceptionSeverity parse(String raw) {
        if (raw == null) {
            return WARNING;
        }
        String upper = raw.trim().toUpperCase();
        for (ExceptionSeverity s : values()) {
            if (s.name().equals(upper)) {
                return s;
            }
        }
        // 兼容旧表级别
        if ("MEDIUM".equals(upper)) {
            return WARNING;
        }
        if ("LOW".equals(upper)) {
            return INFO;
        }
        return WARNING;
    }
}
