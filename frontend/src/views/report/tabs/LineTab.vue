<template>
  <div v-loading="loading">
    <div class="rc-card">
      <div class="rc-card-head">
        <div class="rc-card-title">
          产线分析
          <span class="sub">工位 NG 贡献 · 工位×日热力 · 日趋势</span>
        </div>
        <div class="head-right">
          <el-select v-model="lineId" size="small" style="width: 148px" @change="load">
            <el-option
              v-for="l in selectableLines"
              :key="l.line_id"
              :label="`${l.line_code} · ${l.line_name}`"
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
        <div class="k-value" style="font-size: 17px">{{ topStation?.stationCode || '—' }}</div>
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
          <div ref="barEl" class="rc-chart" :style="{ height: stationChartH + 'px' }"></div>
        </div>
        <div class="rc-note-foot">
          找出「贡献 80% NG 的那几个工位」，比看平均 NG率有用得多 ——
          平均会被大量正常工位稀释，掩盖真正的问题点。
        </div>
      </div>

      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            工位 × 日 NG率热力
            <span class="sub">纵向是工位，横向是日期</span>
          </div>
        </div>
        <div class="rc-card-body tight">
          <div ref="heatEl" class="rc-chart" :style="{ height: heatChartH + 'px' }"></div>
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
      </div>
      <div class="rc-card-body tight">
        <div ref="trendEl" class="rc-chart" style="height: 232px"></div>
      </div>
    </div>

    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          工位明细
          <span class="sub">{{ (d.stations || []).length }} 个工位</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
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
            <tr v-for="s in d.stations || []" :key="s.workstationId">
              <td><b>{{ s.stationCode }}</b></td>
              <td class="muted">{{ s.stationName }}</td>
              <td class="num">{{ fmtW(s.detect) }}</td>
              <td class="num">{{ fmtW(s.ng) }}</td>
              <td class="num"><b>{{ fmtRate(s.rate) }}</b></td>
              <td class="num">{{ fmtW(s.defect) }}</td>
              <td class="num">{{ totalNg ? ((s.ng / totalNg) * 100).toFixed(1) + '%' : '—' }}</td>
              <td class="num">{{ s.cumPct == null ? '—' : s.cumPct + '%' }}</td>
            </tr>
            <tr v-if="!(d.stations || []).length">
              <td colspan="8" class="rc-empty">该产线区间内无数据</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 产线分析 Tab
 *
 * 工位贡献用横向条形而不是瀑布：瀑布需要"上一项的累计值"作为下一项起点，
 * 而工位之间是并列关系（不是流程开销分解），瀑布的视觉语言会让人误以为
 * 「上一个工位的 NG 延续到下一个」。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportLine } from '@/api/report-center'
import { dispose, fmtRate, fmtW, hBarOption, heatmapOption, paint, resizeAll, trendOption } from '../report-charts'
import { BRAND, STATUS } from '@/styles/chart-palette'

const filters = inject('reportFilters')
const options = inject('reportOptions')
const filterParams = inject('filterParams', ref({ lineIds: [] }))

const loading = ref(false)
const d = reactive({})
const lineId = ref(null)

const barEl = ref(null)
const heatEl = ref(null)
const trendEl = ref(null)

/** 顶部全局选中的产线（数值化）。空 = 全部产线 */
const scopeLineIds = computed(() =>
  (filterParams.value?.lineIds || []).map((x) => Number(x)).filter((n) => Number.isFinite(n) && n > 0)
)

/**
 * 可选产线：只列有 REAL 数据的线；顶部选了产线时**再收敛到所选范围**。
 * 不收敛的话，顶部选「ZK65」而这里的下拉还能选 ZK19，用户切一下就看到了
 * 范围外的数据 —— 页内控件不能突破全局筛选的边界。
 */
const selectableLines = computed(() => {
  const base = (options.lines || []).filter((l) => l.report_enabled)
  const sc = scopeLineIds.value
  if (!sc.length) return base
  return base.filter((l) => sc.includes(Number(l.line_id)))
})

let mounted = false

