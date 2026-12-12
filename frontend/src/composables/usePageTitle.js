/**
 * 页面标题 = 顶部页签名称（2026-12-12 统一）
 * ============================================================
 * 现场问题：页签叫「生产日报」，页面里写「产线统计日报」；页签「相机在线」，
 * 页面里写「相机状态」。用户每切一次页都要在脑子里做一次名称映射。
 *
 * 根因是两处真源：`sys_page_tab.tab_name`（管理员可改）与各页面写死的 `<h2>`。
 * 这里把页面标题改为**从页签配置反查**，页面不再自带一套叫法：
 *   · 命中页签 → 用 tabName（改库 → 重新登录 → 页签和标题一起变）；
 *   · 未命中（如 /cameras/:id 详情页）→ 用调用方给的 fallback，再退回 meta.title。
 *
 * 顺带接管 document.title：此前全站没有设置过，浏览器标签页恒为 index.html 的标题。
 */
import { computed, watchEffect } from 'vue'
import { useRoute } from 'vue-router'
import { useUserStore } from '../stores/user'
import { DEFAULT_PAGE_TABS, readStoredTabs } from '../utils/page-tabs'

const SITE_NAME = '产线缺陷在线AI检测系统'
const normalizePath = (p) => {
  const s = String(p || '').trim()
  if (!s) return '/'
  const noQuery = s.split('?')[0].split('#')[0]
  return noQuery.replace(/\/+$/, '') || '/'
}

/**
 * @param {string} [fallback] 该路由不在页签里时使用的标题（如「相机详情」）
 * @returns {{title: import('vue').ComputedRef<string>, tab: import('vue').ComputedRef<object|null>}}
 */
export function usePageTitle(fallback = '') {
  const route = useRoute()
  const store = useUserStore()

  // 页签来源优先级：登录时拉到的 store → 本地缓存 → 内置默认。
  // 三者都为空（管理员全隐藏）时才落回 fallback，避免标题变成空白。
  const tabs = computed(() => {
    const fromStore = store.pageTabs
    if (Array.isArray(fromStore) && fromStore.length) return fromStore
    const stored = readStoredTabs()
    if (stored && Array.isArray(stored.tabs) && stored.tabs.length) return stored.tabs
    return DEFAULT_PAGE_TABS
  })

  const tab = computed(() => {
    const path = normalizePath(route.path)
    return tabs.value.find((t) => normalizePath(t.routePath) === path) || null
  })

  const title = computed(() => tab.value?.tabName || fallback || route.meta?.title || SITE_NAME)

  watchEffect(() => {
    document.title = title.value ? `${title.value} · ${SITE_NAME}` : SITE_NAME
  })

  return { title, tab }
}
