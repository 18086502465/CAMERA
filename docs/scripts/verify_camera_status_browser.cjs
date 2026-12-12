/**
 * 相机状态页 —— 各产线图片/缺陷数可加性浏览器回归（2026-11-05，2026-12-11 更新）
 *
 * 回归现场 bug：
 *   相机状态页顶部【累计图片】在"不筛选产线"时比"筛选产线"
 *   多一整条产线（ZK54=0、ZK23=3133，但全量=6266）。
 *
 * 根因：现场 camera_name 跨产线重名，前端把 cameraName 也当匹配键，
 *   ZK54 的同名相机拿到了 ZK23 的统计 → 累加时多算。
 *
 * 验证点：
 *   ① 每台相机的「图/缺」按 camera_code 归属（重名相机不共享统计）
 *   ② 各产线的图片数之和 === 不筛选产线时的总数
 *   ③ 表格第一列是「产线」（2026-12-11 需求）
 *   ④ 「累计高危缺陷」卡片已删除（2026-12-11 需求）
 *   ⑤ 无 JS 错误
 *
 * 用法：node verify_camera_status_browser.cjs
 * 环境变量：BASE_URL（默认 http://10.2.77.72:8091）、ADMIN_PWD（默认 admin123）
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitFor, waitRows, waitStable, waitText } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const USER = 'admin'
const PWD = process.env.ADMIN_PWD || 'admin123'
const CHROME = resolveChrome()

const results = []
function check(name, ok, detail) {
  results.push({ name, ok })
  console.log(`${ok ? '  ✓' : '  ✗'} ${name}${detail ? ' → ' + detail : ''}`)
}

/** 读取顶部 KPI 卡片 */
async function readKpis(page) {
  return page.evaluate(() => {
    const out = {}
    document.querySelectorAll('.kpi').forEach((c) => {
      const label = (c.querySelector('span')?.textContent || '').trim()
      const value = (c.querySelector('strong')?.textContent || '').trim()
      if (label) out[label] = value
    })
    return out
  })
}

/** 读取表格表头（用于定位列下标 —— 列顺序会变，不能写死下标） */
async function readHeaders(page) {
  return page.evaluate(() =>
    Array.from(document.querySelectorAll('.el-table__header-wrapper thead th'))
      .map((th) => (th.textContent || '').trim()))
}

/** 读取表格里每台相机的 编号 / 图数 / 高危数 */
async function readRows(page) {  return page.evaluate(() => {
    const rows = []
    document.querySelectorAll('.el-table__body-wrapper tbody tr').forEach((tr) => {
      const tds = Array.from(tr.querySelectorAll('td')).map((td) => (td.textContent || '').trim())
      if (tds.length < 4) return
      const codeIdx = tds.findIndex((t) => /^DA[A-Za-z0-9]+$/.test(t))
      const imgCell = tds.find((t) => /图\s*\d+/.test(t))
      const sevCell = tds.find((t) => /高\s*\d+/.test(t))
      const mImg = imgCell && imgCell.match(/图\s*(\d+)/)
      const mHigh = sevCell && sevCell.match(/高\s*(\d+)/)
      rows.push({
        cameraCode: codeIdx >= 0 ? tds[codeIdx] : '',
        firstCell: tds[0],
        imageCount: mImg ? Number(mImg[1]) : null,
        highCount: mHigh ? Number(mHigh[1]) : null,
      })
    })
    return rows
  })
}

/**
 * 读取每行的「运行状态 / 心跳状态」标签文本（★ 2026-12-12 在线口径校验用）。
 *
 * <p>表格里 el-tag 的出现顺序固定为：运行状态 → 心跳状态 → 上传状态，
 * 因此按顺序取前三枚即可，不必依赖列下标（列顺序历史上改过）。
 */
async function readStatusTags(page) {
  return page.evaluate(() => {
    const out = []
    document.querySelectorAll('.el-table__body-wrapper tbody tr').forEach((tr) => {
      const tds = Array.from(tr.querySelectorAll('td')).map((td) => (td.textContent || '').trim())
      if (tds.length < 6) return
      const code = tds.find((t) => /^D[A-Z]\d+$/i.test(t)) || ''
      const tags = Array.from(tr.querySelectorAll('.el-tag')).map((t) => (t.textContent || '').trim())
      out.push({
        cameraCode: code,
        runStatus: tags[0] || '',
        heartbeatState: tags[1] || '',
        uploadState: tags[2] || ''
      })
    })
    return out
  })
}

