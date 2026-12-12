<template>
  <div v-loading="loading">
    <div class="rc-kpi-grid">
      <div class="rc-kpi">
        <span class="k-label">缺陷框总数</span>
        <div class="k-value">{{ fmtW(d.totalDefect) }}<span class="k-unit">个</span></div>
        <div class="k-foot">{{ d.start }} → {{ d.end }}</div>
      </div>
      <div class="rc-kpi">
        <span class="k-label">缺陷类型数</span>
        <div class="k-value">{{ d.typeCount ?? 0 }}<span class="k-unit">种</span></div>
        <div class="k-foot">上报原值，未做归并</div>
      </div>
      <div class="rc-kpi" :class="top3Share >= 60 ? 'is-warn' : ''">
        <span class="k-label">TOP3 占比</span>
        <div class="k-value">{{ top3Share.toFixed(1) }}<span class="k-unit">%</span></div>
        <div class="k-foot">头部越集中越好治</div>
      </div>
      <div class="rc-kpi">
        <span class="k-label">类型数量分布</span>
        <div class="k-value" style="font-size: 13px; line-height: 1.5; padding-top: 4px">
          <span style="color: #dc2626">{{ countRange.high }} 类</span> 高发 ·
          <span style="color: #64748b">{{ countRange.low }} 类</span> 零星
        </div>
        <div class="k-foot">高发 = 占比 ≥ 1%</div>
      </div>
    </div>

    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          缺陷类型帕累托
          <span class="sub">TOP 12 · 累计 80% 分界</span>
        </div>
        <span class="rc-tag plain">共 {{ d.typeCount ?? 0 }} 种</span>
      </div>
      <div class="rc-card-body tight">
        <div ref="paretoEl" class="rc-chart" style="height: 288px"></div>
      </div>
      <div class="rc-note-foot">
        类型名直接取上报原值（如「内外层异物污点3平方毫米以上」）—— 本次决策<b>不做归并治理</b>。
        代价是类型多、名字长；好处是「看到什么就是现场报的什么」，
        并且归并规则一旦变动，历史数据就再也无法前后比较。
      </div>
    </div>

    <div class="rc-grid-2" style="margin-top: 10px">
      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            类型 × 月构成
            <span class="sub">TOP 6 类型</span>
          </div>
        </div>
        <div class="rc-card-body tight">
          <div ref="monthEl" class="rc-chart" style="height: 252px"></div>
        </div>
      </div>

      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            类型 × 工位热力
            <span class="sub">TOP 6 类型 · 看某类缺陷集中在哪个工位</span>
          </div>
        </div>
        <div class="rc-card-body tight">
          <div ref="stationEl" class="rc-chart" :style="{ height: stationHeatH + 'px' }"></div>
        </div>
      </div>
    </div>

    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          类型明细
          <span class="sub">全部 {{ (d.types || []).length }} 种，按数量降序</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x" style="max-height: 340px; overflow-y: auto">
        <table class="rc-table">
          <thead>
            <tr>
              <th class="ctr" style="width: 46px">#</th>
              <th>缺陷类型</th>
              <th class="num">数量</th>
              <th class="num">占比</th>
              <th class="num">累计占比</th>
              <th>分布</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in d.types || []" :key="t.type">
              <td class="ctr muted">{{ t.rank }}</td>
              <td>{{ t.type }}</td>
              <td class="num">{{ fmtW(t.v) }}</td>
              <td class="num">{{ t.pct == null ? '—' : t.pct.toFixed(2) + '%' }}</td>
              <td class="num">{{ t.cumPct == null ? '—' : t.cumPct.toFixed(2) + '%' }}</td>
              <td>
                <span class="mini-bar"><i :style="{ width: (t.pct || 0) + '%' }"></i></span>
              </td>
            </tr>
            <tr v-if="!(d.types || []).length">
              <td colspan="6" class="rc-empty">区间内无缺陷记录</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 缺陷分析 Tab
 *
 * 一个刻意的限制：帕累托只画 TOP 12，热力图只画 TOP 6。
 * 不是"数据不重要"，而是 41 种类型挤在一屏里谁都读不出来；
 * 而"前 6 类占 80%"本身就是结论。完整 41 种在下方明细表里可查可滚。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportDefect } from '@/api/report-center'
import {
  SERIES_COLORS, dispose, fmtW, heatmapOption, paint, paretoOption, resizeAll, trendOption
} from '../report-charts'

