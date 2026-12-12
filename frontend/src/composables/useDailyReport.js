/**
 * 日报页数据与计算（2026-12-12 从 DailyReportView.vue 抽出）
 *
 * 职责边界（规范 N3 §2）：
 *   · 本文件：范围（全厂/多产线）、月历、当日维度、补算、导出、KPI 派生值；
 *   · useDailyReportFilters.js：明细筛选候选 + 相机心跳趋势；
 *   · utils/daily-report.js：纯函数（可单测，不需要挂载组件）；
 *   · 视图：模板 + 事件绑定 + 只属于 UI 的状态。
 *
 * 依赖注入的约定：`filterParams` / `filterActions` 由 Layout 提供，
 * 是「顶部级联 ↔ 页面内胶囊」双向联动的唯一通道 —— provide 缺失时降级为仅本页生效，
 * 不允许抛错（现场有直接深链进页面、Layout 未挂载的场景）。
 */
import { ref, computed, inject, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getDailyReportCalendar, getDailyReportBreakdown } from '@/api/analytics'
import { useDailyReportActions } from './useDailyReportActions'
import { pad2, toDateStr, monthOf, fmtNum, deltaText, barWidth, rateText } from '@/utils/daily-report'
// ★ 2026-12-12 评审修正：errorMessage 原来只定义在 useDailyReportActions 内部，
//   本文件直接调用 → catch 分支必抛 ReferenceError（用户看不到任何失败提示）。
//   已迁到 utils/http-error.js，两处共用一份实现并加了单测。
import { errorMessage } from '@/utils/http-error'

/** 与后端 MAX_SCOPE_LINES 对齐：超过 6 条月历格子与图例都读不出来 */
export const MAX_SCOPE_LINES = 6

const LINE_KEY = 'daily-report:lineId'
const TARGET_KEY = 'daily-report:targetBoxes'

