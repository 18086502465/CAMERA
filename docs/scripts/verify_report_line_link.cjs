/**
 * 报表中心「产线筛选与顶部全局筛选联动」—— 浏览器验收（2026-12-12 新增）
 *
 * 背景：报表中心曾自带一套产线筛选，与顶部全局筛选各说一套，
 * 会出现「顶部显示 ZK65、页面却看全厂」的错位。本次改为同一个筛选，双向同步。
 *
 * 验证点：
 *   ① 全厂基线：进入报表中心，检测量 KPI 有值
 *   ② 产线候选正确：ZK54（无 REAL 相机）/ZK19（无上报数据）/ZK23（无上报数据）灰显且写明原因
 *   ③ 顶部选 ZK65 → 页面 KPI 变化 + 页内下拉显示 ZK65 + 请求带 lineIds=9
 *   ④ 顶部多选 ZK06 → 两条线都生效，KPI 再变
 *   ⑤ 页内清空 → 顶部选择同步清空（回全厂）
 *   ⑥ 页内选 ZK22 → 顶部同步为 ZK22（写回方向）
 *   ⑦ 停留在工位横比 Tab 改顶部产线 → 数据真的重拉（容器只在切 Tab 时重挂载）
 *   ⑧ 产线分析 Tab → 单线下钻自动定位到全局所选产线
 *   ⑨ 全程零 JS 错误
 *
 * 用法：node verify_report_line_link.cjs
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

/** 打开下拉、点某个选项（按文本包含匹配，跳过 disabled） */
async function pickOption(page, selectSel, text) {
  await page.click(`${selectSel} .el-select__wrapper`)
  await sleep(350)
  const clicked = await page.evaluate((txt) => {
    const drops = Array.from(document.querySelectorAll('.el-select-dropdown'))
      .filter((d) => d.offsetParent !== null)
    for (const d of drops) {
      for (const it of d.querySelectorAll('.el-select-dropdown__item')) {
        if (it.classList.contains('is-disabled')) continue
        if (it.innerText.replace(/\s+/g, '').includes(txt)) {
          it.click()
          return true
        }
      }
    }
    return false
  }, text)
  await sleep(500)
  await page.keyboard.press('Escape') // 多选点选后弹层不自动关
  await sleep(250)
  return clicked
}

/** 读下拉展开后的选项列表：[{ text, disabled }] */
async function readOptions(page, selectSel) {
  await page.click(`${selectSel} .el-select__wrapper`)
  await sleep(400)
  const list = await page.evaluate(() => {
    const drops = Array.from(document.querySelectorAll('.el-select-dropdown'))
      .filter((d) => d.offsetParent !== null)
    const out = []
    for (const d of drops) {
      for (const it of d.querySelectorAll('.el-select-dropdown__item')) {
        out.push({
          text: (it.innerText || '').replace(/\s+/g, ''),
          disabled: it.classList.contains('is-disabled')
        })
      }
    }
    return out
  })
  await page.keyboard.press('Escape')
  await sleep(250)
  return list
}

/** 读某个 el-select 已选中的文本（多选返回数组，剔除 placeholder） */
async function selectedTexts(page, selectSel) {
  return page.evaluate((sel) => {
    const box = document.querySelector(sel)
    if (!box) return []
    return Array.from(box.querySelectorAll('.el-select__selected-item'))
      .map((e) => (e.innerText || '').replace(/\s+/g, ' ').trim())
      .filter((t) => t && !t.includes('全部'))
  }, selectSel)
}

/** 清空某个多选：先试 hover 出的 clear 图标（真实鼠标点击），再退回逐项 Backspace */
async function clearSelect(page, selectSel) {
  const box = await page.$(selectSel)
  if (!box) return false
  const b = await box.boundingBox()
  if (b) await page.mouse.move(b.x + b.width - 18, b.y + b.height / 2)
  await sleep(350)
  const clearEl = await page.$(`${selectSel} .el-select__clear`)
  if (clearEl) {
    const cb = await clearEl.boundingBox()
    if (cb) {
      await page.mouse.click(cb.x + cb.width / 2, cb.y + cb.height / 2)
      await sleep(700)
    }
  }
  // 兜底：Element 多选支持聚焦后 Backspace 逐个删 tag
  for (let i = 0; i < 10; i++) {
    const left = await selectedTexts(page, selectSel)
    if (!left.length) break
    await page.click(`${selectSel} .el-select__wrapper`)
    await sleep(150)
    await page.keyboard.press('Backspace')
    await sleep(400)
  }
  await page.keyboard.press('Escape')
  await sleep(350)
  return (await selectedTexts(page, selectSel)).length === 0
}

