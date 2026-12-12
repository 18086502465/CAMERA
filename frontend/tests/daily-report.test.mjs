/**
 * 日报页纯函数单测（2026-12-12，随 DailyReportView 拆分一起引入）
 *
 * 这些函数原先长在 1074 行的视图里，只能靠浏览器回归间接验证。
 * 抽到 utils/daily-report.js 后可以在这里锁死口径 —— 尤其是三个
 * 「宁可留空也不编数字」的判定，它们是对外承诺的语义，不是实现细节：
 *   ① 环比只比相邻自然日，跨过无数据日不给值；
 *   ② 缺陷率拿不到日终计数快照时显示「率待积累」，不拿图片口径充数；
 *   ③ 无数据 / 样本不足一律灰色「不确定」，绝不判绿。
 *
 * 运行：node frontend/tests/daily-report.test.mjs
 */
import {
  pad2, toDateStr, monthOf, fmtNum, deltaText, barWidth, rateText, dateDiffDays,
  buildDodMap, thresholdsOf, cellLevelOf, cellTitleOf, idleRangesText, verdictOf
} from '../src/utils/daily-report.js'

let failed = 0
let passed = 0

function assert(name, ok, detail) {
  if (ok) { passed++; console.log(`  ✓ ${name}${detail ? ' → ' + detail : ''}`) }
  else { failed++; console.log(`  ✗ ${name}${detail ? ' → ' + detail : ''}`) }
}

// ① 日期与格式化
{
  assert('pad2 补零', pad2(7) === '07' && pad2(12) === '12')
  const d = new Date(2026, 11, 5)
  assert('toDateStr 用本地时区不串日', toDateStr(d) === '2026-12-05', toDateStr(d))
  assert('monthOf 取年月', monthOf(d) === '2026-12')
  assert('fmtNum 千分位', fmtNum(1234567) === '1,234,567', fmtNum(1234567))
  assert('fmtNum 空值给破折号而非 0', fmtNum(null) === '—' && fmtNum(undefined) === '—' && fmtNum('abc') === '—')
  assert('deltaText 无基线写「待积累」', deltaText(null) === '待积累' && deltaText(3) === '3')
}

// ② 条宽：0 值也要留最小宽度，否则行高抖动
{
  assert('barWidth 按最大值归一', barWidth(5, 10) === 'max(50.0%, 0px)', barWidth(5, 10))
  assert('barWidth 支持最小像素', barWidth(0, 10, 2) === 'max(0.0%, 2px)', barWidth(0, 10, 2))
  assert('barWidth max=0 不除零', barWidth(3, 0) === 'max(0.0%, 0px)', barWidth(3, 0))
}

// ③ 缺陷率：没有计数快照就诚实留空
{
  assert('有计数快照显示千分率', rateText({ counterRateKilo: 12 }) === '12‰')
  assert('无计数快照显示「率待积累」', rateText({}) === '率待积累')
  assert('counterRateKilo=0 视为有值（真实 0‰≠缺数据）', rateText({ counterRateKilo: 0 }) === '0‰')
}

// ④ 环比：只比相邻自然日
{
  const days = [
    { date: '2026-12-01', hasData: true, defectCount: 100 },
    { date: '2026-12-02', hasData: true, defectCount: 150 },
    { date: '2026-12-04', hasData: true, defectCount: 300 }, // 跳了 03 → 不与 02 比
    { date: '2026-12-05', hasData: true, defectCount: 0 },   // 前一天为 0 → 除零保护
    { date: '2026-12-06', hasData: true, defectCount: 90 }
  ]
  const map = buildDodMap(days)
  assert('相邻日给出涨幅', map['2026-12-02'] === 50, String(map['2026-12-02']))
  assert('跨过无数据日不给环比', map['2026-12-04'] === undefined)
  assert('前一天为 0 不给环比', map['2026-12-06'] === undefined)
  assert('首日无基线不计', map['2026-12-01'] === undefined)
  assert('已过日期区间不含未来日', buildDodMap([{ date: '2026-12-07', hasData: true, isFuture: true, defectCount: 9 }])['2026-12-07'] === undefined)
  assert('dateDiffDays 跨月正确', dateDiffDays('2026-11-30', '2026-12-01') === 1)
}

