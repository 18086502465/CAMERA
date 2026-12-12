<template>
  <div v-loading="loading">
    <div class="rc-card">
      <div class="rc-card-head">
        <div class="rc-card-title">
          产线分析
          <span class="sub">{{ scopeText }}</span>
        </div>
        <div class="head-right">
          <el-select v-model="lineId" size="small" style="width: 184px" @change="load">
            <el-option v-if="allowAll" label="全部产线（汇总）" :value="ALL" />
            <el-option
              v-for="l in lineChoices"
              :key="l.line_id"
              :label="lineOptionLabel(l)"
              :value="l.line_id"
            />
          </el-select>
        </div>
      </div>
    </div>

    <div class="rc-kpi-grid" style="margin-top: 10px">
      <div class="rc-kpi">
        <span class="k-label">检测量</span>
        <div class="k-value">{{ fmtW(totalDetect) }}<span class="k-unit">张</span></div>
        <div class="k-foot">{{ d.days ?? 0 }} 天 · 日均 {{ fmtW(dayAvg) }}</div>
      </div>
      <div class="rc-kpi" :class="rateLevel">
        <span class="k-label">NG率</span>
        <div class="k-value">{{ fmtRate(totalRate) }}<span class="k-unit">‰</span></div>
        <div class="k-foot">Σng ÷ Σdetect</div>
      </div>
      <div class="rc-kpi">
        <span class="k-label">NG 张数</span>
        <div class="k-value">{{ fmtW(totalNg) }}<span class="k-unit">张</span></div>
        <div class="k-foot">缺陷框 {{ fmtW(totalDefect) }} 个</div>
      </div>
      <div class="rc-kpi" :class="topStation ? 'is-warn' : ''">
        <span class="k-label">最大贡献工位</span>
        <div class="k-value k-sm">{{ topStationLabel || '—' }}</div>
        <div class="k-foot">
          {{ topStation ? `${topStation.stationName || ''} · 占 ${topStation.cumPct}% 累计` : '无数据' }}
        </div>
      </div>
    </div>

    <div class="rc-grid-2" style="margin-top: 10px">
      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            工位 NG 贡献
            <span class="sub">降序 · 帕累托 80% 分界</span>
          </div>
        </div>
        <div class="rc-card-body tight">
          <div v-show="stationList.length" ref="barEl" class="rc-chart" :style="{ height: stationChartH + 'px' }"></div>
          <div v-if="!stationList.length" class="rc-empty">区间内无工位数据</div>
        </div>
      </div>

      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            工位 × 日 NG率热力
            <span class="sub">{{ isAll ? '行名带产线' : '纵向是工位，横向是日期' }}</span>
          </div>
        </div>
        <div class="rc-card-body tight">
          <div v-show="heatRows.length" ref="heatEl" class="rc-chart" :style="{ height: heatChartH + 'px' }"></div>
          <div v-if="!heatRows.length" class="rc-empty">区间内无工位数据</div>
        </div>
      </div>
    </div>

    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          日趋势
          <span class="sub">检测量 + NG率双轴</span>
        </div>
        <span v-if="gapText" class="rc-tag warn">{{ gapText }}</span>
      </div>
      <div class="rc-card-body tight">
        <div v-show="(d.trend || []).length" ref="trendEl" class="rc-chart" style="height: 232px"></div>
        <div v-if="!(d.trend || []).length" class="rc-empty">区间内无趋势数据</div>
      </div>
    </div>

    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          工位明细
          <span class="sub">{{ stationList.length }} 个工位</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
              <th v-if="isAll">产线</th>
              <th>工位</th>
              <th>工艺名称</th>
              <th class="num">检测量</th>
              <th class="num">NG 张数</th>
              <th class="num">NG率</th>
              <th class="num">缺陷框数</th>
              <th class="num">NG 占比</th>
              <th class="num">累计占比</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="s in stationList" :key="s.lineId + '-' + s.workstationId">
              <td v-if="isAll"><b>{{ s.lineCode }}</b></td>
              <td><b>{{ s.stationCode }}</b></td>
              <td class="muted">{{ s.stationName }}</td>
              <td class="num">{{ fmtW(s.detect) }}</td>
              <td class="num">{{ fmtW(s.ng) }}</td>
              <td class="num"><b>{{ fmtRate(s.rate) }}</b></td>
              <td class="num">{{ fmtW(s.defect) }}</td>
              <td class="num">{{ totalNg ? ((s.ng / totalNg) * 100).toFixed(1) + '%' : '—' }}</td>
              <td class="num">{{ s.cumPct == null ? '—' : s.cumPct + '%' }}</td>
            </tr>
            <tr v-if="!stationList.length">
              <td :colspan="isAll ? 9 : 8" class="rc-empty">
                该范围内区间无工位数据 —— 换产线或把日期区间往有上报的月份挪
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 产线分析 Tab（工位维度下钻）。
 *
 * 默认看**全部产线汇总**而不是第一条线：顶部筛选写着「全部产线」，
 * 进来却只有 ZK65 一条线的数，是「看着像没数据」的主要来源。
 * 选到具体产线时才收敛成单线视图。
 *
 * 跨线视图里工位必须带产线前缀 —— station_code 是**线内编号**，
 * 6 条线都有 CV-1 且是三道不同工序（棉芯污点 / 芯体检测 / 正面胶污）。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportLine } from '@/api/report-center'