/** 顶部「产线」数量徽标 —— collapse-tags 会把多选折叠成「+1」，读 tag 文本不可靠，读数字最稳 */
async function topBadge(page) {
  return page.evaluate(() => {
    const el = document.querySelector('.hdr .hs-label .badge')
    const n = el ? parseInt((el.innerText || '').trim(), 10) : 0
    return Number.isFinite(n) ? n : 0
  })
}

/** 报表概览的 KPI：返回 {检测量, NG率} 的原始文本 */
async function overviewKpi(page) {
  return page.evaluate(() => {
    const box = document.querySelector('.tab-body')
    if (!box) return {}
    const kpis = Array.from(box.querySelectorAll('.rc-kpi'))
    const pick = (kw) => {
      const k = kpis.find((x) => (x.innerText || '').includes(kw))
      const v = k ? k.querySelector('.k-value') : null
      return v ? (v.innerText || '').replace(/\s+/g, '') : ''
    }
    return { detect: pick('检测量'), rate: pick('NG率') }
  })
}

/** 等概览检测量变成「不是 prev」 */
function waitDetectChange(page, prev, label) {
  return waitFor(page, (before) => {
    const kpis = Array.from(document.querySelectorAll('.tab-body .rc-kpi'))
    const k = kpis.find((x) => (x.innerText || '').includes('检测量'))
    const v = k ? k.querySelector('.k-value') : null
    const t = v ? (v.innerText || '').replace(/\s+/g, '') : ''
    return !!t && t !== before
  }, { timeout: 25000, label }, prev)
}

/** 切到某个 Tab（按名称） */
async function clickTab(page, name) {
  await page.evaluate((n) => {
    const t = Array.from(document.querySelectorAll('.tab-bar .tab')).find((x) => x.innerText.includes(n))
    if (t) t.click()
  }, name)
  await sleep(400)
}

/** 所有 report-center 请求的 URL（解码后） */
function trackRequests(page) {
  const list = []
  page.on('request', (r) => {
    const u = r.url()
    if (u.includes('/report-center/')) list.push(decodeURIComponent(u))
  })
  return list
}

const hit = (urls, keyword) => urls.filter((u) => u.includes(keyword))