// ⑤ 分位分档：固定阈值在跨月波动下会全红/全浅，所以按当月分位
{
  const days = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10].map((n, i) => ({
    date: `2026-12-${pad2(i + 1)}`, hasData: true, defectCount: n * 10
  }))
  const th = thresholdsOf(days)
  assert('分位阈值长度为 3', th.length === 3, JSON.stringify(th))
  assert('P50 ≤ P75 ≤ P90', th[0] <= th[1] && th[1] <= th[2], JSON.stringify(th))
  assert('低于 P50 → lv1', cellLevelOf(th[0] - 1, th) === 1)
  assert('高于 P90 → lv4', cellLevelOf(th[2] + 1, th) === 4)
  assert('无数据日返回空阈值（不崩）', thresholdsOf([]).length === 0)
  assert('空阈值时分档为 lv1', cellLevelOf(5, []) === 1)
}

// ⑥ 日历格文案
{
  assert('未来日文案', cellTitleOf({ date: '2026-12-31', isFuture: true }) === '2026-12-31（未来）')
  assert('无快照文案', cellTitleOf({ date: '2026-12-02', hasData: false, missingSnapshot: true }) === '2026-12-02：无快照')
  const t = cellTitleOf({ date: '2026-12-03', hasData: true, defectCount: 12, detectCount: 800, counterRateKilo: 15, tempAlarmCount: 2 })
  assert('完整文案含四项', /缺陷框 12/.test(t) && /检测图片 800/.test(t) && /缺陷率 15‰/.test(t) && /温度告警 2/.test(t), t)
}

// ⑦ 0 上传分段：夜间不排产不算异常
{
  assert('只有夜间 0 上传 → 不报线索', idleRangesText([1, 2, 22, 23]).text === '无（夜间未排产）')
  assert('白天无 0 上传 → 无', idleRangesText([]).text === '无')
  const r = idleRangesText([9, 10, 11, 14])
  // 注意：单小时段只写「14:00」不带区间尾（沿用原实现的展示习惯，未改口径）
  assert('连续小时合并成区间，单小时不写尾', r.text === '09:00–12:00、14:00', r.text)
  assert('ranges 与 text 一致', r.ranges.length === 2, JSON.stringify(r.ranges))
}

// ⑧ 判断条：不确定的宁可灰，也不判绿
{
  assert('无快照 → 灰色无数据', verdictOf({ breakdown: null }).level === 'gray')
  assert('有快照但零检测 → 灰色无数据', verdictOf({ breakdown: {}, kpi: { detectCount: 0 } }).level === 'gray')
  assert('样本不足 → 灰色样本不足', (() => {
    const v = verdictOf({ breakdown: {}, kpi: { detectCount: 60, sampleInsufficient: true } })
    return v.level === 'gray' && v.label === '样本不足'
  })())
  assert('超目标 → 红色', verdictOf({ breakdown: { defectCount: 30 }, kpi: { detectCount: 900 }, targetBoxes: 20 }).level === 'red')
  assert('温度告警 → 红色', verdictOf({ breakdown: {}, kpi: { detectCount: 900 }, anomalies: { tempAlarmCount: 1 } }).level === 'red')
  assert('相机失联 → 红色', verdictOf({ breakdown: {}, kpi: { detectCount: 900 }, anomalies: { offlineCameras: 2 } }).level === 'red')
  assert('环比 ≥20% → 黄色', verdictOf({ breakdown: {}, kpi: { detectCount: 900 }, dodPercent: 25 }).level === 'yellow')
  assert('环比 <20% → 绿色', verdictOf({ breakdown: {}, kpi: { detectCount: 900 }, dodPercent: 5 }).level === 'green')
  assert('无环比基线 → 绿色（不因缺基线报警）', verdictOf({ breakdown: {}, kpi: { detectCount: 900 }, dodPercent: null }).level === 'green')
  assert('红色结论里带具体数字', /30 超过目标 20/.test(verdictOf({ breakdown: { defectCount: 30 }, kpi: { detectCount: 900 }, targetBoxes: 20 }).text))
}

console.log(`\n结果：${passed} 通过 / ${failed} 失败`)
process.exit(failed === 0 ? 0 : 1)