/** 选择产线（通过顶栏 el-select 下拉） */
/**
 * 选中产线。
 *
 * ★ 踩坑：Element Plus 的 el-select 是 **toggle** 语义 —— 选完一项后弹层已关闭，
 *   此时再点 .el-select__wrapper 会把"已关闭"再 toggle 成"打开"… 但实测第二次
 *   点击后下拉项仍是不可见（visible 项为空），连续切换极不可靠。
 * ★ 稳妥做法：**每次筛选前重新加载页面**，从干净状态操作。
 */
async function pickLine(page, lineName) {
  await page.goto(`${BASE}/camera-status`, { waitUntil: 'networkidle2', timeout: 60000 })
  // ★ 2026-12-12：原 sleep(3500) → 等表格真的有数据行（首屏要等 cameras + summaries 两个接口）
  await waitRows(page, 1, { timeout: 30000, label: '相机表格出现数据行' })
  // ★ 必须点 **.el-select__wrapper** 才会展开；点 .el-select 外层不会触发，
  //   下拉项会一直是隐藏的（offsetParent === null）。
  const opened = await page.evaluate(() => {
    const sels = Array.from(document.querySelectorAll('.el-select'))
    for (const s of sels) {
      const t = (s.textContent || '')
      if (t.includes('全部产线') || t.includes('ZK')) {
        const w = s.querySelector('.el-select__wrapper') || s
        w.click()
        return true
      }
    }
    return false
  })
  if (!opened) return false
  // ★ 2026-12-12：原 sleep(1200) → 等**目标选项可见**（弹层有展开过渡，隐藏项 offsetParent 为 null）
  await waitFor(page, (name) => Array.from(document.querySelectorAll('.el-select-dropdown__item'))
    .some((o) => o.offsetParent !== null && (o.textContent || '').trim() === name),
  { timeout: 10000, interval: 80, label: `下拉项可见：${lineName}`, soft: true }, lineName)
  const ok = await page.evaluate((name) => {
    // 只取**可见**的下拉项（隐藏项属于其它 select 的弹层）
    const opts = Array.from(document.querySelectorAll('.el-select-dropdown__item'))
      .filter((o) => o.offsetParent !== null)
    const hit = opts.find((o) => (o.textContent || '').trim() === name)
    if (hit) { hit.click(); return true }
    return false
  }, lineName)
  // ★ 2026-12-12：原 sleep(3500) → 等「下拉回显所选产线」，这是筛选真正生效的第一手证据
  const applied = await waitFor(page, (name) => {
    const sels = Array.from(document.querySelectorAll('.el-select'))
    for (const s of sels) {
      const t = (s.textContent || '')
      if (t.includes('全部产线') || t.includes('ZK')) return (t || '').trim().includes(name)
    }
    return false
  }, { timeout: 15000, label: `产线筛选回显 ${lineName}`, soft: true }, lineName)
  return ok && applied
}

