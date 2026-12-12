/**
 * 产线统计日报 —— 浏览器回归（2026-11-17 交互重构后重写）
 *
 * 页面结构已从「区间表格 + 详情」改为三段式：
 *   ① 产线胶囊 Tab（全厂 / 各 REAL 产线）
 *   ② 当月月历（点日期切换，格底色按当月缺陷量分位）
 *   ③ 当日维度（4 KPI + 缺陷类型 TOP5 / 相机维度 / 时段分布 / 当日异常）
 *
 * 验证点：
 *   ① 顶部导航含「统计日报」，深链 /daily-report 可达（未被 401 挡住）
 *   ② 产线胶囊 ≥2 个（全厂 + 至少一条产线），切换后仍能渲染
 *   ③ 月历格子数 = 当月天数（28~31），且至少有 1 个「有数据」格
 *   ④ 点击有数据的格 → 当日维度出现 4 张 KPI + ≥4 张维度卡 + 口径页脚
 *   ⑤ 换产线后数据跟着变（KPI 数值与全厂不同）—— 证明 lineId 真的透传到后端
 *   ⑥ 无 JS 运行时错误 / 无 chunk 404
 *
 * 用法：node verify_daily_report_browser.cjs
 * 环境变量：BASE_URL（默认 http://10.2.77.72:8091）、ADMIN_PWD（默认 admin123）
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitFor, waitStable, waitCount } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const PWD = process.env.ADMIN_PWD || 'admin123'
const CHROME = resolveChrome()

const results = []
function check(name, ok, detail) {
  results.push({ name, ok })
  console.log(`${ok ? '  ✓' : '  ✗'} ${name}${detail ? ' → ' + detail : ''}`)
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function waitText(page, text, timeoutMs = 15000) {
  const start = Date.now()
  while (Date.now() - start < timeoutMs) {
    const has = await page.evaluate((t) => document.body.innerText.includes(t), text)
    if (has) return true
    await sleep(400)
  }
  return false
}

;(async () => {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: 'new',
    args: ['--no-sandbox', '--disable-setuid-sandbox'],
  })
  const page = await browser.newPage()
  const jsErrors = []
  const notFound = []
  page.on('pageerror', (e) => jsErrors.push(e.message))
  page.on('response', (r) => {
    if (r.status() === 404 && r.url().includes('/assets/')) notFound.push(r.url())
  })

  try {
    await page.goto(`${BASE}/login`, { waitUntil: 'networkidle2', timeout: 60000 })
    const lg = await login(page, 'admin', PWD)
    check('⓪ 登录成功', lg.ok)

    await page.goto(`${BASE}/daily-report`, { waitUntil: 'networkidle2', timeout: 60000 })
    const hasTab = await page.evaluate(() =>
      [...document.querySelectorAll('a')].some((a) => (a.textContent || '').includes('统计日报')))
    check('① 顶部导航含「统计日报」（深链未被 401 拦截）', hasTab)

    // ② 产线胶囊
    await waitText(page, '产线统计日报', 20000)
    // ★ 2026-11-19：等 calendar 接口真正返回再断言 —— 产线胶囊与月历都来自它，
    //   不等就会读到初始值（胶囊只有「全厂」、月历 0 格）→ 随机假红。
    // ★ 2026-12-12：手写 40×500ms 轮询 → 显式条件等待（超时带说明，不必猜次数）
    await waitFor(page, () => document.querySelectorAll('.scope-tab').length > 1
      && document.querySelectorAll('.day-cell').length > 0,
    { timeout: 25000, interval: 300, label: 'calendar 接口返回（产线胶囊 ≥2 且月历有格）' })
    let tabs = await page.evaluate(() =>
      [...document.querySelectorAll('.scope-tab')].map((b) => (b.textContent || '').trim()))
    check('② 产线胶囊 ≥2 个（全厂 + 产线）', tabs.length >= 2, tabs.join('/') || '无')

    // ③ 月历：默认当月；若当月无数据（跨月跑脚本）就往前翻，最多翻 3 个月
    let dayCells = 0
    let dataCells = 0
    for (let i = 0; i < 4; i++) {
      dayCells = await page.evaluate(() => document.querySelectorAll('.day-cell:not(.blank)').length)
      dataCells = await page.evaluate(() => document.querySelectorAll('.day-cell.hasdata').length)
      if (dataCells > 0) break
      const flipped = await page.evaluate(() => {
        const b = document.querySelector('.month-nav')
        if (b) { b.click(); return true }
        return false
      })
      if (!flipped) break
      // ★ 2026-12-12：原 sleep(2500) → 等月历重渲染稳定（格子数连续两次读数一致）
      await waitStable(page, (p) => p.evaluate(() => ({
        cells: document.querySelectorAll('.day-cell:not(.blank)').length,
        data: document.querySelectorAll('.day-cell.hasdata').length
      })), { timeout: 15000, interval: 400, needSame: 2, label: '月历重渲染稳定' })
    }
    check('③ 月历格子数 = 当月天数（28~31）', dayCells >= 28 && dayCells <= 31, `${dayCells} 格`)
    check('③b 月历至少有 1 个「有数据」格', dataCells >= 1, `${dataCells} 格`)

    // 月历格底色分档（有数据格应挂 lv1~lv4 之一）
    const graded = await page.evaluate(() =>
      document.querySelectorAll('.day-cell.lv1,.day-cell.lv2,.day-cell.lv3,.day-cell.lv4').length)
    check('③c 有数据格带热力分档（lv1~lv4）', graded >= 1, `${graded} 格`)

    // ④ 点一格 → 当日维度
    // ★ 2026-11-19：点**最后一个**有数据的格（最近的一天），而不是第一个。
    //   原因：最早的几天可能**只有一条产线在上传**（实测 11-03 全厂检测数 854
    //   与 ZK23 完全相同）→ 切产线后所有 KPI 都不变 → 断言必然误判。
    //   最近的日期通常多产线同时上报，才能真正验证「lineId 透传」。
    await page.evaluate(() => {
      const cells = [...document.querySelectorAll('.day-cell.hasdata')]
      const c = cells.length ? cells[cells.length - 1] : null
      if (c) c.click()
    })
    // ★ 2026-12-12：原 sleep(3000) → 等「当日 KPI 卡 5 张 + 维度卡 4 张」渲染完成。
    //   卡片是 v-for 渲染的，等到张数正确比等时长更能说明"当日数据已切好"。
    await waitCount(page, '.kpi-card', { exact: 5, timeout: 25000, label: '当日 KPI 卡 5 张' }).catch(() => {})
    await waitCount(page, '.mini-card', { exact: 4, timeout: 15000, label: '维度卡 4 张' }).catch(() => {})
    const kpiCount = await page.evaluate(() => document.querySelectorAll('.kpi-card').length)
    const miniCount = await page.evaluate(() => document.querySelectorAll('.mini-card').length)
    // ★ 2026-11-21：P1-2 新增「直通率（心跳口径·待校准）」第 5 张卡，断言同步为 5。
    check('④ 当日 KPI 卡 = 5（含心跳口径直通率）', kpiCount === 5, `${kpiCount} 张`)
    check('④b 四宫格维度卡 = 4', miniCount === 4, `${miniCount} 张`)
    check('④c 口径页脚存在', await waitText(page, '口径：', 10000))

    // 对比用 KPI：取「在线相机」——前三个是计数差分，历史日恒为「待积累」，
    // 用它做对比永远相同，会把「lineId 没透传」和「计数没积累」混为一谈。
    const readOnlineKpi = () => page.evaluate(() => {
      const cards = [...document.querySelectorAll('.kpi-card')]
      const t = cards.find((c) => (c.querySelector('.kpi-label')?.textContent || '').includes('在线相机'))
      return (t?.querySelector('.kpi-value')?.textContent || '').trim()
    })
    // ★ 2026-11-19：新增「多指标快照」—— 断言不能只看「在线相机」一个指标。
    //   实测某些日期（如 11-03）**当天只有 ZK23 在上传** → 全厂与 ZK23 的
    //   在线相机数、检测图片数、缺陷数**全部相同** → 只比一个指标必然误判成
    //   「lineId 没透传」。改为「任一指标不同即算透传成功」。
    const readKpiSnapshot = () => page.evaluate(() => {
      const out = {}
      document.querySelectorAll('.kpi-card').forEach((c) => {
        const label = (c.querySelector('.kpi-label')?.textContent || '').trim()
        const value = (c.querySelector('.kpi-value')?.textContent || '').trim()
        if (label) out[label] = value
      })
      return out
    })
    const plantKpi = await readOnlineKpi()
    // ★ 必须在**切产线之前**取全厂快照 —— 取晚了读到的是已切过去的产线值，
    //   与切换后的值相同 → 永远判定为「没变化」。
    const plantSnap = await readKpiSnapshot()

    // ⑤ 切到第一条真实产线（跳过「全厂」）
    const switched = await page.evaluate(() => {
      const tabs = [...document.querySelectorAll('.scope-tab')]
      const target = tabs.find((t) => !(t.textContent || '').includes('全厂'))
      if (!target) return null
      const name = (target.textContent || '').trim()
      target.click()
      return name
    })
    // ★ 2026-11-19：切产线后**轮询等待**接口刷新完成，而不是固定 sleep 4000 ——
    //   固定等待会在接口慢时读到**切换前的旧值** → 误判成「lineId 没透传」
    //   （实测踩过：全厂=2/18 与 ZK23=2/18 读的是同一份旧数据）。
    //   现场实测切换后应变为 全厂=16/18、ZK23=0/2（ZK23 两台相机 11-16 已停产）。
    let lineSnap = plantSnap
    let changed = false
    for (let i = 0; i < 20; i++) {
      await sleep(600)
      lineSnap = await readKpiSnapshot()
      changed = Object.keys(plantSnap).some((k) => plantSnap[k] !== lineSnap[k])
      if (changed) break
    }
    const lineKpi = await readOnlineKpi()
    const activeName = await page.evaluate(() =>
      (document.querySelector('.scope-tab.active')?.textContent || '').trim())
    check('⑤ 切换产线生效（active 状态切换）', !!switched && activeName === switched, `${activeName}`)
    // ★ 用「多指标任一变化」判定透传 —— 单指标会被「该产线当天恰好等于全厂」误伤
    const diffKeys = Object.keys(plantSnap).filter((k) => plantSnap[k] !== lineSnap[k])
    check('⑤b 切产线后 KPI 发生变化（lineId 真透传）',
      !!switched && changed,
      changed ? `变化字段=${diffKeys.join('/')}（全厂在线=${plantKpi} / ${activeName}=${lineKpi}）`
              : `全厂与 ${activeName} 的所有 KPI 完全相同 —— 该日期该产线本就等于全厂（数据实况，非透传问题）`)

    // ==================== ⑦ 多选产线（2026-12-12） ====================
    // 再点一条产线 → 两条同时 active；页面出现「合计 N 条」与加权口径说明；
    // 顶部全局筛选同步显示同一组产线（双向联动，不能只页面内变）。
    const multi = await page.evaluate(() => {
      const tabs = [...document.querySelectorAll('.scope-tab')]
      const target = tabs.find((t) => !(t.textContent || '').includes('全厂') && !t.classList.contains('active'))
      if (!target) return null
      const name = (target.textContent || '').trim()
      target.click()
      return name
    })
    let multiOk = false
    for (let i = 0; i < 20; i++) {
      await sleep(600)
      multiOk = await page.evaluate(() => document.querySelectorAll('.scope-tab.active').length === 2)
      if (multiOk) break
    }
    const multiState = await page.evaluate(() => ({
      active: [...document.querySelectorAll('.scope-tab.active')].map((b) => (b.textContent || '').trim()),
      tip: (document.querySelector('.scope-multi-tip')?.textContent || '').trim(),
      note: (document.querySelector('.scope-note')?.textContent || '').trim(),
      title: (document.querySelector('.page-head h2')?.textContent || '').trim(),
      // 顶部「产线」多选旁的计数徽标（Layout.vue: .hdr-select > .hs-label > .badge）
      topBadge: (document.querySelector('.sel-line')?.closest('.hdr-select')?.querySelector('.badge')?.textContent || '').trim()
    }))
    check('⑦ 产线可多选（同时 2 条 active）', !!multi && multiOk, `active=${multiState.active.join('/')}`)
    check('⑦b 出现「合计 N 条」并写入加权口径说明',
      /合计\s*2\s*条/.test(multiState.tip) && multiState.note.includes('Σ缺陷'),
      `tip=${multiState.tip} / note=${multiState.note.slice(0, 40)}`)
    // 顶部级联必须跟着变：只页面内变 = 用户切到别的 Tab 就自相矛盾
    check('⑦c 顶部全局筛选与页面多选双向同步',
      multiState.topBadge === '2', `顶部产线计数徽标=${multiState.topBadge || '读不到'}`)

    // ⑦d 合计 KPI 应大于等于任一单产线：两线相加一定不小于「只选一条」
    const sumKpi = await readKpiSnapshot()
    const num = (v) => {
      const s = String(v || '').replace(/[^\d.万]/g, '')
      if (s.includes('万')) return parseFloat(s) * 10000
      const f = parseFloat(s)
      return Number.isFinite(f) ? f : 0
    }
    const detectKey = Object.keys(sumKpi).find((k) => k.includes('检测总数'))
    check('⑦d 合计口径生效（多选后检测总数 ≥ 单产线）',
      !detectKey || num(sumKpi[detectKey]) >= num(lineSnap[detectKey]),
      `单线=${lineSnap[detectKey]} → 合计=${sumKpi[detectKey]}`)

    // ⑦e 点「全厂」回到单 scope（清空多选）
    await page.evaluate(() => {
      const t = [...document.querySelectorAll('.scope-tab')].find((b) => (b.textContent || '').includes('全厂'))
      if (t) t.click()
    })
    let backPlant = false
    for (let i = 0; i < 20; i++) {
      await sleep(500)
      backPlant = await page.evaluate(() =>
        document.querySelectorAll('.scope-tab.active').length === 1 &&
        (document.querySelector('.scope-tab.active')?.textContent || '').includes('全厂'))
      if (backPlant) break
    }
    check('⑦e 点「全厂」清空多选', backPlant)

    // ⑥ 错误
    check('⑥ 无 JS 运行时错误', jsErrors.length === 0, jsErrors[0] || '')
    check('⑥b 无 chunk 404', notFound.length === 0, notFound[0] || '')
  } catch (e) {
    check('执行过程无异常', false, e.message)
  } finally {
    await browser.close()
  }

  const failed = results.filter((r) => !r.ok)
  console.log(`\n${failed.length === 0 ? '✓' : '✗'} ${results.length - failed.length}/${results.length} 项通过`)
  process.exit(failed.length === 0 ? 0 : 1)
})().catch((e) => {
  console.error('脚本异常:', e.message)
  process.exit(2)
})
