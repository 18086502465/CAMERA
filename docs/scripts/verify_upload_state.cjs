/**
 * 「上传」状态分布回归（2026-12-12）
 * ============================================================
 * 背景：页面里 19 台有图相机会部显示「上传 离线」——判据用的是写死 30s/120s，
 * 而这些相机按工位节拍上传，P90 从 10 秒到 28 分钟不等。
 * 本脚本不判对错，只把两页的**分布**和**tooltip 是否带基线**打出来，
 * 配合数据库逐台核对「判离线的是不是真的停采了」。
 *
 * 用法：BASE_URL=http://10.2.77.72:8091 node verify_upload_state.cjs
 * 退出码：恒 0（这是度量脚本，不是断言脚本）
 */
const fs = require('fs')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const OUT = process.env.OUT || '../../shots-ui-20261212/upload-state'
const sleep = ms => new Promise(r => setTimeout(r, ms))

async function snapshot(p, route) {
  await p.goto(BASE + route, { waitUntil: 'domcontentloaded', timeout: 45000 })
  await p.waitForFunction(() => document.querySelectorAll('.el-table__body-wrapper tbody tr').length > 0, { timeout: 30000, polling: 100 })
  await sleep(1500)
  const probe = await p.evaluate(() => {
    const rows = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    const tags = [...document.querySelectorAll('.tag-pair .el-tag')]
    const upload = tags.filter(t => t.innerText.trim().startsWith('传'))
    const dist = {}
    upload.forEach(t => { const k = t.innerText.trim(); dist[k] = (dist[k] || 0) + 1 })
    const withTip = upload.filter(t => (t.getAttribute('title') || '').includes('该相机近 7 天通常')).length
    // 从表格里取第一行 相机编码 + 上传标签，便于人工核对
    const samples = rows.slice(0, 4).map(r => {
      const cells = [...r.querySelectorAll('td')].map(c => c.innerText.trim().replace(/\s+/g, ' '))
      const ut = [...r.querySelectorAll('.tag-pair .el-tag')].find(t => t.innerText.trim().startsWith('传'))
      return { code: cells[1] || cells[0], upload: ut ? ut.innerText.trim() : '', tip: ut ? ut.getAttribute('title') : '' }
    })
    return { rowCount: rows.length, dist, withTip, samples }
  })
  const file = `${OUT}/${route.replace(/[\\/]/g, '_').replace(/^_/, '')}.png`
  await p.screenshot({ path: file })
  console.log(JSON.stringify({ route, ...probe, file }, null, 1))
}

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const b = await puppeteer.launch({ executablePath: resolveChrome(), headless: 'new', args: ['--no-sandbox', '--lang=zh-CN'] })
  const p = await b.newPage(); await p.setViewport({ width: 1600, height: 1000 })
  await p.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await p.evaluate(() => localStorage.clear())
  await p.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await login(p, 'admin', 'admin123')
  for (const r of ['/camera-status', '/cameras']) await snapshot(p, r)
  await b.close()
})().catch(e => { console.error(e); process.exit(1) })
