/**
 * 全局区交互巡检 —— 顶部筛选 / 页签 / 用户菜单
 * ============================================================
 * verify_interactions.cjs 只看 `main.cnt` 里的页面内容（每个页面自己的按钮）。
 * 但顶部的「工厂 / 产线 / 工位 / 刷新配置」与 8 个页签、用户下拉是 **Layout 全局的**，
 * 在每一页都渲染同一份 —— 它们出问题会影响所有页面，必须单独验一轮：
 *
 *   ① 工厂下拉：切到第二个工厂 → 页面数据重新拉取，不能报错、不能白屏
 *   ② 产线下拉（多选）：选一条线 → 联动刷新（报表中心产线随筛选收敛）
 *   ③ 工位下拉（多选）：选一个工位 → 不报错
 *   ④ 刷新配置：重新拉 cascade，不能 4xx/5xx
 *   ⑤ 8 个页签逐个点：URL 正确、内容落地、无 console 报错
 *   ⑥ 用户下拉：个人中心跳转正常；退出登录回登录页（放在最后，会清 token）
 *
 * 用法：BASE_URL=http://10.2.77.72:8091 node verify_global.cjs
 */
const fs = require('fs')
const path = require('path')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitFor, waitStable, waitNetworkIdle, sleep } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const OUT = process.env.OUT || 'shots-interact'

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--lang=zh-CN']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1600, height: 1000, deviceScaleFactor: 1 })

  let bucket = { console: [], pageError: [], http: [], failed: [] }
  page.on('console', (m) => {
    if (m.type() === 'error') {
      const t = m.text().slice(0, 300)
      if (!/favicon|ResizeObserver loop/i.test(t)) bucket.console.push(t)
    }
  })
  page.on('pageerror', (e) => bucket.pageError.push(String(e.message).slice(0, 300)))
  page.on('requestfailed', (r) => {
    const u = r.url()
    if (!/favicon/.test(u)) bucket.failed.push(u.replace(BASE, '').slice(0, 120) + ' :: ' + (r.failure() || {}).errorText)
  })
  page.on('response', (r) => {
    if (r.status() >= 400) bucket.http.push(r.status() + ' ' + r.url().replace(BASE, '').slice(0, 140))
  })

  const results = []
  let pass = 0
  let fail = 0
  const reset = () => { bucket = { console: [], pageError: [], http: [], failed: [] } }
  const drain = () => ({
    console: [...new Set(bucket.console)].slice(0, 3),
    pageError: [...new Set(bucket.pageError)].slice(0, 3),
    http: [...new Set(bucket.http)].slice(0, 4),
    failed: [...new Set(bucket.failed)].slice(0, 2)
  })
  const imgOnly = (h) => h.length > 0 && h.every(x => /\/api\/(images|files|media)|defect-images\/file|\.(png|jpg|jpeg|webp)(\?|$)/i.test(x))

  function check(name, errs, extra = '', mustOk = true) {
    const bad = !mustOk || errs.console.length || errs.pageError.length || (errs.http.length && !imgOnly(errs.http))
    if (bad) {
      fail++
      console.log(`   ✗ ${name}${extra}`)
      if (errs.console.length) console.log('       console: ' + errs.console.join(' | '))
      if (errs.pageError.length) console.log('       pageError: ' + errs.pageError.join(' | '))
      if (errs.http.length) console.log('       http: ' + errs.http.join(' | '))
    } else {
      pass++
      console.log(`   ✓ ${name}${extra}`)
    }
    results.push({ name, ok: !bad, extra, errs })
    return !bad
  }

  /** 打开某个 el-select（点内部 input），在可见下拉里点一个非「全部」选项 */
  async function pickOption(selectSel, prefer, multi = false) {
    // ★ 必须点 select 内部的 input：`.el-select` 外壳在表单/顶栏里点不动，
    //   原先点外壳会「静默不展开」—— 脚本却因为没有报错而判通过（假绿）。
    const opened = await page.evaluate((sel) => {
      const s = document.querySelector(sel)
      if (!s) return false
      const inp = s.querySelector('input') || s
      inp.click()
      return true
    }, selectSel)
    if (!opened) return { ok: false, why: '下拉不存在 ' + selectSel }
    await sleep(450)
    const picked = await page.evaluate((pref) => {
      const dd = Array.from(document.querySelectorAll('.el-select-dropdown')).filter(d => d.offsetParent !== null).pop()
      if (!dd) return { ok: false, why: '下拉未展开' }
      const items = Array.from(dd.querySelectorAll('.el-select-dropdown__item'))
        .filter(i => i.offsetParent !== null && !i.classList.contains('is-disabled'))
      if (!items.length) return { ok: false, why: '下拉无选项' }
      let target = null
      if (pref) target = items.find(i => (i.innerText || '').includes(pref))
      if (!target) target = items.find(i => !/全部|所有/.test(i.innerText || '')) || items[0]
      const label = (target.innerText || '').trim()
      target.click()
      return { ok: true, label }
    }, prefer || '')
    if (!picked.ok) {
      await page.keyboard.press('Escape')
      return picked
    }
    await sleep(500)
    if (!multi) await page.keyboard.press('Escape')
    await waitNetworkIdle(page, { idle: 400, timeout: 4000 }).catch(() => {})
    return picked
  }

  /** 页面是否「真的落地」：主容器有正文，且没有加载遮罩 */
  async function landed(label) {
    try {
      await waitFor(page, () => {
        const main = document.querySelector('main.cnt')
        if (!main) return false
        const busy = Array.from(document.querySelectorAll('.el-loading-mask')).some(m => m.offsetParent !== null)
        return !busy && (main.innerText || '').trim().length > 40
      }, { timeout: 30000, label })
      return true
    } catch (_) { return false }
  }

  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  await page.evaluate(() => localStorage.clear())
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  const lg = await login(page, 'admin', 'admin123')
  if (!lg.ok) throw new Error('登录失败：' + (lg.error || lg.url))
  await landed('首屏')
  console.log('登录成功，基线 = ' + BASE + '\n')

  // ---------- ① 工厂 ----------
  reset()
  const f = await pickOption('.sel-factory', '')
  const fLanded = await landed('切换工厂后')
  check('工厂下拉切换', drain(), (f.ok ? ' → ' + f.label : ' → ' + (f.why || '')) + (fLanded ? '' : ' [切换后未落地]'), f.ok && fLanded)

  // ---------- ② 产线（多选） ----------
  reset()
  const l = await pickOption('.sel-line', '')
  const lLanded = await landed('选择产线后')
  // 多选会保持展开，收起
  await page.keyboard.press('Escape')
  await sleep(300)
  check('产线下拉选择', drain(), (l.ok ? ' → ' + l.label : ' → ' + (l.why || '')) + (lLanded ? '' : ' [选择后未落地]'), l.ok && lLanded)

  // ---------- ③ 工位（多选） ----------
  reset()
  const s = await pickOption('.sel-station', '')
  const sLanded = await landed('选择工位后')
  await page.keyboard.press('Escape')
  await sleep(300)
  check('工位下拉选择', drain(), (s.ok ? ' → ' + s.label : ' → ' + (s.why || '')) + (sLanded ? '' : ' [选择后未落地]'), s.ok && sLanded)

  // ---------- ④ 刷新配置 ----------
  reset()
  const refreshed = await page.evaluate(() => {
    const b = document.querySelector('.cascade-refresh')
    if (!b) return false
    b.click()
    return true
  })
  await sleep(900)
  await waitNetworkIdle(page, { idle: 500, timeout: 5000 }).catch(() => {})
  check('刷新配置', drain(), refreshed ? '' : ' [按钮不存在]', refreshed)

  // ---------- ⑤ 8 个页签 ----------
  const tabs = await page.evaluate(() => Array.from(document.querySelectorAll('nav.tb a'))
    .map(a => ({ text: (a.innerText || '').trim(), href: a.getAttribute('href'), active: a.classList.contains('active') })))
  console.log(`\n   页签 ${tabs.length} 个：` + tabs.map(t => t.text).join(' / '))
  for (const t of tabs) {
    reset()
    const ok = await page.evaluate((href) => {
      const a = Array.from(document.querySelectorAll('nav.tb a')).find(x => x.getAttribute('href') === href)
      if (!a) return false
      a.click()
      return true
    }, t.href)
    if (!ok) { check(`页签「${t.text}」`, drain(), ' [链接消失]'); continue }
    const good = await landed(`页签「${t.text}」`)
    await waitNetworkIdle(page, { idle: 500, timeout: 6000 }).catch(() => {})
    const path = await page.evaluate(() => location.pathname)
    check(`页签「${t.text}」`, drain(), ` → ${path}` + (good ? '' : ' [未落地]'), good)
  }

  /** hover 展开下拉后，用真实鼠标点击某个菜单项（按文本） */
  async function clickMenuItem(text) {
    await page.hover('.user-trigger').catch(() => {})
    await sleep(450)
    const box = await page.evaluate((t) => {
      const i = Array.from(document.querySelectorAll('.el-dropdown-menu__item'))
        .find(x => x.offsetParent !== null && (x.innerText || '').includes(t))
      if (!i) return null
      const r = i.getBoundingClientRect()
      return { x: r.x + r.width / 2, y: r.y + r.height / 2 }
    }, text)
    if (!box) return false
    await page.mouse.click(box.x, box.y)
    await sleep(600)
    return true
  }

  // ---------- ⑥ 用户下拉 ----------
  reset()
  // ★ el-dropdown 默认 trigger=hover：click 不展开，必须 hover
  let opened = true
  try {
    await page.hover('.user-trigger')
  } catch (_) { opened = false }
  await sleep(600)
  const menu = await page.evaluate(() => Array.from(document.querySelectorAll('.el-dropdown-menu__item'))
    .filter(i => i.offsetParent !== null).map(i => (i.innerText || '').trim()))
  console.log('\n   用户菜单：' + (menu.join(' / ') || '(空)'))
  check('用户下拉展开', drain(), opened ? ` → ${menu.join('/')}` : ' [触发区不存在]', opened && menu.length > 0)

  reset()
  // ★ 用真实鼠标点菜单项：hover 展开后菜单有 hideTimeout，
  //   在 evaluate 里 el.click() 不产生指针事件，菜单可能已收起导致点空。
  const toProfile = await clickMenuItem('个人中心')
  if (toProfile) {
    await landed('个人中心')
    const path = await page.evaluate(() => location.pathname)
    check('菜单→个人中心', drain(), ` → ${path}`, path === '/profile')
  } else {
    check('菜单→个人中心', drain(), ' [菜单项不可点]', false)
  }

  // 退出登录：最后做，且做完不再需要登录态
  reset()
  await page.hover('.user-trigger').catch(() => {})
  await sleep(500)
  const loggedOut = await clickMenuItem('退出登录')
  if (loggedOut) {
    await sleep(800)
    const state = await page.evaluate(() => ({
      path: location.pathname,
      token: localStorage.getItem('camera_token') || localStorage.getItem('token') || ''
    }))
    check('退出登录', drain(), ` → ${state.path} token=${state.token ? '仍在' : '已清'}`,
      state.path === '/login' && !state.token)
  }

  await browser.close()
  fs.writeFileSync(path.join(OUT, 'global.json'),
    JSON.stringify({ base: BASE, at: new Date().toISOString(), results }, null, 2), 'utf8')
  console.log(`\n═══ 全局区：通过 ${pass} / 失败 ${fail}`)
  console.log('证据：' + path.join(OUT, 'global.json'))
  process.exitCode = fail ? 1 : 0
})()
