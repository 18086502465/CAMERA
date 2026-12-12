/**
 * 页面页签（顶栏 Tab）配置工具（2026-12-11）
 *
 * 背景：页签原先后端零配置、前端 Layout.vue 写死 7 个 router-link，
 * 现场想藏掉某个页签只能改代码重新发版。现在由 sys_page_tab 表驱动：
 * 改库 → 重新登录 → 生效。
 *
 * 三条铁律（改动前先读）：
 *   ① **图标只认白名单**。icon_key 来自数据库，绝不能直接当 HTML 渲染；
 *      这里用 key → 常量 SVG 字符串的映射，库里写了别的值一律降级默认图标。
 *   ② **表为空 ≠ 全部隐藏**。configured=false 时回退内置默认页签（DEFAULT_PAGE_TABS），
 *      否则老现场升级后表没建起来，用户会看到一片空白导航。
 *   ③ **只在登录时刷新**。页签缓存在 localStorage，刷新页面沿用缓存，
 *      所以「改库后要重新登录」是设计行为，不是 bug。
 */

/** localStorage 键。退出登录时必须清掉，否则换账号会看到上一个角色的页签。 */
export const PAGE_TABS_STORAGE_KEY = 'camera_page_tabs'

/** 图标白名单：key → SVG 内容（不含外层 <svg>）。与后端 PageTabController 的 ICON_WHITELIST 对齐。 */
export const PAGE_TAB_ICONS = {
  camera: '<path d="M15 10l4.5-2.5v9L15 14"/><rect x="3" y="6" width="12" height="12" rx="2"/><circle cx="8" cy="12" r="1.5"/>',
  image: '<rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><polyline points="21 15 16 10 5 21"/>',
  chart: '<path d="M3 3v18h18"/><rect x="7" y="12" width="3" height="5" rx="1"/><rect x="12" y="8" width="3" height="9" rx="1"/><rect x="17" y="5" width="3" height="12" rx="1"/>',
  calendar: '<rect x="3" y="5" width="18" height="16" rx="2"/><path d="M3 9h18M8 3v4M16 3v4"/><rect x="7" y="12" width="4" height="4" rx="1"/>',
  alert: '<path d="M10.3 3.9L1.8 18a2 2 0 001.7 3h17a2 2 0 001.7-3L13.7 3.9a2 2 0 00-3.4 0z"/><path d="M12 9v4M12 17h.01"/>',
  server: '<rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 21h8M12 17v4"/><path d="M6 11l3-3 2 2 4-4 3 3"/>',
  license: '<circle cx="8" cy="15" r="4"/><path d="M10.8 12.2L20 3M17 6l2 2M14 9l2 2"/>',
  // 统计对比（2026-12-11）：左右两根柱 + 中间对比箭头，与 chart（单组柱）区分
  compare: '<path d="M3 3v18h18"/><rect x="7" y="10" width="3" height="7" rx="1"/><rect x="14" y="6" width="3" height="11" rx="1"/><path d="M11 8h2M12 6.5v3"/>',
  // 报表中心（2026-12-12）：文档 + 折线，与 chart（柱）区分
  report: '<path d="M14 3H7a2 2 0 00-2 2v14a2 2 0 002 2h10a2 2 0 002-2V8z"/><path d="M14 3v5h5"/><path d="M8 16l2.5-3 2 2L16 11"/>',
  // 兜底图标（库里出现未知 icon_key 时使用）
  unknown: '<circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16h.01"/>'
}

/** 内置默认页签 —— 仅当后端返回「表未初始化」时使用，正常情况一律以数据库为准。
 *  ★ 2026-12-12：与 14_page_tab.sql 对齐 —— 名称统一为现场友好叫法，
 *    并补上原孤儿页（/dashboard、/cameras），顺序按「总览→设备→图片→分析→报表→对比→告警→系统」。
 *  ★ 2026-12-12 报表中心上线：新增 /report-center，移除 line-analytics / daily-report /
 *    stats-compare 三个旧页签（口径已废止）。旧路由仍然存在，只是不再出现在导航里 ——
 *    直链可达，便于回滚与排查。 */
