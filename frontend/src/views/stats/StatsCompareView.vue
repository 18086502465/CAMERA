<template>
  <div class="stats-compare-page">
    <!-- 页面头 -->
    <div class="page-head">
      <div>
        <h2>统计对比</h2>
        <p>把不同产线 / 工位 / 相机放在同一时间轴上横向比对。数据来自预聚合表，区间越过水位时自动回退明细实时计算。</p>
      </div>
      <div class="head-actions">
        <el-button :loading="loading" @click="runQuery">刷新</el-button>
      </div>
    </div>

    <!-- 顶部范围筛选 -->
    <el-card shadow="never" class="scope-card">
      <div class="scope-row">
        <span class="scope-label">数据范围</span>
        <el-select v-model="scope.factoryId" clearable placeholder="全部工厂" class="scope-item" @change="onScopeChange">
          <el-option v-for="f in meta.factories" :key="f.id" :label="f.name" :value="f.id" />
        </el-select>
        <el-select v-model="scope.lineIds" multiple collapse-tags clearable placeholder="全部产线" class="scope-item" @change="onScopeChange">
          <el-option v-for="l in scopeLines" :key="l.id" :label="l.name" :value="l.id" />
        </el-select>
        <el-select v-model="scope.stationIds" multiple collapse-tags clearable placeholder="全部工位" class="scope-item" @change="onScopeChange">
          <el-option v-for="s in scopeStations" :key="s.id" :label="s.name" :value="s.id" />
        </el-select>
        <el-button link type="primary" @click="resetScope">重置筛选</el-button>
      </div>
      <p class="scope-note">
        范围决定「有哪些数据可看」；下方「对比对象」只决定「放在一起比的是谁」。两者是包含关系，不是二选一。
      </p>
    </el-card>

    <div class="layout">
      <!-- 左侧报表维度 -->
      <aside class="side">
        <div class="side-title">统计维度</div>
        <button
          v-for="m in METRICS"
          :key="m.code"
          class="side-item"
          :class="{ active: state.metric === m.code }"
          @click="switchMetric(m.code)"
        >
          <span class="radio"></span>{{ m.name }}
        </button>
        <div class="side-tip">
          左侧选报表；图表系列由「对比对象」或「缺陷类型」决定。下方表格可同时并列多个指标。
        </div>
      </aside>

      <main class="content">
        <!-- ① 对比对象 -->
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="panel-hd">
              <span class="no">1</span><b>对比对象</b>
              <span class="sub">维度随顶部筛选自动收敛，多选 = 多条系列（最多 {{ maxObjects }} 个）</span>
            </div>
          </template>
          <div class="row">
            <span class="field-label">对比维度</span>
            <el-select v-model="state.dimension" class="dim-select" @change="onDimensionChange">
              <el-option
                v-for="d in DIMENSIONS"
                :key="d.code"
                :label="d.label"
                :value="d.code"
                :disabled="!availableDimensions.includes(d.code)"
              />
            </el-select>
            <span class="dim-note">{{ dimNote }}</span>
          </div>
          <div v-if="availableObjects.length" class="chips">
            <span
              v-for="(o, i) in availableObjects"
              :key="o.id"
              class="chip"
              :class="{ on: state.objectIds.includes(o.id) }"
              @click="toggleObject(o.id)"
            >
              <i class="dot" :style="{ background: state.objectIds.includes(o.id) ? '#fff' : palette(i) }"></i>
              {{ o.name }}
            </span>
          </div>
          <div v-else class="empty-hint">当前范围下该维度没有可用对象，请调整顶部筛选或对比维度。</div>
        </el-card>

        <!-- ② 缺陷类型（仅缺陷类型报表） -->
        <el-card v-if="state.metric === 'DEFECT_TYPE'" shadow="never" class="panel">
          <template #header>
            <div class="panel-hd">
              <span class="no">2</span><b>缺陷类型</b>
              <span class="sub">单选 / 多选 / 全选；最多对比 {{ maxTypes }} 个（超出无法阅读）</span>
            </div>
          </template>
          <div class="type-bar">
            <el-select
              v-model="state.defectTypes"
              multiple
              collapse-tags
              collapse-tags-tooltip
              filterable
              clearable
              placeholder="选择缺陷类型"
              class="type-select"
              :multiple-limit="maxTypes"
            >
              <el-option
                v-for="t in meta.defectTypes"
                :key="t.defectType"
                :label="`${t.defectType}（${fmtNum(t.cnt)}）`"
                :value="t.defectType"
              />
            </el-select>
            <el-button size="small" @click="selectTopTypes(5)">仅 TOP5</el-button>
            <el-button size="small" @click="selectTopTypes(maxTypes)">取最多的 {{ maxTypes }} 个</el-button>
            <el-button size="small" @click="state.defectTypes = []">清空</el-button>
            <div class="seg">
              <button :class="{ on: state.seriesBy === 'TYPE' }" @click="state.seriesBy = 'TYPE'">系列=类型</button>
              <button :class="{ on: state.seriesBy === 'OBJECT' }" @click="state.seriesBy = 'OBJECT'">系列=对象</button>
            </div>
          </div>
          <p class="series-hint">{{ seriesByHint }}</p>
        </el-card>

        <!-- ③ 时间维度 -->
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="panel-hd">
              <span class="no">{{ state.metric === 'DEFECT_TYPE' ? 3 : 2 }}</span><b>时间维度</b>
              <span class="sub">切换粒度会重置日期范围并对齐坐标轴</span>
            </div>
          </template>
          <div class="row">
            <div class="seg">
              <button
                v-for="g in meta.granularities"
                :key="g.code"
                :class="{ on: state.granularity === g.code }"
                @click="setGranularity(g.code)"
              >
                {{ g.label }}
              </button>
            </div>
            <el-date-picker
              v-model="state.start"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="起"
              class="date-item"
              :clearable="false"
            />
            <span class="date-sep">至</span>
            <el-date-picker
              v-model="state.end"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="止"
              class="date-item"
              :clearable="false"
            />
            <span class="sub">{{ granHint }}</span>
          </div>
        </el-card>

        <!-- ④ 展示设置 -->
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="panel-hd">
              <span class="no">{{ state.metric === 'DEFECT_TYPE' ? 4 : 3 }}</span><b>展示设置</b>
            </div>
          </template>
          <div class="tool-row">
            <el-switch v-model="state.showValues" active-text="显示数值" />
            <div class="seg">
              <button :class="{ on: state.chartType === 'line' }" @click="state.chartType = 'line'">折线图</button>
              <button :class="{ on: state.chartType === 'bar' }" @click="state.chartType = 'bar'">柱状图</button>
            </div>
          </div>
        </el-card>

        <!-- ⑤ 图表 -->
        <el-card shadow="never" class="panel chart-panel">
          <div class="chart-wrap">
            <div ref="chartRef" class="chart"></div>
            <div v-if="!series.length && !loading" class="chart-empty">
              {{ state.metric === 'DEFECT_TYPE' ? '请至少选择 1 个缺陷类型' : '请至少勾选 1 个对比对象' }}
            </div>
            <div class="ds-tag" :class="{ rt: dataSource !== 'PREAGG' }">
              数据来源：<b>{{ dataSourceLabel }}</b>
              <span v-if="watermark"> · 水位 {{ watermark }}</span>
            </div>
          </div>
          <ul v-if="notes.length" class="notes">
            <li v-for="(n, i) in notes" :key="i">{{ n }}</li>
          </ul>
        </el-card>

        <!-- ⑥ 多指标表格 -->
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="panel-hd">
              <span class="no">{{ state.metric === 'DEFECT_TYPE' ? 5 : 4 }}</span><b>多指标对比表</b>
              <span class="sub">同一筛选下并列多个指标，便于横向核对</span>
            </div>
          </template>
          <div class="row">
            <span class="sub">指标列：</span>
            <span
              v-for="c in COLUMN_OPTIONS"
              :key="c.code"
              class="chip"
              :class="{ on: state.cols[c.code] }"
              @click="state.cols[c.code] = !state.cols[c.code]"
            >
              <i class="dot"></i>{{ c.label }}
            </span>
            <span class="spacer"></span>
            <div class="seg">
              <button :class="{ on: state.rowBy === 'OBJECT' }" @click="state.rowBy = 'OBJECT'">行=对象</button>
              <button :class="{ on: state.rowBy === 'BUCKET' }" @click="state.rowBy = 'BUCKET'">行=时间</button>
            </div>
          </div>
          <el-table :data="tableRows" border size="small" class="cmp-table" max-height="420">
            <el-table-column :label="state.rowBy === 'OBJECT' ? '对比对象' : '时间桶'" prop="name" min-width="150" fixed show-overflow-tooltip />
            <el-table-column v-if="state.cols.DETECT" label="检测总数" prop="detect" align="right" min-width="110">
              <template #default="{ row }">{{ fmtNum(row.detect) }}</template>
            </el-table-column>
            <el-table-column v-if="state.cols.DEFECT" label="缺陷数" prop="defect" align="right" min-width="100">
              <template #default="{ row }">{{ fmtNum(row.defect) }}</template>
            </el-table-column>
            <el-table-column v-if="state.cols.NG_RATE" label="NG率" align="right" min-width="100">
              <template #default="{ row }">
                <span class="rate">{{ row.ngRate == null ? '—' : row.ngRate + '%' }}</span>
              </template>
            </el-table-column>
            <el-table-column v-if="state.cols.TOP" label="TOP3 缺陷类型" min-width="260">
              <template #default="{ row }">
                <span v-if="row.top && row.top.length" class="top">
                  {{ row.top.map(t => `${t.type} ${fmtNum(t.count)}`).join(' / ') }}
                </span>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
          </el-table>
          <p class="tbl-note">
            合计口径：数量类直接求和；NG率 = ΣNG ÷ Σ检测（加权），不是各行 NG率 的算术平均；TOP3 类型不合计。
          </p>
        </el-card>

        <!-- ⑦ 汇总 -->
        <div class="summary">
          <el-card shadow="never" class="sum-card">
            <span>合计</span><strong>{{ summary.total == null ? '—' : fmtNum(summary.total) + rateSuffix }}</strong>
          </el-card>
          <el-card shadow="never" class="sum-card orange">
            <span>峰值</span><strong>{{ summary.peak == null ? '—' : fmtNum(summary.peak) + rateSuffix }}</strong>
          </el-card>
          <el-card shadow="never" class="sum-card">
            <span>均值</span><strong>{{ summary.avg == null ? '—' : fmtNum(summary.avg) + rateSuffix }}</strong>
          </el-card>
          <el-card shadow="never" class="sum-card">
            <span>环比</span>
            <strong>{{ summary.mom == null ? '—' : (summary.mom > 0 ? '+' : '') + summary.mom + '%' }}</strong>
          </el-card>
        </div>
        <p class="caliber">口径说明：{{ caliber }}</p>
      </main>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive, computed, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { ElMessage } from 'element-plus'
