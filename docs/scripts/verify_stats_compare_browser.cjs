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
const { waitFor, waitStable, waitNetworkIdle, gotoReady, waitCanvasPainted } = require('./wait-helper.cjs')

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
  // ★ 2026-12-12：原 sleep(2500) → 等「页标题有字 + 汇总卡 4 张」。
  //   本脚本 40 项断言全依赖首屏就绪，固定等待在批量跑时曾导致整页未渲染 → 全红。
  await gotoReady(page, `${BASE}/stats/compare`, {
    ready: '.page-head h2', readyText: '.page-head h2', timeout: 60000
  })
  await waitFor(page, () => document.querySelectorAll('.kpi-grid .kpi').length === 4,
    { timeout: 30000, label: '汇总卡 4 张渲染完成' })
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
  // ★ 2026-12-12：原 sleep(1200) → 等表格行数稳定（切换视角会整表重建）
  const rowsBucket = await waitStable(page, () => rowCount(), {
    timeout: 15000, interval: 300, needSame: 2, accept: (n) => n > 0, label: '行=时间 表格行稳定'
  }) || 0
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
  // ★ 2026-12-12：原 sleep(3000) → 等类型选择器出现（该报表特有控件，出现即已切换）
  const typeSel = await waitFor(page, () => !!document.querySelector('.type-select'),
    { timeout: 20000, label: '缺陷类型报表：类型选择器出现', soft: true })
  check('切到缺陷类型报表后出现类型选择器', typeSel)
  const typeSeries = await page.evaluate(() => {
    const legend = document.querySelector('.chart canvas')
    return !!legend
  })
  check('缺陷类型报表图表仍在', typeSeries)

  // ==================== 时间维度：任何粒度都可点，点了就换成该粒度的默认区间 ====================
  // ★ 2026-12-12 现场问题：粒度按钮用「当前区间装不装得下」来决定置灰，用户把区间拉长到
  //   730 天后六个维度全灰、页面锁死；且「季」的默认区间本身就是 730 天 → 撞后端 400 天硬限。
  //   现在改为：按钮永不置灰，点下去把日期控件重置为该粒度的默认区间。
  const granBtns = await page.evaluate(() => {
    const row = document.querySelector('.time-row')
    return Array.from(row.querySelectorAll('.seg button')).map(b => ({
      text: (b.textContent || '').trim(), disabled: b.disabled, title: b.title
    }))
  })
  check('时间维度按钮全部可点（不再置灰）',
    granBtns.length >= 6 && granBtns.every(b => !b.disabled),
    granBtns.map(b => `${b.text}${b.disabled ? '(灰)' : ''}`).join('/'))

  const readGranState = (p) => p.evaluate(() => {
    const row = document.querySelector('.time-row')
    const vals = Array.from(row.querySelectorAll('input')).map(i => i.value)
    const span = vals.length >= 2 && vals[0] && vals[1]
      ? Math.round((new Date(vals[1] + 'T00:00:00') - new Date(vals[0] + 'T00:00:00')) / 86400000) + 1
      : -1
    return {
      vals, span,
      on: Array.from(row.querySelectorAll('.seg button')).filter(b => b.className.includes('on'))
        .map(b => (b.textContent || '').trim()),
      err: Array.from(document.querySelectorAll('.el-message--error')).map(e => (e.textContent || '').trim()),
      ds: (document.querySelector('.ds-tag')?.textContent || '').trim(),
      hint: (document.querySelector('.time-row .sub')?.textContent || '').trim()
    }
  })

  const clickGran = async label => {
    await page.evaluate(l => {
      const row = document.querySelector('.time-row')
      const b = Array.from(row.querySelectorAll('.seg button')).find(x => (x.textContent || '').trim() === l)
      if (b) b.click()
    }, label)
    // ★ 2026-12-12：原 sleep(3000) → 等「按钮高亮 + 日期控件跨度稳定」。
    //   粒度切换会重置日期区间并重新取数，读到中间态会算出错误跨度（曾把 0 天吞成 30 天）。
    const st = await waitStable(page, readGranState, {
      timeout: 25000, interval: 400, needSame: 2,
      accept: (v) => v.on.includes(label) || v.err.length > 0,
      label: `时间粒度切到「${label}」`
    })
    return st || readGranState(page)
  }

  const weekState = await clickGran('周')
  check('切「周」粒度不再报时间桶超限', weekState.err.length === 0,
    `报错=${weekState.err.join(' / ') || '无'} hint=${weekState.hint}`)
  check('切「周」后正常出数', weekState.ds.includes('数据来源'), weekState.ds.replace(/\s+/g, ' '))
  check('切「周」：日期控件换成近半年默认区间（约 169 天）且按钮高亮',
    weekState.span >= 160 && weekState.span <= 175 && weekState.on.includes('周'),
    `区间=${weekState.vals.join(' ~ ')} 跨度=${weekState.span} 高亮=${weekState.on.join(',')}`)

  const monthState = await clickGran('月')
  check('切「月」粒度后仍出数', monthState.ds.includes('数据来源'), monthState.ds.replace(/\s+/g, ' '))
  check('切「月」：日期控件换成近 1 年（约 366 天）',
    monthState.span >= 360 && monthState.span <= 370 && monthState.on.includes('月'),
    `区间=${monthState.vals.join(' ~ ')} 跨度=${monthState.span}`)

  // 历史坑：季的默认 730 天 → 后端 400 天硬限 → 红条「查询区间不得超过 400 天」
  const quarterState = await clickGran('季')
  check('切「季」不再撞后端 400 天硬限', quarterState.err.length === 0,
    `报错=${quarterState.err.join(' / ') || '无'} 区间=${quarterState.vals.join(' ~ ')}`)
  check('切「季」：日期控件换成不超 400 天的默认区间',
    quarterState.span > 0 && quarterState.span <= 400 && quarterState.on.includes('季'),
    `跨度=${quarterState.span} 天`)

  const hourState = await clickGran('时')
  // ★ HOUR 的默认跨度是 0（只看今天）—— 0 曾被 `|| 30` 吞成 30 天，点「时」实际拿到「班」的区间
  check('切「时」：日期控件换成今天（单日 24 桶）',
    hourState.span === 1 && hourState.hint.includes('24 个时间桶') && hourState.err.length === 0,
    `区间=${hourState.vals.join(' ~ ')} 跨度=${hourState.span} hint=${hourState.hint}`)

  // 手动把开始日期拉到 730 天前：前端必须先自愈（收到 400 天），不能把红条甩给用户
  // ★ 2026-12-12：原写法在浏览器上下文里 sleep(300)+sleep(3000)。
  //   改为：输入完成后交给 Node 侧等「跨度自愈到合法范围」，不再固定等 3.3 秒。
  await page.evaluate(() => {
    const row = document.querySelector('.time-row')
    const input = row.querySelectorAll('input')[0]
    input.focus(); input.click()
    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
    setter.call(input, '2024-12-12')
    input.dispatchEvent(new Event('input', { bubbles: true }))
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
    input.blur()
  })
  const readClampState = (p) => p.evaluate(() => {
    const row = document.querySelector('.time-row')
    const vals = Array.from(row.querySelectorAll('input')).map(i => i.value)
    const span = vals[0] && vals[1]
      ? Math.round((new Date(vals[1] + 'T00:00:00') - new Date(vals[0] + 'T00:00:00')) / 86400000) + 1
      : -1
    return {
      vals, span,
      err: Array.from(document.querySelectorAll('.el-message--error')).map(e => (e.textContent || '').trim()),
      warn: Array.from(document.querySelectorAll('.el-message--warning')).map(e => (e.textContent || '').trim())
    }
  })
  const clampState = (await waitStable(page, readClampState, {
    timeout: 20000, interval: 400, needSame: 2,
    accept: (v) => v.span > 0 && v.span <= 400,
    label: '前端把 730 天自愈到 400 天以内'
  })) || (await readClampState(page))
  check('手动拉长到 730 天：前端自动收到 400 天以内，不发非法请求',
    clampState.err.length === 0 && clampState.span > 0 && clampState.span <= 400,
    `区间=${clampState.vals.join(' ~ ')} 跨度=${clampState.span} 报错=${clampState.err.join('/') || '无'} 提示=${clampState.warn.join('/') || '无'}`)

  // ==================== 2026-12-11 改版新增：多选维度 / 新图表 / 合并-单独 ====================

  // 回到「检测总数」再叠加「缺陷数」—— 验证多选后同名图例带指标前缀
  await page.evaluate(() => {
    const items = Array.from(document.querySelectorAll('.side-item'))
    const b = items.find(x => (x.textContent || '').includes('检测总数'))
    if (b) b.click()
  })
  // ★ 2026-12-12：原 sleep(2500) → 等侧栏维度项渲染出来
  await waitFor(page, () => document.querySelectorAll('.side-item').length >= 6,
    { timeout: 15000, label: '侧栏出现 ≥6 个统计维度', soft: true })
  const metricItems = await page.evaluate(() =>
    Array.from(document.querySelectorAll('.side-item')).map(x => (x.textContent || '').trim()))
  check('统计维度改多选：出现 6 个以上可选维度', metricItems.length >= 6, metricItems.join(' | '))

  await page.evaluate(() => {
    const items = Array.from(document.querySelectorAll('.side-item'))
    const b = items.find(x => (x.textContent || '').trim().startsWith('缺陷数'))
    if (b) b.click()
  })
  // ★ 2026-12-12：原 sleep(2800) → 等「两个维度同时 active」
  await waitFor(page, () => document.querySelectorAll('.side-item.active').length === 2,
    { timeout: 15000, label: '两个统计维度同时选中', soft: true })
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

  // ★ 2026-12-12：口径文案是随维度选择异步重算的，固定 sleep 会读到上一版文案。
  //   等到「两个维度名都出现」再读；真没更新就由下面的 check 判红（soft 不抛错）。
  await waitFor(page, () => {
    const t = (document.querySelector('.ds-tag')?.textContent || '')
    return t.includes('检测总数') && t.includes('缺陷数')
  }, { timeout: 12000, label: '口径说明更新为双维度', soft: true })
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
  // ★ 2026-12-12：原 sleep(2800) → 等图表重绘完成（画布数/高度稳定）
  const readChart0 = () => page.evaluate(() => ({
    canvases: document.querySelectorAll('.chart canvas').length,
    h: document.querySelector('.chart')?.clientHeight || 0
  }))
  await waitStable(page, readChart0, {
    timeout: 20000, interval: 400, needSame: 2, accept: (v) => v.canvases > 0, label: '选第二个对象后图表重绘完成'
  })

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
    // ★ 2026-12-12：原 sleep(900) → 等 tooltip 真的有内容
    await waitFor(page, () => ((document.querySelector('.chart')?.innerText || '').trim().length > 0),
      { timeout: 6000, label: '合并 tooltip 出现', soft: true })
  }
  const tipText = await page.evaluate(() =>
    (document.querySelector('.chart')?.innerText || '').replace(/\s+/g, ' ').trim())
  check('「合并」tooltip 给出各对象分量 + 合计', tipText.includes('合计'), tipText.slice(0, 120))

  // ② 单独 = 同一张图内并排（不叠加、不拆画布）
  await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('.seg button')).find(x => (x.textContent || '').trim() === '单独')
    if (b) b.click()
  })
  // ★ 2026-12-12：原 sleep(1500) → 等图表状态稳定（标题/提示/画布一起就位）
  const side = (await waitStable(page, readChart, {
    timeout: 15000, interval: 400, needSame: 2, accept: (v) => v.canvases > 0, label: '「单独」视图渲染完成'
  })) || (await readChart())
  check('「单独」= 同一张图内并排（单画布、不叠加、不拆格）',
    side.canvases === 1 && side.h === 340
      && side.title.includes('单独') && side.hint.includes('并排'),
    `canvas=${side.canvases} 高=${side.h} 标题=${side.title} hint=${side.hint}`)

  // 并排口径不该出现「合计」—— 那是叠加才有的口径
  if (hoverAt) {
    await page.mouse.move(hoverAt.x, hoverAt.y + 6)
    await waitFor(page, () => ((document.querySelector('.chart')?.innerText || '').trim().length > 0),
      { timeout: 6000, label: '单独 tooltip 出现', soft: true })
  }
  const tipSide = await page.evaluate(() =>
    (document.querySelector('.chart')?.innerText || '').replace(/\s+/g, ' ').trim())
  check('「单独」tooltip 只列各对象，不出现合计', !tipSide.includes('合计'), tipSide.slice(0, 120))

  // 切回合并，后续步骤基于合并态
  await page.evaluate(() => {
    const b = Array.from(document.querySelectorAll('.seg button')).find(x => (x.textContent || '').trim() === '合并')
    if (b) b.click()
  })
  // ★ 2026-12-12：原 sleep(1200) → 等切回「合并」后的状态稳定
  const backMerged = (await waitStable(page, readChart, {
    timeout: 15000, interval: 400, needSame: 2, accept: (v) => v.canvases > 0, label: '「合并」视图渲染完成'
  })) || (await readChart())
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
  // ★ 2026-12-12：原 sleep(1500) → 等画布真的出图（width>0）
  await waitFor(page, () => {
    const c = document.querySelector('.chart canvas')
    return !!c && c.width > 0
  }, { timeout: 12000, label: '环形图出图', soft: true })
  const pie = await page.evaluate(() => {
    const c = document.querySelector('.chart canvas')
    return { exists: !!c, w: c ? c.width : 0, title: (document.querySelector('.card-title span')?.textContent || '').trim() }
  })
  check('环形图可渲染', pie.exists && pie.w > 0, `canvas=${pie.w}`)

  // 环形两环不能串位：每个环的渲染状态必须与「它自己的合计」一致 ——
  //   有合计的环要画出扇区；合计为 0 的环只画灰色占位环（不能借别的环的扇区）。
  // ★ 2026-12-12：多个环现在画在同一张 canvas 上（不再一指标一 canvas），
  //   所以改为**分左右半幅**统计饱和色像素 —— 左 = 检测总数环、右 = 缺陷数环。
  //   ECharts 对「合计为 0」的饼图会硬等分画出扇区（并把别的环的百分比标签混进来），
  //   所以全 0 的指标现在画灰色占位环。
  // ★ 2026-12-12 二次修正：期望值不能硬编码「缺陷数一定为 0」——区间一变它就有值了，
  //   那样断言的其实是数据而不是渲染。改成先从表格数据算出两个指标各自的合计，再决定期望。
  // ★ 2026-12-12：canvas.width>0 在 ECharts 初始化即成立，像素还是空的。
  //   读像素类断言（环里有没有扇区）必须等真的画完，否则把"还没画"当成"画错"。
  await waitCanvasPainted(page, '.chart canvas', { timeout: 15000, label: '环形图绘制完成' })
  const readRing = (p) => p.evaluate(() => {
    const c = document.querySelector('.chart canvas')
    if (!c) return { halves: [0, 0], detect: 0, defect: 0 }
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
    // 从表格「行=时间」求和，判断两个数量指标是否真的都为 0
    const heads = Array.from(document.querySelectorAll('.el-table__header th .cell'))
      .map(x => (x.textContent || '').trim())
    const idxDetect = heads.indexOf('检测总数')
    const idxDefect = heads.indexOf('缺陷数')
    const sumCol = idx => idx < 0 ? 0 : Array.from(document.querySelectorAll('.el-table__body tr'))
      .reduce((acc, tr) => {
        const cell = tr.querySelectorAll('td .cell')[idx]
        const n = parseFloat((cell?.textContent || '').replace(/[^\d.-]/g, ''))
        return acc + (isNaN(n) ? 0 : n)
      }, 0)
    return { halves: [stat(0, half), stat(half, c.width - half)], detect: sumCol(idxDetect), defect: sumCol(idxDefect) }
  })
  // ★ 2026-12-12：环形图是「数据到位 → 首帧（灰环占位）→ 二次渲染（真扇区）」两段式。
  //   只等"画布画了东西"会落在首帧灰环上（实测左环 0.18% 被误判成扇区画错）。
  //   这里等「表格合计 + 两侧饱和度」都停止变化，再交给断言判定 —— 不预设结论，只等稳定。
  const pieHalves = (await waitStable(page, readRing, {
    timeout: 20000, interval: 400, needSame: 2,
    accept: (v) => v.detect > 0 || v.defect > 0,
    label: '环形图数据与像素稳定'
  })) || (await readRing(page))
  const [leftSat, rightSat] = pieHalves.halves
  // 左环 = 检测总数、右环 = 缺陷数；有合计 → 必须出扇区，合计为 0 → 必须只画灰环
  const expectRing = (sum, sat) => (sum > 0 ? sat > 2 : sat < 0.5)
  check('环形两环不串位（有合计的环出扇区、合计为 0 的环只画灰色占位环）',
    expectRing(pieHalves.detect, leftSat) && expectRing(pieHalves.defect, rightSat),
    `检测总数合计=${pieHalves.detect} 左环 ${leftSat}% / 缺陷数合计=${pieHalves.defect} 右环 ${rightSat}%`)

  // 表格新增列（良品数）
  await page.evaluate(() => {
    const btns = Array.from(document.querySelectorAll('.seg button'))
    const b = btns.find(x => (x.textContent || '').trim() === '折线')
    if (b) b.click()
  })
  // ★ 2026-12-12：原 sleep(800) → 等「良品数」筹码可点（视图切换后筹码会重建）
  await waitFor(page, () => Array.from(document.querySelectorAll('.chip.sm'))
    .some(x => (x.textContent || '').trim() === '良品数'),
  { timeout: 10000, label: '「良品数」筹码出现', soft: true })
  await page.evaluate(() => {
    const chips = Array.from(document.querySelectorAll('.chip.sm'))
    const b = chips.find(x => (x.textContent || '').trim() === '良品数')
    if (b) b.click()
  })
  // ★ 2026-12-12：原 sleep(1200) → 等对比表表头渲染
  await waitFor(page, () => document.querySelectorAll('.cmp-table .el-table__header-wrapper thead th').length >= 3,
    { timeout: 15000, label: '对比表表头渲染完成', soft: true })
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
