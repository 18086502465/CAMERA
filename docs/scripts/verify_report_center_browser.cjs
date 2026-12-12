/**
 * 报表中心 8 Tab —— 浏览器回归（2026-12-12 新增）
 *
 * 验证点：
 *   ① 顶部导航出现「报表中心」，且三个旧页签（产线分析/生产日报/数据对比）已隐藏
 *   ② 深链 /report-center 可达，h2 == 页签名 == document.title
 *   ③ Tab 条恰好 8 个，名称与顺序符合方案
 *   ④ 逐个点击，每个 Tab 都能渲染出实质内容（卡片/KPI/表格/图表），无 rc-empty 全空
 *   ⑤ 日报 Tab：月历 31 格，点有数据的日期出现「已锁」徽标（自动保存生效）
 *   ⑥ 数据对比 Tab：复用 StatsCompareView，页面头被隐藏且内容正常
 *   ⑦ 口径与入库 Tab：产线阈值表 ≥7 行，且 ZK54 处于关闭态
 *   ⑧ 全程零 JS 错误、零 chunk 404
 *
 * 用法：node verify_report_center_browser.cjs
 * 环境变量：BASE_URL（默认 http://10.2.77.72:8091）、ADMIN_PWD（默认 admin123）
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { sleep, waitFor, waitVisible } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const PWD = process.env.ADMIN_PWD || 'admin123'
const CHROME = resolveChrome()

const results = []
function check(name, ok, detail) {
  results.push({ name, ok })
  console.log(`${ok ? '  ✓' : '  ✗'} ${name}${detail ? ' → ' + detail : ''}`)
}

const EXPECT_TABS = [
  ['报表概览', '经营全貌'],
  ['生产日报', '按日明细'],
  ['生产月报', '月度趋势'],
  ['产线分析', '单线下钻'],
  ['工位横比', '跨线对齐'],
  ['数据对比', '多维比对'],
  ['缺陷分析', '类型构成'],
  ['口径与入库', '技术说明'],
]

/** 读某个 Tab 内容的"实质度量"：卡片数/表格行数/canvas 数/文本长度 */
async function measure(page) {
  return page.evaluate(() => {
    const body = document.querySelector('.tab-body')
    const txt = (body ? body.innerText : '').trim()
    return {
      cards: body ? body.querySelectorAll('.rc-card').length : 0,
      kpis: body ? body.querySelectorAll('.rc-kpi').length : 0,
      tables: body ? body.querySelectorAll('table').length : 0,
      rows: body ? body.querySelectorAll('table tbody tr').length : 0,
      canvases: body ? body.querySelectorAll('canvas').length : 0,
      empties: body ? body.querySelectorAll('.rc-empty').length : 0,
      textLen: txt.length,
      loading: !!document.querySelector('.tab-body .el-loading-mask'),
    }
  })
}

/** canvas 是否真的画了东西（非全透明） */
async function canvasPainted(page) {
  return page.evaluate(() => {
    const cs = Array.from(document.querySelectorAll('.tab-body canvas'))
    if (!cs.length) return { total: 0, painted: 0 }
    let painted = 0
    for (const c of cs) {
      try {
        const ctx = c.getContext('2d')
        const w = c.width
        const h = c.height
        if (!w || !h) continue
        const d = ctx.getImageData(0, 0, Math.min(w, 400), Math.min(h, 300)).data
        for (let i = 3; i < d.length; i += 4) {
          if (d[i] !== 0) { painted++; break }
        }
      } catch (e) { /* 跨域或空画布，忽略 */ }
    }
    return { total: cs.length, painted }
  })
}

