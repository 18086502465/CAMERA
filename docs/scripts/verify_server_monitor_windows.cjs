/**
 * 系统运行页 · 多时间窗口折线图验收
 *
 * 验证四件事：
 *   1. 窗口选择器存在，默认「最近 1 小时」；
 *   2. 切换 10m / 1h / 6h / 24h 后，接口确实带 window 参数且返回对应 bucketSeconds；
 *   3. 每次切换后四张图副标题同步更新为真实窗口 + 粒度；
 *   4. 全程无 console 报错、无 pageerror、无 4xx/5xx。
 *
 * 用法：BASE_URL=http://10.2.77.72:8091 OUT=shots-interact node verify_server_monitor_windows.cjs
 */
const fs = require('fs')
const path = require('path')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { sleep } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const OUT = process.env.OUT || 'shots-interact'
const PAGE_URL = BASE + '/server-monitor'

const WINDOWS = [
  { value: '10m', label: '最近 10 分钟', bucket: 0, expect: '10 分钟 · 原始采样' },
  { value: '1h', label: '最近 1 小时', bucket: 30, expect: '1 小时 · 30 秒粒度' },
  { value: '6h', label: '最近 6 小时', bucket: 180, expect: '6 小时 · 3 分钟粒度' },
  { value: '24h', label: '最近 24 小时', bucket: 720, expect: '24 小时 · 12 分钟粒度' }
]

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1600, height: 1000, deviceScaleFactor: 1 })

  const errors = { console: [], pageError: [], http: [] }
  const all404 = []
  let favicon404 = false
  // favicon 404 会在 console 里记一条无 URL 的通用错误；单独记录响应 URL 后再判定，避免漏掉真实资源 404
  page.on('console', (m) => {
    if (m.type() !== 'error') return
    const t = m.text()
    if (/Failed to load resource/.test(t)) return
    errors.console.push(t.slice(0, 300))
  })
  page.on('pageerror', (e) => errors.pageError.push(String(e).slice(0, 300)))
  page.on('response', (r) => {
    if (r.status() === 404) {
      all404.push(r.url())
      if (/favicon/.test(r.url())) favicon404 = true
    }
    if (r.status() >= 400 && !/favicon/.test(r.url())) errors.http.push(`${r.status()} ${r.url()}`)
  })

  let metrics = null
  page.on('response', async (r) => {
    if (!/system\/server\/metrics/.test(r.url())) return
    try {
      const data = await r.json()
      const d = data && data.data
      metrics = {
        url: r.url(),
        window: d && d.window,
        bucketSeconds: Number((d && d.bucketSeconds) || 0),
        points: d && d.history ? d.history.length : -1,
        sampleCount: d && d.sampleCount
      }
    } catch (_) { /* 忽略非 JSON */ }
  })

  const results = []
  const check = (name, ok, extra = '') => {
    results.push({ name, ok, extra })
    console.log(`${ok ? '✓' : '✗'} ${name}${extra ? ' — ' + extra : ''}`)
  }

  try {
    await page.goto(BASE, { waitUntil: 'domcontentloaded', timeout: 60000 })
    const logged = await login(page, 'admin', 'admin123', 20000)
    if (!logged.ok) throw new Error('登录失败：' + logged.error)
    await page.goto(PAGE_URL, { waitUntil: 'domcontentloaded', timeout: 60000 })
    await page.waitForSelector('.window-select', { timeout: 30000 })
    await sleep(2500)

    const initial = await page.evaluate(() => {
      const sel = document.querySelector('.window-select .el-select__placeholder')
      const subs = Array.from(document.querySelectorAll('.chart-card .card-title small')).map(e => (e.innerText || '').trim())
      return { label: sel ? (sel.innerText || '').trim() : '', subs }
    })
    check('窗口选择器默认 1 小时', initial.label === '最近 1 小时', initial.label)
    check('四张图副标题一致', initial.subs.length === 4 && initial.subs.every(s => s === initial.subs[0]), initial.subs.join(' | '))

    // 选一个下拉项：Element Plus 的下拉挂在 body 上，用真实鼠标点可见项
    const pick = async (label) => {
      await page.click('.window-select')
      await sleep(400)
      const box = await page.evaluate((t) => {
        const item = Array.from(document.querySelectorAll('.el-select-dropdown__item'))
          .find(e => e.offsetParent !== null && (e.innerText || '').trim() === t)
        if (!item) return null
        const r = item.getBoundingClientRect()
        return { x: r.x + r.width / 2, y: r.y + r.height / 2 }
      }, label).catch(() => null)
      if (!box) return false
      await page.mouse.click(box.x, box.y)
      await sleep(1800)
      return true
    }

    for (const w of WINDOWS) {
      metrics = null
      const clicked = await pick(w.label)
      const sub = await page.evaluate(() => {
        const e = document.querySelector('.chart-card .card-title small')
        return e ? (e.innerText || '').trim() : ''
      })
      const paramOk = !!metrics && new globalThis.URL(metrics.url).searchParams.get('window') === w.value
      const bucketOk = !!metrics && metrics.bucketSeconds === w.bucket
      const pointsOk = !!metrics && metrics.points > 0 && metrics.points <= 125
      check(`${w.value} 切换可达`, clicked)
      check(`${w.value} 请求带 window 参数`, paramOk, metrics ? metrics.url.split('?')[1] || '(无参数)' : '(未捕获请求)')
      check(`${w.value} 粒度正确`, bucketOk, metrics ? `bucketSeconds=${metrics.bucketSeconds}` : '(无数据)')
      check(`${w.value} 点数收敛`, pointsOk, metrics ? `${metrics.points} 点` : '(无数据)')
      check(`${w.value} 副标题同步`, sub.includes(w.expect), sub)
      await page.screenshot({ path: path.join(OUT, `server-monitor-${w.value}.png`), fullPage: true })
    }

    check('无 console 报错', errors.console.length === 0, errors.console.slice(0, 2).join(' | '))
    check('无 pageerror', errors.pageError.length === 0, errors.pageError.slice(0, 2).join(' | '))
    const bad404 = all404.filter(u => !/favicon/.test(u))
    check('无 HTTP 4xx/5xx', errors.http.length === 0 && bad404.length === 0,
      [...errors.http, ...bad404].slice(0, 2).join(' | ') + (favicon404 ? ' (favicon 404 已忽略)' : ''))
  } catch (e) {
    check('脚本执行完成', false, String(e).slice(0, 300))
  } finally {
    await browser.close()
    const bad = results.filter(r => !r.ok)
    console.log(`\n合计 ${results.length} 项，通过 ${results.length - bad.length}，失败 ${bad.length}`)
    process.exitCode = bad.length ? 1 : 0
  }
})()
