/**
 * 日报页的「明细筛选候选 + 相机心跳趋势」（2026-12-12 从 DailyReportView.vue 抽出）
 *
 * 为什么单独一个 composable 而不是并进 useDailyReport：这两块是**旁路数据**——
 * 加载失败只降级为空选项 / 一句提示，绝不影响日报主流程。放在一起会让主流程的
 * 错误处理边界变模糊。
 */
import { ref, computed } from 'vue'
import { getCascadeAll } from '@/api/cascade'
import { getCameraOptions, getDefectImageFilterOptions, getCameraHeartbeatTrend } from '@/api/camera'
import { getAnalyticsMetadata } from '@/api/analytics'

export function useDailyReportFilters() {
  const workstationOptions = ref([])
  const cameraOptions = ref([])
  const defectTypeOptions = ref([])
  const shiftOptions = ref([])

  /** 加载明细筛选候选：失败只降级为空选项，不影响日报主流程 */
  async function loadFilterOptions() {
    try {
      const [cascade, cams, types, meta] = await Promise.all([
        getCascadeAll().catch(() => null),
        getCameraOptions().catch(() => null),
        getDefectImageFilterOptions().catch(() => null),
        getAnalyticsMetadata().catch(() => null)
      ])
      const rows = cascade?.data?.data || cascade?.data || {}
      // cascade 同时给顶层 workstations[] 与 factories[].lines[].stations[]，优先前者（更全）
      const rawStations = (rows.workstations && rows.workstations.length)
        ? rows.workstations
        : (rows.factories || []).flatMap(f => (f.lines || []).flatMap(l => l.stations || []))
      workstationOptions.value = rawStations.map(s => ({
        workstationId: s.workstationId || s.stationId,
        workstationName: s.stationName || s.workstationName || s.stationCode
      })).filter(w => w.workstationId)
      const camData = cams?.data?.data || cams?.data || []
      cameraOptions.value = Array.isArray(camData) ? camData : (camData.options || camData.cameras || [])
      const typeData = types?.data?.data || types?.data || []
      defectTypeOptions.value = (Array.isArray(typeData) ? typeData : (typeData.options || []))
        .map(t => ({ label: t.label || t.name || t.defectType, value: t.value || t.defectType || t.name }))
        .filter(t => t.value)
      const metaData = meta?.data?.data || meta?.data || {}
      shiftOptions.value = Array.isArray(metaData.shifts) ? metaData.shifts : []
    } catch (e) { /* 候选加载失败不影响主流程 */ }
  }

  /* ★ P1-1：温度趋势迷你折线（纯 SVG，避免再引 ECharts 实例） */
  const trendCameraCode = ref('')
  const trendPoints = ref([])
  const trendNote = ref('')

  const trendTemps = computed(() => trendPoints.value.map(p => Number(p.temperature)).filter(n => Number.isFinite(n)))
  const trendMax = computed(() => trendTemps.value.length ? Math.max(...trendTemps.value) : 0)
  const trendMin = computed(() => trendTemps.value.length ? Math.min(...trendTemps.value) : 0)
  const trendLinePoints = computed(() => {
    const vals = trendTemps.value
    if (vals.length < 2) return ''
    const lo = Math.min(...vals), hi = Math.max(...vals), span = hi - lo || 1
    return vals.map((v, i) => `${(i * 600 / (vals.length - 1)).toFixed(1)},${(80 - (v - lo) / span * 70).toFixed(1)}`).join(' ')
  })
  const trendWarnY = computed(() => {
    const vals = trendTemps.value
    if (vals.length < 2) return null
    const lo = Math.min(...vals), hi = Math.max(...vals), span = hi - lo || 1
    const warn = 70 // 温度告警阈值提示线（仅为参考线，真实阈值以设备配置为准）
    return warn >= lo && warn <= hi ? (80 - (warn - lo) / span * 70).toFixed(1) : null
  })

  async function loadHeartbeatTrend() {
    trendPoints.value = []
    trendNote.value = ''
    if (!trendCameraCode.value) return
    try {
      const res = await getCameraHeartbeatTrend(trendCameraCode.value, 24, 120)
      const data = res.data?.data
      trendPoints.value = Array.isArray(data) ? data : []
      if (!trendPoints.value.length) trendNote.value = '该相机近 24h 暂无心跳历史采样（功能刚上线需积累）'
    } catch (e) {
      trendNote.value = '趋势数据暂不可用：' + (e?.response?.data?.message || e?.message || '未知错误')
    }
  }

  return {
    workstationOptions, cameraOptions, defectTypeOptions, shiftOptions, loadFilterOptions,
    trendCameraCode, trendPoints, trendNote, trendMax, trendMin, trendLinePoints, trendWarnY, loadHeartbeatTrend
  }
}
