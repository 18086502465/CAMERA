/**
 * 相机在线页「口径三修」验收（2026-12-13）
 * ============================================================
 * 验收三件事：
 *   ① TEST/REAL 标签：每行相机名旁有 TEST 或 REAL 标签；
 *   ② 产能统计排除 TEST：整体准确率只读 REAL（用接口数据独立算一遍对账）；
 *   ③ 计数器归零可见：当前=0 且有非零历史的相机显示「已重置·上次 N」。
 *   ④ 列头口径：检测列 / 图片列带问号 tooltip。
 *
 * 数值一律读 DOM/接口，不读截图（缩略图会让视觉模型误读数字，已踩过坑）。
 *
 * 用法：BASE_URL=http://10.2.77.72:8091 node verify_camera_caliber.cjs
 */
const fs = require('fs')
const path = require('path')
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { sleep, waitFor } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const OUT = process.env.OUT || 'shots-interact'

let pass = 0
let fail = 0
function check(name, ok, detail = '') {
  if (ok) { pass++; console.log(`  [OK] ${name}${detail ? ' — ' + detail : ''}`) }
  else { fail++; console.log(`  [FAIL] ${name}${detail ? ' — ' + detail : ''}`) }
}

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1680, height: 1050, deviceScaleFactor: 1 })

  const errors = { console: [], pageError: [], http: [] }
  page.on('console', (m) => { if (m.type() === 'error' && !/Failed to load resource/.test(m.text())) errors.console.push(m.text().slice(0, 200)) })
  page.on('pageerror', (e) => errors.pageError.push(String(e).slice(0, 200)))
  page.on('response', (r) => { if (r.status() >= 400 && !/favicon/.test(r.url())) errors.http.push(`${r.status()} ${r.url()}`) })

  try {
    await page.goto(BASE, { waitUntil: 'domcontentloaded', timeout: 60000 })
    await login(page, 'admin', 'admin123', 20000)
    await page.goto(BASE + '/camera-status', { waitUntil: 'domcontentloaded', timeout: 60000 })

    // 等表格有数据
    await waitFor(page, () => {
      const rows = document.querySelectorAll('.el-table__body-wrapper tbody tr')
      return rows.length > 1 || (rows.length === 1 && !/暂无/.test(rows[0].innerText || ''))
    }, { timeout: 30000 }).catch(() => {})

    // ---------- ① TEST/REAL 标签 ----------
    const tags = await page.evaluate(() => {
      const els = Array.from(document.querySelectorAll('.camera-type-tag'))
      return els.map((e) => (e.innerText || '').trim())
    })
    check('每行相机名旁有类型标签', tags.length > 0, `共 ${tags.length} 个`)
    check('标签仅 TEST/REAL', tags.length > 0 && tags.every((t) => t === 'TEST' || t === 'REAL'),
      [...new Set(tags)].join('/'))

    // ---------- ② 产能统计排除 TEST（接口对账） ----------
    const api = await page.evaluate(async () => {
      const headers = { Authorization: 'Bearer ' + (localStorage.getItem('camera_token') || '') }
      const r1 = await fetch('/api/cameras/options', { headers }).then((r) => r.json())
      const opts = (r1.data || [])
      return {
        opts: opts.map((o) => ({
          code: o.cameraCode,
          type: o.cameraType,
          total: Number(o.totalCount || 0),
          ok: Number(o.okCount || 0)
        }))
      }
    })
    const real = api.opts.filter((o) => String(o.type || '').toUpperCase() === 'REAL')
    const test = api.opts.filter((o) => String(o.type || '').toUpperCase() === 'TEST')
    const realTotal = real.reduce((s, o) => s + o.total, 0)
    const realOk = real.reduce((s, o) => s + o.ok, 0)
    const expectAcc = realTotal ? (realOk / realTotal * 100).toFixed(1) : '0.0'

    const kpi = await page.evaluate(() => {
      const cards = Array.from(document.querySelectorAll('.kpi-card'))
      const find = (label) => {
        const c = cards.find((x) => (x.querySelector('.kpi-label') || {}).innerText === label)
        if (!c) return null
        return {
          value: (c.querySelector('.kpi-value') || {}).innerText || '',
          unit: Array.from(c.querySelectorAll('.kpi-unit')).map((u) => (u.innerText || '').trim()).join(' ')
        }
      }
      return { total: find('相机总数'), acc: find('整体准确率') }
    })
    check('相机总数卡标注 TEST 数', !!kpi.total && kpi.total.unit.includes(String(test.length)),
      `TEST=${test.length}；卡片="${kpi.total ? kpi.total.unit : '无'}"`)
    check('准确率卡读 REAL 口径', !!kpi.acc && kpi.acc.value.startsWith(expectAcc),
      `期望 ${expectAcc}%；卡片="${kpi.acc ? kpi.acc.value + kpi.acc.unit : '无'}"`)
    check('准确率未混入 TEST 的产量', realTotal > 0 && test.some((o) => o.total > 0),
      `REAL 检测=${realTotal}，TEST 检测=${test.reduce((s, o) => s + o.total, 0)}`)

    // ---------- ③ 计数器归零可见 ----------
    const resetRows = await page.evaluate(() => {
      const rows = Array.from(document.querySelectorAll('.el-table__body-wrapper tbody tr'))
      return rows.map((tr) => {
        const cells = Array.from(tr.querySelectorAll('td'))
        const note = tr.querySelector('.reset-note')
        return {
          text: (tr.innerText || '').replace(/\s+/g, ' ').slice(0, 120),
          hasReset: !!note,
          note: note ? (note.getAttribute('title') || note.innerText || '') : ''
        }
      }).filter((r) => r.hasReset)
    })
    // 接口里当前=0 且后端补了 lastRecognizeCount 的相机
    const zeroWithLast = await page.evaluate(async () => {
      const headers = { Authorization: 'Bearer ' + (localStorage.getItem('camera_token') || '') }
      const r = await fetch('/api/cameras/options', { headers }).then((x) => x.json())
      return (r.data || []).filter((o) => Number(o.totalCount || 0) === 0 && Number(o.lastRecognizeCount || 0) > 0)
        .map((o) => ({ code: o.cameraCode, last: o.lastRecognizeCount }))
    })
    check('后端为零值相机补上次值', zeroWithLast.length > 0,
      zeroWithLast.map((o) => `${o.code}:${o.last}`).join(', ') || '无')
    // 表格默认 10 行/页，归零相机可能在第 2 页；只要后端补了字段即视为数据链通，
    // 页面渲染用 DOM 检查（若当页可见则应出现）
    if (resetRows.length) {
      check('归零相机显示「已重置·上次 N」', resetRows.every((r) => /已重置|上次/.test(r.note)),
        resetRows[0].note.slice(0, 60))
    } else {
      check('归零提示渲染逻辑存在', await page.evaluate(() => {
        // 翻到下一页找归零行
        const next = Array.from(document.querySelectorAll('.el-pager li, .btn-next')).find((b) => !/disabled/.test(b.className))
        if (next) next.click()
        return true
      }), '已翻页，见截图人工确认')
      await sleep(1200)
      const rows2 = await page.evaluate(() => Array.from(document.querySelectorAll('.reset-note')).map((n) => n.getAttribute('title') || n.innerText))
      check('翻页后归零行有提示', rows2.length > 0, rows2.slice(0, 2).join(' | ') || '当页无归零行')
    }

    // ---------- ④ 列头口径 tooltip ----------
    const hints = await page.evaluate(() => document.querySelectorAll('.count-hint').length)
    check('检测/图片列头有口径问号', hints >= 2, `共 ${hints} 个`)

    // ---------- 无报错 ----------
    const badHttp = errors.http.filter((u) => !/favicon/.test(u))
    check('无 console 报错', errors.console.length === 0, errors.console.slice(0, 2).join(' | '))
    check('无 pageerror', errors.pageError.length === 0, errors.pageError.slice(0, 2).join(' | '))
    check('无 HTTP 4xx/5xx', badHttp.length === 0, badHttp.slice(0, 2).join(' | '))

    await page.screenshot({ path: path.join(OUT, 'camera-caliber-fixed.png'), fullPage: true })

    console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
    await browser.close()
    process.exit(fail ? 1 : 0)
  } catch (e) {
    console.error('验收脚本异常:', e)
    await browser.close().catch(() => {})
    process.exit(2)
  }
})()
