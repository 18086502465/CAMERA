/**
 * 页面截图基线工具（架构改造期间用）
 *
 * 用途：改造前 / 改造后各截一次指定路由的全页图，做像素比对，
 * 证明「只改了代码组织，没改视觉」。比肉眼比对可靠，也比逐页写断言快。
 *
 * 用法：
 *   BASE_URL=http://127.0.0.1:3200 OUT=shots/before node snapshot_pages.cjs
 *   BASE_URL=http://127.0.0.1:3200 OUT=shots/after  node snapshot_pages.cjs
 *
 * ★ 2026-12-12 修正（此前基线与比对全是假的）：
 *   应用是 **createWebHistory（history 模式）**，原来用 `BASE + '#' + route` 打开，
 *   实际请求的是 `BASE/` → 被路由重定向到第一个页签。结果
 *   `shots-before/ shots-after2/ shots-after-color/ shots-head-color/` 里
 *   每张图都是**同一个文件**（13 张同 md5、同为 75320 字节、内容都是
 *   「相机状态页 · 加载中 · KPI 全 0」）。所谓「改造前后像素 0 差异」比的是同一张图。
 *   现在改为真实路径 `BASE + route`，并用显式等待替代 `sleep(2500)`。
 *
 * 说明：
 *   · 同一后端、同一份数据，两次截图唯一的变量就是前端代码；
 *   · 动效/时钟类元素会抖动，先注入 CSS 关掉 transition/animation 再截；
 *   · 页面本身有随机数据的（Dashboard 演示数据）不要纳入清单，会永久 diff。
 */
const fs = require('fs')
const path = require('path')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitFor, waitStable, waitNetworkIdle } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://127.0.0.1:3200'
const OUT = process.env.OUT || 'shots'
const USER = process.env.ADMIN_USER || 'admin'
const PWD = process.env.ADMIN_PWD || 'admin123'

/** 路由 → 文件名。只放「数据稳定、页面确定性」的页 */
const PAGES = [
  ['/daily-report', 'daily-report'],
  ['/line-analytics', 'line-analytics'],
  ['/stats/compare', 'stats-compare'],
  ['/system/config', 'system-config'],
  ['/exceptions', 'exception-center'],
  ['/stats/yield', 'yield'],
  ['/stats/defects', 'defects'],
  // 2026-12-12 补：这三页有模板内联色值改动，原先不在基线里，覆盖不到
  ['/detection', 'detection-list'],
  ['/anomaly', 'anomaly-list'],
  ['/defects/gallery', 'defect-gallery'],
  ['/cameras', 'camera-list'],
  ['/camera-status', 'camera-status'],
  ['/operation-logs', 'operation-log']
]

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--lang=zh-CN']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1600, height: 1000, deviceScaleFactor: 1 })
  await page.goto(BASE + '/login', { waitUntil: 'networkidle2', timeout: 60000 })
  const lg = await login(page, USER, PWD)
  if (!lg.ok) throw new Error('登录失败：' + (lg.error || lg.url))
  console.log('  登录成功')

  for (const [route, name] of PAGES) {
    try {
      // ★ 必须用真实路径：history 模式下 `BASE + '#' + route` 会落回首页
      await page.goto(BASE + route, { waitUntil: 'domcontentloaded', timeout: 45000 })
      // 就绪 = 主容器可见 + 无加载遮罩 + 无「加载中」文案 + 正文长度稳定
      await waitFor(page, () => {
        const main = document.querySelector('main.cnt')
        if (!main) return false
        const busy = Array.from(document.querySelectorAll('.el-loading-mask'))
          .some(m => m.offsetParent !== null)
        const t = main.innerText || ''
        return !busy && !/加载中|正在加载/.test(t) && t.trim().length > 60
      }, { timeout: 40000, label: `页面就绪 ${name}` })
      await waitNetworkIdle(page, { idle: 800, timeout: 8000 })
      await waitStable(page, p => p.evaluate(() => {
        const m = document.querySelector('main.cnt')
        return (m ? m.innerText : '').replace(/\s+/g, ' ').trim().length
      }), { needSame: 2, interval: 350, timeout: 12000 })
      // 关掉动效与 caret，避免两次截图因动画相位不同而假 diff
      await page.addStyleTag({
        content: '*,*::before,*::after{transition:none!important;animation:none!important;caret-color:transparent!important}'
      })
      await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))))
      const file = path.join(OUT, name + '.png')
      await page.screenshot({ path: file, fullPage: true })
      console.log('  ✓', name, '→', file)
    } catch (e) {
      console.log('  ✗', name, '→', e.message)
    }
  }
  await browser.close()
})()
