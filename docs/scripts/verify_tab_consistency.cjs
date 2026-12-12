/**
 * 页签（tab）视觉一致性回归（2026-12-12）
 *
 * 目标：四套页签实现共用一套度量
 *   font-size 14 / line-height 20 / 左右内边距 16 / 字重 500（激活 600）
 *
 * 覆盖：
 *   顶栏页签   .tb-item
 *   异常分类   .el-tabs__item（Element 首个页签 padding-left:0 属对齐需要，单独放行）
 *   报表中心   .tab（标题 .tab-name）
 *   产线日报   .scope-tab（实心胶囊，激活态白字属设计）
 *
 * 用法：BASE_URL=http://10.2.77.72:8091 node verify_tab_consistency.cjs
 */
const p = require('puppeteer-core')
const { resolveChrome, login } = require('./browser-helper.cjs')
const fs = require('fs')
const path = require('path')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const OUT = process.env.OUT || 'D:/050_camera项目/031_45344camera_代码/shots-tabs-20261212'
const PRIMARY = 'rgb(37, 99, 235)'

const PAGES = [
  { url: '/camera-status', name: '相机在线', mode: 'nav', label: '顶栏页签' },
  { url: '/exceptions', name: '异常告警', mode: 'eltabs', label: '分类页签' },
  { url: '/report-center', name: '报表中心', mode: 'report', label: '报表页签' },
  { url: '/daily-report', name: '产线日报', mode: 'pill', label: '产线页签' }
]

const COLORS = {
  nav: { idle: 'rgb(51, 65, 85)', active: PRIMARY },
  eltabs: { idle: 'rgb(51, 65, 85)', active: PRIMARY },
  report: { idle: 'rgb(51, 65, 85)', active: PRIMARY },
  // 日报是实心胶囊：激活态白字、空闲态深灰字
  pill: { idle: 'rgb(51, 65, 85)', active: 'rgb(255, 255, 255)' }
}

const probe = (mode) => {
  const pick = (el, padEl, activeEl) => {
    const cs = getComputedStyle(el)
    const ps = getComputedStyle(padEl)
    return {
      text: (el.textContent || '').trim().slice(0, 14).replace(/\s+/g, ' '),
      active: activeEl.classList.contains('active') || activeEl.classList.contains('is-active'),
      fontSize: cs.fontSize,
      lineHeight: cs.lineHeight,
      fontWeight: cs.fontWeight,
      color: cs.color,
      paddingLeft: ps.paddingLeft,
      paddingRight: ps.paddingRight,
      height: Math.round(activeEl.getBoundingClientRect().height)
    }
  }
  if (mode === 'nav') return [...document.querySelectorAll('.tb-item')].map(n => pick(n, n, n))
  if (mode === 'eltabs') return [...document.querySelectorAll('.el-tabs__item')].map(n => pick(n, n, n))
  if (mode === 'report') return [...document.querySelectorAll('.tab')].map(n => pick(n.querySelector('.tab-name') || n, n, n))
  return [...document.querySelectorAll('.scope-tab')].map(n => pick(n, n, n))
}

;(async () => {
  if (!fs.existsSync(OUT)) fs.mkdirSync(OUT, { recursive: true })
  const browser = await p.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 1 })
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded', timeout: 60000 })
  await login(page, 'admin', 'admin123')

  const rows = []
  let failed = 0

  for (const item of PAGES) {
    await page.goto(`${BASE}${item.url}`, { waitUntil: 'domcontentloaded', timeout: 60000 })
    await new Promise(r => setTimeout(r, item.url === '/report-center' ? 3500 : 2200))
    const list = await page.evaluate(probe, item.mode)
    const problems = []

    if (!list.length) problems.push('未找到页签元素')

    const idle = list.filter(s => !s.active)
    const active = list.find(s => s.active)

    for (const s of list) {
      if (s.fontSize !== '14px') problems.push(`「${s.text}」字号 ${s.fontSize}`)
      if (s.lineHeight !== '20px') problems.push(`「${s.text}」行高 ${s.lineHeight}`)
      if (!s.active && s.fontWeight !== '500') problems.push(`「${s.text}」空闲字重 ${s.fontWeight}`)
      if (s.active && s.fontWeight !== '600') problems.push(`「${s.text}」激活字重 ${s.fontWeight}`)
    }
    // 异常分类页签沿用 Element 的「首项贴左、末项贴右」：首项文字与卡片正文左对齐，
    // 末项右内边距归零，均属容器对齐需要；标签之间的间距仍是 16+16=32px。
    const paddingOk = list.every((s, i) => {
      const leftOk = s.paddingLeft === '16px' || (i === 0 && item.mode === 'eltabs' && s.paddingLeft === '0px')
      const rightOk = s.paddingRight === '16px' ||
        (i === list.length - 1 && item.mode === 'eltabs' && s.paddingRight === '0px')
      return leftOk && rightOk
    })
    if (!paddingOk) {
      problems.push(`左右内边距 ` + list.map(s => `${s.paddingLeft}/${s.paddingRight}`).join(', '))
    }
    if (idle.length) {
      const badIdle = idle.find(s => s.color !== COLORS[item.mode].idle)
      if (badIdle) problems.push(`空闲色 ${badIdle.color}`)
    }
    if (active && active.color !== COLORS[item.mode].active) {
      problems.push(`激活色 ${active.color}`)
    }

    rows.push({ page: item.name, label: item.label, count: list.length, idle: idle.slice(0, 2), active, problems })
    if (problems.length) failed++

    await page.screenshot({
      path: path.join(OUT, `${item.name}-tabs.png`),
      clip: { x: 0, y: 0, width: 1440, height: 300 }
    })
  }

  console.log(JSON.stringify({ base: BASE, rows, failed }, null, 1))
  const sizes = [...new Set(rows.flatMap(r => [...r.idle, r.active].filter(Boolean).map(s => s.fontSize)))]
  const lhs = [...new Set(rows.flatMap(r => [...r.idle, r.active].filter(Boolean).map(s => s.lineHeight)))]
  console.log('\n结论：字号', sizes.join('/'), '| 行高', lhs.join('/'), '| 失败页数', failed)
  console.log(failed === 0 ? '✓ 四套页签度量一致' : `✗ ${failed} 处不一致`)

  await browser.close()
  process.exit(failed === 0 ? 0 : 1)
})().catch(e => {
  console.error('脚本异常：', e)
  process.exit(2)
})