import {
  clearChart, dispose, fmtRate, fmtW, hBarOption, heatmapOption, paint, resizeAll, trendOption
} from '../report-charts'
import { sortByLineThenStation, stationLabel } from '../station-label'
import { BRAND, STATUS } from '@/styles/chart-palette'

const filters = inject('reportFilters')
const options = inject('reportOptions')
const filterParams = inject('filterParams', ref({ lineIds: [] }))

const ALL = 0

const loading = ref(false)
const d = reactive({})
const lineId = ref(ALL)

const barEl = ref(null)
const heatEl = ref(null)
const trendEl = ref(null)

const isAll = computed(() => Number(lineId.value) === ALL)

/** 顶部全局选中的产线（数值化）。空 = 全部产线 */
const scopeLineIds = computed(() =>
  (filterParams.value?.lineIds || []).map((x) => Number(x)).filter((n) => Number.isFinite(n) && n > 0)
)

/**
 * 可选产线：只列有 REAL 数据的线；顶部选了产线时**再收敛到所选范围**。
 * 不收敛的话，顶部选「ZK65」而这里的下拉还能选 ZK19，用户切一下就看到了
 * 范围外的数据 —— 页内控件不能突破全局筛选的边界。
 */
const lineChoices = computed(() => {
  const base = (options.lines || []).filter((l) => l.report_enabled)
  const sc = scopeLineIds.value
  if (!sc.length) return base
  return base.filter((l) => sc.includes(Number(l.line_id)))
})

/** 全局恰好只圈了一条线时，「全部产线」与那条线等价，不必给两个同义选项 */
const allowAll = computed(() => scopeLineIds.value.length !== 1)

const scopeText = computed(() => {
  if (!isAll.value) {
    return `${d.lineCode || ''} · 工位 NG 贡献 · 工位×日热力 · 日趋势`
  }
  return `全部产线汇总 · ${lineChoices.value.length} 条线 · 工位按「产线·工位」区分`
})

const stationList = computed(() => d.stations || [])
const totalDetect = computed(() => stationList.value.reduce((a, s) => a + (s.detect || 0), 0))
const totalNg = computed(() => stationList.value.reduce((a, s) => a + (s.ng || 0), 0))
const totalDefect = computed(() => stationList.value.reduce((a, s) => a + (s.defect || 0), 0))
const totalRate = computed(() => (totalDetect.value > 0 ? (totalNg.value / totalDetect.value) * 1000 : null))
const dayAvg = computed(() => (d.days > 0 ? Math.round(totalDetect.value / d.days) : 0))
const topStation = computed(() => stationList.value[0] || null)
const topStationLabel = computed(() => {
  const s = topStation.value
  if (!s) return ''
  return stationLabel(isAll.value ? s.lineCode : null, s.stationCode, s.workstationId)
})

const rateLevel = computed(() => {
  const v = totalRate.value
  if (v == null) return ''
  if (v >= 8) return 'is-danger'
  if (v >= 6) return 'is-warn'
  return ''
})

const stationChartH = computed(() => Math.max(150, Math.min(460, stationList.value.length * 22 + 30)))

/** 热力行集合：单线内按工位区分，跨线按「产线|工位」区分 */
const heatRows = computed(() => {
  const map = new Map()
  ;(d.heatmap || []).forEach((r) => {
    const key = `${r.line_id}|${r.workstation_id}`
    if (!map.has(key)) {
      map.set(key, {
        key,
        lineCode: r.line_code,
        stationCode: r.station_code,
        workstationId: r.workstation_id
      })
    }
  })
  const list = [...map.values()].sort(sortByLineThenStation)
  return list.map((x) => ({
    ...x,
    label: stationLabel(isAll.value ? x.lineCode : null, x.stationCode, x.workstationId)
  }))
})
const heatChartH = computed(() => Math.max(150, Math.min(460, heatRows.value.length * 22 + 56)))

/** 区间内的断点压缩成「11-30 ~ 12-05 共 6 天」 */
const gapText = computed(() => {
  const g = d.gaps || []
  if (!g.length) return ''
  const ranges = []
  let from = g[0]
  let prev = g[0]
  for (let i = 1; i < g.length; i++) {
    const day = g[i]
    const diff = (new Date(day + 'T00:00:00') - new Date(prev + 'T00:00:00')) / 86400000
    if (diff === 1) {
      prev = day
      continue
    }
    ranges.push([from, prev])
    from = day
    prev = day
  }
  ranges.push([from, prev])
  const label = (x) => x.slice(5)
  const text = ranges
    .slice(0, 2)
    .map(([a, b]) => (a === b ? label(a) : `${label(a)} ~ ${label(b)}`))
    .join('、')
  const more = ranges.length > 2 ? ` 等 ${ranges.length} 段` : ''
  return `${text}${more} 无上报`
})