import * as echarts from '@/utils/echarts-core'
import { getStatsCompareMetadata, queryStatsCompare } from '@/api/stats-compare'

/** 临工配色：深蓝主色 + 橙强调，与 PPT/看板一致。 */
const PALETTE = ['#003B6F', '#F58D2E', '#2E8B8B', '#7C5CBF', '#C1443E', '#3F7D20', '#B8860B', '#4A6FA5']

const METRICS = [
  { code: 'DETECT', name: '检测总数统计' },
  { code: 'DEFECT', name: '缺陷数统计' },
  { code: 'DEFECT_TYPE', name: '缺陷类型统计' },
  { code: 'NG_RATE', name: 'NG率统计' }
]

const DIMENSIONS = [
  { code: 'LINE', label: '产线' },
  { code: 'STATION', label: '工位' },
  { code: 'CAMERA', label: '相机' }
]

const COLUMN_OPTIONS = [
  { code: 'DETECT', label: '检测总数' },
  { code: 'DEFECT', label: '缺陷数' },
  { code: 'NG_RATE', label: 'NG率' },
  { code: 'TOP', label: 'TOP3类型' }
]

const meta = reactive({
  factories: [],
  lines: [],
  stations: [],
  cameras: [],
  defectTypes: [],
  granularities: [],
  watermark: {},
  limits: { maxObjects: 8, maxTypes: 8 }
})

