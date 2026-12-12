/**
 * 色值守护测试（2026-12-12 第二轮评审补充）
 *
 * 为什么需要这份测试而不是只靠 ESLint：
 *   ESLint 的 `no-restricted-syntax` 只解析 `<script>`，**完全看不到 `<template>`**。
 *   上一轮收敛后仍有 17 处 `style="color:#ef4444"` / `:style="{ color: '#22c55e' }"`
 *   藏在模板里，规则一条都没报。模板内联样式同样能写 `var(--color-*)`，
 *   没有任何理由留 hex 字面量。
 *
 * 分四档检查，档位不同、要求不同：
 *   ① 模板内联（硬性 0）—— 已全部令牌化，禁止回潮
 *   ② 脚本块（硬性 0）—— ECharts 色值一律取 chart-palette
 *   ③ 业务 JS（硬性 0，白名单除外）—— 白名单是「定义处」与「Element 生态色」
 *   ④ 样式块（上限 60，只许降不许升）—— 存量未收敛部分用天花板冻结，
 *      改动一旦让数字变大就失败，与人肉记忆无关
 *
 * 运行：npm test（node --test tests/*.test.mjs）
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'src')
const HEX = /#[0-9a-fA-F]{3,8}\b/g

/** 样式块存量天花板：只许降不许升。降了就同步改这个数字。 */
const STYLE_HEX_CEILING = 51

/** 允许出现 hex 的业务 JS，以及为什么允许 */
const JS_ALLOWLIST = new Map([
  ['styles/chart-palette.js', '图表调色板定义处（ECharts 不认 CSS 变量，必须 hex）'],
  ['utils/message.js', 'Element 生态色（#f56c6c/#67c23a/#e6a23c），与 --color-* 取值不等，映射会改视觉']
])

/** 允许出现 hex 的 CSS，以及为什么允许 */
const CSS_ALLOWLIST = new Map([
  ['styles/tokens.css', '设计令牌定义处']
])

let passed = 0
let failed = 0

function assert(name, ok, detail) {
  if (ok) {
    passed++
    console.log(`  ✓ ${name}${detail ? ' → ' + detail : ''}`)
  } else {
    failed++
    console.log(`  ✗ ${name}${detail ? ' → ' + detail : ''}`)
  }
}

function walk(dir) {
  const out = []
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) out.push(...walk(full))
    else out.push(full)
  }
  return out
}

function count(text) {
  return (text.match(HEX) || []).length
}

/**
 * 按标签配对深度取出**最外层**块。
 *
 * ★ 不能用 `/<template>(.*?)<\/template>/`：古地表格列里的
 *   `<template #default="{ row }">` 也是 `</template>` 结尾，非贪婪正则会
 *   在第一个嵌套槽位上截断，导致块后半段完全不被检查 ——
 *   这正是 2026-12-12 首轮收敛漏掉 13 处模板色值的根因
 *   （当时统计出「模板 0 处」，实际上是只看了每个文件的前半段）。
 */
function outermost(text, tag) {
  const re = new RegExp(`<${tag}(?=[\\s>])|</${tag}>`, 'g')
  let start = null
  let depth = 0
  for (const m of text.matchAll(re)) {
    if (m[0].startsWith('</')) {
      depth--
      if (depth === 0 && start !== null) return text.slice(start, m.index + m[0].length)
    } else {
      if (depth === 0) start = m.index
      depth++
    }
  }
  return null
}

/**
 * 取 `<script>` / `<style>` 块内容。
 *
 * 这里刻意用**非贪婪**正则而非深度配对：这两类标签不存在嵌套，
 * 非贪婪足够；反过来用深度配对会被 CSS 注释里出现的 `<style>` 字样骗到
 * （ConfigView.vue 的注释里就写了 "组件自身的 <style> 里从未定义这两个类名"），
 * 计数只增不减 → 该块的色值全部漏检。深度配对只用于 `<template>`（有嵌套槽位）。
 */
function blocks(text, tag) {
  const re = new RegExp(`<${tag}[^>]*>([\\s\\S]*?)</${tag}>`, 'g')
  return [...text.matchAll(re)].map(m => m[1])
}

function rel(p) {
  return path.relative(ROOT, p).split(path.sep).join('/')
}

