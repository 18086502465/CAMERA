/**
 * 页面首屏加载计时（2026-12-12）
 * ============================================================
 * 用途：回答「这个页面为什么慢」时，先把时间拆开看，而不是凭感觉猜。
 * 采集项：
 *   · 导航耗时（DOMContentLoaded / 首屏表格行出现）
 *   · 每个 XHR/fetch 的耗时（降序），以及同一 URL 的重复请求次数
 *   · 最慢的静态资源
 *
 * 用法：
 *   BASE_URL=http://10.2.77.72:8091 ROUTES=/camera-status,/cameras node measure_load.cjs
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const ROUTES = (process.env.ROUTES || '/camera-status,/cameras').split(',').map(s => s.trim())
const USER = process.env.ADMIN_USER || 'admin'
const PWD = process.env.ADMIN_PWD || 'admin123'

async function measure(page, route) {
  const reqs = []
  page.on('requestfinished', handler)
  function handler(req) {
    try {
      const res = req.response()
      const timing = req.timing()
      reqs.push({
        url: req.url().replace(BASE, ''),
        type: req.resourceType(),
        status: res ? res.status() : 0,
        ms: timing ? Math.round(timing.receiveHeadersEnd) : null
      })
    } catch (_) { /* ignore */ }
  }
  const t0 = Date.now()
  await page.goto(BASE + route, { waitUntil: 'domcontentloaded', timeout: 60000 })
  const tDom = Date.now() - t0
  let rowsAt = -1
  try {
    await page.waitForFunction(() => document.querySelectorAll('.el-table__body tbody tr').length > 0,
      { timeout: 30000, polling: 100 })
    rowsAt = Date.now() - t0
  } catch (_) { /* 该页没有表格 */ }
  try { await page.waitForNetworkIdle({ idleTime: 800, timeout: 30000 }) } catch (_) { /* ignore */ }
  const tIdle = Date.now() - t0
  const rows = await page.$$eval('.el-table__body tbody tr', els => els.length).catch(() => 0)
  const nav = await page.evaluate(() => {
    const n = performance.getEntriesByType('navigation')[0] || {}
    return {
      domContentLoaded: Math.round(n.domContentLoadedEventEnd || 0),
      loadEvent: Math.round(n.loadEventEnd || 0),
      responseEnd: Math.round(n.responseEnd || 0),
      paint: performance.getEntriesByType('paint').map(p => p.name + '=' + Math.round(p.startTime) + 'ms')
    }
  })
  const res = await page.evaluate(() => performance.getEntriesByType('resource').map(r => ({
    url: r.name.replace(location.origin, ''),
    ms: Math.round(r.duration),
    start: Math.round(r.startTime),
    size: r.transferSize
  })))
  const apiRes = res.filter(r => r.url.startsWith('/api')).sort((a, b) => b.ms - a.ms)
  const assetRes = res.filter(r => !r.url.startsWith('/api')).sort((a, b) => b.ms - a.ms).slice(0, 8)
  const dup = {}
  for (const r of reqs) dup[r.url] = (dup[r.url] || 0) + 1
  const duplicated = Object.entries(dup).filter(([, n]) => n > 1).map(([u, n]) => `${n}x ${u}`)
  const api = reqs.filter(r => r.url.startsWith('/api')).sort((a, b) => (b.ms || 0) - (a.ms || 0))
  const assets = reqs.filter(r => !r.url.startsWith('/api')).sort((a, b) => (b.ms || 0) - (a.ms || 0)).slice(0, 6)
  console.log('\n===== ' + route + ' =====')
  console.log(`DOMContentLoaded=${tDom}ms  首屏表格行=${rowsAt}ms  networkIdle=${tIdle}ms  行数=${rows}`)
  console.log('导航:', JSON.stringify(nav))
  console.log('接口(ResourceTiming 降序):\n  ' + (apiRes.length
    ? apiRes.map(r => `${r.url} ${r.ms}ms @${r.start}ms ${r.size}B`).join('\n  ') : '(无)'))
  console.log('静态资源(降序):\n  ' + (assetRes.length
    ? assetRes.map(r => `${r.url} ${r.ms}ms ${r.size}B`).join('\n  ') : '(无)'))
  console.log('重复请求:', duplicated.length ? duplicated.join(' | ') : '(无)')
  page.off('requestfinished', handler)
}

;(async () => {
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--ignore-certificate-errors']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 900 })
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  const r = await login(page, USER, PWD)
  if (!r.ok) throw new Error('登录失败：' + (r.error || r.url))
  for (const route of ROUTES) {
    await measure(page, route)
  }
  await browser.close()
})().catch(e => { console.error(e); process.exit(1) })