const scope = reactive({ factoryId: null, lineIds: [], stationIds: [] })

const state = reactive({
  metric: 'DETECT',
  dimension: 'LINE',
  objectIds: [],
  defectTypes: [],
  seriesBy: 'TYPE',
  granularity: 'DAY',
  start: '',
  end: '',
  chartType: 'line',
  showValues: false,
  rowBy: 'OBJECT',
  cols: { DETECT: true, DEFECT: true, NG_RATE: true, TOP: true }
})

const loading = ref(false)
const buckets = ref([])
const series = ref([])
const table = ref({ byObject: [], byBucket: [], totals: {} })
const summary = ref({})
const dataSource = ref('PREAGG')
const watermark = ref('')
const notes = ref([])
const caliber = ref('')

const chartRef = ref(null)
let chartInstance = null

const maxObjects = computed(() => meta.limits?.maxObjects || 8)
const maxTypes = computed(() => meta.limits?.maxTypes || 8)

// ==================== 范围收敛 ====================

const scopeLines = computed(() =>
  meta.lines.filter(l => scope.factoryId == null || l.factoryId === scope.factoryId)
)

const scopeStations = computed(() => {
  const lineIds = scope.lineIds.length ? scope.lineIds : scopeLines.value.map(l => l.id)
  return meta.stations.filter(s => lineIds.includes(s.lineId))
})