/** 收集违规位置（文件:行 + 片段），用于直接定位改哪一行 */
function collect(violations, file, text, filter) {
  text.split('\n').forEach((line, i) => {
    if (!filter(line)) return
    const hits = line.match(HEX)
    if (hits) violations.push(`${file}:${i + 1}  ${hits.join(',')}  ${line.trim().slice(0, 80)}`)
  })
}

const files = walk(ROOT)
const vueFiles = files.filter(f => f.endsWith('.vue'))
const jsFiles = files.filter(f => f.endsWith('.js'))
const cssFiles = files.filter(f => f.endsWith('.css'))

// ① 模板内联
{
  const bad = []
  for (const f of vueFiles) {
    const text = fs.readFileSync(f, 'utf8')
    for (const tpl of [outermost(text, 'template')].filter(Boolean)) collect(bad, rel(f), tpl, () => true)
  }
  assert(
    '模板内联无 hex 色值（用 var(--color-*)）',
    bad.length === 0,
    bad.length ? `${bad.length} 处\n      ${bad.slice(0, 6).join('\n      ')}` : '0 处'
  )
}

// ② 脚本块（ECharts 必须走 chart-palette）
{
  const bad = []
  for (const f of vueFiles) {
    const text = fs.readFileSync(f, 'utf8')
    for (const scr of blocks(text, 'script')) collect(bad, rel(f), scr, () => true)
  }
  assert(
    '脚本块无 hex 色值（ECharts 取 chart-palette）',
    bad.length === 0,
    bad.length ? `${bad.length} 处\n      ${bad.slice(0, 6).join('\n      ')}` : '0 处'
  )
}

// ③ 业务 JS
{
  const bad = []
  for (const f of jsFiles) {
    if (JS_ALLOWLIST.has(rel(f))) continue
    collect(bad, rel(f), fs.readFileSync(f, 'utf8'), () => true)
  }
  assert(
    '业务 JS 无 hex 色值（白名单：调色板定义、Element 生态色）',
    bad.length === 0,
    bad.length ? `${bad.length} 处\n      ${bad.slice(0, 6).join('\n      ')}` : '0 处'
  )
}

// ④ 独立 CSS 文件（除令牌定义处）
{
  const bad = []
  for (const f of cssFiles) {
    if (CSS_ALLOWLIST.has(rel(f))) continue
    collect(bad, rel(f), fs.readFileSync(f, 'utf8'), () => true)
  }
  assert(
    '独立 CSS 文件无 hex 色值（白名单：tokens.css）',
    bad.length === 0,
    bad.length ? `${bad.length} 处\n      ${bad.slice(0, 6).join('\n      ')}` : '0 处'
  )
}

// ⑤ 样式块天花板
{
  let total = 0
  const perFile = []
  for (const f of vueFiles) {
    const text = fs.readFileSync(f, 'utf8')
    let n = 0
    for (const sty of blocks(text, 'style')) n += count(sty)
    if (n) perFile.push(`${rel(f)} ${n}`)
    total += n
  }
  assert(
    `样式块 hex 不超过天花板 ${STYLE_HEX_CEILING}（只许降不许升）`,
    total <= STYLE_HEX_CEILING,
    `${total} 处（余量 ${STYLE_HEX_CEILING - total}）`
  )
  if (total) console.log(`    存量分布：${perFile.join(' | ')}`)
  if (total < STYLE_HEX_CEILING) {
    console.log(`    ↑ 已低于天花板，请把 STYLE_HEX_CEILING 改成 ${total} 锁死当前水位`)
  }
}

// ⑥ 令牌守卫：新增的 var(--color-*) 必须真的有定义
{
  const tokens = fs.readFileSync(path.join(ROOT, 'styles/tokens.css'), 'utf8')
  const defined = new Set([...tokens.matchAll(/(--color-[\w-]+)\s*:/g)].map(m => m[1]))
  const used = new Set()
  for (const f of [...vueFiles, ...jsFiles, ...cssFiles]) {
    if (rel(f) === 'styles/tokens.css') continue
    for (const m of fs.readFileSync(f, 'utf8').matchAll(/var\((--color-[\w-]+)/g)) used.add(m[1])
  }
  const missing = [...used].filter(t => !defined.has(t)).sort()
  assert(
    '引用的 --color-* 都有定义（防拼写错，拼错会静默失效）',
    missing.length === 0,
    missing.length ? missing.join(', ') : `${used.size} 个引用全部命中`
  )
}

console.log(`\n结果：${passed} 通过 / ${failed} 失败`)
process.exit(failed === 0 ? 0 : 1)
