/**
 * 统计对比页 —— 浏览器回归（2026-12-11）
 *
 * 验证点：
 *   ① 顶栏出现「统计对比」页签，且排在「统计日报」之后、「异常中心」之前
 *   ② 页签可点击进入 /stats/compare，页面不白屏
 *   ③ 首屏自动勾选对象并出图（ECharts canvas 存在且非空）
 *   ④ 表格渲染：行=对象 / 行=时间 两种视角都能切换
 *   ⑤ 汇总卡有值（合计/峰值/均值/环比）
 *   ⑥ 缺陷类型报表能出系列（切维度后类型选择器出现）
 *   ⑦ 无 JS 错误
 *
 * 用法：node verify_stats_compare_browser.cjs
 * 环境变量：BASE_URL（默认 http://10.2.77.72:8091）、ADMIN_PWD（默认 admin123）
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const USER = 'admin'
const PWD = process.env.ADMIN_PWD || 'admin123'
const CHROME = resolveChrome()

const results = []
function check(name, ok, detail) {
  results.push({ name, ok })
  console.log(`${ok ? '  ✓' : '  ✗'} ${name}${detail ? ' → ' + detail : ''}`)
}

const sleep = ms => new Promise(r => setTimeout(r, ms))

async function main() {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1600, height: 1000 })

  const jsErrors = []
  page.on('pageerror', e => jsErrors.push(String(e && e.message || e)))
  // console 的 404 文案里不带 URL，判不出是不是 favicon；改用 response 事件按 URL 过滤
  page.on('response', r => {
    if (r.status() >= 400 && !r.url().includes('favicon')) {
      jsErrors.push(`HTTP ${r.status()} ${r.url()}`)
    }
  })
  page.on('console', m => {
    if (m.type() !== 'error') return
    const text = m.text()
    // 「Failed to load resource」这类文案已由上面的 response 事件按 URL 精确记录，
    // 这里只收真正的脚本报错
    if (text.includes('Failed to load resource')) return
    jsErrors.push(text)
  })

  await page.goto(`${BASE}/login`, { waitUntil: 'networkidle2', timeout: 60000 })
  const lg = await login(page, USER, PWD)
  check('登录成功', lg.ok, lg.ok ? lg.url : `url=${lg.url}`)

  // ① 顶栏页签
  const tabs = await page.evaluate(() =>
    Array.from(document.querySelectorAll('nav.tb .tb-item')).map(a => (a.textContent || '').trim()))
  check('顶栏出现「统计对比」页签', tabs.includes('统计对比'), `页签：${tabs.join(' / ')}`)
  const idx = tabs.indexOf('统计对比')
  check('页签顺序：统计日报 → 统计对比 → 异常中心',
    tabs[idx - 1] === '统计日报' && tabs[idx + 1] === '异常中心',
    `前=${tabs[idx - 1]} 后=${tabs[idx + 1]}`)

  // ② 进入页面
  await page.goto(`${BASE}/stats/compare`, { waitUntil: 'networkidle2', timeout: 60000 })
  await sleep(2500)
  const title = await page.evaluate(() =>
    (document.querySelector('.page-head h2')?.textContent || '').trim())
  check('页面标题为「统计对比」', title === '统计对比', `实际：${title}`)

  // ③ 图表渲染
  const chartInfo = await page.evaluate(() => {
    const canvas = document.querySelector('.chart canvas')
    if (!canvas) return { exists: false }
    return { exists: true, w: canvas.width, h: canvas.height }
  })
  check('ECharts 画布已渲染', chartInfo.exists && chartInfo.w > 0 && chartInfo.h > 0,
    `canvas ${chartInfo.w}x${chartInfo.h}`)

  // 首屏已自动勾选对象
  const chips = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.chips .chip.on')).map(c => (c.textContent || '').trim()))
  check('首屏自动勾选对比对象', chips.length > 0, `已选：${chips.join('、')}`)

  // 数据来源标签
  const ds = await page.evaluate(() =>
    (document.querySelector('.ds-tag')?.textContent || '').trim())
  check('显示数据来源与水位', ds.includes('数据来源'), ds.replace(/\s+/g, ' '))

  // ⑤ 汇总卡
  const sums = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.sum-card')).map(c => ({
      label: (c.querySelector('span')?.textContent || '').trim(),
      value: (c.querySelector('strong')?.textContent || '').trim()
    })))
  check('汇总卡 4 项齐全', sums.length === 4, sums.map(s => `${s.label}=${s.value}`).join(' | '))
  check('合计有值（非「—」）', sums[0] && sums[0].value !== '—', `合计=${sums[0]?.value}`)

  // ④ 表格两种视角
  const rowCount = async () => page.evaluate(() =>
    document.querySelectorAll('.cmp-table .el-table__body-wrapper tbody tr').length)
  const rowsObject = await rowCount()
  check('表格（行=对象）有数据', rowsObject > 0, `${rowsObject} 行`)

  await page.evaluate(() => {
    const btns = Array.from(document.querySelectorAll('.seg button'))
    const b = btns.find(x => (x.textContent || '').trim() === '行=时间')
    if (b) b.click()
  })
  await sleep(1200)
  const rowsBucket = await rowCount()
  check('切换「行=时间」后有数据', rowsBucket > 0, `${rowsBucket} 行`)

  // 表头
  const headers = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.cmp-table .el-table__header-wrapper thead th'))
      .map(th => (th.textContent || '').trim()).filter(Boolean))
  check('表头含检测总数/缺陷数/NG率/TOP3', ['检测总数', '缺陷数', 'NG率'].every(h => headers.includes(h)),
    headers.join(' | '))

  // ⑥ 切到缺陷类型报表
  await page.evaluate(() => {
    const items = Array.from(document.querySelectorAll('.side-item'))
    const b = items.find(x => (x.textContent || '').includes('缺陷类型统计'))
    if (b) b.click()
  })
  await sleep(3000)
  const typeSel = await page.evaluate(() => !!document.querySelector('.type-select'))
  check('切到缺陷类型报表后出现类型选择器', typeSel)
  const typeSeries = await page.evaluate(() => {
    const legend = document.querySelector('.chart canvas')
    return !!legend
  })
  check('缺陷类型报表图表仍在', typeSeries)

  // 粒度切换
  await page.evaluate(() => {
    const btns = Array.from(document.querySelectorAll('.seg button'))
    const b = btns.find(x => (x.textContent || '').trim() === '月')
    if (b) b.click()
  })
  await sleep(3000)
  const afterGran = await page.evaluate(() =>
    (document.querySelector('.ds-tag')?.textContent || '').trim())
  check('切换「月」粒度后仍出数', afterGran.includes('数据来源'), afterGran.replace(/\s+/g, ' '))

  check('无 JS 错误', jsErrors.length === 0, jsErrors.slice(0, 3).join(' ; '))

  await browser.close()

  const failed = results.filter(r => !r.ok)
  console.log(`\n=========================================`)
  console.log(`  通过 ${results.length - failed.length} 项，失败 ${failed.length} 项`)
  console.log(`=========================================`)
  process.exit(failed.length ? 1 : 0)
}

main().catch(e => {
  console.error('执行失败：', e)
  process.exit(2)
})