export const DEFAULT_PAGE_TABS = [
  { tabKey: 'dashboard', tabName: '产线总览', routePath: '/dashboard', iconKey: 'chart', sortOrder: 5 },
  { tabKey: 'camera-status', tabName: '相机在线', routePath: '/camera-status', iconKey: 'camera', sortOrder: 10 },
  // ★ 2026-12-12 合并：原「相机清单」(/cameras) 已整表并入「相机在线」，
  //   两页读同一份 options + summaries、字段几乎完全重复，分两处维护必然口径漂移。
  //   /cameras 路由保留为重定向，仅不再作为页签出现。
  { tabKey: 'stats-images', tabName: '图片记录', routePath: '/stats/images', iconKey: 'image', sortOrder: 20 },
  { tabKey: 'report-center', tabName: '报表中心', routePath: '/report-center', iconKey: 'report', sortOrder: 30 },
  { tabKey: 'exceptions', tabName: '异常告警', routePath: '/exceptions', iconKey: 'alert', sortOrder: 50 },
  { tabKey: 'server-monitor', tabName: '系统运行', routePath: '/server-monitor', iconKey: 'server', sortOrder: 60 },
  { tabKey: 'system-license', tabName: '授权管理', routePath: '/system/license', iconKey: 'license', sortOrder: 70 }
]

/** 取白名单内的 SVG 内容，未知 key 降级为兜底图标（绝不做 HTML 透传）。 */
export function iconSvg(iconKey) {
  const inner = PAGE_TAB_ICONS[iconKey] || PAGE_TAB_ICONS.unknown
  // 只拼接常量白名单里的片段；iconKey 本身不会被写进 HTML
  return '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" '
    + 'stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' + inner + '</svg>'
}

/**
 * 归一化单条页签：丢弃脏数据，避免一条坏配置让整个导航白屏。
 * 返回 null 表示这条不可用。
 */
export function normalizeTab(row) {
  if (!row || typeof row !== 'object') return null
  const tabKey = String(row.tabKey ?? '').trim()
  const routePath = String(row.routePath ?? '').trim()
  const tabName = String(row.tabName ?? '').trim()
  // 路由必须是以单个 / 开头的站内路径；//evil.com 之类会被浏览器当成协议相对 URL
  if (!tabKey || !tabName || !routePath.startsWith('/') || routePath.startsWith('//')) return null
  return {
    tabKey,
    tabName,
    routePath,
    iconKey: String(row.iconKey ?? '').trim() || 'unknown',
    sortOrder: Number.isFinite(Number(row.sortOrder)) ? Number(row.sortOrder) : 0
  }
}

/** 归一化列表：去空、去重（同 tabKey 保留第一条）、按 sortOrder 升序。 */
export function normalizeTabs(list) {
  if (!Array.isArray(list)) return []
  const seen = new Set()
  const out = []
  for (const item of list) {
    const tab = normalizeTab(item)
    if (!tab || seen.has(tab.tabKey)) continue
    seen.add(tab.tabKey)
    out.push(tab)
  }
  return out.sort((a, b) => a.sortOrder - b.sortOrder || a.tabKey.localeCompare(b.tabKey))
}

/**
 * 解析后端响应为最终要渲染的页签数组。
 *
 * @param {{configured?: boolean, tabs?: Array}} payload 接口 data
 * @returns {Array} 页签数组（可能是空数组 —— 管理员把页签全隐藏了）
 */
export function resolveTabs(payload) {
  const tabs = normalizeTabs(payload && payload.tabs)
  const configured = !!(payload && payload.configured)
  if (!configured) return normalizeTabs(DEFAULT_PAGE_TABS)
  return tabs
}

/** 读本地缓存；无缓存返回 null（区别于「缓存了空数组」）。 */
export function readStoredTabs(storage) {
  const store = storage || (typeof localStorage !== 'undefined' ? localStorage : null)
  if (!store) return null
  try {
    const raw = store.getItem(PAGE_TABS_STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw)
    const tabs = normalizeTabs(parsed && parsed.tabs)
    return { configured: !!(parsed && parsed.configured), tabs }
  } catch {
    return null
  }
}

/** 写本地缓存。 */
export function writeStoredTabs(payload, storage) {
  const store = storage || (typeof localStorage !== 'undefined' ? localStorage : null)
  if (!store) return
  try {
    store.setItem(PAGE_TABS_STORAGE_KEY, JSON.stringify({
      configured: !!(payload && payload.configured),
      tabs: normalizeTabs(payload && payload.tabs),
      fetchedAt: Date.now()
    }))
  } catch {
    // 隐私模式 / 配额满：页签退化为本次会话内存态，不影响使用
  }
}

/** 清本地缓存（退出登录、或接口判定未初始化时调用）。 */
export function clearStoredTabs(storage) {
  const store = storage || (typeof localStorage !== 'undefined' ? localStorage : null)
  if (!store) return
  try {
    store.removeItem(PAGE_TABS_STORAGE_KEY)
  } catch {
    // ignore
  }
}