/** 当前线若不在候选里（顶部改了筛选），切到全局首选或候选首条 */
function syncLine() {
  const list = selectableLines.value
  if (!list.length) {
    lineId.value = null
    return
  }
  if (list.some((l) => Number(l.line_id) === Number(lineId.value))) return
  const preferred = scopeLineIds.value.find((id) => list.some((l) => Number(l.line_id) === id))
  lineId.value = preferred ?? list[0].line_id
  if (mounted) load()
}

const totalDetect = computed(() => (d.stations || []).reduce((a, s) => a + (s.detect || 0), 0))
const totalNg = computed(() => (d.stations || []).reduce((a, s) => a + (s.ng || 0), 0))
const totalDefect = computed(() => (d.stations || []).reduce((a, s) => a + (s.defect || 0), 0))
const totalRate = computed(() => (totalDetect.value > 0 ? (totalNg.value / totalDetect.value) * 1000 : null))
const dayAvg = computed(() => (d.days > 0 ? Math.round(totalDetect.value / d.days) : 0))
const topStation = computed(() => (d.stations || [])[0] || null)

const rateLevel = computed(() => {
  const v = totalRate.value
  if (v == null) return ''
  if (v >= 8) return 'is-danger'
  if (v >= 6) return 'is-warn'
  return ''
})

const stationChartH = computed(() => Math.max(160, Math.min(420, (d.stations || []).length * 22 + 30)))
const heatRows = computed(() => {
  const map = new Map()
  ;(d.heatmap || []).forEach((r) => {
    const code = r.station_code || ('WS' + r.workstation_id)
    if (!map.has(code)) map.set(code, r)
  })
  return [...map.keys()]
})
const heatChartH = computed(() => Math.max(160, Math.min(420, heatRows.value.length * 22 + 56)))

function renderBar() {
  const items = (d.stations || []).map((s) => ({
    label: s.stationCode,
    value: s.ng,
    color: s.cumPct != null && s.cumPct <= 80 ? STATUS.errorDeep : BRAND.primaryLight
  }))
  paint(barEl.value, hBarOption({ items, unit: ' 张', height: stationChartH.value }))
}

function renderHeat() {
  const rows = d.heatmap || []
  if (!rows.length) return
  const dates = [...new Set(rows.map((r) => String(r.d).slice(0, 10)))].sort()
  const codes = heatRows.value
  const codeIdx = new Map(codes.map((c, i) => [c, i]))
  const data = []
  const acc = new Map()
  rows.forEach((r) => {
    const code = r.station_code || ('WS' + r.workstation_id)
    const key = String(r.d).slice(0, 10) + '|' + code
    const cur = acc.get(key) || { det: 0, ng: 0 }
    cur.det += r.detect || 0
    cur.ng += r.ng || 0
    acc.set(key, cur)
  })
  acc.forEach((v, key) => {
    const [date, code] = key.split('|')
    const xi = dates.indexOf(date)
    const yi = codeIdx.get(code)
    if (xi < 0 || yi == null) return
    data.push([xi, yi, v.det > 0 ? Number(((v.ng / v.det) * 1000).toFixed(2)) : null])
  })
  paint(heatEl.value, heatmapOption({
    xLabels: dates.map((x) => x.slice(5)),
    yLabels: codes,
    data,
    unit: '‰',
    height: heatChartH.value
  }))
}

function renderTrend() {
  const t = d.trend || []
  if (!t.length) return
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
  if (!lineId.value) return
  loading.value = true
  try {
    const { data: res } = await getReportLine({
      lineId: lineId.value,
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

watch(() => [filters.start, filters.end, filters.tick], () => {
  if (lineId.value) load()
})

// 顶部全局产线变化 → 重新定位当前线。
// options.lines.length 也进依赖：容器元数据异步到达时，候选从空变有，
// 此时才谈得上"当前线是否还在范围内"。
watch(
  () => [scopeLineIds.value.join(','), (options.lines || []).length].join('|'),
  syncLine,
  { immediate: true }
)

onMounted(() => {
  mounted = true
  syncLine()
  if (lineId.value) load()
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
</style>
