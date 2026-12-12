/**
 * 显式等待工具 —— 用「等什么条件」替代「等多久」
 * ============================================================
 * 为什么要有这个文件（2026-12-12）
 * ------------------------------------------------------------
 * 原脚本普遍写成 `await sleep(3000)`。固定等待有两类后果，且都真实发生过：
 *
 *   1. **慢机器假红**：批量跑 12 个脚本时同时构建前端，CPU 争抢导致页面
 *      3.5s 内没渲染完 → 断言读到空标题、canvas 尺寸 undefined，
 *      同一份代码单独跑全绿（`stats_compare` 40/40、`camera_status` 25/27 各出现一次）。
 *   2. **快机器白等**：接口 200ms 就回来了，仍要等满 3.5s。全场累计近百处
 *      固定等待，一轮全量回归的一半时间是纯等待。
 *
 * 两者同一个根因：**把"什么时候算就绪"写成了时间，而不是条件**。
 *
 * 使用约定
 * ------------------------------------------------------------
 * - 页面渲染完不完工：等**具体元素可见**（`waitVisible`）或**表格有行**（`waitRows`）。
 * - 数据到位不完工：等**数值非空**或**稳定**（`waitStable`）——接口是异步的，
 *   元素在但数字还是 `—`/`0` 的情况很常见。
 * - 轮询间隔仍然要 `sleep`：那是「多久查一次」，不是「等多久」，保留即可。
 * - 所有等待都有 `timeout`，超时抛错并带上 label，失败原因能直接看懂；
 *   不确定是否必现的辅助等待用 `soft: true`，只降速不判失败。
 *
 * 刻意不做的两件事
 * ------------------------------------------------------------
 * - 不重试断言：等待只保证「条件到了」，条件是否满足仍由 `check()` 判定。
 * - 不吞异常：除 `soft` 外一律抛出，避免"等不到就当通过"。
 */

/** 仅用于**轮询间隔**，不要再用它当"等页面加载好" */
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

function fmtErr(e) {
  const m = String((e && e.message) || e)
  return m.split('\n')[0].slice(0, 160)
}

/**
 * 等待页面内条件为真。
 *
 * @param {import('puppeteer-core').Page} page
 * @param {Function} predicate 在浏览器上下文执行的判断函数，返回 truthy 即通过
 * @param {object} [opts]
 * @param {number} [opts.timeout=15000] 最长等待（ms）
 * @param {number} [opts.interval=100] 轮询间隔（ms）
 * @param {string} [opts.label] 失败时的说明，写清"在等什么"
 * @param {boolean} [opts.soft=false] 超时不抛错，返回 false
 * @param {...any} args 传给 predicate 的参数（注意：只能是可序列化的值）
 * @returns {Promise<boolean>}
 */
async function waitFor(page, predicate, opts = {}, ...args) {
  const { timeout = 15000, interval = 100, label = '条件成立', soft = false } = opts
  const deadline = Date.now() + timeout
  let lastErr = null

  // ★ 刻意不用 page.waitForFunction：本项目在 headless 下多次出现
  //   「明明 .kpi-card 已在 DOM 里，waitForFunction 却等到超时」（rAF 驱动）。
  //   改为 evaluate + sleep 的朴素轮询：每轮重新取上下文，页面跳转/重渲染
  //   只会让本轮返回 false，不会把整个等待打断。
  while (Date.now() < deadline) {
    try {
      const ok = await page.evaluate(predicate, ...args)
      if (ok) return true
    } catch (e) {
      // 跳转中/节点被替换 —— 记录后继续轮询
      lastErr = e
    }
    await sleep(interval)
  }

  if (soft) return false
  throw new Error(
    `显式等待超时（${timeout}ms）：${label}` + (lastErr ? ` | ${fmtErr(lastErr)}` : '')
  )
}

/**
 * 等待元素**可见**（存在且非 display:none / visibility:hidden / 零尺寸）。
 * 比 `waitForSelector` 更明确：Element Plus 的弹层/表格常"挂在 DOM 里但不可见"。
 */
async function waitVisible(page, selector, opts = {}) {
  const { timeout = 20000, label } = opts
  const ok = await waitFor(page, (sel) => {
    const el = document.querySelector(sel)
    if (!el) return false
    if (el.offsetParent === null) {
      const s = getComputedStyle(el)
      if (s.position !== 'fixed') return false
    }
    const r = el.getBoundingClientRect()
    return r.width > 0 && r.height > 0
  }, { timeout, label: label || `元素可见 ${selector}`, soft: opts.soft }, selector)
  if (!ok && !opts.soft) throw new Error(`元素不可见：${selector}`)
  return ok
}

