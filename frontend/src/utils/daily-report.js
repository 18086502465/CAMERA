/**
 * 日报页纯函数集（2026-12-12 从 DailyReportView.vue 抽出）
 *
 * 为什么抽出来：这些函数不碰响应式、不碰 DOM、不碰接口，是最该被单测覆盖的部分。
 * 留在 1074 行的视图里，等于放弃了测试（视图里的函数必须先挂载组件才能跑）。
 * 对应单测：`frontend/tests/daily-report.test.mjs`
 *
 * 语义约定（改动前务必读懂，都是现场踩过的坑）：
 *   · 缺陷率「率待积累」是诚实留空，不是 bug —— 历史补算拿不到日终计数快照；
 *   · 环比只比**相邻自然日**，跳过无数据日会让差分失真，所以宁可不给值；
 *   · 色阶按当月分位（P50/P75/P90）而非固定阈值，现场缺陷量跨月波动大。
 */

/** 两位补零 */
export function pad2(n) {
  return n < 10 ? '0' + n : String(n)
}

/** Date → YYYY-MM-DD（本地时区，不走 toISOString，避免时区偏移串日） */
export function toDateStr(d) {
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`
}

/** 当月字符串 YYYY-MM */
export function monthOf(d) {
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}`
}

/** 千分位；空/非数 → 破折号（不显示 0，0 和「没有」是两件事） */
export function fmtNum(n) {
  if (n === null || n === undefined || Number.isNaN(Number(n))) return '—'
  return Number(n).toLocaleString('zh-CN')
}

/** 环比文案：null 表示还没有前一日基线 */
export function deltaText(v) {
  if (v === null || v === undefined) return '待积累'
  return fmtNum(v)
}

/** 横向条宽度：百分比 + 最小像素，避免 0 值时条消失导致行高跳动 */
export function barWidth(v, max, minPct = 0) {
  const pct = max > 0 ? (Number(v) || 0) * 100 / max : 0
  return `max(${pct.toFixed(1)}%, ${minPct}px)`
}

/**
 * 日历格副值：缺陷率。
 *
 * 历史日大多是「率待积累」：缺陷率 = NG 计数日增 / 检测总数日增，依赖心跳累计值的
 * 日终快照差分；补算历史日期时当前计数已含之后的上传，拍下来必然算错，所以补算一律
 * 不拍计数。图片通道又每张必带缺陷框（图片口径恒 1000‰），不能拿来充数。
 */
export function rateText(cell) {
  if (cell.counterRateKilo != null) return `${cell.counterRateKilo}‰`
  return '率待积累'
}

/** 相差天数（本地时区零点对齐） */
export function dateDiffDays(a, b) {
  return Math.round((new Date(`${b}T00:00:00`) - new Date(`${a}T00:00:00`)) / 86400000)
}

/**
 * 逐日环比：缺陷框数相对前一天。
 * 只比紧邻自然日；前一天缺数据或为 0（除零）→ 该日不进 map（调用方按 null 处理）。
 */
export function buildDodMap(days) {
  const map = {}
  const list = (days || []).filter(c => c.hasData && !c.isFuture)
  for (let i = 1; i < list.length; i++) {
    const prev = Number(list[i - 1].defectCount) || 0
    const cur = Number(list[i].defectCount) || 0
    const consecutive = dateDiffDays(list[i - 1].date, list[i].date) === 1
    if (consecutive && prev > 0) map[list[i].date] = Math.round((cur - prev) * 10000.0 / prev) / 100
  }
  return map
}

/** 色阶分位阈值 [P50, P75, P90]；当月无数据日则返回空数组 */
export function thresholdsOf(days) {
  const vals = (days || []).filter(c => c.hasData).map(c => Number(c.defectCount) || 0).sort((a, b) => a - b)
  if (!vals.length) return []
  const q = p => vals[Math.min(vals.length - 1, Math.floor(vals.length * p))]
  return [q(0.5), q(0.75), q(0.9)]
}

/** 热力分档 1~4 */
export function cellLevelOf(count, thresholds) {
  const v = Number(count) || 0
  const [p50, p75, p90] = thresholds || []
  if (v > p90) return 4
  if (v > p75) return 3
  if (v > p50) return 2
  return 1
}