const filters = inject('reportFilters')
const loading = ref(false)
const d = reactive({})
const paretoEl = ref(null)
const monthEl = ref(null)
const stationEl = ref(null)

const top3Share = computed(() => {
  const t = (d.types || []).slice(0, 3)
  return t.reduce((a, x) => a + (x.pct || 0), 0)
})

const countRange = computed(() => {
  const types = d.types || []
  const high = types.filter((t) => (t.pct || 0) >= 1).length
  return { high, low: types.length - high }
})

const stationHeatH = ref(200)

function renderPareto() {
  const items = (d.types || []).slice(0, 12).map((t) => ({
    label: t.type,
    value: t.v,
    cumPct: t.cumPct
  }))
  if (!items.length) return
  paint(paretoEl.value, paretoOption({ items, height: 288, barName: '缺陷框数' }))
}

function renderMonth() {
  const months = d.months || []
  const rows = d.byMonth || []
  if (!months.length || !rows.length) return
  const topTypes = [...new Set(rows.map((r) => r.defect_type))].slice(0, 6)
  // 按总量排序，让图例稳定
  const totals = new Map()
  rows.forEach((r) => totals.set(r.defect_type, (totals.get(r.defect_type) || 0) + r.v))
  topTypes.sort((a, b) => (totals.get(b) || 0) - (totals.get(a) || 0))
  paint(monthEl.value, trendOption({
    labels: months.map((m) => m.slice(2)),
    bars: topTypes.map((t, i) => ({
      name: t.length > 12 ? t.slice(0, 12) + '…' : t,
      stack: true,
      color: SERIES_COLORS[i % SERIES_COLORS.length],
      data: months.map((m) => {
        const hit = rows.find((r) => r.ym === m && r.defect_type === t)
        return hit ? hit.v : 0
      })
    })),
    lines: [],
    leftUnit: '个',
    height: 252
  }))
}

function renderStationHeat() {
  const rows = d.byStation || []
  if (!rows.length) return
  const types = [...new Set(rows.map((r) => r.defect_type))]
  const stations = []
  rows.forEach((r) => {
    const key = `${r.line_id}|${r.workstation_id}`
    if (!stations.find((s) => s.key === key)) {
      stations.push({
        key,
        label: (r.station_code || ('WS' + r.workstation_id))
      })
    }
  })
  // 工位太多时截断：热力图横向超过 24 列就完全读不出来了
  const shown = stations.slice(0, 24)
  const idx = new Map(shown.map((s, i) => [s.key, i]))
  const data = []
  rows.forEach((r) => {
    const key = `${r.line_id}|${r.workstation_id}`
    const xi = idx.get(key)
    const yi = types.indexOf(r.defect_type)
    if (xi == null || yi < 0) return
    data.push([xi, yi, r.v])
  })
  stationHeatH.value = Math.max(180, types.length * 26 + 60)
  paint(stationEl.value, heatmapOption({
    xLabels: shown.map((s) => s.label),
    yLabels: types.map((t) => (t.length > 8 ? t.slice(0, 8) + '…' : t)),
    data,
    unit: ' 个',
    height: stationHeatH.value
  }))
}

async function load() {
  loading.value = true
  try {
    const { data: res } = await getReportDefect({
      start: filters.start,
      end: filters.end,
      lineIds: (filters.lineIds || []).join(',')
    })
    Object.keys(d).forEach((k) => delete d[k])
    Object.assign(d, res.data || {})
    await nextTick()
    renderPareto()
    renderMonth()
    renderStationHeat()
  } catch (e) {
    ElMessage.error('缺陷分析加载失败：' + (e?.message || '未知错误'))
  } finally {
    loading.value = false
  }
}

/** 同 StationTab：容器只在切 Tab 时重挂载，停留在本 Tab 改筛选必须自己重拉 */
watch(
  () => [filters.start, filters.end, (filters.lineIds || []).join(','), filters.tick].join('|'),
  () => load()
)

onMounted(() => {
  load()
  window.addEventListener('resize', resizeAll)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', resizeAll)
  ;[paretoEl, monthEl, stationEl].forEach((r) => dispose(r.value))
})
</script>

<style scoped>
.mini-bar {
  display: block;
  width: 96px;
  height: 6px;
  background: var(--color-bg-subtle);
  border-radius: 3px;
  overflow: hidden;
}
.mini-bar i {
  display: block;
  height: 100%;
  background: linear-gradient(90deg, #fca5a5, #dc2626);
  border-radius: 3px;
}
</style>
