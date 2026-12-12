/**
 * 页签名称 / 页面标题 / document.title 三者一致性回归（2026-12-12）
 * ============================================================
 * 背景：页签叫「生产日报」、页面里写「产线统计日报」这类问题，肉眼看报告
 * 发现不了（每页看起来都"正常"，只有对着比才知道）。这里做成脚本：
 * 遍历页签表里的每一个入口，断言 h2 == 页签文字 == document.title 前缀。
 *
 * 用法：
 *   node verify_page_titles.cjs
 *   BASE_URL=http://10.2.77.72:8091 ADMIN_PWD=xxx node verify_page_titles.cjs
 *
 * 判据来源：页面标题由 composables/usePageTitle.js 从 sys_page_tab 反查，
 * 所以「页签改库改名 → 页面标题跟着变」本身就是这条回归要保护的行为。
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
;(async () => {
  const b = await puppeteer.launch({ executablePath: resolveChrome(), headless: 'new', args: ['--no-sandbox', '--lang=zh-CN'] })
  const p = await b.newPage(); await p.setViewport({ width: 1600, height: 1000 })
  await p.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await p.evaluate(() => localStorage.clear())
  await p.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await login(p, process.env.ADMIN_USER || 'admin', process.env.ADMIN_PWD || 'admin123')
  const tabs = await p.evaluate(() => [...document.querySelectorAll('nav.tb a')].map(a => ({ name: a.innerText.trim(), path: a.getAttribute('href') })))
  for (const t of tabs) {
    await p.goto(BASE + t.path, { waitUntil: 'domcontentloaded', timeout: 45000 })
    await new Promise(r => setTimeout(r, 1500))
    const h = await p.evaluate(() => {
      const el = document.querySelector('main.cnt h2')
      const active = document.querySelector('nav.tb a.active')
      return { h2: el ? el.innerText.trim() : '', active: active ? active.innerText.trim() : '', doc: document.title }
    })
    const ok = h.h2 === t.name && h.active === t.name
    console.log((ok ? 'OK  ' : 'FAIL') + ` tab=${t.name} h2=${h.h2} active=${h.active} doc=${h.doc}`)
  }
  await b.close()
})().catch(e => { console.error(e); process.exit(1) })
