/**
 * 逐页「按钮 / 交互」巡检 —— 点一遍，抓报错
 * ============================================================
 * 与 accept_pages.cjs 的分工：
 *   · accept_pages.cjs 只「进页面截图 + 采证据」，证明页能打开；
 *   · 本脚本负责「点下去会不会炸」——页签切换、下拉展开选择、翻页、
 *     排序、日期面板、开关、复选框、弹层打开/关闭，逐个真实点击，
 *     点击后采集 console error / pageerror / HTTP 4xx-5xx。
 *
 * 安全边界（服务器是现场验证机，不是我的沙箱）：
 *   · 删除/清空/重置/重启/停止/卸载/注销/退出/保存/提交/导入/下发/回滚 等
 *     **破坏性或写配置** 的按钮 **只校验可见可用，不实际点击**（记为 skipped）。
 *   · 任何确认弹窗（.el-message-box）出现，一律按「取消/ESC」收掉，绝不点确定。
 *   · 记录每一步「点了什么 → 触发了哪些请求 → 有没有报错」，可回溯。
 *
 * 用法：
 *   BASE_URL=http://10.2.77.72:8091 node verify_interactions.cjs
 *   ONLY=report-center,stats-images BASE_URL=... node verify_interactions.cjs
 *   MODE=inventory ...            # 只枚举控件清单，不点击（先看规模）
 *   CLICK_LIMIT=40 ...            # 单页最多点多少个（默认 40，防跑飞）
 */
const fs = require('fs')
const path = require('path')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitFor, waitStable, waitNetworkIdle, sleep } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const OUT = process.env.OUT || 'shots-interact'
const USER = process.env.ADMIN_USER || 'admin'
const PWD = process.env.ADMIN_PWD || 'admin123'
const ONLY = process.env.ONLY ? process.env.ONLY.split(',').map(s => s.trim()) : null
const MODE = process.env.MODE || 'click'
const CLICK_LIMIT = Number(process.env.CLICK_LIMIT || 40)

/** 路由 → [文件名, 中文名]；顺序按左侧导航 */
const PAGES = [
  ['/camera-status', 'camera-status', '相机在线'],
  ['/dashboard', 'dashboard', '产线总览'],
  ['/detection', 'detection-list', '检测记录'],
  ['/anomaly', 'anomaly-list', '异常告警(旧)'],
  ['/exceptions', 'exception-center', '异常告警中心'],
  ['/stats/yield', 'yield', '良率分析'],
  ['/stats/defects', 'defects', '缺陷统计'],
  ['/stats/images', 'stats-images', '图像记录'],
  ['/stats/compare', 'stats-compare', '数据对比'],
  ['/line-analytics', 'line-analytics', '产线统计'],
  ['/daily-report', 'daily-report', '生产日报'],
  ['/report-center', 'report-center', '报表中心'],
  ['/defects/gallery', 'defect-gallery', '缺陷图库'],
  ['/cameras/41', 'camera-detail', '相机详情'],
  ['/profile', 'profile', '个人中心'],
  ['/system/config', 'system-config', '系统配置'],
  ['/server-monitor', 'server-monitor', '服务器监控'],
  ['/system/license', 'system-license', '服务器授权'],
  ['/login', 'login', '登录'],
  ['/register', 'register', '注册']
]

/* ---------------------------------------------------------------- 危险词
 * 命中即「只验可见可用、不点」。宁可漏点一个安全按钮，
 * 也不能把现场配置点没了 —— 巡检的价值在于发现问题，不在于点满。
 */
