package com.wms.shared.exception;

import java.util.Map;

/**
 * 异常事件上报端口（接口定义在<b>消费方</b>侧的共享内核）。
 *
 * <p><b>为什么放在 shared 而不是某个业务域</b>：三类异常分别由 {@code system}（脚本/巡检）、
 * {@code device}（心跳链路）、{@code defect}（上传链路）写入。若把接口放进任一业务域，
 * 另外两个域注入它就会撞 ArchUnit 铁律①（跨域不得依赖他人 infra）。
 * 放在 shared 则三个域都只依赖共享内核，铁律②（shared 不得反向依赖业务域）也满足。
 *
 * <p><b>去重语义</b>（实现见 {@code ExceptionEventRepository}）：
 * <pre>
 * report(...)
 *   ├─ 命中 (source_key, event_type) 且该行未解决
 *   │    → occurrence_count+1、last_seen_at=NOW()、刷新 message/detail/severity
 *   ├─ 命中但该行已解决（问题复发）
 *   │    → 原地重新打开：is_resolved=0、清空 resolved_ 与 acknowledged_ 各列、
 *   │      first_seen_at 与 occurrence_count 按新一轮重新计时
 *   └─ 未命中 → INSERT 新行
 * </pre>
 * 用唯一键 + {@code INSERT ... ON DUPLICATE KEY UPDATE} 实现，而不是
 * 「SELECT 再 UPDATE」—— 避免脚本里踩过的 {@code ROW_COUNT()} 语义坑
 * （它返回实际修改行数而非匹配行数）。
 *
 * <p><b>★ 2026-12-11 变更</b>：唯一键由 {@code (source_key, event_type, is_resolved)}
 * 改为 {@code (source_key, event_type)}。旧键会让「未解决转已解决」撞历史已解决行，
 * 导致 {@link #markRecovered} 永远失败、告警无法自动解除。代价是不再保留历史周期时间线。
 *
 * <p><b>所有方法都不允许抛异常</b>：异常上报是「旁路」，绝不能因为写告警失败
 * 而让心跳 / 上传主流程失败。实现内部吞掉 {@code DataAccessException} 并记 WARN。
 */
public interface ExceptionEventPort {

    /**
     * 上报一条异常事件（自动去重累加）。
     *
     * @param category        大类（决定前端 tab）
     * @param eventType       细分类型（如 {@code IMAGE_CONTENT_INVALID}）
     * @param severity        级别
     * @param sourceKey       去重键（同一对象同一类型合并），如 {@code camera:DA6560407}
     * @param title           一句话标题（列表主列，≤200）
     * @param message         正文（关键信息放前 500 字，≤2000）
     * @param detail          结构化上下文（可空；值会被序列化成 detail_json）
     * @param suggestedAction 建议处理措施（可空）
     * @param cameraCode      关联相机编码（CAMERA / IMAGE 类必填，SERVER 类可空）
     * @param refPath         关联样本或日志路径（可空）
     * @return 事件 ID；写入失败返回 {@code null}（调用方不应依赖它做业务判断）
     */
    Long report(ExceptionCategory category,
                String eventType,
                ExceptionSeverity severity,
                String sourceKey,
                String title,
                String message,
                Map<String, Object> detail,
                String suggestedAction,
                String cameraCode,
                String refPath);

    /**
     * 带静默标记的上报（2026-12-08 规则入表后新增）。
     *
     * <p>静默期间事件<b>照常入库</b>，只是标记 {@code is_silenced=1}，页面显示「静默中」。
     * default 实现委托给原方法（忽略标记），保证已有的测试桩与调用方无需改动。
     *
     * @param silenced 是否处于静默窗口
     */
    default Long report(ExceptionCategory category,
                        String eventType,
                        ExceptionSeverity severity,
                        String sourceKey,
                        String title,
                        String message,
                        Map<String, Object> detail,
                        String suggestedAction,
                        String cameraCode,
                        String refPath,
                        boolean silenced) {
        return report(category, eventType, severity, sourceKey, title, message,
                detail, suggestedAction, cameraCode, refPath);
    }

    /**
     * 自动解除某类异常（配对事件成功后调用）。
     *
     * <p>与 {@link #resolve} 的区别：自动解除<b>不记录处理人</b>，用于「水位回落」
     * 「心跳恢复」这类系统自己知道已经好了的场景。
     *
     * @param sourceKey 去重键
     * @param eventType 细分类型
     * @return 实际解除的条数（0 表示本来就没有未解决事件）
     */
    int markRecovered(String sourceKey, String eventType);

    /**
     * 人工标记已解决。
     *
     * @param eventId 事件 ID
     * @param by      处理人
     * @param comment 处理说明
     * @return 是否成功（事件不存在或已解决返回 {@code false}）
     */
    boolean resolve(Long eventId, String by, String comment);
}