export function useDailyReport() {
  // 布局级联筛选只在首次进入时作为默认产线参考（之后以页面内胶囊为准）
  const filterParams = inject('filterParams', ref({ factoryId: null, lineIds: [], stationIds: [] }))
  // ★ 2026-12-12 双向联动：页面内改产线时写回顶部全局筛选（顶部可见、切页沿用）
  const filterActions = inject('filterActions', null)

  const todayStr = toDateStr(new Date())
  const month = ref(monthOf(new Date()))
  // 产线 scope：空数组 = 全厂；1 条 = 单产线；多条 = 合并汇总（后端加权口径）
  const lineIds = ref(initialLineIds())
  const lines = ref([{ lineId: 0, lineName: '全厂' }])
  const calendarDays = ref([])
  const summary = ref({})
  const caliber = ref({})
  const selectedDate = ref('')
  const breakdown = ref(null)
  const loading = ref(false)
  const detailLoading = ref(false)
  const exporting = ref(false)
  const regenerating = ref(false)
  const targetBoxes = ref(loadTarget())
  // ★ P1-3 / G20：明细筛选状态（候选在 useDailyReportFilters）
  const detailFilters = ref({ workstationId: null, cameraId: null, defectType: null, shiftId: null })
  // G20：明细筛选是否激活（用于 KPI 区「未随筛选」角标，避免误读）
  const detailFilterActive = computed(() =>
    !!(detailFilters.value.workstationId || detailFilters.value.cameraId ||
       (detailFilters.value.defectType && String(detailFilters.value.defectType).trim()) ||
       detailFilters.value.shiftId))

  /**
   * 初始 scope：本地记住的上次选择 → 顶部全局筛选 → 全厂。
   * 存的是**逗号分隔**的产线 ID（老版本存单个数字，同样能解析），
   * 因为多选是这一版才加的，不能让老会话的 localStorage 变成「只看一条」。
   */
  function initialLineIds() {
    let saved = ''
    try { saved = String(localStorage.getItem(LINE_KEY) || '') } catch (e) { /* 隐私模式忽略 */ }
    const fromSaved = saved.split(',').map(s => Number(String(s).trim())).filter(n => Number.isFinite(n) && n > 0)
    if (fromSaved.length) return Array.from(new Set(fromSaved)).slice(0, MAX_SCOPE_LINES)
    const injected = (filterParams.value?.lineIds || []).map(Number).filter(n => Number.isFinite(n) && n > 0)
    return injected.slice(0, MAX_SCOPE_LINES)
  }

  /** 请求参数：多选传 lineIds，单选传 lineId，全厂不传（与后端 parseScopeLines 对应）。 */
  function scopeParams() {
    if (lineIds.value.length > 1) return { lineIds: lineIds.value.join(',') }
    if (lineIds.value.length === 1) return { lineId: lineIds.value[0] }
    return {}
  }

  function scopeKeyOf() {
    return lineIds.value.length ? lineIds.value.join(',') : 'all'
  }

  /** 目标缺陷框数：按 scope 存 localStorage，空/0 表示未设目标（区分「异常」与「超标」用） */
  function loadTarget() {
    try {
      const v = Number(localStorage.getItem(`${TARGET_KEY}:${scopeKeyOf()}`))
      return Number.isFinite(v) && v > 0 ? v : 0
    } catch (e) { return 0 }
  }
  function persistTarget() {
    const v = Math.max(0, Number(targetBoxes.value) || 0)
    targetBoxes.value = v
    try { localStorage.setItem(`${TARGET_KEY}:${scopeKeyOf()}`, String(v)) } catch (e) { /* 忽略 */ }
  }

  const monthLabel = computed(() => `${Number(month.value.slice(0, 4))} 年 ${Number(month.value.slice(5, 7))} 月`)
  const scopeName = computed(() => {
    if (!lineIds.value.length) return '全厂'
    const names = lineIds.value.map(id => lines.value.find(l => l.lineId === id)?.lineName || `#${id}`)
    return names.length === 1 ? names[0] : names.join(' + ') + ' 合计'
  })

  /** 当月 1 日是周几（周一起始）→ 前面补几个空格 */
  const leadingBlanks = computed(() => {
    if (!calendarDays.value.length) return 0
    const first = calendarDays.value[0].date
    const d = new Date(`${first}T00:00:00`)
    return (d.getDay() + 6) % 7
  })

  async function loadCalendar() {
    loading.value = true
    try {
      const params = { month: month.value, ...scopeParams() }
      const res = await getDailyReportCalendar(params)
      const data = res.data?.data || {}
      calendarDays.value = data.days || []
      summary.value = data.summary || {}
      caliber.value = data.caliber || {}
      if (Array.isArray(data.lines) && data.lines.length) lines.value = data.lines
      ensureSelection()
    } catch (e) {
      ElMessage.error('加载月历失败：' + (await errorMessage(e)))
    } finally { loading.value = false }
  }

  /** 选中日期：保持当前选中（同月内）；否则今天；再否则最近一个有数据的日子 */
  function ensureSelection() {
    const days = calendarDays.value
    if (!days.length) return
    const keep = days.find(d => d.date === selectedDate.value && !d.isFuture)
    if (keep) return
    const today = days.find(d => d.isToday)
    if (today) { selectedDate.value = today.date; loadBreakdown(); return }
    const lastData = [...days].reverse().find(d => d.hasData && !d.isFuture)
    if (lastData) { selectedDate.value = lastData.date; loadBreakdown() }
  }

  async function loadBreakdown() {
    if (!selectedDate.value) return
    detailLoading.value = true
    try {
      const params = { ...scopeParams() }
      // ★ P1-3：把明细筛选真正传给后端（有值才传，避免空串被当成筛选）
      if (detailFilters.value.workstationId) params.workstationId = detailFilters.value.workstationId
      if (detailFilters.value.cameraId) params.cameraId = detailFilters.value.cameraId
      if (detailFilters.value.defectType && String(detailFilters.value.defectType).trim()) {
        params.defectType = String(detailFilters.value.defectType).trim()
      }
      if (detailFilters.value.shiftId) params.shiftId = detailFilters.value.shiftId
      const res = await getDailyReportBreakdown(selectedDate.value, params)
      breakdown.value = res.data?.data || null
      if (breakdown.value?.caliber) caliber.value = breakdown.value.caliber
    } catch (e) {
      breakdown.value = null
      ElMessage.error('加载当日维度失败：' + (await errorMessage(e)))
    } finally { detailLoading.value = false }
  }

  function pickDate(c) {
    if (c.isFuture) return
    if (c.date === selectedDate.value) return
    selectedDate.value = c.date
    loadBreakdown()
  }

  /** 胶囊是否选中：全厂 = 没有任何产线被选；产线 = 在 scope 里 */
  function isActiveLine(id) {
    return id === 0 ? lineIds.value.length === 0 : lineIds.value.includes(id)
  }

  /**
   * 点胶囊：多选切换（2026-12-12）。
   *
   * <ul>
   *   <li>点「全厂」→ 清空选择（scope = 全厂）；</li>
   *   <li>点产线 → 加入 / 移出 scope；全部移出后自动回到「全厂」，不出现空 scope；</li>
   *   <li>超过 {@link MAX_SCOPE_LINES} 条 → 提示并拒绝（后端同样硬拒绝，两边一致）。</li>
   * </ul>
   * 改完立刻写回顶部全局筛选，并重载月历 —— 月历与 KPI 会按「所选产线合计」重算。
   */
  function selectLine(id) {
    let next
    if (id === 0) {
      next = []
    } else if (lineIds.value.includes(id)) {
      next = lineIds.value.filter(x => x !== id)
    } else {
      if (lineIds.value.length >= MAX_SCOPE_LINES) {
        ElMessage.warning(`最多同时对比 ${MAX_SCOPE_LINES} 条产线`)
        return
      }
      next = [...lineIds.value, id]
    }
    const same = next.join(',') === lineIds.value.join(',')
    if (same) return
    applyScope(next)
  }

  /** 应用 scope：更新状态 / 本地记忆 / 顶部级联 / 重载数据（唯一入口，避免三处各写一遍） */
  function applyScope(next, reload = true) {
    lineIds.value = next
    try { localStorage.setItem(LINE_KEY, next.join(',')) } catch (e) { /* 忽略 */ }
    // 双向联动：顶部全局筛选同步（切到别的 Tab 也沿用同一组产线）
    try { filterActions?.setLines?.(next) } catch (e) { /* 提供方缺失时降级为仅本页生效 */ }
    targetBoxes.value = loadTarget()
    selectedDate.value = ''
    if (reload) loadCalendar()
  }

  function shiftMonth(delta) {
    const [y, m] = month.value.split('-').map(Number)
    const d = new Date(y, m - 1 + delta, 1)
    month.value = `${d.getFullYear()}-${pad2(d.getMonth() + 1)}`
    selectedDate.value = ''
    loadCalendar()
  }

  function goToday() {
    month.value = todayStr.slice(0, 7)
    selectedDate.value = todayStr
    loadCalendar().then(() => loadBreakdown())
  }

  function onKeydown(e) {
    if (!selectedDate.value) return
    if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
      const idx = calendarDays.value.findIndex(d => d.date === selectedDate.value)
      if (idx < 0) return
      const next = calendarDays.value[idx + (e.key === 'ArrowRight' ? 1 : -1)]
      if (!next || next.isFuture) return
      e.preventDefault()
      pickDate(next)
    } else if (e.key === 'Home') {
      e.preventDefault()
      goToday()
    }
  }

  function resetDetailFilters() {
    detailFilters.value = { workstationId: null, cameraId: null, defectType: null, shiftId: null }
    loadBreakdown()
  }

  async function loadAll() {
    await loadCalendar()
    if (selectedDate.value) await loadBreakdown()
  }

  // 顶部布局级联的产线是全局筛选，变化时跟随；页面内点胶囊会**回写**级联（双向一致），
  // 所以这里只在「外部真的改了筛选」时生效 —— 用 join 比较，避免自己写回去又被自己触发。
  watch(() => (filterParams.value?.lineIds || []).join(','), (v) => {
    const next = String(v || '').split(',').map(s => Number(s)).filter(n => Number.isFinite(n) && n > 0)
    if (next.join(',') === lineIds.value.join(',')) return
    lineIds.value = next.slice(0, MAX_SCOPE_LINES)
    targetBoxes.value = loadTarget()
    selectedDate.value = ''
    loadCalendar()
  })

  /** 首屏：本地记住的 scope 先写回顶部筛选，否则顶部空、页面看 2 条线，错位 */
  function init() {
    if (lineIds.value.length) {
      try { filterActions?.setLines?.(lineIds.value) } catch (e) { /* 无提供方时忽略 */ }
    }
    loadAll()
  }

  const { handleRegenerate, handleExport } = useDailyReportActions({
    month, selectedDate, scopeName, exporting, regenerating,
    reloadAll: loadAll,
    scopeParams
  })

  return {
    // 状态
    month, lineIds, lines, calendarDays, summary, caliber, selectedDate, breakdown,
    loading, detailLoading, exporting, regenerating, targetBoxes, detailFilters, detailFilterActive,
    todayStr,
    // 派生（展示层派生值见 useDailyReportCells）
    monthLabel, scopeName, leadingBlanks,
    // 展示辅助
    fmt: fmtNum, deltaText, barWidth, rateText,
    // 动作
    init, loadAll, loadCalendar, loadBreakdown, pickDate, isActiveLine, selectLine, shiftMonth,
    goToday, onKeydown, persistTarget, resetDetailFilters, handleRegenerate, handleExport
  }
}