const DANGER = /删除|移除|清空|清除|重置|重启|重新启动|停止|关机|卸载|注销|退出|登出|恢复默认|初始化|格式化|作废|回滚|下发|导入|上传|保存|提交|确认|应用|启用|停用|关闭服务|立即执行|强制|批量|认领|解决|指派|忽略|标记|补算|聚合|重算|重建|授权包|机器码包|大屏/i
/** 白名单：命中危险词但语义安全（避免误判成跳过，例如「重置」按钮其实是重置筛选条件） */
const SAFE_OVERRIDE = /^(重置|重置筛选|重置查询|重置条件)$|查询|搜索|刷新|筛选|展开|收起|更多|查看|详情|导出|下载|列设置|全屏|折叠|上一页|下一页|帮助|返回|取消/i

function probe() {
  return true
}

/** 在页面里枚举可交互元素并打 data-it 标记，返回清单 */
function collect() {
  const visible = (el) => {
    if (!el || el.offsetParent === null) {
      if (!el) return false
      const s = getComputedStyle(el)
      if (s.position !== 'fixed') return false
    }
    const r = el.getBoundingClientRect()
    const s = getComputedStyle(el)
    return r.width > 3 && r.height > 3 && s.visibility !== 'hidden' && s.display !== 'none' && s.opacity !== '0'
  }
  const label = (el) => {
    // 图标按钮没有文本：退化为 title / aria-label / 子图标类名
    let t = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim()
    if (!t) t = el.getAttribute('title') || el.getAttribute('aria-label') || ''
    if (!t) {
      const i = el.querySelector('i[class*="el-icon"], svg, .el-icon')
      if (i) t = '[' + (i.getAttribute('class') || 'icon').split(' ').filter(c => c.includes('icon') || c.includes('el-')).join('.') + ']'
    }
    return t.slice(0, 40)
  }
  const disabled = (el) => !!el.disabled || el.classList.contains('is-disabled') ||
    el.getAttribute('aria-disabled') === 'true' || !!el.querySelector('.is-disabled')

  const selectorMap = [
    ['.el-tabs__item:not(.is-disabled)', 'tab'],
    ['.el-radio-button__inner, .el-radio-group .el-radio', 'radio'],
    // 只取容器：`.el-select` 内还有 input，一起收会同一个下拉点两次
    ['.el-select', 'select'],
    ['.el-date-editor', 'date'],
    ['.el-switch', 'switch'],
    ['.el-pagination .btn-prev, .el-pagination .btn-next, .el-pager li', 'pager'],
    ['.caret-wrapper', 'sort'],
    ['.el-checkbox', 'checkbox'],
    ['button', 'button'],
    ['a[href]:not([href^="javascript"])', 'link']
  ]

  document.querySelectorAll('[data-it]').forEach(e => e.removeAttribute('data-it'))
  const out = []
  const seen = new Set()
  // ★ 只在页面内容区（main.cnt）里找。
  //   顶部的全局筛选（工厂/产线/工位）与 8 个页签在所有页面都渲染一份，
  //   放进每页巡检里会：① 每页重复点 11 次同样的东西；② 点页签直接离开当前页。
  //   全局区在 verify_global 里单独验一轮。
  const root = document.querySelector('main.cnt') || document.body
  for (const [sel, kind] of selectorMap) {
    let nodes = []
    try { nodes = Array.from(root.querySelectorAll(sel)) } catch (_) { continue }
    for (const el of nodes) {
      if (seen.has(el)) continue
      seen.add(el)
      if (!visible(el)) continue
      const idx = out.length
      el.setAttribute('data-it', String(idx))
      out.push({ idx, kind, text: label(el), disabled: disabled(el), tag: el.tagName.toLowerCase() })
    }
  }
  return out
}

/**
 * 点击第 idx 个元素。
 *
 * ★ 对 .el-select / .el-date-editor 这类容器，直接 `el.click()` **不展开**
 *   （Element Plus 的触发点在内部 input 上）。原先那样点，脚本会「没展开但也没报错」
 *   → 判成通过（假绿），实际一个下拉都没验到。这里对容器优先点其内部 input。
 */