/** 顶部选得越细，可对比的维度越窄：选了工位就只能比相机。 */
const availableDimensions = computed(() => {
  if (scope.stationIds.length) return ['CAMERA']
  if (scope.lineIds.length) return ['STATION', 'CAMERA']
  return ['LINE', 'STATION', 'CAMERA']
})

const dimNote = computed(() => {
  if (scope.stationIds.length) return '顶部已选工位 → 只能对比相机'
  if (scope.lineIds.length) return '顶部已选产线 → 可对比工位 / 相机'
  return '顶部未限定 → 产线 / 工位 / 相机均可对比'
})

const availableObjects = computed(() => {
  const inScope = x => scope.factoryId == null || x.factoryId === scope.factoryId
  if (state.dimension === 'LINE') {
    return meta.lines
      .filter(inScope)
      .filter(l => !scope.lineIds.length || scope.lineIds.includes(l.id))
      .map(l => ({ id: l.id, name: l.name }))
  }
  if (state.dimension === 'STATION') {
    const lids = scope.lineIds.length ? scope.lineIds : meta.lines.filter(inScope).map(l => l.id)
    return meta.stations
      .filter(inScope)
      .filter(s => lids.includes(s.lineId))
      .filter(s => !scope.stationIds.length || scope.stationIds.includes(s.id))
      .map(s => ({ id: s.id, name: s.name }))
  }
  let pool = meta.cameras.filter(inScope)
  if (scope.stationIds.length) {
    pool = pool.filter(c => scope.stationIds.includes(c.stationId))
  } else if (scope.lineIds.length) {
    pool = pool.filter(c => scope.lineIds.includes(c.lineId))
  }
  return pool.map(c => ({ id: c.id, name: `${c.name}（${c.code}）` }))
})

const seriesByHint = computed(() =>
  state.seriesBy === 'TYPE'
    ? '当前：每条系列 = 1 个缺陷类型（对比对象作为范围合并）'
    : '当前：每条系列 = 1 个对比对象（缺陷类型合并求和）'
)

const dataSourceLabel = computed(() => ({
  PREAGG: '预聚合表',
  PARTIAL: '预聚合 + 明细实时补齐',
  REALTIME: '明细实时计算'
}[dataSource.value] || dataSource.value))

const rateSuffix = computed(() => (state.metric === 'NG_RATE' ? '%' : ''))

const tableRows = computed(() =>
  state.rowBy === 'OBJECT' ? table.value.byObject || [] : table.value.byBucket || []
)

// ==================== 工具 ====================

function palette(i) {
  return PALETTE[i % PALETTE.length]
}

function fmtNum(n) {
  if (n == null) return '—'
  if (typeof n !== 'number') return String(n)
  return n >= 10000 ? (n / 10000).toFixed(2) + '万' : n.toLocaleString()
}

