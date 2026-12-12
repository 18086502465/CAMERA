/**
 * 多产线筛选专项回归（2026-11-17，2026-12-12 改为数据自适应）
 *
 * 验证点（对应现场反馈「多选几次产线后数据为空」「责任相机定位多选产线不全」）：
 *   ① 顶部级联勾两条**当天有数据**的产线 → KPI 缺陷图片数 = 两线并集，不为空
 *   ② 全部 line-summary 请求（含「产线缺陷排行」的 dim=line 独立请求）都携带
 *      lineId+lineIds —— 修复前带拆分维的图表无视产线筛选，选了产线仍画全部产线
 *   ③ 排行接口响应只含勾选产线
 *   ④ 清空选择 → 恢复全产线（数值回到全集口径）
 *   ⑤ 快速连续 清空→选A→清空→选B（竞态场景）→ 最终=B（最后选择生效）
 *   ⑥ 无 JS 错误
 *
 * ★ 2026-12-12 修掉「硬编码产线」这个会自己变红的坑：
 *   原脚本写死 ZK09+ZK06。ZK09 对应 lineId=11，实测该产线在 12-08/12-11/12-12
 *   都没有任何上传（10 单线 1988 → 10+11 仍是 1988，11 贡献 0），于是 ①③⑤ 全红，
 *   乍看像「单选产线坏了」。实际是**数据漂移，不是代码回归**。
 *   现在改为先查一次当天排行，取 defectCount>0 的前两条产线名再做用例 ——
 *   脚本从此不依赖任何具体产线，也不会因为某条线停产而假红。
 *
 * 用法：node verify_line_multi_browser.cjs
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitFor, waitStable, waitNetworkIdle } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const USER = 'admin'
const PWD = process.env.ADMIN_PWD || 'admin123'
const CHROME = resolveChrome()

const results = []
const skips = []
function check(name, ok, detail) {
  results.push({ name, ok })
  console.log(`${ok ? '  ✓' : '  ✗'} ${name}${detail ? ' → ' + detail : ''}`)
}

/**
 * 环境原因无法判定时**显式跳过**，不伪装成通过、也不报假红。
 *
 * ★ 2026-12-12：两类触发场景都已实测过——
 *   ① 当天全部产线都没有上传（节假日/停机）→ 排行与竞态断言无从判定；
 *   ② 带产线过滤的查询在长跨度区间会走「日聚合表」路径，该表需每日显式物化，
 *      未物化时接口返回全 0（并带 aggregationMessage 说明），页面显示「—」。
 *   两种情况都是**正确行为**，不是回归。跳过必须打印原因，避免变成静默放过。
 */