/** 日历格 tooltip 文案 */
export function cellTitleOf(cell) {
  if (cell.isFuture) return `${cell.date}（未来）`
  if (!cell.hasData) return `${cell.date}：${cell.missingSnapshot ? '无快照' : '无检测数据'}`
  const parts = [`${cell.date}`, `缺陷框 ${cell.defectCount}`, `检测图片 ${cell.detectCount}`]
  if (cell.counterRateKilo != null) parts.push(`缺陷率 ${cell.counterRateKilo}‰`)
  if (cell.tempAlarmCount) parts.push(`温度告警 ${cell.tempAlarmCount}`)
  return parts.join(' · ')
}

/**
 * 0 上传小时分段文案。
 *
 * 夜间（20:00–08:00）本来就不排产，全算进去会天天报「13 小时无上传」，变成噪音。
 * 所以只把**白天 08:00–20:00** 的 0 上传当异常线索，夜间段单独提一句。
 *
 * @returns {{ranges: string[], text: string}}
 */
export function idleRangesText(idleHours) {
  const hours = idleHours || []
  const day = hours.filter(h => h >= 8 && h <= 19)
  const night = hours.filter(h => h < 8 || h > 19).length
  if (!day.length) return { ranges: [], text: night ? '无（夜间未排产）' : '无' }
  const ranges = []
  let start = day[0]
  let prev = day[0]
  for (let i = 1; i < day.length; i++) {
    if (day[i] === prev + 1) { prev = day[i]; continue }
    ranges.push([start, prev]); start = day[i]; prev = day[i]
  }
  ranges.push([start, prev])
  const labels = ranges.map(([a, b]) => (a === b ? `${pad2(a)}:00` : `${pad2(a)}:00–${pad2(b + 1)}:00`))
  return { ranges: labels, text: labels.join('、') }
}

/**
 * 今日质量判断条：把 KPI 收敛成一句可拍板结论。
 *
 * 原则（对齐 PRD「数字不骗人」）：
 *   · 无快照 / 无数据 / 样本不足 → 一律 gray「不确定」，绝不绿；
 *   · 有硬信号（超标 / 温度告警 / 相机未上报）→ red；
 *   · 只有环比恶化 → yellow；其余 → green「暂无异常信号」。
 * 这是「线索不是结论」的聚合，按钮文案避免下质量定论。
 *
 * @param {object} ctx
 * @param {object|null} ctx.breakdown       当日维度数据（null / missing 表示无快照）
 * @param {object} ctx.kpi                  告警与样本标记
 * @param {object} ctx.anomalies            温度告警 / 离线相机数
 * @param {number} ctx.targetBoxes          目标缺陷框数（0 = 未设定）
 * @param {number|null} ctx.dodPercent      当日缺陷框环比（null = 无基线）
 */
export function verdictOf(ctx) {
  const b = ctx.breakdown
  if (!b || b.missing) return { level: 'gray', label: '无数据', text: '这一天没有日报快照，无法判断。可用「补算这一天」生成。' }
  const detect = Number(ctx.kpi?.detectCount) || 0
  if (detect <= 0) return { level: 'gray', label: '无数据', text: '这一天没有检测数据，无法判断。' }
  if (ctx.kpi?.sampleInsufficient) {
    return { level: 'gray', label: '样本不足', text: `当日仅 ${fmtNum(detect)} 张（<100），统计仅供参考，不做健康判断。` }
  }
  const anomalies = ctx.anomalies || {}
  const hard = []
  const target = Number(ctx.targetBoxes) || 0
  const defect = Number(b.defectCount ?? ctx.kpi.defectCount) || 0
  if (target > 0 && defect > target) hard.push(`缺陷框 ${defect} 超过目标 ${target}`)
  if ((anomalies.tempAlarmCount || 0) > 0) hard.push(`温度告警 ${anomalies.tempAlarmCount} 条`)
  if ((anomalies.offlineCameras || 0) > 0) hard.push(`${anomalies.offlineCameras} 台相机当日未上报`)
  if (hard.length) return { level: 'red', label: '需关注', text: hard.join('；') + '。建议下钻对应维度核实。' }
  const dod = ctx.dodPercent
  if (dod != null && dod >= 20) return { level: 'yellow', label: '略有抬头', text: `缺陷框较前一天上升 ${dod.toFixed(1)}%，未超目标但需留意趋势。` }
  return { level: 'green', label: '暂无异常信号', text: '缺陷量未超目标、无设备告警与相机失联。仅为线索汇总，非质量定论。' }
}