function todayStr() {
  const d = new Date()
  const p = n => (n < 10 ? '0' + n : '' + n)
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

function shiftDate(base, days) {
  const d = new Date(base + 'T00:00:00')
  d.setDate(d.getDate() + days)
  const p = n => (n < 10 ? '0' + n : '' + n)
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

/** 切换粒度时重置区间 —— 每个粒度的桶数上限不同，沿用旧区间必然超限。 */
function applyDefaultRange(gran) {
  const end = todayStr()
  const span = { HOUR: 1, SHIFT: 13, DAY: 30, WEEK: 83, MONTH: 335, QUARTER: 730 }[gran] || 30
  state.end = end
  state.start = shiftDate(end, -span)
}

const granHint = computed(() => {
  const g = meta.granularities.find(x => x.code === state.granularity)
  if (!g) return ''
  return `最多 ${g.maxBuckets} 个时间桶` + (g.realtimeCapable ? '' : ' · 超出水位部分无法实时补齐')
})

// ==================== 交互 ====================

function toggleObject(id) {
  const i = state.objectIds.indexOf(id)
  if (i >= 0) {
    state.objectIds.splice(i, 1)
  } else {
    if (state.objectIds.length >= maxObjects.value) {
      ElMessage.warning(`最多同时对比 ${maxObjects.value} 个对象`)
      return
    }
    state.objectIds.push(id)
  }
  runQuery()
}

function selectTopTypes(n) {
  state.defectTypes = meta.defectTypes.slice(0, n).map(t => t.defectType)
  runQuery()
}

function switchMetric(code) {
  state.metric = code
  if (code === 'DEFECT_TYPE' && !state.defectTypes.length && meta.defectTypes.length) {
    state.defectTypes = meta.defectTypes.slice(0, 3).map(t => t.defectType)
  }
  runQuery()
}

function setGranularity(code) {
  state.granularity = code
  applyDefaultRange(code)
  runQuery()
}

function onDimensionChange() {
  state.objectIds = []
  runQuery()
}

function onScopeChange() {
  // 范围变了：可选维度与可选对象都可能失效，先收敛再重新拉元数据
  const dims = availableDimensions.value
  if (!dims.includes(state.dimension)) {
    state.dimension = dims[0]
  }
  const valid = availableObjects.value.map(o => o.id)
  state.objectIds = state.objectIds.filter(id => valid.includes(id))
  loadMetadata().then(() => runQuery())
}

function resetScope() {
  scope.factoryId = null
  scope.lineIds = []
  scope.stationIds = []
  onScopeChange()
}

// ==================== 数据加载 ====================

function scopeParams() {
  const p = {}
  if (scope.factoryId != null) p.factoryId = scope.factoryId
  if (scope.lineIds.length) p.lineIds = scope.lineIds.join(',')
  if (scope.stationIds.length) p.stationIds = scope.stationIds.join(',')
  return p
}

async function loadMetadata() {
  try {
    const res = await getStatsCompareMetadata({
      ...scopeParams(),
      granularity: state.granularity,
      start: state.start,
      end: state.end
    })
    // ★ 拦截器返回的是完整 axios response：res.data 是 ResultVO，业务数据在 res.data.data
    const d = (res.data && res.data.data) || {}
    meta.factories = d.factories || []
    meta.lines = d.lines || []
    meta.stations = d.stations || []
    meta.cameras = d.cameras || []
    meta.defectTypes = d.defectTypes || []
    meta.granularities = d.granularities || []
    meta.watermark = d.watermark || {}
    meta.limits = d.limits || { maxObjects: 8, maxTypes: 8 }
    watermark.value = meta.watermark.quality || ''
    // 缺陷类型清单变了：已选的类型若不在新范围内就剔除，避免查不到数据
    const valid = new Set(meta.defectTypes.map(t => t.defectType))
    state.defectTypes = state.defectTypes.filter(t => valid.has(t))
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '加载筛选项失败')
  }
}

async function runQuery() {
  if (!state.objectIds.length) {
    series.value = []
    buckets.value = []
    table.value = { byObject: [], byBucket: [], totals: {} }
    summary.value = {}
    renderChart()
    return
  }
  if (state.metric === 'DEFECT_TYPE' && !state.defectTypes.length) {
    series.value = []
    renderChart()
    return
  }
  loading.value = true
  try {
    const res = await queryStatsCompare({
      metric: state.metric,
      dimension: state.dimension,
      objectIds: state.objectIds.join(','),
      defectTypes: state.defectTypes.join(','),
      seriesBy: state.seriesBy,
      granularity: state.granularity,
      start: state.start,
      end: state.end,
      ...scopeParams()
    })
    const d = (res.data && res.data.data) || {}
    buckets.value = d.buckets || []
    series.value = d.series || []
    table.value = d.table || { byObject: [], byBucket: [], totals: {} }
    summary.value = d.summary || {}
    dataSource.value = d.dataSource || 'PREAGG'
    watermark.value = d.watermark || watermark.value
    notes.value = d.notes || []
    caliber.value = d.caliber || ''
    await nextTick()
    renderChart()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '查询失败')
  } finally {
    loading.value = false
  }
}