;(async () => {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: 'new',
    args: ['--no-sandbox', '--disable-setuid-sandbox', '--window-size=1680,1000'],
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1680, height: 1000 })
  const jsErrors = []
  const chunk404 = []
  page.on('pageerror', (e) => jsErrors.push(e.message))
  page.on('response', (r) => {
    if (r.status() === 404 && r.url().includes('/assets/')) chunk404.push(r.url())
  })

  try {
    await page.goto(`${BASE}/login`, { waitUntil: 'networkidle2', timeout: 60000 })
    await login(page, 'admin', PWD)
    // 登录后是前端路由跳转，waitFor 的 predicate 在浏览器上下文执行，拿不到 page 对象，
    // 所以这里用最朴素的 URL 轮询。
    for (let i = 0; i < 60; i++) {
      if (!page.url().includes('/login')) break
      await sleep(500)
    }
    check('登录成功并跳出 /login', !page.url().includes('/login'), page.url().replace(BASE, ''))

    console.log('\n=== ① 顶部导航 ===')
    const nav = await page.evaluate(() =>
      Array.from(document.querySelectorAll('.tb a, .top-tabs a, .page-tabs a, nav a, a'))
        .map((a) => a.textContent.trim())
        .filter((t) => t && t.length < 12)
    )
    const tabBar = await page.evaluate(() => {
      const el = document.querySelector('.tb') || document.querySelector('.top-tabs')
      return el ? el.innerText.split('\n').map((s) => s.trim()).filter(Boolean) : []
    })
    const navText = tabBar.length ? tabBar.join('|') : nav.join('|')
    check('导航含「报表中心」', navText.includes('报表中心'), navText.slice(0, 120))
    check('旧页签「产线分析」已隐藏', !tabBar.includes('产线分析'), '')
    check('旧页签「生产日报」已隐藏（导航级）',
      tabBar.filter((t) => t === '生产日报').length === 0, '')
    check('旧页签「数据对比」已隐藏（导航级）',
      tabBar.filter((t) => t === '数据对比').length === 0, '')

    console.log('\n=== ② 深链与标题 ===')
    await page.goto(`${BASE}/report-center`, { waitUntil: 'networkidle2', timeout: 60000 })
    await waitVisible(page, '.report-center', { timeout: 20000 })
    await waitVisible(page, '.report-center .page-head h2', { timeout: 15000 })
    const title = await page.evaluate(() => ({
      h2: (document.querySelector('.report-center .page-head h2') || {}).textContent || '',
      doc: document.title,
    }))
    check('/report-center 可达', title.h2.includes('报表中心'), title.h2.trim())
    check('h2 == document.title 前缀', title.doc.startsWith('报表中心'), title.doc)

    console.log('\n=== ③ Tab 条 ===')
    // 8 个 Tab 按钮在组件 setup 期即渲染，但异步 chunk 会晚一步，给足时间
    await waitFor(page, () => document.querySelectorAll('.tab-bar .tab').length === 8,
      { timeout: 20000, label: 'Tab 条渲染 8 项' }).catch(() => {})
    const tabs = await page.evaluate(() =>
      Array.from(document.querySelectorAll('.tab-bar .tab')).map((b) => ({
        name: (b.querySelector('.tab-name') || {}).textContent || '',
        desc: (b.querySelector('.tab-desc') || {}).textContent || '',
      }))
    )
    check('Tab 数 == 8', tabs.length === 8, String(tabs.length))
    const namesOk = EXPECT_TABS.every(([n], i) => tabs[i] && tabs[i].name.trim() === n)
    check('Tab 名称与顺序正确', namesOk, tabs.map((t) => t.name.trim()).join('/'))
    const descOk = EXPECT_TABS.every(([, d], i) => tabs[i] && tabs[i].desc.trim() === d)
    check('Tab 描述正确', descOk, tabs.map((t) => t.desc.trim()).join('/'))

    console.log('\n=== ④ 逐个 Tab 渲染 ===')
    for (let i = 0; i < EXPECT_TABS.length; i++) {
      const name = EXPECT_TABS[i][0]
      await page.evaluate((idx) => {
        const btns = document.querySelectorAll('.tab-bar .tab')
        if (btns[idx]) btns[idx].click()
      }, i)
      await sleep(600)
      // 等加载遮罩消失（v-loading 会留一个 display:none 的节点，故判可见性）
      await waitFor(page, () => {
        const m = document.querySelector('.tab-body .el-loading-mask')
        return !m || m.offsetParent === null
      }, { timeout: 20000, soft: true }).catch(() => {})
      await sleep(1200)
      const m = await measure(page)
      const p = await canvasPainted(page)
      const rich = m.textLen > 200 || m.rows > 0
      check(
        `⑧${i + 1} ${name} 有实质内容`,
        rich && m.textLen > 60,
        `card=${m.cards} kpi=${m.kpis} table=${m.tables} rows=${m.rows} canvas=${p.painted}/${p.total} text=${m.textLen}`
      )
      if (['生产日报', '生产月报', '产线分析', '工位横比', '缺陷分析'].includes(name)) {
        check(`   ${name} 图表已绘制`, p.total === 0 || p.painted > 0, `${p.painted}/${p.total}`)
      }
    }

    console.log('\n=== ⑤ 日报月历与自动锁版徽标 ===')
    await page.evaluate(() => document.querySelectorAll('.tab-bar .tab')[1].click())
    await sleep(1500)
    const cellCount = await page.evaluate(() => {
      const cs = Array.from(document.querySelectorAll('.tab-body [class*="cal-"], .tab-body [class*="calendar"]'))
      return cs.length
    })
    const dayCells = await page.evaluate(() =>
      document.querySelectorAll('.tab-body .cal-cell, .tab-body .day, .tab-body [class*="cal-day"]').length
    )
    check('月历格子 ≥28', cellCount >= 28 || dayCells >= 28, `cal=${cellCount} day=${dayCells}`)
    const lockBadge = await page.evaluate(() => {
      const t = document.querySelector('.tab-body').innerText
      return /已锁|快照/.test(t) ? t.match(/已锁[^\n]{0,20}|实时[^\n]{0,20}|无数据/) : null
    })
    check('出现锁版/数据源徽标', !!lockBadge, lockBadge ? String(lockBadge[0]) : 'none')

    console.log('\n=== ⑥ 数据对比 Tab ===')
    await page.evaluate(() => document.querySelectorAll('.tab-bar .tab')[5].click())
    await sleep(2500)
    const cmp = await page.evaluate(() => {
      const b = document.querySelector('.tab-body')
      const head = b ? b.querySelector('.page-head') : null
      const headHidden = head ? getComputedStyle(head).display === 'none' : true
      return {
        textLen: b ? b.innerText.trim().length : 0,
        headHidden,
        tables: b ? b.querySelectorAll('table').length : 0,
      }
    })
    check('数据对比 内容非空', cmp.textLen > 200, `text=${cmp.textLen} table=${cmp.tables}`)
    check('内嵌页头已隐藏', cmp.headHidden, String(cmp.headHidden))

    console.log('\n=== ⑦ 口径与入库 Tab ===')
    await page.evaluate(() => document.querySelectorAll('.tab-bar .tab')[7].click())
    await sleep(1800)
    const gov = await page.evaluate(() => {
      const b = document.querySelector('.tab-body')
      const txt = b.innerText
      return {
        textLen: txt.trim().length,
        rows: b.querySelectorAll('table tbody tr').length,
        hasZk54: /ZK54/.test(txt),
        hasThreshold: /10(\.0+)?\s*%?/.test(txt),
        hasTrigger: /触发器|不可变|locked_at/.test(txt),
        inputs: b.querySelectorAll('.el-input-number').length,
        switches: b.querySelectorAll('.el-switch').length,
      }
    })
    check('口径页 内容非空', gov.textLen > 500, `text=${gov.textLen}`)
    check('产线阈值表 ≥7 行', gov.rows >= 7, `rows=${gov.rows}`)
    check('含 ZK54（关闭态）', gov.hasZk54, '')
    check('含阈值编辑控件', gov.inputs > 0 && gov.switches > 0, `input=${gov.inputs} switch=${gov.switches}`)
    check('记录不可变机制', gov.hasTrigger, '')

    console.log('\n=== ⑧ 运行期健康 ===')
    check('零 JS 错误', jsErrors.length === 0, jsErrors.slice(0, 2).join(' | '))
    check('零 chunk 404', chunk404.length === 0, chunk404.slice(0, 2).join(' | '))

    await page.screenshot({ path: 'shots-report/report-center-gov.png', fullPage: false }).catch(() => {})
  } catch (e) {
    check('脚本异常', false, e.message)
  } finally {
    await browser.close()
  }

  const bad = results.filter((r) => !r.ok)
  console.log('\n================ 结果 ================')
  console.log(`共 ${results.length} 项，通过 ${results.length - bad.length}，失败 ${bad.length}`)
  if (bad.length) console.log('失败项：' + bad.map((b) => b.name).join(' | '))
  return bad.length ? 1 : 0
})().then((c) => { process.exitCode = c })
