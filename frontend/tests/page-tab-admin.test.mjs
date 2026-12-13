/**
 * 管理员页签配置页纯逻辑测试（2026-12-11）。
 *
 * 锁死三条：
 *   ① 管理端不能像用户端那样静默丢脏行 —— 要留下并标出问题让管理员修；
 *   ② 保存只发白名单字段，绝不把 saving/valid/issues 等前端字段写回后端；
 *   ③ 图标下拉始终来自白名单，脏 icon 作为临时选项出现但校验不通过。
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import {
  PAGE_TAB_ICON_OPTIONS,
  buildTabUpdate,
  iconOptionsFor,
  normalizeAdminTab,
  normalizeAdminTabs,
  validateTabDraft
} from '../src/utils/page-tab-admin.js'

/**
 * 直接读后端 `PageTabController.ICON_WHITELIST`，不在测试里手写一份期望值。
 *
 * ★ 为什么这么写：原先是 `values === 'camera,...,compare'` 手写字符串，
 *   2026-12-12 后端加了 `report`、前端 PAGE_TAB_ICONS 也加了，两边都对，
 *   唯独测试里的期望值没人改 → 测试红了一整天且指向「前后端不一致」，
 *   实际是断言本身过期。读取真源后，后端加图标而前端漏加会立刻报红，
 *   后端加而前端同步加则自动通过 —— 这才是「一致性检查」应有的行为。
 */
function backendIconWhitelist() {
  const file = path.resolve(
    path.dirname(fileURLToPath(import.meta.url)),
    '../../fact-product/src/main/java/com/wms/system/api/PageTabController.java'
  )
  const src = fs.readFileSync(file, 'utf8')
  const m = src.match(/ICON_WHITELIST\s*=\s*Arrays\.asList\(([\s\S]*?)\)\s*;/)
  if (!m) throw new Error('未在 PageTabController 中找到 ICON_WHITELIST')
  return [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]).join(',')
}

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

console.log('=== 管理员页签配置逻辑测试 ===\n')

// ① 管理端保留脏行并标记问题
{
  const good = normalizeAdminTab({
    tabKey: 'camera-status', tabName: ' 相机状态 ', routePath: '/camera-status',
    iconKey: 'camera', sortOrder: '10', isVisible: '1', minRole: 0
  })
  assert('合法行会被 trim 且数字转 Number',
    good.tabName === '相机状态' && good.sortOrder === 10 && good.isVisible === 1 && good.valid)

  const dirty = normalizeAdminTab({
    tabKey: 'bad', tabName: '', routePath: '//evil.com', iconKey: '<script>',
    sortOrder: 'x', isVisible: 9, minRole: 3
  })
  assert('脏行不会被丢弃（管理员能看见并修）', dirty !== null && dirty.tabKey === 'bad')
  assert('脏行标为 invalid', dirty.valid === false && dirty.issues.length >= 3,
    `${dirty.issues.length} 个问题`)
  assert('脏行问题包含名称/路由/图标',
    dirty.issues.some((msg) => msg.includes('名称')) &&
    dirty.issues.some((msg) => msg.includes('路由')) &&
    dirty.issues.some((msg) => msg.includes('白名单')))
  assert('缺 tabKey 的行仍被丢弃', normalizeAdminTab({ tabName: 'A', routePath: '/a' }) === null)
}

// ② 列表排序 / 去重 / configured
{
  const list = normalizeAdminTabs({
    configured: true,
    tabs: [
      { tabKey: 'b', tabName: 'B', routePath: '/b', iconKey: 'chart', sortOrder: 20, isVisible: 1, minRole: 0 },
      { tabKey: 'a', tabName: 'A', routePath: '/a', iconKey: 'camera', sortOrder: 10, isVisible: 1, minRole: 0 },
      { tabKey: 'a', tabName: 'A2', routePath: '/a2', iconKey: 'camera', sortOrder: 30, isVisible: 1, minRole: 0 },
      { tabKey: '', tabName: 'bad', routePath: '/bad', iconKey: 'camera', sortOrder: 1, isVisible: 1, minRole: 0 }
    ]
  })
  assert('按 sortOrder 升序', list.tabs[0].tabKey === 'a' && list.tabs[1].tabKey === 'b')
  assert('同 tabKey 只保留第一条', list.tabs.length === 2 && list.tabs[0].tabName === 'A')
  assert('configured 原样透传', list.configured === true)
  assert('空表仍返回空数组', normalizeAdminTabs({ configured: true, tabs: null }).tabs.length === 0)
}

// ③ 请求体白名单
{
  const row = normalizeAdminTab({
    tabKey: 'daily-report', tabName: '统计日报', routePath: '/daily-report',
    iconKey: 'calendar', sortOrder: 40, isVisible: 1, minRole: 0, remark: '日报'
  })
  row.saving = true
  row.valid = true
  row.issues = []

  const body = buildTabUpdate(row)
  const keys = Object.keys(body).sort().join(',')
  assert('只发送 6 个后端允许字段', keys === 'iconKey,isVisible,minRole,routePath,sortOrder,tabName', keys)
  assert('前端私有字段不会写回后端',
    !('saving' in body) && !('valid' in body) && !('issues' in body) && !('remark' in body))

  const patch = buildTabUpdate({ isVisible: '0', tabName: '  日报  ', unknown: 'x' })
  assert('数字字符串转 Number', patch.isVisible === 0 && typeof patch.isVisible === 'number')
  assert('字符串字段 trim', patch.tabName === '日报')
  assert('未知字段被过滤', !('unknown' in patch))
}

// ④ 图标白名单与脏值选项
{
  const values = PAGE_TAB_ICON_OPTIONS.map((item) => item.value).join(',')
  const expected = backendIconWhitelist()
  assert('图标选项与后端白名单逐项一致（读 PageTabController）', values === expected, values)

  const options = iconOptionsFor('<script>')
  assert('脏 icon 作为临时选项出现在最前', options[0].value === '<script>')
  assert('临时选项提示管理员修改', options[0].label.includes('请修改'))

  const bad = validateTabDraft({ tabName: 'A', routePath: '/a', iconKey: '<script>', sortOrder: 1, minRole: 0, isVisible: 1 })
  assert('脏 icon 校验不通过', bad.some((msg) => msg.includes('白名单')))

  const ok = validateTabDraft({ tabName: 'A', routePath: '/a', iconKey: 'camera', sortOrder: 1, minRole: 0, isVisible: 1 })
  assert('合法草稿无问题', ok.length === 0)
}

console.log(`\n结果：${passed} 通过 / ${failed} 失败`)
process.exit(failed === 0 ? 0 : 1)
