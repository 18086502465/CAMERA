/**
 * 日报页的「展示层派生值 + 判断」composable（2026-12-12）
 *
 * 拆分理由：这些计算全部只依赖 `breakdown` / `calendarDays` / `summary` / `targetBoxes`
 * 四个响应式输入，与 fetch、范围切换完全无关。放在 useDailyReport 里会把那个文件撑到
 * 425 行（超过规范 N3 §3 的 300 行上限），也让"改一个 KPI 口径"要在状态逻辑里翻找。
 *
 * 入参故意用**外部传入的 ref**，而不是自己发起请求：
 * 这样同一份数据可以被别处复用（例如后续做「日报对比」页直接复用分档逻辑），
 * 也不会出现两个 composable 各请求一次的局面。
 */
import { computed } from 'vue'
import { cellLevelOf, cellTitleOf, idleRangesText, buildDodMap, thresholdsOf, verdictOf } from '@/utils/daily-report'

/**
 * @param {object} src
 * @param {import('vue').Ref<object|null>} src.breakdown
 * @param {import('vue').Ref<Array>} src.calendarDays
 * @param {import('vue').Ref<object>} src.summary
 * @param {import('vue').Ref<number>} src.targetBoxes
 * @param {import('vue').Ref<string>} src.selectedDate
 */
export function useDailyReportCells(src) {
  const kpi = computed(() => src.breakdown.value?.kpi || {})
  const anomalies = computed(() => src.breakdown.value?.anomalies || {})
  // P0-4：五类相机告警的近 7 日趋势（后端 breakdown.alertTrend）
  const alertTypes = computed(() => src.breakdown.value?.alertTrend?.types || [])
  const alertNote = computed(() => src.breakdown.value?.alertTrend?.note || '')
  const alertMax = computed(() => Math.max(1, ...alertTypes.value.flatMap(t => (t.daily || []).map(n => Number(n) || 0))))
  function alertTrendTitle(t) {
    const days = src.breakdown.value?.alertTrend?.days || []
    return `${t.label} 近 7 日：${(t.daily || []).map((n, i) => `${days[i] || ''} ${n}`).join('，')}`
  }

  const detailsAvailable = computed(() => src.breakdown.value?.detailsAvailable !== false)
  const topCameras = computed(() => (src.breakdown.value?.cameraBreakdown || []).slice(0, 5))
  const maxTypeCount = computed(() => Math.max(1, ...((src.breakdown.value?.typeBreakdown || []).map(t => Number(t.count) || 0))))
  const maxCameraCount = computed(() => Math.max(1, ...((src.breakdown.value?.cameraBreakdown || []).map(t => Number(t.defectCount) || 0))))
  const maxHourCount = computed(() => Math.max(1, ...((src.breakdown.value?.hourly || []).map(t => Number(t.count) || 0))))

  const idleRanges = computed(() => idleRangesText(anomalies.value.idleHours).ranges)
  const idleText = computed(() => idleRangesText(anomalies.value.idleHours).text)

  const thresholds = computed(() => thresholdsOf(src.calendarDays.value))
  const dodByDate = computed(() => buildDodMap(src.calendarDays.value))

  function dodOf(c) {
    const v = dodByDate.value[c.date]
    return v === undefined ? null : v
  }
  function dodText(c) {
    const v = dodOf(c)
    if (v == null) return ''
    return `${v > 0 ? '▲' : v < 0 ? '▼' : '—'} ${Math.abs(v).toFixed(1)}%`
  }
  function dodTitle(c) {
    const v = dodOf(c)
    return v == null ? '与前一天无可用基线（前一天无数据或为 0）' : `缺陷框数较前一天${v > 0 ? '上升' : v < 0 ? '下降' : '持平'} ${Math.abs(v).toFixed(1)}%`
  }

  /** 是否超过目标线（目标未设或该日无数据 → 不算超标，避免误报） */
  function overTarget(c) {
    const t = Number(src.targetBoxes.value) || 0
    return t > 0 && c.hasData && (Number(c.defectCount) || 0) > t
  }

  function cellClass(c) {
    if (c.isFuture) return 'future'
    if (!c.hasData) return 'nodata'
    const lv = cellLevelOf(c.defectCount, thresholds.value)
    return ['hasdata', `lv${lv}`, { selected: c.date === src.selectedDate.value, today: c.isToday, over: overTarget(c) }]
  }
  function cellTitle(c) {
    return cellTitleOf(c)
  }

  /** 是否本月最佳/最差日（后端 summary 已排除今天，直接按日期比对，不重复计算） */
  function isBest(c) { return !!src.summary.value.bestDate && c.date === src.summary.value.bestDate && c.hasData }
  function isWorst(c) { return !!src.summary.value.worstDate && c.date === src.summary.value.worstDate && c.hasData && !c.isToday }

  const verdict = computed(() => verdictOf({
    breakdown: src.breakdown.value,
    kpi: kpi.value,
    anomalies: anomalies.value,
    targetBoxes: src.targetBoxes.value,
    dodPercent: src.selectedDate.value ? dodOf({ date: src.selectedDate.value }) : null
  }))

  return {
    kpi, anomalies, alertTypes, alertNote, alertMax, alertTrendTitle,
    detailsAvailable, topCameras, maxTypeCount, maxCameraCount, maxHourCount,
    idleRanges, idleText, thresholds, verdict,
    cellClass, cellTitle, dodOf, dodText, dodTitle, isBest, isWorst, overTarget
  }
}