function clickIdx(idx) {
  const el = document.querySelector(`[data-it="${idx}"]`)
  if (!el) return false
  el.scrollIntoView({ block: 'center' })
  const target = (el.tagName === 'INPUT') ? el : (el.querySelector('input') || el)
  target.click()
  return true
}

/** 关闭任何弹层：确认框按取消，下拉/日期按 ESC */
async function dismissOverlays(page) {
  // 1) 确认框：绝不点确定
  const canceled = await page.evaluate(() => {
    const box = document.querySelector('.el-message-box')
    if (box && box.offsetParent !== null) {
      const btn = Array.from(box.querySelectorAll('button'))
        .find(b => /取\s*消|关闭|Cancel/i.test(b.textContent || ''))
      if (btn) { btn.click(); return 'box-cancel' }
      return 'box-found-no-cancel'
    }
    return ''
  })
  if (canceled) { await sleep(200); return canceled }
  // 2) 下拉/日期/气泡：ESC
  await page.keyboard.press('Escape')
  await sleep(120)
  // 3) 抽屉/对话框：找关闭按钮
  const closed = await page.evaluate(() => {
    for (const sel of ['.el-drawer__close-btn', '.el-dialog__headerbtn', '.el-overlay-dialog .el-dialog__headerbtn']) {
      const b = Array.from(document.querySelectorAll(sel)).find(e => e.offsetParent !== null)
      if (b) { b.click(); return sel }
    }
    return ''
  })
  if (closed) await sleep(250)
  return closed || 'esc'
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
  // 导出/下载类按钮会真的触发下载：不接管的话 headless 会卡在"等待下载完成"，
  // 把整个巡检拖死。统一落到临时目录，点完即弃。
  try {
    const cdp = await page.createCDPSession()
    await cdp.send('Page.setDownloadBehavior', {
      behavior: 'allow', downloadPath: path.resolve(OUT, '_downloads')
    })
  } catch (_) { /* 老版本 puppeteer 没有该命令，忽略 */ }

  let bucket = { console: [], pageError: [], http: [], failed: [] }
  page.on('console', (m) => {
    if (m.type() === 'error') {
      const t = m.text().slice(0, 300)
      // 无关噪声：浏览器扩展、图片懒加载占位
      if (!/favicon|ResizeObserver loop/i.test(t)) bucket.console.push(t)
    }
  })
  page.on('pageerror', (e) => bucket.pageError.push(String(e.message).slice(0, 300)))
  page.on('requestfailed', (r) => {
    const u = r.url()
    if (!/favicon/.test(u)) bucket.failed.push(u.replace(BASE, '').slice(0, 120) + ' :: ' + (r.failure() || {}).errorText)
  })
  page.on('response', (r) => {
    const st = r.status()
    if (st >= 400) bucket.http.push(st + ' ' + r.url().replace(BASE, '').slice(0, 140))
  })

  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  await page.evaluate(() => localStorage.clear())
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  const lg = await login(page, USER, PWD)
  if (!lg.ok) throw new Error('登录失败：' + (lg.error || lg.url))
  console.log('登录成功，基线 = ' + BASE + '\n')

  const todo = ONLY ? PAGES.filter(p => ONLY.includes(p[1]) || ONLY.includes(p[0])) : PAGES
  const report = { base: BASE, at: new Date().toISOString(), mode: MODE, pages: [] }

  /** 等页面「可操作」：正文有内容、无遮罩、无加载中 */
  async function ready(zh, timeout = 35000) {
    await waitFor(page, () => {
      const auth = ['/login', '/register'].includes(location.pathname)
      if (auth) return document.body.innerText.trim().length > 20
      const main = document.querySelector('main.cnt')
      if (!main) return false
      const busy = Array.from(document.querySelectorAll('.el-loading-mask')).some(m => m.offsetParent !== null)
      const t = main.innerText || ''
      return !busy && !/加载中|正在加载/.test(t) && t.trim().length > 60
    }, { timeout, label: zh + ' 就绪' })
    await waitNetworkIdle(page, { idle: 500, timeout: 6000 })
  }

  for (const [route, name, zh] of todo) {
    const pageRec = { route, name, zh, ok: true, interactions: [], pageErrors: [] }
    try {
      if (route === '/login' || route === '/register') await page.evaluate(() => localStorage.clear())
      bucket = { console: [], pageError: [], http: [], failed: [] }
      await page.goto(BASE + route, { waitUntil: 'domcontentloaded', timeout: 45000 })
      await ready(zh)
      await waitStable(page, p => p.evaluate(() => {
        const m = document.querySelector('main.cnt') || document.body
        return (m.innerText || '').replace(/\s+/g, ' ').trim().length
      }), { needSame: 2, interval: 300, timeout: 8000 })

      // 首屏自身的报错先记账（不算某个按钮的）
      pageRec.pageErrors = [...new Set(bucket.console.concat(bucket.pageError))].slice(0, 5)
      pageRec.firstScreenHttp = [...new Set(bucket.http)].slice(0, 6)

      // ---- 枚举 ----
      let list = await page.evaluate(collect)
      pageRec.inventory = list.map(i => `${i.kind}:${i.text}${i.disabled ? '(disabled)' : ''}`)
      console.log(`\n── ${zh} (${route})  控件 ${list.length} 个`)
      if (MODE === 'inventory') {
        console.log('   ' + pageRec.inventory.join(' | '))
        report.pages.push(pageRec)
        continue
      }

      // ---- 交互：按「种类+文本」逐个点，每个只点一次 ----
      //
      // ★ 不按首轮快照的 index 顺序点：点页签 / 翻页 / 下拉都会让 DOM 重排，
      //   `[data-it="7"]` 重新标记后可能已经是另一个元素 —— 会「点错还记对账」。
      //   改为每轮重新枚举，取第一个没点过的（kind|text）打标记后点。
      const done = new Set()
      let clicked = 0

      while (clicked < CLICK_LIMIT) {
        const now = await page.evaluate(collect)
        const next = now.find(i => !i.disabled && !done.has(i.kind + '|' + i.text))
        if (!next) break
        done.add(next.kind + '|' + next.text)
        const item = next
        const desc = `${item.kind}:${item.text || '(无文本)'}`

        const danger = DANGER.test(item.text) && !SAFE_OVERRIDE.test(item.text)
        if (danger) {
          pageRec.interactions.push({ idx: item.idx, desc, status: 'skip-danger' })
          continue
        }

        bucket = { console: [], pageError: [], http: [], failed: [] }
        const t0 = Date.now()
        const hit = await page.evaluate(clickIdx, item.idx)
        if (!hit) continue
        clicked++

        // 点完给它异步落地的机会；轮询到「有变化」或最多 1.2s
        await sleep(item.kind === 'select' || item.kind === 'date' ? 450 : 320)
        await waitNetworkIdle(page, { idle: 350, timeout: 2500 }).catch(() => {})

        // 下拉/日期：真的选一项，才算验到「选择后查询」
        let extra = ''
        if (item.kind === 'select') {
          const picked = await page.evaluate(() => {
            const dd = Array.from(document.querySelectorAll('.el-select-dropdown'))
              .filter(d => d.offsetParent !== null).pop()
            if (!dd) return ''
            const items = Array.from(dd.querySelectorAll('.el-select-dropdown__item'))
              .filter(i => i.offsetParent !== null && !i.classList.contains('is-disabled'))
            // 跳过「全部」类选项（等价于没选），尽量选第二个真实值
            const target = items.find(i => !/全部|所有/.test(i.innerText || '')) || items[0]
            if (!target) return ''
            const t = (target.innerText || '').trim()
            target.click()
            return t
          })
          if (picked) {
            extra = ' → 选了「' + picked + '」'
            await sleep(400)
            await waitNetworkIdle(page, { idle: 400, timeout: 3000 }).catch(() => {})
          }
        } else if (item.kind === 'date') {
          const ok = await page.evaluate(() => {
            const p = Array.from(document.querySelectorAll('.el-picker-panel'))
              .find(e => e.offsetParent !== null)
            if (!p) return ''
            const d = Array.from(p.querySelectorAll('td.available:not(.disabled)'))[0]
            if (d) { d.click(); return '选中日期' }
            return ''
          })
          if (ok) { extra = ' → ' + ok; await sleep(350) }
        }

        // 收弹层：确认框绝不点确定
        const closed = await dismissOverlays(page)
        if (closed === 'box-found-no-cancel') extra += ' [确认框无取消按钮]'

        const errs = {
          console: [...new Set(bucket.console)].slice(0, 3),
          pageError: [...new Set(bucket.pageError)].slice(0, 3),
          http: [...new Set(bucket.http)].slice(0, 4),
          failed: [...new Set(bucket.failed)].slice(0, 2)
        }
        // 图片/静态资源 404 单独归类：属于数据缺失（已知 P2-1），不是交互缺陷
        const httpOnlyImages = errs.http.length > 0 &&
          errs.http.every(h => /\/api\/(images|files|media)|\.(png|jpg|jpeg|webp)(\?|$)/i.test(h))
        const bad = errs.console.length || errs.pageError.length || (errs.http.length && !httpOnlyImages)

        const rec = { idx: item.idx, desc: desc + extra, ms: Date.now() - t0, status: bad ? 'FAIL' : 'ok', errs }
        if (httpOnlyImages && !errs.console.length && !errs.pageError.length) rec.status = 'ok-img404'
        pageRec.interactions.push(rec)
        if (bad) {
          pageRec.ok = false
          console.log(`   ✗ ${rec.desc}`)
          if (errs.console.length) console.log('       console: ' + errs.console.join(' | '))
          if (errs.pageError.length) console.log('       pageError: ' + errs.pageError.join(' | '))
          if (errs.http.length) console.log('       http: ' + errs.http.join(' | '))
        }
      }
      const okN = pageRec.interactions.filter(i => i.status === 'ok' || i.status === 'ok-img404').length
      const failN = pageRec.interactions.filter(i => i.status === 'FAIL').length
      const skipN = pageRec.interactions.filter(i => i.status === 'skip-danger').length
      console.log(`   点击 ${okN} 通过 / ${failN} 失败 / ${skipN} 跳过(危险)；首屏报错 ${pageRec.pageErrors.length}`)
      if (pageRec.pageErrors.length) {
        pageRec.ok = false
        console.log('   ✗ 首屏: ' + pageRec.pageErrors.join(' | '))
      }
    } catch (e) {
      pageRec.ok = false
      pageRec.fatal = String(e.message || e).split('\n')[0].slice(0, 200)
      console.log(`   ✗✗ 中断: ${pageRec.fatal}`)
    }
    report.pages.push(pageRec)
  }

  await browser.close()
  const json = path.join(OUT, MODE === 'inventory' ? 'inventory.json' : 'interact.json')
  fs.writeFileSync(json, JSON.stringify(report, null, 2), 'utf8')

  const bad = report.pages.filter(p => !p.ok)
  const totalClick = report.pages.reduce((n, p) => n + (p.interactions || []).filter(i => i.status !== 'skip-danger').length, 0)
  const totalFail = report.pages.reduce((n, p) => n + (p.interactions || []).filter(i => i.status === 'FAIL').length, 0)
  console.log(`\n═══ 汇总：${report.pages.length} 页 / 点击 ${totalClick} 次 / 失败 ${totalFail} 次 / 有问题页面 ${bad.length} 个`)
  if (bad.length) console.log('    ' + bad.map(p => p.zh + (p.fatal ? '(中断)' : '')).join('、'))
  console.log('证据：' + json)
  process.exitCode = bad.length ? 1 : 0
})()
