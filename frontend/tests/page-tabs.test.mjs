/**
 * 页面页签配置化单元测试（2026-12-11）。
 *
 * 回归背景：页签原先写死在 Layout.vue，现在由 sys_page_tab 表驱动。
 * 一旦归一化/回退逻辑写错，现场会直接「导航栏空白」或「点了跳到外站」，
 * 所以这里锁死四条：
 *   ① 表未初始化（configured=false）→ 回退内置 7 个默认页签，绝不空白；
 *   ② 表已配置但全隐藏（configured=true + 空数组）→ 返回空，不能又被放出来；
 *   ③ 脏数据（缺字段 / //evil.com / javascript: 协议）必须被丢弃；
 *   ④ icon_key 只走白名单常量映射，库里的字符串绝不进入 HTML。
 *
 * 运行：node frontend/tests/page-tabs.test.mjs
 */
import {
  DEFAULT_PAGE_TABS,
  PAGE_TABS_STORAGE_KEY,
  iconSvg,
  normalizeTab,
  normalizeTabs,
  readStoredTabs,
  resolveTabs,
  writeStoredTabs,
  clearStoredTabs
} from '../src/utils/page-tabs.js'

let failed = 0
let passed = 0

function assert(name, ok, detail) {
  if (ok) {
    passed++
    console.log(`  ✓ ${name}${detail ? ' → ' + detail : ''}`)
  } else {
    failed++
    console.log(`  ✗ ${name}${detail ? ' → ' + detail : ''}`)
  }
}

function fakeStorage() {
  const map = new Map()
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    _dump: () => Object.fromEntries(map)
  }
}

console.log('=== 页面页签配置单元测试 ===\n')

// ① 非法行必须被丢弃
{
  assert('缺 tabName 的行被丢弃', normalizeTab({ tabKey: 'a', routePath: '/a' }) === null)
  assert('缺 tabKey 的行被丢弃', normalizeTab({ tabName: 'A', routePath: '/a' }) === null)
  assert('相对路径被丢弃', normalizeTab({ tabKey: 'a', tabName: 'A', routePath: 'a/b' }) === null)
  assert('协议相对地址 //evil.com 被丢弃',
    normalizeTab({ tabKey: 'a', tabName: 'A', routePath: '//evil.com' }) === null)
  assert('javascript: 伪协议被丢弃',
    normalizeTab({ tabKey: 'a', tabName: 'A', routePath: 'javascript:alert(1)' }) === null)
  const ok = normalizeTab({ tabKey: ' a ', tabName: ' A ', routePath: '/a', iconKey: 'camera' })
  assert('合法行会被 trim', ok.tabKey === 'a' && ok.tabName === 'A' && ok.iconKey === 'camera')
  assert('sortOrder 非法时回落到 0',
    normalizeTab({ tabKey: 'a', tabName: 'A', routePath: '/a', sortOrder: 'x' }).sortOrder === 0)
}

// ② 去重 + 排序
{
  const tabs = normalizeTabs([
    { tabKey: 'b', tabName: 'B', routePath: '/b', sortOrder: 20 },
    { tabKey: 'a', tabName: 'A', routePath: '/a', sortOrder: 10 },
    { tabKey: 'a', tabName: 'A2', routePath: '/a2', sortOrder: 30 },
    { tabKey: '', tabName: 'bad', routePath: '/bad' }
  ])
  assert('按 sortOrder 升序', tabs[0].tabKey === 'a' && tabs[1].tabKey === 'b')
  assert('同 tabKey 只保留第一条', tabs[0].tabName === 'A' && tabs.length === 2)
  assert('非数组输入返回空数组', normalizeTabs(null).length === 0 && normalizeTabs('x').length === 0)
}

// ③ 回退语义：空表回默认，全隐藏保持空
{
  const fallback = resolveTabs({ configured: false, tabs: [] })
  assert('表未初始化 → 回退内置默认页签', fallback.length === DEFAULT_PAGE_TABS.length,
    `${fallback.length} 个`)
  // 2026-12-12 页签重排：总览在前（产线总览 → 设备 → 图片 → 分析 → 报表 → 对比 → 告警 → 系统）
  assert('默认页签第一项是产线总览', fallback[0].tabKey === 'dashboard')
  assert('默认页签第二项是相机在线', fallback[1].tabKey === 'camera-status')

  const hiddenAll = resolveTabs({ configured: true, tabs: [] })
  assert('已配置但全部隐藏 → 保持空（不能又放出默认）', hiddenAll.length === 0)

  const custom = resolveTabs({
    configured: true,
    tabs: [{ tabKey: 'daily-report', tabName: '统计日报', routePath: '/daily-report', iconKey: 'calendar', sortOrder: 10 }]
  })
  assert('已配置 → 只返回配置项', custom.length === 1 && custom[0].tabKey === 'daily-report')

  assert('缺 configured 字段按未配置处理（老接口兼容）',
    resolveTabs({ tabs: [] }).length === DEFAULT_PAGE_TABS.length)
}

// ④ 图标白名单
{
  const known = iconSvg('camera')
  assert('白名单图标渲染为 svg', known.startsWith('<svg') && known.includes('<path'))
  assert('未知 icon_key 降级兜底图标', iconSvg('../../etc/passwd').includes('circle'))
  assert('库里的字符串不会进入 HTML', !iconSvg('<script>alert(1)</script>').includes('script'))
}

// ⑤ 本地缓存读写
{
  const store = fakeStorage()
  assert('无缓存返回 null', readStoredTabs(store) === null)

  writeStoredTabs({ configured: true, tabs: [{ tabKey: 'a', tabName: 'A', routePath: '/a', sortOrder: 1 }] }, store)
  const read = readStoredTabs(store)
  assert('写入后可读出', read && read.tabs.length === 1 && read.tabs[0].tabKey === 'a')
  assert('configured 标记一并持久化', read.configured === true)

  writeStoredTabs({ configured: true, tabs: [] }, store)
  const empty = readStoredTabs(store)
  assert('缓存空数组与"无缓存"可区分', empty && empty.tabs.length === 0)

  store.setItem(PAGE_TABS_STORAGE_KEY, '{bad json')
  assert('缓存损坏不抛错，按无缓存处理', readStoredTabs(store) === null)

  store.setItem(PAGE_TABS_STORAGE_KEY, JSON.stringify({
    configured: true,
    tabs: [{ tabKey: 'x', tabName: 'X', routePath: '//evil.com' }]
  }))
  const sanitized = readStoredTabs(store)
  assert('缓存被篡改为外站地址时同样过滤', sanitized && sanitized.tabs.length === 0)

  clearStoredTabs(store)
  assert('clearStoredTabs 清空缓存（退出登录）', readStoredTabs(store) === null)
}

console.log(`\n结果：${passed} 通过 / ${failed} 失败`)
process.exit(failed === 0 ? 0 : 1)
