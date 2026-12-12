import request from '../utils/request'

/**
 * 告警 API（2026-12-12 新增）。
 *
 * <p><b>为什么单独建文件</b>：{@code Dashboard.vue} 原直接 {@code import request}
 * 调 {@code /alerts/active}，绕过 api 层 —— 违反规范 N3 §5。
 * 绕过 api 层的代价是「改后端路径时查不全调用方」，因为 grep 端点路径找不到页面里的字面量。</p>
 */

/**
 * 当前活跃告警。
 *
 * <p>返回 axios response（未解包），与项目其它 api 模块一致；
 * 调用方按 {@code res.data?.data || res.data} 取。保持原始形状是为了不改
 * Dashboard 的解包逻辑（该页兼容两种后端返回形态）。</p>
 */
export function getActiveAlerts() {
  return request({
    url: '/alerts/active',
    method: 'get'
  })
}