/** 等待元素出现（不要求可见），用于"结构已渲染" */
async function waitPresent(page, selector, opts = {}) {
  return waitFor(page, (sel) => !!document.querySelector(sel),
    { timeout: opts.timeout || 20000, label: opts.label || `元素出现 ${selector}`, soft: opts.soft }, selector)
}

/** 等待元素消失 */
async function waitGone(page, selector, opts = {}) {
  return waitFor(page, (sel) => !document.querySelector(sel),
    { timeout: opts.timeout || 20000, label: opts.label || `元素消失 ${selector}`, soft: opts.soft }, selector)
}

/**
 * 等待元素文本满足条件。
 * @param {string|RegExp|{nonEmpty:boolean}} expect
 *   - 字符串：包含该子串
 *   - 正则：匹配
 *   - 对象 `{ nonEmpty: true }`：仅要求去空白后非空
 */
async function waitText(page, selector, expect, opts = {}) {
  let mode = 'nonEmpty'
  let value = ''
  if (typeof expect === 'string') { mode = 'includes'; value = expect }
  else if (expect instanceof RegExp) { mode = 'regex'; value = expect.source }
  else if (expect && expect.nonEmpty === false) { mode = 'regex'; value = '.' }

  const ok = await waitFor(page, (sel, m, v) => {
    const el = document.querySelector(sel)
    if (!el) return false
    const t = (el.textContent || '')
    if (m === 'includes') return t.includes(v)
    if (m === 'regex') return new RegExp(v).test(t)
    return t.trim().length > 0
  }, { timeout: opts.timeout || 20000, label: opts.label || `文本就绪 ${selector}`, soft: opts.soft },
  selector, mode, value)

  return ok
}

/** 等待元素数量：min 最少几个 / exact 恰好几个（读的是 querySelectorAll，不要求可见） */
async function waitCount(page, selector, { min = 1, exact, timeout = 20000, label } = {}) {
  // ⚠️ exact 必须是 null 或缺省，不能塞 -1 当"未指定"：predicate 里 typeof 判定
  //    会把 -1 当成期望数量 → n === -1 恒假 → 所有 waitCount/waitRows 永久超时。
  const exactOrNull = exact == null ? null : exact
  const ok = await waitFor(page, (sel, mn, ex) => {
    const n = document.querySelectorAll(sel).length
    if (ex != null) return n === ex
    return n >= mn
  }, { timeout, label: label || `元素数量 ${selector} ${exactOrNull != null ? '= ' + exactOrNull : '≥ ' + min}` },
  selector, min, exactOrNull)
  return ok
}

/** Element Plus 表格有行（表格渲染完但 tbody 还空是最常见的"假就绪"） */
async function waitRows(page, min = 1, opts = {}) {
  return waitCount(page, '.el-table__body-wrapper tbody tr', {
    min,
    timeout: opts.timeout || 25000,
    label: opts.label || `表格出现 ${min} 行`
  })
}

/** 等待 URL 变化：包含 / 不包含 */
async function waitUrlIncludes(page, part, opts = {}) {
  return waitFor(page, (p) => window.location.href.includes(p),
    { timeout: opts.timeout || 20000, label: opts.label || `URL 包含 ${part}`, soft: opts.soft }, part)
}
async function waitUrlExcludes(page, part, opts = {}) {
  return waitFor(page, (p) => !window.location.href.includes(p),
    { timeout: opts.timeout || 20000, label: opts.label || `URL 不含 ${part}`, soft: opts.soft }, part)
}

/**
 * 等待一个读取函数的值**稳定**（连续 needSame 次读数一致）。
 *
 * <p>用于 KPI / 累计类数字：接口分多批回来，第一次读到的往往只是部分数据。
 * 固定 sleep 要么读早（得到中间态），要么白等。
 *
 * @param {Function} read (page) => 可 JSON 序列化的值
 * @param {object} [opts]
 * @param {number} [opts.needSame=2] 连续一致次数
 * @param {Function} [opts.accept] 额外验收：如 (v)=>v.total>0，不满足则继续等
 * @returns {Promise<any>} 稳定值；超时则返回最后一次读到值（由断言判定，不在此抛错）
 */
