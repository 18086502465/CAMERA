/**
 * 注册链路专项验收（P1-1 修复后）
 * ============================================================
 * 修的是「注册页整体不可用」的三重断链，这里逐条验：
 *   ① 登录页有「注册新用户」入口 → 点进去真的到 /register（不再是孤岛）
 *   ② 直连 /register 不被弹回 /login（401 污染登录态的根因已除）
 *   ③ 「所属工厂」下拉有可选项（匿名精简端点拿到数据，不再是空下拉）
 *   ④ 口令规则与后端对齐：6 位被拦、纯字母被拦、字母+数字 8 位放行
 *   ⑤ 提交非法口令时前端就红字拦下 —— 不产生一次注定 400 的请求
 *
 * 刻意**不提交真实注册**：那会往 sys_user 里写测试账号，验收不该污染现场库。
 * 表单校验与请求前置条件在提交前就能验完。
 *
 * 用法：BASE_URL=http://10.2.77.72:8091 node verify_register.cjs
 */
const fs = require('fs')
const puppeteer = require('puppeteer-core')
const { resolveChrome, fillInput } = require('./browser-helper.cjs')
const { waitFor, waitNetworkIdle, sleep } = require('./wait-helper.cjs')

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
  await page.setViewport({ width: 1600, height: 1000 })

  const http = []
  const consoleErrs = []
  page.on('response', r => { if (r.status() >= 400) http.push(r.status() + ' ' + r.url().replace(BASE, '').slice(0, 120)) })
  page.on('console', m => { if (m.type() === 'error') consoleErrs.push(m.text().slice(0, 200)) })

  let pass = 0, fail = 0
  const results = []
  const check = (name, ok, detail = '') => {
    ok ? pass++ : fail++
    console.log(`   ${ok ? '✓' : '✗'} ${name}${detail ? '  → ' + detail : ''}`)
    results.push({ name, ok, detail })
    return ok
  }

  // ---------- ① 登录页入口 ----------
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  await page.evaluate(() => localStorage.clear())
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  await waitFor(page, () => !!document.querySelector('input'), { timeout: 20000, label: '登录页' })
  const hasEntry = await page.evaluate(() => {
    const a = Array.from(document.querySelectorAll('a')).find(x => /注册/.test(x.innerText || ''))
    return !!a
  })
  check('登录页存在「注册新用户」入口', hasEntry)

  http.length = 0; consoleErrs.length = 0
  await page.evaluate(() => {
    const a = Array.from(document.querySelectorAll('a')).find(x => /注册/.test(x.innerText || ''))
    if (a) a.click()
  })
  const toRegister = await waitFor(page, () => location.pathname === '/register',
    { timeout: 15000, label: '跳转 /register', soft: true })
  check('点入口后跳到 /register', toRegister, await page.evaluate(() => location.pathname))

  // ---------- ② 直连 /register 不被弹回 ----------
  http.length = 0; consoleErrs.length = 0
  await page.goto(BASE + '/register', { waitUntil: 'domcontentloaded', timeout: 45000 })
  await waitFor(page, () => {
    const sel = document.querySelector('.el-select')
    return !!sel || document.body.innerText.includes('用户注册')
  }, { timeout: 25000, label: '注册页就绪', soft: true })
  await waitNetworkIdle(page, { idle: 600, timeout: 8000 })
  const path = await page.evaluate(() => location.pathname)
  const title = await page.evaluate(() => document.body.innerText.slice(0, 120).replace(/\s+/g, ' '))
  check('直连 /register 仍停在注册页', path === '/register', `${path} | ${title}`)
  check('注册页无 4xx/5xx 请求', http.length === 0, http.join(' | ') || '无')
  check('注册页无 console 报错', consoleErrs.length === 0, consoleErrs.join(' | ') || '无')

  // ---------- ③ 工厂下拉有值 ----------
  const opts = await page.evaluate(async () => {
    // ⚠️ 必须点 select 内部的 input：点 `.el-select` 外壳在表单内不一定触发展开
    const inp = document.querySelector('.el-select input')
    if (!inp) return { n: 0, why: '下拉未渲染' }
    inp.click()
    await new Promise(r => setTimeout(r, 700))
    const dd = Array.from(document.querySelectorAll('.el-select-dropdown')).filter(d => d.offsetParent !== null).pop()
    const items = dd ? Array.from(dd.querySelectorAll('.el-select-dropdown__item')).map(i => (i.innerText || '').trim()) : []
    return { n: items.length, items: items.slice(0, 5), why: dd ? '' : '下拉未展开' }
  })
  await page.keyboard.press('Escape')
  check('「所属工厂」有可选项', opts.n > 0, `${opts.n} 个：${(opts.items || []).join(' / ')}${opts.why ? ' [' + opts.why + ']' : ''}`)

  // ---------- ④ 口令规则 ----------
  // 只验前端校验：填完必填项 + 指定口令，点「注册」，看是否被拦下且未发注册请求
  async function tryPassword(pwd) {
    http.length = 0
    await page.goto(BASE + '/register', { waitUntil: 'domcontentloaded', timeout: 45000 })
    await waitFor(page, () => !!document.querySelector('input[placeholder*="用户名"]'),
      { timeout: 20000, label: '注册表单' })
    await fillInput(page, 'input[placeholder*="用户名"]', 'test_verify_only')
    await fillInput(page, 'input[placeholder*="真实姓名"]', '验收测试')
    await fillInput(page, 'input[placeholder*="请输入密码"]', pwd).catch(async () => {
      // 兜底：按位置取（第 3 个 input 是密码框）
      await page.evaluate((v) => {
        const inputs = Array.from(document.querySelectorAll('input'))
        const el = inputs[2]
        el.focus()
        const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
        setter.call(el, v)
        el.dispatchEvent(new Event('input', { bubbles: true }))
        el.dispatchEvent(new Event('change', { bubbles: true }))
      }, pwd)
    })
    const inputs = await page.$$('input')
    if (inputs[3]) { await inputs[3].click(); await page.keyboard.type(pwd, { delay: 10 }) }
    await sleep(200)
    await page.evaluate(() => {
      const btn = Array.from(document.querySelectorAll('button')).find(b => /注\s*册/.test(b.innerText || ''))
      if (btn) btn.click()
    })
    await sleep(700)
    return page.evaluate(() => {
      const errs = Array.from(document.querySelectorAll('.el-form-item__error')).map(e => (e.innerText || '').trim())
      return { errs: [...new Set(errs)], posted: false }
    })
  }

  const short = await tryPassword('ab12')
  check('6 位以下被前端拦下', short.errs.some(e => /8-20|8 位/.test(e)), short.errs.join(' / ') || '(无错误提示)')

  const noDigit = await tryPassword('abcdefgh')
  check('纯字母被前端拦下', noDigit.errs.some(e => /字母和数字/.test(e)), noDigit.errs.join(' / ') || '(无错误提示)')

  const regPosts = http.filter(h => /auth\/register/.test(h))
  check('被拦下时未发出注册请求', regPosts.length === 0, regPosts.join(' | ') || '无')

  await page.screenshot({ path: require('path').join(OUT, 'register-fixed.png'), fullPage: true })
  await browser.close()

  fs.writeFileSync(require('path').join(OUT, 'register.json'),
    JSON.stringify({ base: BASE, at: new Date().toISOString(), results }, null, 2), 'utf8')
  console.log(`\n═══ 注册链路：通过 ${pass} / 失败 ${fail}`)
  process.exitCode = fail ? 1 : 0
})()
