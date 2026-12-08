import request from '../utils/request'

/**
 * 告警规则 API（2026-12-08 规则入表）。
 *
 * 阈值 / 启停 / 静默窗口统一存 sys_alert_rule：现场改规则只改数据、不改代码。
 * 读接口登录即可；写接口需要 ADMIN（后端 SecurityConfig + @PreAuthorize 双保险）。
 */

/** 规则列表，含 silencedNow（当前是否处于静默窗口） */
export function getAlertRules() {
  return request.get('/v1/alert-rules')
}

/** 规则概览：{ total, enabled, silencedNow } */
export function getAlertRuleStatus() {
  return request.get('/v1/alert-rules/status')
}

/** 改阈值 / 静默窗口。data 可含：enabled, thresholdJson, silenceEnabled, silenceStart, silenceEnd */
export function updateAlertRule(ruleKey, data) {
  return request.put(`/v1/alert-rules/${encodeURIComponent(ruleKey)}`, data)
}

/** 一键启停。data: { enabled: boolean } */
export function toggleAlertRule(ruleKey, enabled) {
  return request.post(`/v1/alert-rules/${encodeURIComponent(ruleKey)}/toggle`, { enabled })
}