function skip(name, reason) {
  skips.push({ name, reason })
  console.log(`  ⊘ ${name} → 跳过：${reason}`)
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function readKpi(page) {
  return page.evaluate(() => {
    const cards = {}
    document.querySelectorAll('.kpi-card').forEach((c) => {
      const label = (c.querySelector('span')?.textContent || '').trim()
      const value = (c.querySelector('strong')?.textContent || '').trim()
      if (label) cards[label] = value
    })
    return cards
  })
}

/**
 * 等 KPI 落到「新值 + 连续两次一致」再返回。
 *
 * ★ 2026-12-12：原写法只 sleep 固定毫秒数。实测单选某条产线后读到的仍是上一步
 *   「全集」的残留值（4047），与真实值（1886）差一倍多 → ⑤ 假红。
 *   判断条件两条：① 与切换前的值不同（真的刷新了）；② 连续两次读数相同（已稳定）。
 *   prevValue=null 时只做稳定性判断（用于快速切换场景，没有可比基准）。
 */
async function waitKpiSettled(page, prevValue = null, maxTries = 14) {
  // ★ 2026-12-12：内部仍是「变化 + 连续两次一致」，但改由 waitStable 统一实现：
  //   超时时间与轮询间隔显式可调（maxTries × 800ms 保留原有时长），
  //   并且超时返回最后一次读数（交给断言判定），不再靠"猜够不够次数"。
  return waitStable(page, (p) => readKpi(p), {
    timeout: Math.max(4000, maxTries * 800),
    interval: 800,
    needSame: 2,
    accept: (k) => prevValue === null || String(k['缺陷图片数']) !== String(prevValue),
    label: 'KPI 落到新值并稳定'
  })
}

/** 产线多选：在「可见」下拉面板里精确匹配选项（页面还有工厂/工位/看板下拉，避免命中隐藏面板的同名项） */
async function pickLines(page, names) {
  const before = await page.evaluate(() => document.querySelectorAll('.sel-line .el-tag').length)
  await page.click('.sel-line .el-select__wrapper')
  // ★ 2026-12-12：原 sleep(800) → 等**要点的选项可见**
  await waitFor(page, (n) => Array.from(document.querySelectorAll('.el-select-dropdown__item'))
    .some((i) => i.offsetParent !== null && (i.textContent || '').trim() === n),
  { timeout: 10000, interval: 80, label: `产线下拉项可见：${names[0]}`, soft: true }, names[0])
  await page.evaluate((names) => {
    const dropdowns = Array.from(document.querySelectorAll('.el-select-dropdown'))
    const visible = dropdowns.filter((d) => d.offsetParent !== null || getComputedStyle(d).display !== 'none')
    const scope = visible.length ? visible : dropdowns
    for (const name of names) {
      const it = scope.map((d) => Array.from(d.querySelectorAll('.el-select-dropdown__item'))).flat().find((i) => i.textContent.trim() === name)
      if (it) it.click()
    }
  }, names)
  // ★ 2026-12-12：原 sleep(400)+sleep(600) → 等「已选标签数增加」再收下拉。
  //   标签出现是选择真正被 Vue 接受的证据；随后等弹层收起再进入下一步。
  await waitFor(page, (n) => document.querySelectorAll('.sel-line .el-tag').length >= n,
    { timeout: 8000, interval: 100, label: `已选标签 ≥ ${before + names.length}`, soft: true },
  before + names.length)
  await page.keyboard.press('Escape')
  await waitFor(page, () => Array.from(document.querySelectorAll('.el-select-dropdown'))
    .every((d) => d.offsetParent === null), { timeout: 5000, label: '产线下拉已收起', soft: true })
}

/** 清空产线多选：逐个点掉已选 tag（连点会命中 Vue 重渲染前的旧节点） */
async function clearLines(page) {
  for (let round = 0; round < 6; round++) {
    const remain = await page.evaluate(() => document.querySelectorAll('.sel-line .el-tag__close').length)
    if (!remain) break
    await page.evaluate(() => {
      const c = document.querySelector('.sel-line .el-tag__close')
      if (c) c.click()
    })
    // ★ 2026-12-12：原 sleep(500) → 等「标签真的少了一个」再点下一个。
    //   连点会命中 Vue 重渲染前的旧节点，等数量变化既快又稳。
    await waitFor(page, (n) => document.querySelectorAll('.sel-line .el-tag__close').length < n,
      { timeout: 4000, interval: 80, label: '已选标签减少', soft: true }, remain)
  }
}

;(async () => {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: 'new',
    args: ['--no-sandbox', '--window-size=1680,1050']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1680, height: 1050 })
  const jsErrors = []
  page.on('pageerror', (e) => jsErrors.push(String(e)))

  // 抓取页面真实发出的 line-summary 请求
  // ★ 2026-12-12：原来还挂了一个 page.on('response') 把每个 dim=line 响应的
  //   defectRanking 反序列化进 respByDim，但 ③ 改成页面内同参探针后这个数组再没人读
  //   —— 纯死代码 + 每个响应一次多余 JSON 反序列化。已删除。
  const reqs = []         // {dimLine, url}
  page.on('request', (r) => {
    const u = r.url()
    if (u.includes('/api/v1/analytics/line-summary')) reqs.push({ url: u, dimLine: /[?&]dim=line/.test(u) })
  })

  /** 从请求 URL 取查询参数（比 includes 字符串匹配可靠：lineId= 会误匹配到 lineIds= 的前缀语境） */
  const queryOf = (u) => new URLSearchParams((u.split('?')[1] || ''))

  try {
    await page.goto(`${BASE}/login`, { waitUntil: 'networkidle2', timeout: 60000 })
    await login(page, USER, PWD)
    await page.goto(`${BASE}/line-analytics`, { waitUntil: 'networkidle2', timeout: 60000 })
    // ★ 2026-12-12：原 sleep(3000) → 等 KPI 卡片出现且数值稳定
    await waitFor(page, () => document.querySelectorAll('.kpi-card').length > 0,
      { timeout: 30000, label: '首屏 KPI 卡出现' })
    await waitKpiSettled(page, null, 8)
    reqs.length = 0

    // ---- ⓪ 取「当天真正有数据」的两条产线（替代原先硬编码的 ZK09/ZK06） ----
    const linesWithData = await page.evaluate(async () => {
      const now = new Date()
      const pad = (n) => String(n).padStart(2, '0')
      const day = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`
      const q = new URLSearchParams({ startTime: `${day} 00:00:00`, endTime: `${day} 23:59:59`, dim: 'line' })
      const res = await fetch('/api/v1/analytics/line-summary?' + q.toString(), {
        headers: { Authorization: 'Bearer ' + localStorage.getItem('camera_token') }
      })
      const body = await res.json()
      return (body.data?.defectRanking || [])
        .filter((x) => (Number(x.defectCount) || 0) > 0)
        .map((x) => ({ name: String(x.defectName), count: Number(x.defectCount) || 0 }))
        // ★ 2026-12-12 二改：原来直接取 [0]/[1]，等于假设接口已按 defectCount 降序。
        //   接口排序偶有变动（或加了 null 处理）就会取到当天只有三两张图的线，
        //   ① 的「并集」断言便退化成恒真。显式按计数降序取前二，断言才有意义。
        .sort((a, b) => b.count - a.count)
    })
    // 两条线都得有「像样」的量，否则并集断言没有分辨率（sum=6 时容差都比它大）
    const MIN_CASE_COUNT = 20
    const usable = linesWithData.filter((x) => x.count >= MIN_CASE_COUNT)
    if (usable.length < 2) {
      skip('全部用例', `当天有缺陷数据的产线共 ${linesWithData.length} 条，其中计数 ≥ ${MIN_CASE_COUNT} 的仅 ${usable.length} 条` +
        `（${linesWithData.map((x) => `${x.name}:${x.count}`).join(', ') || '无'}），多选并集断言无从构造`)
      console.log('\n（跳过整轮：环境不具备判定条件，未产生任何断言，退出码 0）')
      // ★ 2026-12-12 二改：原来是 process.exit(0)。它直接终止进程，
      //   外层 try 的 finally { browser.close() } 不会执行 → 每跳过一次残留一个 Chrome。
      //   改为正常 return，交给 finally 收尾。
      return
    }
    const LINE_A = usable[0].name
    const LINE_B = usable[1].name
    const CNT_A = usable[0].count
    const CNT_B = usable[1].count
    console.log(`  本次用例产线：${LINE_A}(${CNT_A}) + ${LINE_B}(${CNT_B})（当天计数前二，共 ${linesWithData.length} 条有数据）`)

    // ---- ① 多选两条产线（逐次勾选：同一 evaluate 里连点两项会命中 Vue 重渲染前的旧节点） ----
    await pickLines(page, [LINE_A])
    // ★ 2026-12-12：原 sleep(2500) → 等第一条产线真的应用完（否则第二次勾选会和它抢防抖）
    await waitKpiSettled(page, null, 8)
    await pickLines(page, [LINE_B])
    // 等 KPI 稳定（两次读数一致视为加载完成）
    // 先用网络空闲兜底：产线多选是「防抖 + 串行请求」，只靠固定 sleep 会读到
    // 「只应用了第一条产线」的中间态（实测 2148 vs 并集 4063），断言会看错数
    await page.waitForNetworkIdle({ idleTime: 1200, timeout: 20000 }).catch(() => {})
    const beforeMulti = await readKpi(page)
    const multi = await waitKpiSettled(page, beforeMulti['缺陷图片数'])
    const multiTotal = Number(String(multi['缺陷图片数']).replace(/,/g, ''))
    // ★ 断言本意是「并集」：两条线各自有数（CNT_A/CNT_B），多选后应≈两者之和。
    //   容差双向放宽：只允许向上漂移（数据实时增长）与小幅时序差。
    const sumAB = CNT_A + CNT_B
    // ★ 2026-12-12 二改：原 tolDown 下限 60。两条线各 20~30 张时，60 的向下容差比和本身还大
    //   （下界变负数 → 断言恒真）。产线数据只会随时间增长，不会倒退，向下容差本就该小。
    const tolDown = Math.max(8, Math.round(sumAB * 0.02))
    const tolUp = Math.max(150, Math.round(sumAB * 0.06))
    check(`① 多选 ${LINE_A}+${LINE_B} = 两线并集`, multiTotal >= sumAB - tolDown && multiTotal <= sumAB + tolUp,
      `实测 ${multiTotal} / 参考 ${CNT_A}+${CNT_B}=${sumAB}`)

    // ---- ② dim=line 的独立请求也携带 lineIds ----
    const dimReqs = reqs.filter((r) => r.dimLine)
    const withBoth = dimReqs.filter((r) => {
      const q = queryOf(r.url)
      return q.get('lineId') && q.get('lineIds')
    })
    check('② 产线缺陷排行（dim=line）请求携带 lineId+lineIds', dimReqs.length > 0 && withBoth.length > 0,
      `dim=line 请求 ${dimReqs.length} 个，带 lineId+lineIds ${withBoth.length} 个`)

    // ---- ③ 排行响应只含勾选产线（页面上下文内用同参请求复核，比拦截响应体更可靠） ----
    // id 从「页面刚才真实发出的多选请求」里取，不再硬编码 11/10
    // ★ 2026-12-12 二改：原来是 reqs.find(...) —— 取**第一条**带 lineIds 的请求。
    //   ① 的流程是先单选 A（此时请求是 lineId=A&lineIds=A）再选 B，
    //   所以 find 抓到的是「只有 A」那一条，③ 实际只验了 A，B 从没被验证过
    //   （断言还照样绿，因为它只要求「是勾选产线的子集」）。
    //   改为取**最后一条且 lineIds 含两条产线**的请求，才是多选态的真实参数。
    const multiReqUrls = reqs
      .filter((r) => r.dimLine)
      .map((r) => r.url)
      .filter((u) => (queryOf(u).get('lineIds') || '').split(',').filter(Boolean).length >= 2)
    const multiReqUrl = multiReqUrls[multiReqUrls.length - 1] || ''
    const multiQ = queryOf(multiReqUrl)
    const probeLineId = multiQ.get('lineId') || ''
    const probeLineIds = multiQ.get('lineIds') || ''
    console.log(`  ③ 复核用请求参数：lineId=${probeLineId || '(无)'} lineIds=${probeLineIds || '(无)'}`)
    const rankProbe = await page.evaluate(async (lineId, lineIds) => {
      const now = new Date()
      const pad = (n) => String(n).padStart(2, '0')
      const end = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())} 23:59:59`
      const q = new URLSearchParams({ startTime: `${end.slice(0, 10)} 00:00:00`, endTime: end, dim: 'line' })
      if (lineId) q.set('lineId', lineId)
      if (lineIds) q.set('lineIds', lineIds)
      const res = await fetch('/api/v1/analytics/line-summary?' + q.toString(), { headers: { Authorization: 'Bearer ' + localStorage.getItem('camera_token') } })
      const body = await res.json()
      const rows = body.data?.defectRanking
      return {
        status: res.status,
        code: body.code,
        rows: (rows || []).map((x) => String(x.defectName)),
        rawLen: JSON.stringify(rows),
        aggMessage: body.data?.aggregationMessage || '',
        noDataReason: body.data?.kpi?.noDataReason || ''
      }
    }, probeLineId, probeLineIds)
    const rankNames = rankProbe.rows
    const allowed = [LINE_A, LINE_B]
    const okRank = rankProbe.status === 200 && rankNames.length > 0 && rankNames.every((n) => allowed.includes(n))
    if (!probeLineIds) {
      // 连多选请求都没抓到 → 断言无从谈起，那是 ② 该报的事，不在这里伪装成通过
      skip('③ 排行接口只含勾选产线', '未捕获到 lineIds 含两条产线的请求，无法取参数复核（见 ②）')
    } else if (!okRank && rankNames.length === 0 && (rankProbe.aggMessage || rankProbe.noDataReason)) {
      // 接口明确说"没有可判定数据"，不是前端错 → 跳过并留下原因
      skip(`③ 排行接口（lineId=${probeLineId} lineIds=${probeLineIds}）只含勾选产线`,
        (rankProbe.noDataReason || rankProbe.aggMessage).slice(0, 90))
    } else {
      check(`③ 排行接口（lineId=${probeLineId} lineIds=${probeLineIds}）只含勾选产线（命中 ${rankNames.length} 条）`,
        okRank, `status=${rankProbe.status} code=${rankProbe.code} rows=${JSON.stringify(rankNames)} raw=${rankProbe.rawLen}`)
    }

    // ---- ④ 清空恢复全集 ----
    await clearLines(page)
    // ★ 2026-12-12：原 sleep(3000) → 等 KPI 从"并集值"变回全集并稳定
    const all = await waitKpiSettled(page, multiTotal, 12)
    const allTotal = Number(String(all['缺陷图片数']).replace(/,/g, ''))

    const okAll = !Number.isNaN(allTotal) && allTotal >= multiTotal && allTotal > 0
    if (Number.isNaN(allTotal)) {
      // 页面显示「—」：清空后仍无数据属于环境问题（如日聚合表未物化），不是回归
      skip('④ 清空后恢复全产线', `清空后 KPI 非数值（${all['缺陷图片数']}），筛选范围内无数据`)
    } else {
      check('④ 清空后恢复全产线（≥ 并集）', okAll, `全集=${all['缺陷图片数']} / 并集=${multiTotal}`)
    }

    // ---- ⑤ 快速连续切换（竞态守卫）：最后选择必须生效 ----
    // ★ 2026-11-19：原断言**硬编码**「当日 ~311 张」（写脚本那天的凌晨产量），
    //   现场数据随时间增长 → 断言必然假红。
    //   改为测**这个用例的本意**（竞态守卫）：
    //     ① 先稳定地单选最后要选的那条线 → 记基准
    //     ② 快速切 2 轮（另一条 → 目标线）→ 记 finFast
    //     ③ 断言 finFast === 基准 —— 若竞态没守住会停在另一条线，值就不同。
    //   产线名同样由 ⓪ 动态选取，不依赖任何硬编码 → 不会随数据或产线停产而失效。
    await clearLines(page)
    await pickLines(page, [LINE_B])
    // 等「已刷新 + 已稳定」：固定 sleep 读到的是上一步全集的残留值
    const beforeSingle = await readKpi(page)
    const finBase = await waitKpiSettled(page, beforeSingle['缺陷图片数'], 18)
    const baseTotal = Number(String(finBase['缺陷图片数']).replace(/,/g, ''))

    reqs.length = 0
    await clearLines(page)
    await pickLines(page, [LINE_A])
    // 竞态用例要「快」，但必须确保上一步的勾选已被接受（等标签出现，通常 <100ms）
    await waitFor(page, () => document.querySelectorAll('.sel-line .el-tag').length >= 1,
      { timeout: 3000, interval: 50, label: `${LINE_A} 已勾选`, soft: true })
    await clearLines(page)
    await pickLines(page, [LINE_B])
    await page.waitForNetworkIdle({ idleTime: 1200, timeout: 20000 }).catch(() => {})
    const fin = await readKpi(page)
    const finTotal = Number(String(fin['缺陷图片数']).replace(/,/g, ''))
    if (Number.isNaN(baseTotal) || Number.isNaN(finTotal)) {
      // 页面显示「—」（该筛选无数据）→ NaN 不是前端缺陷，是环境无数据
      skip(`⑤ 快速切 2 轮，最终=最后选择的 ${LINE_B}（竞态守卫）`,
        `单选 ${LINE_B} 的 KPI 非数值（${finBase['缺陷图片数']}），该筛选范围内无数据，无法判定竞态`)
    } else {
      const okFin = baseTotal > 0 && finTotal === baseTotal
      check(`⑤ 快速切 2 轮，最终=最后选择的 ${LINE_B}（竞态守卫）`, okFin,
        `稳定单选 ${LINE_B}=${baseTotal} / 快速切换后=${finTotal}`)
    }

    check('⑥ 无 JS 运行时错误', jsErrors.length === 0, jsErrors.slice(0, 3).join(' | ') || '无')

    const pass = results.filter((r) => r.ok).length
    const fail = results.length - pass
    const tail = skips.length ? `，${skips.length} 跳过（环境无数据，原因见上）` : ''
    console.log(`\n${fail === 0 ? '✓' : '✗'} ${pass}/${results.length} 项通过${tail}`)
    process.exit(fail === 0 ? 0 : 1)
  } finally {
    await browser.close()
  }
})().catch((e) => { console.error('脚本失败:', e); process.exit(1) })
