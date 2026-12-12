/**
 * 报表中心 8 Tab 全页截图（人工验收用）
 * 用法：node shots_report_center.cjs
 */
const fs = require('fs')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { sleep, waitVisible, waitFor } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const PWD = process.env.ADMIN_PWD || 'admin123'
const OUT = 'shots-report'
const NAMES = ['overview', 'daily', 'monthly', 'line', 'station', 'compare', 'defect', 'gov']

;(async () => {
  if (!fs.existsSync(OUT)) fs.mkdirSync(OUT, { recursive: true })
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-setuid-sandbox'],
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1680, height: 1050 })
  const errs = []
  page.on('pageerror', (e) => errs.push(e.message))

  await page.goto(`${BASE}/login`, { waitUntil: 'networkidle2', timeout: 60000 })
  await login(page, 'admin', PWD)
  for (let i = 0; i < 40; i++) {
    if (!page.url().includes('/login')) break
    await sleep(500)
  }
  await page.goto(`${BASE}/report-center`, { waitUntil: 'networkidle2', timeout: 60000 })
  await waitVisible(page, '.tab-bar .tab', { timeout: 25000 })

  for (let i = 0; i < NAMES.length; i++) {
    await page.evaluate((idx) => {
      const b = document.querySelectorAll('.tab-bar .tab')
      if (b[idx]) b[idx].click()
    }, i)
    await waitFor(page, () => {
      const m = document.querySelector('.tab-body .el-loading-mask')
      return !m || m.offsetParent === null
    }, { timeout: 20000, soft: true }).catch(() => {})
    await sleep(2000)
    await page.screenshot({ path: `${OUT}/${String(i + 1).padStart(2, '0')}-${NAMES[i]}.png`, fullPage: true })
    console.log('shot', NAMES[i])
  }
  console.log('JS 错误:', errs.length)
  await browser.close()
})()