function lineOptionLabel(l) {
  const days = l.data_days ?? 0
  return `${l.line_code} · ${l.line_name || ''}${days ? `（${days} 天）` : ''}`
}

function renderBar() {
  const items = stationList.value.map((s) => ({
    label: stationLabel(isAll.value ? s.lineCode : null, s.stationCode, s.workstationId),
    value: s.ng,
    color: s.cumPct != null && s.cumPct <= 80 ? STATUS.errorDeep : BRAND.primaryLight
  }))
  if (!items.length) {
    clearChart(barEl.value)
    return
  }
  paint(barEl.value, hBarOption({ items, unit: ' 张', height: stationChartH.value }))
}

function renderHeat() {
  const rows = d.heatmap || []
  const codes = heatRows.value
  if (!rows.length || !codes.length) {
    clearChart(heatEl.value)
    return
  }
  const dates = [...new Set(rows.map((r) => String(r.d).slice(0, 10)))].sort()
  const codeIdx = new Map(codes.map((c, i) => [c.key, i]))
  const acc = new Map()
  rows.forEach((r) => {
    const key = `${String(r.d).slice(0, 10)}|${r.line_id}|${r.workstation_id}`
    const cur = acc.get(key) || { det: 0, ng: 0 }
    cur.det += r.detect || 0
    cur.ng += r.ng || 0
    acc.set(key, cur)
  })
  const data = []
  acc.forEach((v, key) => {
    const [date, lineIdStr, wsId] = key.split('|')
    const xi = dates.indexOf(date)
    const yi = codeIdx.get(`${lineIdStr}|${wsId}`)
    if (xi < 0 || yi == null) return
    data.push([xi, yi, v.det > 0 ? Number(((v.ng / v.det) * 1000).toFixed(2)) : null])
  })
  paint(heatEl.value, heatmapOption({
    xLabels: dates.map((x) => x.slice(5)),
    yLabels: codes.map((c) => c.label),
    data,
    unit: '‰',
    height: heatChartH.value
  }))
}

function renderTrend() {
  const t = d.trend || []
  if (!t.length) {
    clearChart(trendEl.value)
    return
  }
  paint(trendEl.value, trendOption({
    labels: t.map((x) => String(x.d).slice(5)),
    bars: [{ name: '检测量', data: t.map((x) => x.detect), color: BRAND.primaryPale }],
    lines: [{ name: 'NG率', data: t.map((x) => x.rate), color: STATUS.errorDeep, yAxisIndex: 1, dashed: true }],
    leftUnit: '张',
    rightUnit: '‰',
    height: 232
  }))
}

async function load() {
  loading.value = true
  try {
    const { data: res } = await getReportLine({
      // 全部产线时省略 lineId（后端按「空 = 全部」处理），传 0 会被当成真实线号查空
      lineId: isAll.value ? undefined : lineId.value,
      start: filters.start,
      end: filters.end
    })
    Object.keys(d).forEach((k) => delete d[k])
    Object.assign(d, res.data || {})
    await nextTick()
    renderBar()
    renderHeat()
    renderTrend()
  } catch (e) {
    ElMessage.error('产线分析加载失败：' + (e?.message || '未知错误'))
  } finally {
    loading.value = false
  }
}

let mounted = false

/**
 * 顶部全局产线变化 → 重定当前选择。
 * 只在「当前选择已经不在候选里」时才改，避免把用户手动选的线抢回去。
 */
function syncLine() {
  const list = lineChoices.value
  const keepAll = allowAll.value && Number(lineId.value) === ALL
  if (keepAll) return
  if (!list.length) {
    lineId.value = ALL
    return
  }
  if (list.some((l) => Number(l.line_id) === Number(lineId.value))) return
  const preferred = scopeLineIds.value.find((id) => list.some((l) => Number(l.line_id) === id))
  lineId.value = preferred ?? list[0].line_id
  if (mounted) load()
}

watch(() => [filters.start, filters.end, filters.tick], () => {
  if (mounted) load()
})

// options.lines.length 也进依赖：容器元数据异步到达时，候选从空变有，
// 此时才谈得上「当前选择是否还在范围内」。
watch(
  () => [scopeLineIds.value.join(','), (options.lines || []).length, allowAll.value].join('|'),
  () => syncLine(),
  { immediate: true }
)

onMounted(() => {
  mounted = true
  lineId.value = allowAll.value ? ALL : (lineChoices.value[0]?.line_id ?? ALL)
  syncLine()
  load()
  window.addEventListener('resize', resizeAll)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', resizeAll)
  ;[barEl, heatEl, trendEl].forEach((r) => dispose(r.value))
})
</script>

<style scoped>
.head-right {
  display: flex;
  align-items: center;
  gap: 8px;
}
.k-sm {
  font-size: 15px;
}
</style>
