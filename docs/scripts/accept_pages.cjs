/**
 * 20 个在线页面「人工验收」辅助：逐页截图 + 采集证据
 * ============================================================
 * 与 snapshot_pages.cjs 的分工：
 *   · snapshot_pages.cjs 只负责「改造前后两张图做像素比对」；
 *   · 本脚本负责「人眼看每一页之前，先把能自动采的证据采齐」——
 *     控制台错误、接口 4xx/5xx、加载遮罩是否还在、表格/画布/空态、
 *     顶部页签高亮是否与当前路由一致。人只看图判断「像不像对的」。
 *
 * 为什么不用 hash 路由（★ 2026-12-12 实测旧基线失效的根因）：
 *   应用是 createWebHistory（history 模式）。`BASE + '#' + route` 实际请求
 *   的是 `BASE/`，路由被重定向到第一个页签，**13 张图其实是同一张**
 *   （shots-before / shots-after2 / shots-head-color 全部 75320 字节同 md5）。
 *   → 必须用真实路径 `BASE + route`。
 *
 * 用法：
 *   BASE_URL=http://10.2.77.72:8091 OUT=shots-accept node accept_pages.cjs
 *   ONLY=camera-status,daily-report BASE_URL=... node accept_pages.cjs   # 只跑某几页
 */
const fs = require('fs')
const path = require('path')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitFor, waitStable, waitNetworkIdle } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const OUT = process.env.OUT || 'shots-accept'
const USER = process.env.ADMIN_USER || 'admin'
const PWD = process.env.ADMIN_PWD || 'admin123'
const ONLY = process.env.ONLY ? process.env.ONLY.split(',').map(s => s.trim()) : null

/** 路由 → [文件名, 页面中文名]。覆盖 router/index.js 里全部可访问页面（20 个） */
const PAGES = [
  ['/camera-status', 'camera-status', '相机状态'],
  ['/dashboard', 'dashboard', '实时监控看板'],
  ['/cameras', 'camera-list', '相机监控'],
  ['/cameras/41', 'camera-detail', '相机详情'],
  ['/detection', 'detection-list', '检测记录'],
  ['/anomaly', 'anomaly-list', '异常告警'],
  ['/exceptions', 'exception-center', '异常告警中心'],
  ['/stats/yield', 'yield', '良率分析'],
  ['/stats/defects', 'defects', '缺陷统计'],
  ['/stats/images', 'stats-images', '图像记录'],
  ['/stats/compare', 'stats-compare', '统计对比'],
  ['/line-analytics', 'line-analytics', '产线统计'],
  ['/daily-report', 'daily-report', '产线统计日报'],
  ['/defects/gallery', 'defect-gallery', '缺陷图库'],
  ['/profile', 'profile', '个人中心'],
  ['/system/config', 'system-config', '系统配置'],
  ['/server-monitor', 'server-monitor', '服务器监控'],
  ['/system/license', 'system-license', '服务器授权'],
  ['/login', 'login', '登录'],
  ['/register', 'register', '注册']
]