async function waitStable(page, read, opts = {}) {
  const { timeout = 25000, interval = 400, needSame = 2, accept, label = '数值稳定' } = opts
  const deadline = Date.now() + timeout
  let prevSig = null
  let same = 0
  let last = null

  while (Date.now() < deadline) {
    let cur
    try {
      cur = await read(page, sleep)
    } catch (_) {
      cur = null
    }
    last = cur

    const usable = cur != null && (!accept || accept(cur))
    if (usable) {
      const sig = JSON.stringify(cur)
      if (sig === prevSig) {
        same += 1
        if (same >= needSame - 1) return cur
      } else {
        prevSig = sig
        same = 0
      }
    } else {
      prevSig = null
      same = 0
    }
    await sleep(interval)
  }

  if (opts.soft) return last
  // 超时不抛错：这里的值是"证据"，该不该通过由脚本里的 check 判定，
  // 抛错会让脚本中断并丢掉其它断言的结果。
  return last
}

/**
 * 等网络安静（辅助用，默认 soft）。
 *
 * <p>不要用它替代"等元素"：页面可能有轮询请求，永远不安静；
 * 这里的定位只是"顺手让首屏请求落地"，超时不算失败。
 */
async function waitNetworkIdle(page, opts = {}) {
  const { idle = 700, timeout = 10000 } = opts
  try {
    await page.waitForNetworkIdle({ idleTime: idle, timeout })
    return true
  } catch (_) {
    return false
  }
}

/**
 * 打开页面并等到"真的可以用"。
 *
 * <p>`waitUntil: 'networkidle2'` 单用不够：SPA 首屏渲染在 network idle 之后，
 * 且接口慢时 networkidle2 自己会超时。改为 domcontentloaded + 具体就绪条件。
 *
 * @param {string} url
 * @param {object} [opts]
 * @param {string} [opts.ready] 就绪选择器（推荐传页面主体容器或表格）
 * @param {string} [opts.readyText] 就绪文本选择器（如页面标题）
 * @param {number} [opts.timeout=45000]
 */
async function gotoReady(page, url, opts = {}) {
  const { ready, readyText, timeout = 45000 } = opts
  await page.goto(url, { waitUntil: 'domcontentloaded', timeout })
  if (ready) await waitVisible(page, ready, { timeout, label: `页面就绪 ${url}` })
  if (readyText) await waitText(page, readyText, { nonEmpty: true }, { timeout, label: `页面标题就绪 ${url}` })
  await waitNetworkIdle(page, { idle: 500, timeout: 6000 })
}

/**
 * 等画布**真的画上了东西**（不是只有 width/height）。
 *
 * <p>★ 2026-12-12 实测踩到：`canvas.width > 0` 在 ECharts 初始化那一刻就成立，
 *   但此时像素还全白/全透明。断言如果读像素（例如"环里有没有扇区"），
 *   就会读到一张空画布 → 把「还没画」误判成「画错了」。
 *
 * <p>判据：采样 4000 个点左右，出现 3 种以上不同像素即认为已绘制。
 */
async function waitCanvasPainted(page, selector = 'canvas', opts = {}) {
  return waitFor(page, (sel) => {
    const c = document.querySelector(sel)
    if (!c || !c.width || !c.height) return false
    let ctx = null
    try { ctx = c.getContext('2d') } catch (_) { return false }
    if (!ctx) return false
    const d = ctx.getImageData(0, 0, c.width, c.height).data
    const px = Math.max(1, Math.floor((d.length / 4) / 4000))
    let first = null
    let varied = 0
    for (let i = 0; i < d.length; i += 4 * px) {
      const key = `${d[i]},${d[i + 1]},${d[i + 2]},${d[i + 3]}`
      if (first === null) first = key
      else if (key !== first && ++varied > 3) return true
    }
    return false
  }, { timeout: opts.timeout || 15000, interval: opts.interval || 200, label: opts.label || `画布已绘制 ${selector}`, soft: opts.soft }, selector)
}

module.exports = {
  sleep,
  waitFor,
  waitVisible,
  waitPresent,
  waitGone,
  waitText,
  waitCount,
  waitRows,
  waitUrlIncludes,
  waitUrlExcludes,
  waitStable,
  waitNetworkIdle,
  waitCanvasPainted,
  gotoReady
}