/** 清掉产线筛选（选"全部产线"） */
async function clearLine(page) {
  await page.goto(`${BASE}/camera-status`, { waitUntil: 'networkidle2', timeout: 60000 })
  await waitRows(page, 1, { timeout: 30000, label: '相机表格出现数据行' })
  const opened = await page.evaluate(() => {
    const sels = Array.from(document.querySelectorAll('.el-select'))
    for (const s of sels) {
      const t = (s.textContent || '')
      if (t.includes('全部产线') || t.includes('ZK')) {
        const w = s.querySelector('.el-select__wrapper') || s
        w.click()
        return true
      }
    }
    return false
  })
  if (!opened) return false
  await waitFor(page, () => Array.from(document.querySelectorAll('.el-select-dropdown__item'))
    .some((o) => o.offsetParent !== null && (o.textContent || '').trim() === '全部产线'),
  { timeout: 10000, interval: 80, label: '下拉项可见：全部产线', soft: true })
  const ok = await page.evaluate(() => {
    const opts = Array.from(document.querySelectorAll('.el-select-dropdown__item'))
      .filter((o) => o.offsetParent !== null)
    const hit = opts.find((o) => (o.textContent || '').trim() === '全部产线')
    if (hit) { hit.click(); return true }
    return false
  })
  // 等「回显为全部产线（即不再显示某个 ZK 产线）」
  await waitFor(page, () => {
    const sels = Array.from(document.querySelectorAll('.el-select'))
    for (const s of sels) {
      const t = (s.textContent || '')
      if (t.includes('全部产线') || t.includes('ZK')) return t.includes('全部产线')
    }
    return false
  }, { timeout: 15000, label: '产线筛选已清空', soft: true })
  return ok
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
  page.on('console', (m) => { if (m.type() === 'error') jsErrors.push(m.text()) })
  page.on('response', (r) => { if (r.status() >= 400) notFound.push(r.url()) })

  try {
    await page.goto(`${BASE}/login`, { waitUntil: 'networkidle2', timeout: 60000 })
    const lg = await login(page, USER, PWD)
    check('登录成功', lg.ok, lg.ok ? lg.url : `url=${lg.url}`)

    await page.goto(`${BASE}/camera-status`, { waitUntil: 'networkidle2', timeout: 60000 })
    // ★ 2026-12-12：原 sleep(4000) → 等表格有行 + 首屏 KPI 数值落地稳定
    await waitRows(page, 1, { timeout: 30000, label: '相机表格出现数据行' })
    await waitStable(page, (p) => p.evaluate(() => {
      const out = {}
      document.querySelectorAll('.kpi').forEach((c) => {
        const l = (c.querySelector('span')?.textContent || '').trim()
        const v = (c.querySelector('strong')?.textContent || '').trim()
        if (l) out[l] = v
      })
      return out
    }), { timeout: 25000, interval: 400, needSame: 2, accept: (k) => Object.keys(k).length > 0, label: '首屏 KPI 稳定' })

    // ---- 不筛选 ----
    const allKpi = await readKpis(page)
    const allRows = await readRows(page)
    const headers = await readHeaders(page)
    console.log('    [全部] KPI:', JSON.stringify(allKpi))
    console.log('    [全部] 表头:', JSON.stringify(headers))
    check('不筛选读到「累计图片」', '累计图片' in allKpi, String(allKpi['累计图片']))
    // ★ 2026-12-11 需求：累计高危缺陷卡片已删除（现场 severity 恒为 HIGH，该指标无信息量）
    check('★「累计高危缺陷」卡片已删除', !('累计高危缺陷' in allKpi),
      '累计高危缺陷' in allKpi ? '仍然存在' : '已移除')
    // ★ 2026-12-11 需求：产线列必须是第一个字段
    check('★ 表格第一列是「产线」', headers[0] === '产线', `实际第一列：${headers[0] || '(空)'}`)
    check('表格仍保留「严重度」列', headers.includes('严重度'), headers.join(' | '))

    // ================= ★ 2026-12-12 在线口径 =================
    // 原缺陷：camera_status.status 是**设备自报工况**，只在心跳到达时被覆盖写入。
    // 设备一掉线，心跳链路就断了，没有任何代码再去改这一列 —— 工况永久冻结在
    // 最后一次心跳时的值。现场 35 台全 RUNNING，其中 DA6560407 已失联 10 天，
    // 页面仍显示「运行中」，统计接口返回 running=35 / offline=0。
    // 判定已改为按心跳时间推导（阈值与离线告警同源：camera.heartbeat-timeout，5 分钟）。
    check('★ KPI 改用「在线 / 离线」两张卡（原「运行中」取设备自报工况，恒为满）',
      '在线' in allKpi && '离线' in allKpi, Object.keys(allKpi).join(' | '))
    const numOf = (v) => Number(String(v || '').replace(/[^\d-]/g, ''))
    const onlineN = numOf(allKpi['在线'])
    const offlineN = numOf(allKpi['离线'])
    const totalN = numOf(allKpi['相机总数'])
    check('★ 在线 + 离线 === 相机总数', onlineN + offlineN === totalN,
      `在线 ${onlineN} + 离线 ${offlineN} = ${onlineN + offlineN}，总数 ${totalN}`)

    const token = await page.evaluate(() => localStorage.getItem('camera_token'))
    const apiStats = await page.evaluate(async (tk) => {
      const r = await fetch('/api/cameras/stats', { headers: { Authorization: 'Bearer ' + tk } })
      return (await r.json()).data
    }, token)
    console.log('    [接口] /cameras/stats:', JSON.stringify(apiStats))
    const apiOffline = Number(apiStats.offline || 0)
    const apiSum = ['running', 'stopped', 'fault', 'standby', 'offline']
      .reduce((a, k) => a + Number(apiStats[k] || 0), 0)
    check('★ 接口五类互斥、求和 === total（不漏不重）', apiSum === Number(apiStats.total || 0),
      `${apiSum} vs total=${apiStats.total}`)
    check('★ 接口返回心跳阈值，前端不必自定一套', Number(apiStats.heartbeatTimeoutMinutes) >= 1,
      String(apiStats.heartbeatTimeoutMinutes))

    // 独立复算：直接用 /cameras/options 里每台的 onlineState 数一遍，与 stats 对账。
    // 不写死"N 台离线"，避免哪天全场在线就变成假红。
    const optState = await page.evaluate(async (tk) => {
      const r = await fetch('/api/cameras/options', { headers: { Authorization: 'Bearer ' + tk } })
      const list = (await r.json()).data || []
      const missing = list.filter((c) => !c.onlineState).length
      const offline = list.filter((c) => String(c.onlineState).toUpperCase() === 'OFFLINE').length
      return { total: list.length, offline, missing }
    }, token)
    check('★ /cameras/options 每台都带 onlineState（前端据此判定运行/离线）',
      optState.missing === 0, `${optState.missing}/${optState.total} 台缺少该字段`)
    check('★ options 复算的离线台数 === stats.offline', optState.offline === apiOffline,
      `options ${optState.offline} / stats ${apiOffline}`)
    check('★ 页面离线卡与接口一致（容差 1 台，心跳实时漂移）',
      Math.abs(offlineN - optState.offline) <= 1, `页面 ${offlineN} / 接口 ${optState.offline}`)

    // 逐行自洽：心跳状态为离线的行，运行状态不得显示「运行」——
    // 这正是原缺陷的正面证据（同一行两列互相打脸）。
    const tagRows = await readStatusTags(page)
    const contradictions = tagRows.filter((r) => r.heartbeatState === '离线' && r.runStatus === '运行')
    check('★ 没有「心跳离线却仍显示运行」的行', contradictions.length === 0,
      contradictions.length ? JSON.stringify(contradictions.slice(0, 5)) : `${tagRows.length} 行全部自洽`)
    check('★ 表格仍保留「心跳状态」列（与运行状态分开表达通信/工况）',
      headers.includes('心跳状态'), headers.join(' | '))
    // ================= 在线口径校验结束 =================

    // ---- 逐产线累加 ----
    const lineNames = await page.evaluate(() => {
      const opts = Array.from(document.querySelectorAll('.el-select-dropdown__item'))
      return opts.map((o) => (o.textContent || '').trim()).filter((t) => /^ZK/.test(t))
    })
    console.log('    可选产线:', lineNames.join(', ') || '(未取到)')

    let sumImg = 0
    const perLine = []
    for (const ln of lineNames) {
      const picked = await pickLine(page, ln)
      check(`产线筛选已生效：${ln}`, picked, picked ? '' : '下拉未展开或未应用')
      if (!picked) continue
      const kpi = await readKpis(page)
      const rows = await readRows(page)
      const img = Number(String(kpi['累计图片'] || '0').replace(/,/g, ''))
      sumImg += img
      // 筛选某条产线后，第一列（产线）应全部是该产线名 —— 顺带验证产线列取值正确
      const firstColOk = rows.length > 0 && rows.every((r) => (r.firstCell || '').includes(ln))
      perLine.push({ line: ln, img, cams: rows.length, firstColOk })
      console.log(`    [${ln}] 累计图片=${img} 相机数=${rows.length} 产线列一致=${firstColOk}`)
    }
    console.log('    各产线累加:', JSON.stringify(perLine), '→ 图片', sumImg)
    check('★ 筛选产线后「产线」列取值与所选产线一致',
      perLine.length > 0 && perLine.every((p) => p.firstColOk),
      perLine.filter((p) => !p.firstColOk).map((p) => p.line).join(',') || '全部一致')

    // ---- 核心断言 ----
    const allImg = Number(String(allKpi['累计图片'] || '0').replace(/,/g, ''))
    // ★ 2026-11-07：原断言用严格相等，在现场实时写入下**必然假红**。
    //   allKpi 在遍历各产线之前取，而遍历每条产线都要重新加载页面（4s+ 等待），
    //   期间相机继续上传 → 各产线之和恒大于「不筛选总数」，差值约等于耗时×写入速率
    //   （实测 5~96 条，与本次遍历耗时成正比）。
    //   真正的 bug（重名相机共享统计）会让某条产线多出**接近一整条产线**的量
    //   （现场实测 3133），与几十条的时序噪声不在一个量级。
    //   所以：少算仍然严格报错（说明筛选丢了数据），多算只允许容差内。
    const tolImg = Math.max(200, Math.round(allImg * 0.02))
    const okImg = sumImg >= allImg && (sumImg - allImg) <= tolImg
    check('★ 各产线「累计图片」之和 === 不筛选总数', okImg,
      `各产线合计 ${sumImg} vs 不筛选 ${allImg}（时序容差 ${tolImg}）`)

    // ---- 逐行归属检查：重名相机不得共享统计 ----
    await clearLine(page)
    // ★ 2026-12-12：原 sleep(3000) → 等行级统计重新落地稳定（清空后会重拉 summaries）
    await waitStable(page, (p) => readRows(p), {
      timeout: 25000, interval: 500, needSame: 2, label: '清空后行数据稳定'
    })
    const rowsNow = await readRows(page)
    const byCode = new Map()
    rowsNow.forEach((r) => { if (r.cameraCode) byCode.set(r.cameraCode, r) })
    // ★ 重名检查必须用**全量相机**（表格分页只显示 10 台，会漏掉重名组）
    const camInfo = await page.evaluate(async () => {
      const token = localStorage.getItem('camera_token') || localStorage.getItem('token') || ''
      const res = await fetch('/api/cameras?page=1&size=999', {
        headers: { Authorization: 'Bearer ' + token }
      })
      const json = await res.json()
      const recs = (json.data && (json.data.records || json.data.list)) || []
      const groups = {}
      recs.forEach((r) => {
        const name = (r.cameraName || '').trim()
        if (!name) return
        if (!groups[name]) groups[name] = []
        groups[name].push(r.cameraCode || r.deviceId)
      })
      return { total: recs.length, dups: Object.entries(groups).filter(([, c]) => c.length > 1) }
    })
    console.log(`    全量相机 ${camInfo.total} 台，重名组: ${camInfo.dups.length}`)
    check('现场存在重名相机组（本次 bug 的触发条件）', camInfo.dups.length > 0,
      camInfo.dups.map(([n, c]) => `${n}:${c.join('/')}`).join(' | '))

    // 每台相机的「图/缺」必须按 camera_code 归属：重名组内不能共享同一个非零值
    const summaryApi = await page.evaluate(async () => {
      const token = localStorage.getItem('camera_token') || localStorage.getItem('token') || ''
      const res = await fetch('/api/v1/defect-images/camera-summaries?latestLimit=1', {
        headers: { Authorization: 'Bearer ' + token }
      })
      const json = await res.json()
      return (json.data || []).map((r) => ({
        code: r.cameraCode || r.cameraId, name: (r.cameraName || '').trim(),
        imageCount: Number(r.imageCount || 0)
      }))
    })
    let shared = 0
    camInfo.dups.forEach(([, codes]) => {
      const counts = codes
        .map((c) => summaryApi.find((s) => s.code === c)?.imageCount)
        .filter((v) => v != null)
      if (counts.length > 1 && new Set(counts).size === 1 && counts[0] > 0) shared++
    })
    check('★ 重名相机的图片数未被共享（无 >0 的相同值）', shared === 0,
      shared === 0 ? '无共享' : `${shared} 组共享了非零值`)

    // ---- JS 错误 ----
    const realErrors = jsErrors.filter(
      (e) => !/favicon/i.test(e) && !/Failed to load resource/i.test(e))
    const real404 = notFound.filter((u) => !/favicon/i.test(u))
    check('无 JS 错误', realErrors.length === 0, realErrors.slice(0, 2).join(' | ') || '无')
    check('无 404 资源（favicon 除外）', real404.length === 0, real404.slice(0, 2).join(' | ') || '无')
  } catch (e) {
    check('执行过程无异常', false, e.message)
  } finally {
    await browser.close()
  }

  const failed = results.filter((r) => !r.ok)
  console.log(`\n${failed.length === 0 ? '✓' : '✗'} ${results.length - failed.length}/${results.length} 项通过`)
  process.exit(failed.length === 0 ? 0 : 1)
})()