;(async () => {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1680, height: 1000 })

  const jsErrors = []
  page.on('pageerror', (e) => jsErrors.push(String(e && e.message ? e.message : e)))

  let reqs = []
  try {
    // ---------- 登录 ----------
    await page.goto(`${BASE}/login`, { waitUntil: 'networkidle2', timeout: 60000 })
    await login(page, 'admin', PWD)
    await waitFor(page, () => {
      const tk = localStorage.getItem('camera_token') || localStorage.getItem('token') || ''
      return !!tk && !location.href.includes('/login')
    }, { timeout: 25000, label: '登录完成' })
    reqs = trackRequests(page)

    // ---------- ① 全厂基线 ----------
    await page.goto(`${BASE}/report-center`, { waitUntil: 'networkidle2', timeout: 60000 })
    await waitVisible(page, '.report-center', { timeout: 20000, label: '报表中心容器' })
    await waitFor(page, () => {
      const v = document.querySelector('.tab-body .rc-kpi .k-value')
      return !!v && !!(v.innerText || '').trim()
    }, { timeout: 25000, label: '概览 KPI 出现在页面上' })
    const base = await overviewKpi(page)
    check('① 全厂基线有检测量', !!base.detect, `检测量=${base.detect} NG率=${base.rate}`)
    check('① 全厂时页内无产线标签', (await selectedTexts(page, '.line-select')).length === 0, JSON.stringify(await selectedTexts(page, '.line-select')))
    check('① 初始顶部未选产线', (await topBadge(page)) === 0, `badge=${await topBadge(page)}`)

    // ---------- ② 候选与灰显原因 ----------
    const pageOpts = await readOptions(page, '.line-select')
    const byCode = (code) => pageOpts.find((o) => o.text.startsWith(code)) || {}
    check('② 下拉列出 7 条产线', pageOpts.length === 7, `${pageOpts.length} 条`)
    // ZK54 是纯 TEST 线：配置已关闭 + 无 REAL 相机，两条都成立，报「已关闭」是更直接的原因
    check('② ZK54 灰显且写明原因', !!byCode('ZK54').disabled && /已关闭|无REAL相机/.test(byCode('ZK54').text), byCode('ZK54').text || '缺失')
    check('② ZK19 灰显且写明无上报数据', !!byCode('ZK19').disabled && byCode('ZK19').text.includes('无上报数据'), byCode('ZK19').text || '缺失')
    check('② ZK23 灰显且写明无上报数据', !!byCode('ZK23').disabled && byCode('ZK23').text.includes('无上报数据'), byCode('ZK23').text || '缺失')
    check('② 有数据的 4 条线可选', ['ZK65', 'ZK06', 'ZK09', 'ZK22'].every((c) => !byCode(c).disabled && !byCode(c).text.includes('（')),
      ['ZK65', 'ZK06', 'ZK09', 'ZK22'].map((c) => byCode(c).text).join(' / '))

    // ---------- ③ 顶部选 ZK65 ----------
    reqs.length = 0
    const ok65 = await pickOption(page, '.hdr .sel-line', 'ZK65')
    check('③ 顶部可选中 ZK65', ok65, '')
    await waitDetectChange(page, base.detect, '检测量随 ZK65 变化')
    const k65 = await overviewKpi(page)
    const pageSel65 = await selectedTexts(page, '.line-select')
    check('③ 页面 KPI 随顶部变化', k65.detect !== base.detect, `${base.detect} → ${k65.detect}`)
    check('③ 页内下拉同步显示 ZK65', JSON.stringify(pageSel65).includes('ZK65'), JSON.stringify(pageSel65))
    const urls65 = hit(reqs, '/overview')
    check('③ 概览请求带 lineIds=9', urls65.some((u) => /lineIds=9(&|$)/.test(u)), urls65.slice(-1)[0] || '无请求')
    check('③ 出现「跟随顶部」提示', !!(await page.$('.link-tip')), '')

    await page.screenshot({ path: 'shots-report/09-link-top-zk65.png', fullPage: false })

    // ---------- ④ 顶部再加 ZK06（多选） ----------
    reqs.length = 0
    const ok06 = await pickOption(page, '.hdr .sel-line', 'ZK06')
    check('④ 顶部可多选 ZK06', ok06, '')
    await waitDetectChange(page, k65.detect, '加选第二条有数据的线后检测量再变')
    const k2 = await overviewKpi(page)
    const badge2 = await topBadge(page)
    check('④ 顶部 badge = 2（两条线）', badge2 === 2, `badge=${badge2}`)
    check('④ 两条线 KPI 再变', k2.detect !== k65.detect, `${k65.detect} → ${k2.detect}`)
    const u2 = hit(reqs, '/overview')
    check('④ 请求 lineIds 同时含 9 与 10',
      u2.some((u) => u.includes('lineIds=9') && u.includes('10')),
      u2.slice(-1)[0] || '无请求')

    // ---------- ⑤ 页内清空 → 顶部同步清空 ----------
    const cleared = await clearSelect(page, '.line-select')
    check('⑤ 页内多选可被清空', cleared, '')
    const topCleared = await waitFor(page, () => {
      const badge = document.querySelector('.hdr .hs-label .badge')
      const box = document.querySelector('.hdr .sel-line')
      return !badge && !!box && /全部产线/.test(box.innerText || '')
    }, { timeout: 15000, label: '顶部产线选择被清空', soft: true })
    const kAll = await overviewKpi(page)
    check('⑤ 页内清空后顶部同步清空', topCleared && (await topBadge(page)) === 0, `badge=${await topBadge(page)}`)
    check('⑤ 回到全厂数值', kAll.detect === base.detect, `${base.detect} vs ${kAll.detect}`)

    // ---------- ⑥ 页内选 ZK22 → 写回顶部 ----------
    const okPage22 = await pickOption(page, '.line-select', 'ZK22')
    check('⑥ 页内可选中 ZK22', okPage22, '')
    const topHas22 = await waitFor(page, () => {
      const badge = document.querySelector('.hdr .hs-label .badge')
      const box = document.querySelector('.hdr .sel-line')
      return !!badge && badge.innerText.trim() === '1' && !!box && (box.innerText || '').includes('ZK22')
    }, { timeout: 15000, label: '顶部同步为 ZK22（单条不折叠）', soft: true })
    check('⑥ 页内改动写回顶部', topHas22 && (await topBadge(page)) === 1, `badge=${await topBadge(page)}`)

    // ---------- ⑦ 停留在工位横比 Tab 改顶部产线 ----------
    await clickTab(page, '工位横比')
    await waitFor(page, () => {
      const b = document.querySelector('.tab-body')
      return !!b && (b.querySelectorAll('.rc-card').length > 0 || b.querySelectorAll('.rc-empty').length > 0)
    }, { timeout: 25000, label: '工位横比渲染出卡片或空态', soft: true })
    await sleep(1800)
    const readStation = () => page.evaluate(() => {
      const b = document.querySelector('.tab-body')
      return {
        text: b ? (b.innerText || '').replace(/\s+/g, '').slice(0, 500) : '',
        rows: b ? b.querySelectorAll('tbody tr').length : 0,
        canvases: b ? b.querySelectorAll('canvas').length : 0
      }
    })
    const st1 = await readStation()
    reqs.length = 0
    await clearSelect(page, '.line-select')
    await sleep(400)
    await pickOption(page, '.hdr .sel-line', 'ZK06')
    await sleep(3500)
    const st2 = await readStation()
    const stCalls = hit(reqs, '/station-compare')
    check('⑦ 工位横比页重拉了数据', stCalls.length > 0, `${stCalls.length} 次请求`)
    check('⑦ 请求带 lineIds=10', stCalls.some((u) => /lineIds=10(&|$)/.test(u)), stCalls.slice(-1)[0] || '无请求')
    check('⑦ 页面内容真的变了', st1.text !== st2.text || st1.rows !== st2.rows,
      `rows ${st1.rows}→${st2.rows} canvases ${st1.canvases}→${st2.canvases}`)

    // ---------- ⑧ 产线分析自动定位 ----------
    await clickTab(page, '产线分析')
    await waitFor(page, () => {
      const b = document.querySelector('.tab-body')
      return !!b && (b.querySelectorAll('.rc-card').length > 0 || b.querySelectorAll('.rc-empty').length > 0)
    }, { timeout: 25000, label: '产线分析渲染出卡片或空态', soft: true })
    await sleep(1800)
    const lineTabSel = await page.evaluate(() => {
      const body = document.querySelector('.tab-body')
      if (!body) return []
      const box = body.querySelector('.el-select')
      if (!box) return []
      return Array.from(box.querySelectorAll('.el-select__selected-item'))
        .map((e) => (e.innerText || '').replace(/\s+/g, ' ').trim())
        .filter(Boolean)
    })
    check('⑧ 产线分析定位到 ZK06', lineTabSel.some((x) => x.includes('ZK06')), JSON.stringify(lineTabSel))
    const lineTabData = await page.evaluate(() => {
      const b = document.querySelector('.tab-body')
      return {
        kpis: b ? b.querySelectorAll('.rc-kpi').length : 0,
        rows: b ? b.querySelectorAll('tbody tr').length : 0,
        canvases: b ? b.querySelectorAll('canvas').length : 0
      }
    })
    check('⑧ 产线分析有实质内容', lineTabData.rows > 0 || lineTabData.canvases > 0, JSON.stringify(lineTabData))

    await page.screenshot({ path: 'shots-report/10-link-line-tab.png', fullPage: false })

    // ---------- ⑨ 工厂切换 → 产线候选收敛 ----------
    await clickTab(page, '报表概览')
    await sleep(1200)
    const okFactory = await pickOption(page, '.hdr .sel-factory', '一期')
    check('⑨ 顶部可切到一期工厂', okFactory, '')
    await sleep(1800)
    const optsAfterFactory = await readOptions(page, '.line-select')
    check('⑨ 产线候选收敛到该工厂 2 条', optsAfterFactory.length === 2,
      optsAfterFactory.map((o) => o.text).join(' / '))
    check('⑨ 收敛后仍写明无数据原因',
      optsAfterFactory.every((o) => o.disabled && /无上报数据|已关闭|无REAL相机/.test(o.text)),
      optsAfterFactory.map((o) => o.text).join(' / '))

    // ---------- ⑩ 选无数据线 → 明确提示不参与统计 ----------
    const okNoData = await pickOption(page, '.hdr .sel-line', 'ZK19')
    check('⑩ 顶部可选 ZK19', okNoData, '')
    const noteShown = await waitFor(page, () => {
      const n = document.querySelector('.scope-note')
      return !!n && (n.innerText || '').includes('不参与统计')
    }, { timeout: 15000, label: '出现「不参与统计」提示', soft: true })
    const noteText = await page.evaluate(() => {
      const n = document.querySelector('.scope-note')
      return n ? (n.innerText || '').replace(/\s+/g, ' ').slice(0, 90) : '无提示'
    })
    check('⑩ 无数据线有明确提示', noteShown, noteText)
    await page.screenshot({ path: 'shots-report/12-link-nodata.png', fullPage: false })

    // 还原到全部工厂、全部产线
    await pickOption(page, '.hdr .sel-factory', '全部工厂')
    await sleep(1500)

    // ---------- ⑪ 零错误 ----------
    check('⑪ 全程零 JS 错误', jsErrors.length === 0, jsErrors.slice(0, 2).join(' | '))
  } catch (e) {
    check('执行未抛异常', false, String(e && e.message ? e.message : e))
  } finally {
    await browser.close()
  }

  const pass = results.filter((r) => r.ok).length
  console.log(`\n=== 联动验收 ${pass}/${results.length} 通过 ===`)
  if (pass !== results.length) {
    console.log('失败项：')
    results.filter((r) => !r.ok).forEach((r) => console.log('  - ' + r.name))
    process.exitCode = 1
  }
})()
