/**
 * 管理员「页面页签配置」页面的纯逻辑工具（2026-12-11）。
 *
 * 与 utils/page-tabs.js 的区别：
 * - page-tabs.js 服务**普通用户导航**：脏数据直接丢弃，保证不白屏、不跳外站；
 * - 本文件服务**管理员配置**：脏行必须留下来让管理员看见并修好，所以只标记
 *   valid/issues，不静默丢弃；保存时只发送白名单字段，避免把缓存标记等
 *   前端私有字段写回后端。
 */
import { PAGE_TAB_ICONS } from './page-tabs.js'

const ICON_LABELS = {
  camera: '相机',
  image: '图片',
  chart: '图表',
  calendar: '日历',
  alert: '告警',
  server: '服务器',
  license: '授权'
}

/** 图标下拉选项（与后端 PageTabController.ICON_WHITELIST 同源：取出 unknown 之外的白名单键）。 */
export const PAGE_TAB_ICON_OPTIONS = Object.keys(PAGE_TAB_ICONS)
  .filter((key) => key !== 'unknown')
  .map((value) => ({ value, label: ICON_LABELS[value] || value }))

const trimmed = (value) => (value == null ? '' : String(value).trim())
const isRole = (value) => Number(value) === 0 || Number(value) === 1
const isOrder = (value) => Number.isFinite(Number(value))

/**
 * 归一化管理端单行。
 *
 * 注意：**不丢弃非法行**。与用户端 normalizeTab 相反，这里把问题暴露在
 * issues 里让管理员能看见、能修；只有 tabKey 缺失时才会被过滤（后端靠它定位行）。
 */
export function normalizeAdminTab(row) {
  if (!row || typeof row !== 'object') return null

  const tabKey = trimmed(row.tabKey)
  if (!tabKey) return null

  const tabName = trimmed(row.tabName)
  const routePath = trimmed(row.routePath)
  const iconKey = trimmed(row.iconKey) || 'unknown'
  const sortOrder = isOrder(row.sortOrder) ? Number(row.sortOrder) : 0
  const isVisible = isRole(row.isVisible) ? Number(row.isVisible) : 1
  const minRole = isRole(row.minRole) ? Number(row.minRole) : 0

  const tab = {
    tabKey,
    tabName,
    routePath,
    iconKey,
    sortOrder,
    isVisible,
    minRole,
    remark: trimmed(row.remark),
    valid: true,
    issues: [],
    saving: false
  }
  tab.issues = validateTabDraft(tab)
  tab.valid = tab.issues.length === 0
  return tab
}

/** 归一化管理端列表并校验；按 sortOrder 升序展示，便于对齐全站导航顺序。 */
export function normalizeAdminTabs(payload) {
  const data = payload && typeof payload === 'object' ? payload : {}
  const rows = Array.isArray(data.tabs) ? data.tabs : []
  const seen = new Set()
  const tabs = []

  rows.forEach((raw) => {
    const tab = normalizeAdminTab(raw)
    if (!tab || seen.has(tab.tabKey)) return
    seen.add(tab.tabKey)
    tabs.push(tab)
  })

  tabs.sort((a, b) => a.sortOrder - b.sortOrder || a.tabKey.localeCompare(b.tabKey))
  return { configured: !!data.configured, tabs }
}

/** 校验可编辑字段，返回中文问题列表（空数组表示可保存）。 */
export function validateTabDraft(tab) {
  const issues = []
  const draft = tab || {}

  if (!trimmed(draft.tabName)) issues.push('页签名称不能为空')

  const route = trimmed(draft.routePath)
  if (!route.startsWith('/') || route.startsWith('//')) {
    issues.push('路由必须以单个 / 开头，例如 /camera-status')
  }

  const icon = trimmed(draft.iconKey)
  if (!icon || !Object.prototype.hasOwnProperty.call(PAGE_TAB_ICONS, icon)) {
    issues.push('图标不在白名单内，请从下拉框重新选择')
  }

  if (!isOrder(draft.sortOrder)) issues.push('排序必须是数字')
  if (!isRole(draft.minRole)) issues.push('最低角色只能是 0 或 1')
  if (!isRole(draft.isVisible)) issues.push('显示状态只能是 0 或 1')

  return issues
}

/**
 * 生成 PUT /page-tabs/{tabKey} 的请求体。
 *
 * 只发送后端允许的 6 个字段；调用方传什么就改什么，未传字段保持后端原值。
 */
export function buildTabUpdate(patch) {
  const body = {}
  const source = patch && typeof patch === 'object' ? patch : {}

  if (Object.prototype.hasOwnProperty.call(source, 'isVisible')) body.isVisible = Number(source.isVisible)
  if (Object.prototype.hasOwnProperty.call(source, 'minRole')) body.minRole = Number(source.minRole)
  if (Object.prototype.hasOwnProperty.call(source, 'sortOrder')) body.sortOrder = Number(source.sortOrder)

  ;['tabName', 'routePath', 'iconKey'].forEach((key) => {
    if (Object.prototype.hasOwnProperty.call(source, key)) body[key] = trimmed(source[key])
  })

  return body
}

/** 编辑弹窗里的图标选项：白名单 + 当前脏值（标红让管理员必须改掉）。 */
export function iconOptionsFor(currentIconKey) {
  const options = PAGE_TAB_ICON_OPTIONS.map((item) => ({ ...item }))
  const current = trimmed(currentIconKey)
  if (current && current !== 'unknown' && !options.some((item) => item.value === current)) {
    options.unshift({ value: current, label: `未知图标（原值：${current}，请修改）` })
  }
  return options
}