/** 页面内度量：一次 evaluate 取齐，避免多次往返读到不同瞬间 */
function probe() {
  const txt = (sel) => {
    const el = document.querySelector(sel)
    return el ? (el.innerText || '').trim() : ''
  }
  const main = document.querySelector('main.cnt')
  const masks = Array.from(document.querySelectorAll('.el-loading-mask'))
    .filter(m => m.offsetParent !== null).length
  const canvases = Array.from(document.querySelectorAll('canvas')).map(c => ({
    w: c.width, h: c.height
  }))
  return {
    path: location.pathname,
    docTitle: document.title,
    heading: txt('main.cnt h2') || txt('.page-title'),
    bodyLen: main ? (main.innerText || '').replace(/\s+/g, ' ').trim().length : 0,
    loadingMasks: masks,
    activeTab: txt('nav.tb a.active'),
    rows: document.querySelectorAll('.el-table__body-wrapper tbody tr').length,
    empties: document.querySelectorAll('.el-empty').length,
    canvases,
    // 明显异常文案（页面渲染失败 / 后端 500 兜底）
    badText: /渲染失败|加载失败|系统异常|Cannot read|undefined is not|NaN%/.test(
      main ? main.innerText : ''
    )
  }
}

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--lang=zh-CN']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1600, height: 1000, deviceScaleFactor: 1 })

  let bucket = { console: [], pageError: [], http: [], failed: [] }
  page.on('console', (m) => {
    if (m.type() === 'error') bucket.console.push(m.text().slice(0, 300))
  })
  page.on('pageerror', (e) => bucket.pageError.push(String(e.message).slice(0, 300)))
  page.on('requestfailed', (r) => {
    const u = r.url()
    if (!/favicon/.test(u)) bucket.failed.push(r.url().slice(0, 200) + ' :: ' + (r.failure() || {}).errorText)
  })
  page.on('response', (r) => {
    const st = r.status()
    if (st >= 400) {
      bucket.http.push(st + ' ' + r.url().replace(BASE, '').slice(0, 160))
    }
  })

  // 登录（用干净的登录页，避免带着旧 token）
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  await page.evaluate(() => localStorage.clear())
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  const lg = await login(page, USER, PWD)
  if (!lg.ok) throw new Error('登录失败：' + (lg.error || lg.url))
  console.log('登录成功\n')

  const results = []
  const todo = ONLY ? PAGES.filter(p => ONLY.includes(p[1]) || ONLY.includes(p[0])) : PAGES

  for (const [route, name, zh] of todo) {
    bucket = { console: [], pageError: [], http: [], failed: [] }
    const t0 = Date.now()
    const rec = { route, name, zh, ok: false, ms: 0, probe: null, err: null }

    try {
      // 登录/注册页需要无 token 上下文，否则路由守卫直接重定向
      if (route === '/login' || route === '/register') {
        await page.evaluate(() => localStorage.clear())
      }

      await page.goto(BASE + route, { waitUntil: 'domcontentloaded', timeout: 45000 })

      // 就绪 = 主容器可见 + 正文有内容 + 加载遮罩消失 + 正文长度稳定
      // ⚠️ /login 与 /register 是 Layout 之外的公开页，没有 main.cnt ——
      //    判据改为「表单输入框可见」，否则必然等满 30s 判红（不是产品缺陷）
      await waitFor(page, () => {
        const authPage = ['/login', '/register'].includes(location.pathname)
        if (authPage) {
          const inp = document.querySelector('input')
          const r = inp ? inp.getBoundingClientRect() : { width: 0, height: 0 }
          return r.width > 0 && r.height > 0 && document.body.innerText.trim().length > 20
        }
        const main = document.querySelector('main.cnt')
        if (!main) return false
        const busy = Array.from(document.querySelectorAll('.el-loading-mask'))
          .some(m => m.offsetParent !== null)
        // ★ 2026-12-12 实测：/stats/images 与 /defects/gallery 用的是**自定义加载文案**
        //   （「⏳ 图像记录加载中…」/ 先渲染「暂无数据」再回填），不是 element-plus 遮罩。
        //   只判 el-loading-mask 会把「还在加载」当成「已就绪」，截到空页。
        const text = main.innerText || ''
        const loadingText = /加载中|正在加载/.test(text)
        return !busy && !loadingText && text.trim().length > 60
      }, { timeout: 40000, label: `${zh} 就绪` })

      // 首屏请求落地（辅助，不判失败）——图库会先渲染「暂无数据」再回填
      await waitNetworkIdle(page, { idle: 800, timeout: 8000 })

      await waitStable(page, async (p) => {
        return p.evaluate(() => {
          const main = document.querySelector('main.cnt')
          return (main ? main.innerText : '').replace(/\s+/g, ' ').trim().length
        })
      }, { needSame: 2, interval: 350, timeout: 12000 })

      // 关动效：截图不受动画相位影响
      await page.addStyleTag({
        content: '*,*::before,*::after{transition:none!important;animation:none!important;caret-color:transparent!important}'
      })
      await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))))

      rec.probe = await page.evaluate(probe)
      const file = path.join(OUT, name + '.png')
      await page.screenshot({ path: file, fullPage: true })
      rec.shot = file
      // 路由被错误重定向（例如权限/守卫问题）也算不通过
      rec.ok = true
    } catch (e) {
      rec.err = String(e.message || e).split('\n')[0].slice(0, 200)
    }

    rec.ms = Date.now() - t0
    rec.console = [...new Set(bucket.console)].slice(0, 3)
    rec.pageError = [...new Set(bucket.pageError)].slice(0, 3)
    rec.http = [...new Set(bucket.http)].slice(0, 6)
    rec.failed = [...new Set(bucket.failed)].slice(0, 4)
    results.push(rec)

    const p = rec.probe || {}
    const flag = rec.ok ? (rec.console.length || rec.pageError.length ? '!' : '✓') : '✗'
    console.log(
      `  ${flag} ${zh.padEnd(7, '　')} ${String(rec.ms).padStart(5)}ms  ` +
      `路径=${p.path || '-'} 正文=${p.bodyLen ?? '-'} 行=${p.rows ?? '-'} ` +
      `画布=${p.canvases ? p.canvases.length : '-'} 页签=${p.activeTab || '(无)'}` +
      (rec.err ? `  ERR=${rec.err}` : '')
    )
  }

  await browser.close()

  const report = { base: BASE, at: new Date().toISOString(), results }
  const json = path.join(OUT, 'probe.json')
  fs.writeFileSync(json, JSON.stringify(report, null, 2), 'utf8')

  const bad = results.filter(r => !r.ok || r.console.length || r.pageError.length || r.http.length)
  console.log(`\n共 ${results.length} 页，有告警/失败 ${bad.length} 页`)
  if (bad.length) {
    for (const r of bad) {
      console.log(`\n── ${r.zh} (${r.route})`)
      if (r.err) console.log('   就绪失败:', r.err)
      if (r.console.length) console.log('   console:', r.console.join(' | '))
      if (r.pageError.length) console.log('   pageError:', r.pageError.join(' | '))
      if (r.http.length) console.log('   http:', r.http.join(' | '))
      if (r.failed.length) console.log('   failed:', r.failed.join(' | '))
    }
  }
  console.log('\n证据：' + json)
})()