// ==================== 图表 ====================

function renderChart() {
  if (!chartRef.value) return
  if (!chartInstance) {
    chartInstance = echarts.init(chartRef.value)
  }
  const isRate = state.metric === 'NG_RATE'
  const unit = isRate ? '%' : ''
  if (!series.value.length) {
    chartInstance.clear()
    return
  }
  chartInstance.setOption({
    color: series.value.map((s, i) => palette(i)),
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: state.chartType === 'bar' ? 'shadow' : 'line' },
      formatter: params => {
        if (!params.length) return ''
        let html = `<b>${params[0].axisValue}</b>`
        params.forEach(p => {
          html += `<br/>${p.marker}${p.seriesName}：${p.value == null ? '—' : p.value + unit}`
        })
        return html
      }
    },
    legend: { data: series.value.map(s => s.name), top: 0, type: 'scroll', textStyle: { color: '#4b5563' } },
    grid: { left: 60, right: 24, top: 40, bottom: 44 },
    xAxis: {
      type: 'category',
      data: buckets.value.map(b => b.label),
      axisLine: { lineStyle: { color: '#cbd5e1' } },
      axisLabel: { color: '#6b7280' }
    },
    yAxis: {
      type: 'value',
      name: isRate ? 'NG率（%）' : '数量',
      splitLine: { lineStyle: { color: '#eef1f6', type: 'dashed' } },
      axisLabel: { color: '#6b7280' }
    },
    series: series.value.map(s => ({
      name: s.name,
      type: state.chartType,
      data: s.values,
      smooth: true,
      symbol: 'circle',
      symbolSize: 6,
      connectNulls: false,
      barMaxWidth: 26,
      label: {
        show: state.showValues,
        position: 'top',
        color: '#374151',
        fontSize: 10,
        formatter: p => (p.value == null ? '' : p.value + unit)
      },
      emphasis: { focus: 'series' }
    }))
  }, true)
}

function onResize() {
  if (chartInstance) chartInstance.resize()
}

watch(() => [state.chartType, state.showValues], () => renderChart())

// ==================== 生命周期 ====================

