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
 * 说明：
 *   · 同一后端、同一份数据，两次截图唯一的变量就是前端代码；
 *   · 动效/时钟类元素会抖动，先注入 CSS 关掉 transition/animation 再截；
 *   · 页面本身有随机数据的（Dashboard 演示数据）不要纳入清单，会永久 diff。
 */
const fs = require('fs')
const path = require('path')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')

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
      await page.goto(BASE + '#' + route, { waitUntil: 'networkidle2', timeout: 45000 })
      // 关掉动效与 caret，避免两次截图因动画相位不同而假 diff
      await page.addStyleTag({
        content: '*,*::before,*::after{transition:none!important;animation:none!important;caret-color:transparent!important}'
      })
      await new Promise(r => setTimeout(r, 2500))
      const file = path.join(OUT, name + '.png')
      await page.screenshot({ path: file, fullPage: true })
      console.log('  ✓', name, '→', file)
    } catch (e) {
      console.log('  ✗', name, '→', e.message)
    }
  }
  await browser.close()
})()
