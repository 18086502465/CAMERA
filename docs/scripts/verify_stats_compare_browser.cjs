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
    Array.from(document.querySelectorAll('.kpi-grid .kpi')).map(c => ({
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
  // ★ 2026-12-12 回归：点「周」曾 100% 报「最多 12 个时间桶，当前区间产生 13 个」
  //   （默认区间 83 天 + 按周一自然对齐会多出 1 个桶，正好顶破旧上限 12）。
  await page.evaluate(() => {
    const btns = Array.from(document.querySelectorAll('.seg button'))
    const b = btns.find(x => (x.textContent || '').trim() === '周')
    if (b) b.click()
  })
  await sleep(3000)
  const weekState = await page.evaluate(() => ({
    err: Array.from(document.querySelectorAll('.el-message--error'))
      .map(e => (e.textContent || '').trim()).filter(Boolean),
    ds: (document.querySelector('.ds-tag')?.textContent || '').trim(),
    hint: (document.querySelector('.time-row .sub')?.textContent || '').trim(),
    disabled: Array.from(document.querySelectorAll('.seg button'))
      .filter(b => b.disabled).map(b => (b.textContent || '').trim())
  }))
  check('切「周」粒度不再报时间桶超限', weekState.err.length === 0,
    `报错=${weekState.err.join(' / ') || '无'} hint=${weekState.hint}`)
  check('切「周」后正常出数', weekState.ds.includes('数据来源'), weekState.ds.replace(/\s+/g, ' '))

  await page.evaluate(() => {
    const btns = Array.from(document.querySelectorAll('.seg button'))
    const b = btns.find(x => (x.textContent || '').trim() === '月')
    if (b) b.click()
  })
  await sleep(3000)
  const afterGran = await page.evaluate(() =>
    (document.querySelector('.ds-tag')?.textContent || '').trim())
  check('切换「月」粒度后仍出数', afterGran.includes('数据来源'), afterGran.replace(/\s+/g, ' '))
  check('时段可用的粒度自动置灰（不可点的按钮带 disabled）',
    weekState.disabled.length >= 1, `置灰=${weekState.disabled.join('/') || '无'}`)

  // ==================== 2026-12-11 改版新增：多选维度 / 新图表 / 合并-单独 ====================

  // 回到「检测总数」再叠加「缺陷数」—— 验证多选后同名图例带指标前缀
  await page.evaluate(() => {
    const items = Array.from(document.querySelectorAll('.side-item'))
    const b = items.find(x => (x.textContent || '').includes('检测总数'))
    if (b) b.click()
  })
  await sleep(2500)
  const metricItems = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.side-item')).map(x => (x.textContent || '').trim()))
  check('统计维度改多选：出现 6 个以上可选维度', metricItems.length >= 6, metricItems.join(' | '))

  await page.evaluate(() => {
    const items = Array.from(document.querySelectorAll('.side-item'))
    const b = items.find(x => (x.textContent || '').trim().startsWith('缺陷数'))
    if (b) b.click()
  })
  await sleep(2800)
  const activeMetrics = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.side-item.active')).map(x => (x.textContent || '').trim()))
  check('可同时选中多个统计维度', activeMetrics.length === 2, activeMetrics.join(' + '))

  const multiSummary = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.kpi-grid .kpi')).map(c => ({
      label: (c.querySelector('span')?.textContent || '').trim(),
      parts: Array.from(c.querySelectorAll('strong.part i')).map(i => (i.textContent || '').trim())
    })))
  check('多维度时汇总卡内按指标分行', multiSummary.length === 4
    && multiSummary[0].parts.length === 2, JSON.stringify(multiSummary[0]))

  const multiCaliber = await page.evaluate(() =>
    (document.querySelector('.ds-tag')?.textContent || '').trim())
  check('口径说明同时包含两个维度',
    multiCaliber.includes('检测总数') && multiCaliber.includes('缺陷数'), multiCaliber.slice(0, 90))

  // 图表类型：折线/面积/柱状/环形
  const chartTypes = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.set-row .seg button')).map(b => (b.textContent || '').trim()))
  check('图表类型含折线/面积/柱状/环形',
    ['折线', '面积', '柱状', '环形'].every(t => chartTypes.includes(t)), chartTypes.join(' | '))
  // ★ 2026-12-12：「堆叠柱」并入「合并」—— 叠加与否只由展示方式控制，不再有第二个开关
  check('「堆叠柱」不再单列（叠加改由「合并」控制）',
    !chartTypes.includes('堆叠柱'), chartTypes.join(' | '))

  // 选第二个对象：有 2 个对象才谈得上「合并 / 单独」
  await page.evaluate(() => {
    const chips = Array.from(document.querySelectorAll('.chips .chip'))
    const off = chips.find(c => !c.classList.contains('on'))
    if (off) off.click()
  })
  await sleep(2800)

  const readChart = () => page.evaluate(() => {
    const box = document.querySelector('.chart')
    return {
      canvases: document.querySelectorAll('.chart canvas').length,
      h: box ? box.clientHeight : 0,
      title: (document.querySelector('.chart-panel .card-title span')?.textContent || '').trim(),
      hint: (document.querySelector('.chart-panel .card-title small')?.textContent || '').trim()
    }
  })

  // ① 合并 = 一张图内按对象叠加求和
  const merged = await readChart()
  check('「合并」= 一张图内按对象叠加（柱高 / 上沿 = 合计）',
    merged.canvases === 1 && merged.h === 340
      && merged.title.includes('合并') && merged.hint.includes('叠加'),
    `canvas=${merged.canvases} 高=${merged.h} 标题=${merged.title} hint=${merged.hint}`)

  // ★ 合并必须真的求和：hover 后 tooltip 要有「合计」行，否则柱高与分量对不上
  const hoverAt = await page.evaluate(() => {
    const c = document.querySelector('.chart canvas')
    if (!c) return null
    const r = c.getBoundingClientRect()
    return { x: r.x + r.width / 2, y: r.y + r.height * 0.6 }
  })
  if (hoverAt) {
    await page.mouse.move(hoverAt.x, hoverAt.y)
    await sleep(900)
  }
  const tipText = await page.evaluate(() =>
    (document.querySelector('.chart')?.innerText || '').replace(/\s+/g, ' ').trim())
  check('「合并」tooltip 给出各对象分量 + 合计', tipText.includes('合计'), tipText.slice(0, 120))

  // ② 单独 = 同一张图内并排（不叠加、不拆画布）
  await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('.seg button')).find(x => (x.textContent || '').trim() === '单独')
    if (b) b.click()
  })
  await sleep(1500)
  const side = await readChart()
  check('「单独」= 同一张图内并排（单画布、不叠加、不拆格）',
    side.canvases === 1 && side.h === 340
      && side.title.includes('单独') && side.hint.includes('并排'),
    `canvas=${side.canvases} 高=${side.h} 标题=${side.title} hint=${side.hint}`)

  // 并排口径不该出现「合计」—— 那是叠加才有的口径
  if (hoverAt) {
    await page.mouse.move(hoverAt.x, hoverAt.y + 6)
    await sleep(900)
  }
  const tipSide = await page.evaluate(() =>
    (document.querySelector('.chart')?.innerText || '').replace(/\s+/g, ' ').trim())
  check('「单独」tooltip 只列各对象，不出现合计', !tipSide.includes('合计'), tipSide.slice(0, 120))

  // 切回合并，后续步骤基于合并态
  await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('.seg button')).find(x => (x.textContent || '').trim() === '合并')
    if (b) b.click()
  })
  await sleep(1200)
  const backMerged = await readChart()
  check('切回「合并」仍是同一张 340 高画布', backMerged.canvases === 1 && backMerged.h === 340,
    `canvas=${backMerged.canvases} 高=${backMerged.h}`)

  // 可用时按钮要有 title 说明
  const sideBtn = await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('.seg button')).find(x => (x.textContent || '').trim() === '单独')
    return b ? { disabled: b.disabled, title: (b.getAttribute('title') || '').trim() } : null
  })
  check('「单独」按钮可用时有 title 说明', !!sideBtn && !sideBtn.disabled && !!sideBtn.title,
    `disabled=${sideBtn?.disabled} title=${sideBtn?.title}`)

  // 环形图
  await page.evaluate(() => {
    const btns = Array.from(document.querySelectorAll('.seg button'))
    const b = btns.find(x => (x.textContent || '').trim() === '环形')
    if (b) b.click()
  })
  await sleep(1500)
  const pie = await page.evaluate(() => {
    const c = document.querySelector('.chart canvas')
    return { exists: !!c, w: c ? c.width : 0, title: (document.querySelector('.card-title span')?.textContent || '').trim() }
  })
  check('环形图可渲染', pie.exists && pie.w > 0, `canvas=${pie.w}`)

  // 环形两环不能串位：检测总数（有值）应画出扇区；缺陷数（现场全 0）应只显示「无数据」文字。
  // ★ 2026-12-12：多个环现在画在同一张 canvas 上（不再一指标一 canvas），
  //   所以改为**分左右半幅**统计饱和色像素 —— 左 = 检测总数环、右 = 缺陷数环。
  //   ECharts 对「合计为 0」的饼图会硬等分画出扇区（并把别的环的百分比标签混进来），
  //   所以全 0 的指标现在画灰色占位环，右半必须是 0 饱和色。
  const pieHalves = await page.evaluate(() => {
    const c = document.querySelector('.chart canvas')
    if (!c) return [0, 0]
    const ctx = c.getContext('2d')
    const half = Math.floor(c.width / 2)
    const stat = (x0, w) => {
      const d = ctx.getImageData(x0, 0, w, c.height).data
      let sat = 0, total = 0
      for (let i = 0; i < d.length; i += 4 * 7) {
        total++
        const r = d[i], g = d[i + 1], b = d[i + 2], a = d[i + 3]
        if (a > 10 && Math.max(r, g, b) - Math.min(r, g, b) > 40) sat++
      }
      return total ? +(sat / total * 100).toFixed(2) : 0
    }
    return [stat(0, half), stat(half, c.width - half)]
  })
  check('环形两环不串位（有值的环出扇区、全 0 的环只画灰色占位环）',
    pieHalves.length === 2 && pieHalves[0] > 2 && pieHalves[1] < 0.5,
    `左半饱和色 ${pieHalves[0]}% / 右半 ${pieHalves[1]}%`)

  // 表格新增列（良品数）
  await page.evaluate(() => {
    const btns = Array.from(document.querySelectorAll('.seg button'))
    const b = btns.find(x => (x.textContent || '').trim() === '折线')
    if (b) b.click()
  })
  await sleep(800)
  await page.evaluate(() => {
    const chips = Array.from(document.querySelectorAll('.chip.sm'))
    const b = chips.find(x => (x.textContent || '').trim() === '良品数')
    if (b) b.click()
  })
  await sleep(1200)
  const headers2 = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.cmp-table .el-table__header-wrapper thead th'))
      .map(th => (th.textContent || '').trim()).filter(Boolean))
  check('表格可开「良品数」等新列', headers2.includes('良品数'), headers2.join(' | '))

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