onMounted(async () => {
  applyDefaultRange(state.granularity)
  await loadMetadata()
  // 默认勾选前 2 个对象，避免首屏空白
  state.objectIds = availableObjects.value.slice(0, 2).map(o => o.id)
  await runQuery()
  window.addEventListener('resize', onResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  if (chartInstance) {
    chartInstance.dispose()
    chartInstance = null
  }
})
</script>

<style scoped>
.stats-compare-page { padding: 16px 18px; background: #f4f6f9; min-height: 100%; }
.page-head { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 12px; }
.page-head h2 { margin: 0 0 4px; font-size: 18px; color: #003B6F; }
.page-head p { margin: 0; font-size: 12px; color: #6b7280; }
.scope-card { margin-bottom: 12px; }
.scope-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.scope-label { font-size: 13px; color: #6b7280; }
.scope-item { width: 170px; }
.scope-note { margin: 8px 0 0; font-size: 12px; color: #6b7280; }
.layout { display: flex; gap: 14px; align-items: flex-start; }
.side { width: 190px; flex: none; background: #fff; border: 1px solid #e5e9f0; border-radius: 8px; padding: 10px; }
.side-title { font-size: 12px; color: #6b7280; padding: 4px 8px 10px; font-weight: 600; }
.side-item { display: flex; align-items: center; gap: 9px; width: 100%; text-align: left; padding: 11px 10px;
  border: 1px solid transparent; background: #fff; border-radius: 6px; cursor: pointer; color: #374151;
  margin-bottom: 3px; font-size: 13px; }
.side-item:hover { background: #f8fafc; }
.side-item.active { background: #eaf2fa; border-color: #cfe0f0; color: #003B6F; font-weight: 700; }
.side-item .radio { width: 14px; height: 14px; border: 2px solid #cbd5e1; border-radius: 50%; flex: none; }
.side-item.active .radio { border-color: #003B6F; background: radial-gradient(circle, #003B6F 45%, transparent 50%); }
.side-tip { margin-top: 12px; padding: 9px; font-size: 11px; line-height: 1.7; color: #6b7280;
  background: #f8fafc; border-radius: 6px; border: 1px dashed #e5e9f0; }
.content { flex: 1; min-width: 0; }
.panel { margin-bottom: 12px; }
.panel-hd { display: flex; align-items: center; gap: 8px; font-size: 13px; }
.panel-hd .no { width: 18px; height: 18px; border-radius: 50%; background: #003B6F; color: #fff;
  font-size: 11px; display: inline-flex; align-items: center; justify-content: center; flex: none; }
.panel-hd .sub { color: #6b7280; font-size: 12px; }
.row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.field-label { font-size: 12px; color: #6b7280; }
.dim-select { width: 140px; }
.dim-note { font-size: 12px; color: #6b7280; }
.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 10px; }
.chip { display: inline-flex; align-items: center; gap: 6px; padding: 5px 10px; border: 1px solid #e5e9f0;
  border-radius: 14px; font-size: 12px; cursor: pointer; background: #fff; color: #374151; }
.chip:hover { border-color: #003B6F; }
.chip.on { background: #003B6F; border-color: #003B6F; color: #fff; }
.chip .dot { width: 8px; height: 8px; border-radius: 50%; background: #cbd5e1; display: inline-block; }
.empty-hint { margin-top: 10px; font-size: 12px; color: #9ca3af; }
.type-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.type-select { width: 320px; }
.series-hint { margin: 8px 0 0; font-size: 12px; color: #6b7280; }
.seg { display: inline-flex; border: 1px solid #e5e9f0; border-radius: 6px; overflow: hidden; }
.seg button { padding: 5px 12px; border: none; background: #fff; cursor: pointer; font-size: 12px; color: #374151; }
.seg button + button { border-left: 1px solid #e5e9f0; }
.seg button.on { background: #003B6F; color: #fff; }
.date-item { width: 140px; }
.date-sep { font-size: 12px; color: #6b7280; }
.tool-row { display: flex; align-items: center; gap: 16px; }
.sub { font-size: 12px; color: #6b7280; }
.spacer { flex: 1; }
.chart-panel :deep(.el-card__body) { padding: 10px; }
.chart-wrap { position: relative; }
.chart { width: 100%; height: 340px; }
.chart-empty { position: absolute; inset: 0; display: flex; align-items: center; justify-content: center;
  color: #9ca3af; font-size: 14px; pointer-events: none; }
.ds-tag { margin-top: 6px; font-size: 12px; color: #6b7280; }
.ds-tag.rt b { color: #F58D2E; }
.notes { margin: 8px 0 0; padding-left: 18px; font-size: 12px; color: #F58D2E; }
.cmp-table { margin-top: 10px; }
.rate { color: #003B6F; font-weight: 600; }
.top { font-size: 12px; color: #4b5563; }
.muted { color: #9ca3af; }
.tbl-note { margin: 8px 0 0; font-size: 12px; color: #6b7280; }
.summary { display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px; margin-bottom: 10px; }
.sum-card { text-align: center; }
.sum-card span { display: block; font-size: 12px; color: #6b7280; margin-bottom: 4px; }
.sum-card strong { font-size: 20px; color: #003B6F; }
.sum-card.orange strong { color: #F58D2E; }
.caliber { margin: 0; font-size: 12px; color: #6b7280; line-height: 1.7; }
</style>
