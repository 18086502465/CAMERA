<template>
  <div class="stats-compare-page">
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>多产线 / 工位 / 相机同一时间轴横向比对，预聚合优先、越过水位自动回退明细。</p>
      </div>
      <div class="head-actions">
        <el-button type="primary" :loading="loading" @click="runQuery">刷新</el-button>
      </div>
    </div>

    <div class="layout">
      <!-- 左侧统计维度：数量/比率类可多选，缺陷类型是构成口径只能单选 -->
      <aside class="side">
        <div class="side-head">统计维度<span>可多选 · 最多 {{ maxMetrics }}</span></div>
        <button
          v-for="m in countMetrics"
          :key="m.code"
          class="side-item"
          :class="{ active: state.metrics.includes(m.code) }"
          @click="toggleMetric(m.code)"
        >
          <span class="check"></span>{{ m.label }}
          <i class="unit" v-if="m.unit">{{ m.unit }}</i>
        </button>
        <div class="side-head sub-head">构成<span>单选</span></div>
        <button
          class="side-item"
          :class="{ active: state.metrics.includes('DEFECT_TYPE') }"
          @click="selectTypeMetric"
        >
          <span class="radio"></span>缺陷类型统计
        </button>
        <div class="side-note">
          {{ state.metrics.includes('DEFECT_TYPE') ? '按缺陷类型分组，与其它维度互斥'
            : '选 2~3 个即可同图对比（如检测总数 + 缺陷数）' }}
        </div>
      </aside>

      <main class="content">
        <!-- 对比设置：对象 / 类型 / 时间 / 呈现，合成一张卡 -->
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="card-title">
              <span>对比设置</span>
              <small>维度随顶部筛选收敛，多选 = 多条系列（上限 {{ maxObjects }}）；工位 / 相机带产线前缀</small>
            </div>
          </template>

          <div class="set-row">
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
            <span class="sub">{{ dimNote }}</span>
          </div>

          <div v-if="availableObjects.length" class="chips">
            <span
              v-for="(o, i) in availableObjects"
              :key="o.id"
              class="chip"
              :class="{ on: state.objectIds.includes(o.id) }"
              :title="o.name"
              @click="toggleObject(o.id)"
            >
              <i class="dot" :style="{ background: state.objectIds.includes(o.id) ? 'var(--color-white)' : palette(i) }"></i>
              {{ o.name }}
            </span>
          </div>
          <div v-else class="empty-hint">当前范围下该维度没有可用对象，请调整顶部筛选或对比维度。</div>

          <div v-if="isTypeMetric" class="set-row type-row">
            <span class="field-label">缺陷类型</span>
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
            <el-button size="small" @click="selectTopTypes(5)">TOP5</el-button>
            <el-button size="small" @click="selectTopTypes(maxTypes)">TOP{{ maxTypes }}</el-button>
            <el-button size="small" @click="state.defectTypes = []">清空</el-button>
            <div class="seg">
              <button :class="{ on: state.seriesBy === 'TYPE' }" @click="state.seriesBy = 'TYPE'">系列=类型</button>
              <button :class="{ on: state.seriesBy === 'OBJECT' }" @click="state.seriesBy = 'OBJECT'">系列=对象</button>
            </div>
            <span class="sub">{{ seriesByHint }}</span>
          </div>

          <div class="set-row time-row">
            <span class="field-label">时间维度</span>
            <div class="seg">
              <button
                v-for="g in meta.granularities"
                :key="g.code"
                :class="{ on: state.granularity === g.code }"
                :title="granTitle(g)"
                @click="setGranularity(g.code)"
              >
                {{ g.label }}
              </button>
            </div>
            <el-date-picker v-model="state.start" type="date" value-format="YYYY-MM-DD" placeholder="起" class="date-item" :clearable="false" @change="onRangeChange" />
            <span class="date-sep">至</span>
            <el-date-picker v-model="state.end" type="date" value-format="YYYY-MM-DD" placeholder="止" class="date-item" :clearable="false" @change="onRangeChange" />
            <span class="sub">{{ granHint }}</span>
          </div>

          <div class="set-row">
            <span class="field-label">图表</span>
            <div class="seg">
              <button
                v-for="c in CHART_TYPES"
                :key="c.code"
                :class="{ on: state.chartType === c.code }"
                @click="state.chartType = c.code"
              >{{ c.label }}</button>
            </div>
            <el-switch v-model="state.showValues" active-text="显示数值" />
            <span class="divider-v"></span>
            <span class="field-label">展示</span>
            <div class="seg">
              <button
                :class="{ on: !isSide }"
                title="把选中的对象按指标叠加求和：柱高 / 面积上沿 = 合计"
                @click="state.viewMode = 'merge'"
              >合并</button>
              <button
                :class="{ on: isSide }"
                :disabled="!canSide"
                :title="canSide
                  ? '同一坐标轴并排画，各对象各一组，直接比高低差异'
                  : sideDisabledReason"
                @click="state.viewMode = 'side'"
              >单独</button>
            </div>
            <span class="sub">{{ viewModeHint }}</span>
          </div>

          <div class="set-row">
            <span class="field-label">表格</span>
            <div class="seg">
              <button :class="{ on: state.rowBy === 'OBJECT' }" @click="state.rowBy = 'OBJECT'">行=对象</button>
              <button :class="{ on: state.rowBy === 'BUCKET' }" @click="state.rowBy = 'BUCKET'">行=时间</button>
            </div>
            <span
              v-for="c in COLUMN_OPTIONS"
              :key="c.code"
              class="chip sm"
              :class="{ on: state.cols[c.code] }"
              @click="state.cols[c.code] = !state.cols[c.code]"
            >
              {{ c.label }}
            </span>
          </div>
        </el-card>

        <!-- 图表：合并=按对象叠加求和（看总量）；单独=同轴并排（比差异） -->
        <el-card shadow="never" class="panel chart-panel">
          <template #header>
            <div class="card-title">
              <span>{{ chartTitle }}</span>
              <small>{{ chartHint }}</small>
            </div>
          </template>
          <div ref="chartWrap" class="chart-wrap">
            <!-- ★ 始终只有一个 canvas：合并 / 单独都画在同一实例里，靠是否叠加区分 -->
            <div class="chart" :style="{ height: chartHeight + 'px' }"></div>
            <div v-if="!panels.length && !loading" class="chart-empty">
              {{ isTypeMetric ? '请至少选择 1 个缺陷类型' : '请至少选择 1 个统计维度与 1 个对比对象' }}
            </div>
          </div>
          <div class="ds-tag" :class="{ rt: dataSource !== 'PREAGG' }">
            数据来源：<b>{{ dataSourceLabel }}</b>
            <span v-if="watermark"> · 水位 {{ watermark }}</span>
            <span v-if="caliber" class="caliber-inline"> · {{ caliber }}</span>
          </div>
          <ul v-if="notes.length || zeroMetricHints.length" class="notes">
            <li v-for="(n, i) in notes" :key="'n' + i">{{ n }}</li>
            <li v-for="(h, i) in zeroMetricHints" :key="'z' + i">{{ h }}</li>
          </ul>
        </el-card>

        <!-- 多指标表格 + 汇总 -->
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="card-title">
              <span>多指标对比</span>
              <small>合计：数量类求和；NG率 = ΣNG ÷ Σ检测（加权）；TOP3 不合计</small>
            </div>
          </template>
          <el-table :data="tableRows" border stripe size="small" class="cmp-table" max-height="420">
            <el-table-column :label="state.rowBy === 'OBJECT' ? '对比对象' : '时间桶'" prop="name" min-width="200" fixed show-overflow-tooltip />
            <el-table-column v-if="state.cols.DETECT" label="检测总数" prop="detect" align="right" min-width="110">
              <template #default="{ row }">{{ fmtNum(row.detect) }}</template>
            </el-table-column>
            <el-table-column v-if="state.cols.OK" label="良品数" prop="ok" align="right" min-width="100">
              <template #default="{ row }">{{ fmtNum(row.ok) }}</template>
            </el-table-column>
            <el-table-column v-if="state.cols.DEFECT" label="缺陷数" prop="defect" align="right" min-width="100">
              <template #default="{ row }">{{ fmtNum(row.defect) }}</template>
            </el-table-column>
            <el-table-column v-if="state.cols.IMAGE" label="缺陷图片数" prop="image" align="right" min-width="120">
              <template #default="{ row }">{{ fmtNum(row.image) }}</template>
            </el-table-column>
            <el-table-column v-if="state.cols.NG_RATE" label="NG率" align="right" min-width="100">
              <template #default="{ row }">
                <span class="rate">{{ row.ngRate == null ? '—' : row.ngRate + '%' }}</span>
              </template>
            </el-table-column>
            <el-table-column v-if="state.cols.DEFECT_RATE" label="缺陷率" align="right" min-width="100">
              <template #default="{ row }">
                <span class="rate">{{ row.defectRate == null ? '—' : row.defectRate + '%' }}</span>
              </template>
            </el-table-column>
            <el-table-column v-if="state.cols.DENSITY" label="缺陷密度" align="right" min-width="110">
              <template #default="{ row }">{{ row.density == null ? '—' : row.density + ' 框/图' }}</template>
            </el-table-column>
            <el-table-column v-if="state.cols.TOP" label="TOP3 缺陷类型" min-width="260">
              <template #default="{ row }">
                <span v-if="row.top && row.top.length" class="top">
                  {{ row.top.map(t => `${t.type} ${fmtNum(t.count)}`).join(' / ') }}
                </span>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <template #empty>
              <span class="muted">当前筛选条件下暂无数据</span>
            </template>
          </el-table>

          <div class="kpi-grid" :class="{ multi: activeMetrics.length > 1 }">
            <el-card v-for="card in summaryCards" :key="card.key" shadow="never" class="kpi" :class="card.tone">
              <span>{{ card.label }}</span>
              <strong v-for="p in card.parts" :key="p.key" class="part">
                <i v-if="p.prefix">{{ p.prefix }}</i>{{ p.text }}
              </strong>
            </el-card>
          </div>
        </el-card>
      </main>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive, computed, watch, onMounted, onBeforeUnmount, nextTick, inject } from 'vue'
import { ElMessage } from 'element-plus'
import * as echarts from '@/utils/echarts-core'
import { getStatsCompareMetadata, queryStatsCompare } from '@/api/stats-compare'
import { BRAND, NEUTRAL, SERIES, STATUS } from '@/styles/chart-palette'
import { usePageTitle } from '@/composables/usePageTitle'
// 页面标题 = 顶部页签名称（2026-12-12 统一，避免页签与页面各叫一套）
const { title: pageTitle } = usePageTitle('数据对比')

/**
 * 系列配色与全站令牌同源（主蓝 / 琥珀 / 绿 / 紫 / 红 / 青 / 粉 / 灰），
 * 与「相机状态」页的语义色一致，不再使用页面私有的临工深蓝。
 */
const PALETTE = [BRAND.primary, STATUS.warning, STATUS.successDeep, SERIES.violetDeep, STATUS.errorDeep, STATUS.infoDeep, SERIES.pinkDeep, NEUTRAL.textMuted]

/**
 * 指标目录兜底：正常情况用后端 /metadata 下发的 metrics（单一真源），
 * 拉不到（旧后端）时才用这份，避免页面直接白掉。
 */
const FALLBACK_METRICS = [
  { code: 'DETECT', label: '检测总数', unit: '', kind: 'count' },
  { code: 'OK', label: '良品数', unit: '', kind: 'count' },
  { code: 'DEFECT', label: '缺陷数', unit: '', kind: 'count' },
  { code: 'IMAGE', label: '缺陷图片数', unit: '', kind: 'count' },
  { code: 'NG_RATE', label: 'NG率', unit: '%', kind: 'rate' },
  { code: 'DEFECT_RATE', label: '缺陷率', unit: '%', kind: 'rate' },
  { code: 'DEFECT_DENSITY', label: '缺陷密度', unit: '框/图', kind: 'rate' },
  { code: 'DEFECT_TYPE', label: '缺陷类型', unit: '', kind: 'type' }
]

/**
 * 图表形态：折线 / 面积 / 柱状 都是时间序列；环形是「按对象占比」（不随时间）。
 *
 * <p>★ 2026-12-12：「堆叠柱」不再是独立形态 —— 叠加与否由「合并 / 单独」控制，
 * 否则两个开关同时管一件事（选「堆叠柱 + 单独」到底是叠还是不叠？）必然打架。
 */
const CHART_TYPES = [
  { code: 'line', label: '折线' },
  { code: 'area', label: '面积' },
  { code: 'bar', label: '柱状' },
  { code: 'pie', label: '环形' }
]

/** 环形图能用的指标：只有数量类才有「占比」含义，比率类取占比没有意义 */
const PIE_METRICS = ['DETECT', 'OK', 'DEFECT', 'IMAGE']

const DIMENSIONS = [
  { code: 'LINE', label: '产线' },
  { code: 'STATION', label: '工位' },
  { code: 'CAMERA', label: '相机' }
]

const COLUMN_OPTIONS = [
  { code: 'DETECT', label: '检测总数' },
  { code: 'OK', label: '良品数' },
  { code: 'DEFECT', label: '缺陷数' },
  { code: 'IMAGE', label: '缺陷图片数' },
  { code: 'NG_RATE', label: 'NG率' },
  { code: 'DEFECT_RATE', label: '缺陷率' },
  { code: 'DENSITY', label: '缺陷密度' },
  { code: 'TOP', label: 'TOP3类型' }
]

/** ★ 2026-12-11：范围筛选统一复用顶栏（Layout provide），本页不再自带工厂/产线/工位下拉。 */
const filterParams = inject('filterParams', ref({ factoryId: null, lineIds: [], stationIds: [] }))

const meta = reactive({
  factories: [],
  lines: [],
  stations: [],
  cameras: [],
  defectTypes: [],
  granularities: [],
  metrics: [],
  watermark: {},
  limits: { maxObjects: 8, maxTypes: 8, maxMetrics: 3 }
})

const scope = computed(() => {
  const f = filterParams.value || {}
  return {
    factoryId: f.factoryId ?? null,
    lineIds: Array.isArray(f.lineIds) ? f.lineIds : [],
    stationIds: Array.isArray(f.stationIds) ? f.stationIds : []
  }
})

const state = reactive({
  // ★ 2026-12-11：统计维度改多选（最多 3 个），缺陷类型与其它维度互斥
  metrics: ['DETECT'],
  // ★ 默认对比维度 = 工位（切换左侧统计维度时同样回到工位）
  dimension: 'STATION',
  objectIds: [],
  defectTypes: [],
  seriesBy: 'TYPE',
  granularity: 'DAY',
  start: '',
  end: '',
  chartType: 'line',
  viewMode: 'merge',
  showValues: false,
  rowBy: 'OBJECT',
  cols: {
    DETECT: true, OK: false, DEFECT: true, IMAGE: false,
    NG_RATE: true, DEFECT_RATE: false, DENSITY: false, TOP: true
  }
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

// 图表容器统一从 .chart-wrap 里按 DOM 顺序取，不再用 v-for 的数组 ref。
// 数组 ref 在「单独 ↔ 合并 ↔ 环形」切换时会留下上一轮的旧节点，
// 下标和 panels 错位 —— 曾导致两个环的数据画反（缺陷数的环里画了检测总数）。
const chartWrap = ref(null)
let chartInstances = []

const maxObjects = computed(() => meta.limits?.maxObjects || 8)
const maxTypes = computed(() => meta.limits?.maxTypes || 8)
const maxMetrics = computed(() => meta.limits?.maxMetrics || 3)

// ==================== 名称与范围 ====================

const lineNameById = computed(() => {
  const map = {}
  meta.lines.forEach(l => { map[String(l.id)] = l.name })
  return map
})

const stationNameById = computed(() => {
  const map = {}
  meta.stations.forEach(s => { map[String(s.id)] = s.name })
  return map
})

/**
 * ★ dim_workstation / dim_camera 的 factory_id 现场为 NULL，
 *   按工厂过滤必须回落到「所属产线的工厂」，否则顶部选工厂后工位/相机会被全部过滤掉。
 */
const lineFactoryById = computed(() => {
  const map = {}
  meta.lines.forEach(l => { map[String(l.id)] = l.factoryId })
  return map
})

/** 工位显示名：产线 / 工位 —— 不同产线存在同名工位，不带产线无法区分。 */
function stationLabel(s) {
  const lineName = lineNameById.value[String(s.lineId)]
  return lineName ? `${lineName} / ${s.name}` : String(s.name)
}

/** 相机显示名：产线 / 相机名（编号）。 */
function cameraLabel(c) {
  const base = `${c.name}（${c.code}）`
  const lineName = lineNameById.value[String(c.lineId)]
  return lineName ? `${lineName} / ${base}` : base
}

const scopeText = computed(() => {
  const f = scope.value
  const factory = f.factoryId == null
    ? '全部工厂'
    : (meta.factories.find(x => String(x.id) === String(f.factoryId))?.name || '全部工厂')
  const lines = f.lineIds.length
    ? f.lineIds.map(id => lineNameById.value[String(id)] || id).join('、')
    : '全部产线'
  const stations = f.stationIds.length
    ? f.stationIds.map(id => stationNameById.value[String(id)] || id).join('、')
    : '全部工位'
  return { factory, lines, stations }
})

// ==================== 范围收敛 ====================

const scopeLines = computed(() =>
  meta.lines.filter(l => scope.value.factoryId == null || String(l.factoryId) === String(scope.value.factoryId))
)

const scopeStations = computed(() => {
  const lineIds = scope.value.lineIds.length ? scope.value.lineIds.map(String) : scopeLines.value.map(l => String(l.id))
  return meta.stations.filter(s => lineIds.includes(String(s.lineId)))
})
/** 顶部选得越细，可对比的维度越窄：选了工位就只能比相机。 */
const availableDimensions = computed(() => {
  if (scope.value.stationIds.length) return ['CAMERA']
  if (scope.value.lineIds.length) return ['STATION', 'CAMERA']
  return ['LINE', 'STATION', 'CAMERA']
})

const dimNote = computed(() => {
  if (scope.value.stationIds.length) return '顶部已选工位 → 只能对比相机'
  if (scope.value.lineIds.length) return '顶部已选产线 → 可对比工位 / 相机'
  return '顶部未限定 → 产线 / 工位 / 相机均可对比'
})

const availableObjects = computed(() => {
  const f = scope.value
  // ★ 工厂归属：自身 factoryId 为空时回落到所属产线的工厂（现场工位/相机 factory_id 为 NULL）
  const factoryOf = x => (x.factoryId == null ? lineFactoryById.value[String(x.lineId)] : x.factoryId)
  const inScope = x => f.factoryId == null || String(factoryOf(x)) === String(f.factoryId)
  if (state.dimension === 'LINE') {
    return meta.lines
      .filter(inScope)
      .filter(l => !f.lineIds.length || f.lineIds.map(String).includes(String(l.id)))
      .map(l => ({ id: l.id, name: l.name }))
  }
  if (state.dimension === 'STATION') {
    const lids = f.lineIds.length ? f.lineIds.map(String) : meta.lines.filter(inScope).map(l => String(l.id))
    return meta.stations
      .filter(inScope)
      .filter(s => lids.includes(String(s.lineId)))
      .filter(s => !f.stationIds.length || f.stationIds.map(String).includes(String(s.id)))
      .map(s => ({ id: s.id, name: stationLabel(s) }))
  }
  let pool = meta.cameras.filter(inScope)
  if (f.stationIds.length) {
    pool = pool.filter(c => f.stationIds.map(String).includes(String(c.stationId)))
  } else if (f.lineIds.length) {
    pool = pool.filter(c => f.lineIds.map(String).includes(String(c.lineId)))
  }
  return pool.map(c => ({ id: c.id, name: cameraLabel(c) }))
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

const tableRows = computed(() =>
  state.rowBy === 'OBJECT' ? table.value.byObject || [] : table.value.byBucket || []
)

// ==================== 统计维度（指标）====================

const metricCatalog = computed(() => (meta.metrics && meta.metrics.length ? meta.metrics : FALLBACK_METRICS))
const countMetrics = computed(() => metricCatalog.value.filter(m => m.kind !== 'type'))
const isTypeMetric = computed(() => state.metrics.includes('DEFECT_TYPE'))
/** 参与图表/汇总的数量与比率指标（缺陷类型单列，不混算） */
const activeMetrics = computed(() => state.metrics.filter(c => c !== 'DEFECT_TYPE'))

function metricMeta(code) {
  return metricCatalog.value.find(m => m.code === code) || { code, label: code, unit: '', kind: 'count' }
}
function metricLabel(code) {
  return metricMeta(code).label
}
function metricUnit(code) {
  return metricMeta(code).unit || ''
}

// ==================== 图表形态与面板 ====================

const objectCount = computed(() => state.objectIds.length)
const isPie = computed(() => state.chartType === 'pie')
/**
 * 「单独」的可用性：至少 2 个对象，且不是环形 / 缺陷类型构成口径。
 *
 * <p>单独 = 同轴并排（不叠加）—— 必须是两个以上对象才有「差异」可比；
 * 环形看的是占比、缺陷类型看的是构成，都没有「并排比高低」的语义。
 */
const canSide = computed(() =>
  !isTypeMetric.value && !isPie.value && objectCount.value > 1
)
const isSide = computed(() => state.viewMode === 'side' && canSide.value)
/** 环形图的环数 = 选中的「有占比含义」的数量类指标个数 */
const groupsCount = computed(() => activeMetrics.value.filter(c => PIE_METRICS.includes(c)).length)

/** 数量类可相加；比率类不能相加（0.5% + 0.3% 不等于实际），只能按加权口径看 */
function isCountMetric(code) {
  return metricMeta(code).kind !== 'rate'
}

const viewModeHint = computed(() => {
  if (isPie.value) return '环形图看占比，不区分合并/单独'
  if (isTypeMetric.value) return '缺陷类型报表不支持单独展示'
  if (objectCount.value < 2) return '选 2 个以上对象才能单独展示'
  return isSide.value
    ? '当前：同轴并排 —— 每个对象各一组，高低差即差异'
    : '当前：按对象叠加求和 —— 柱高 / 上沿即合计'
})

const chartTitle = computed(() => {
  if (isPie.value) return '对象占比'
  return isSide.value ? '趋势对比（单独 · 并排）' : '趋势对比（合并 · 叠加）'
})

const chartHint = computed(() => {
  if (isPie.value) return groupsCount.value > 1
    ? `${groupsCount.value} 个指标各一环 · 所选区间的合计占比`
    : '所选区间的合计占比，不随时间变化'
  if (isSide.value) {
    // 折线并排时两线可能贴在一起（两个对象量级接近），所以异形点 + 虚实线区分，这里说明一下
    const tie = state.chartType === 'line' || state.chartType === 'area'
      ? ' · 线型虚实/点形区分，重合也看得出是两条'
      : ''
    return `${objectCount.value} 个对象并排 · 各自独立不叠加${tie}`
  }
  if (objectCount.value > 1) {
    const counts = activeMetrics.value.filter(isCountMetric).map(metricLabel)
    const rates = activeMetrics.value.filter(c => !isCountMetric(c)).map(metricLabel)
    // 「合计」落在哪个位置随形态变化：柱看柱高、面积看面积上沿、折线看最上面那条
    const topOf = state.chartType === 'bar' ? '柱高' : (state.chartType === 'area' ? '面积上沿' : '最上一条线')
    const merged = counts.length ? `${counts.join(' + ')} 按对象叠加，${topOf} = 合计` : ''
    const keep = rates.length ? `${rates.join(' + ')} 不叠加（比率相加无意义）` : ''
    return [merged, keep].filter(Boolean).join(' · ')
  }
  if (activeMetrics.value.length > 1) {
    return `${activeMetrics.value.map(metricLabel).join(' + ')} · 数量走左轴，比率走右轴`
  }
  return '同一度量下的时间走势'
})

/** 图表面板：环形=每个数量指标一个环；其余始终一张图（合并 / 单独靠是否叠加区分） */
const panels = computed(() => {
  if (!series.value.length) return []
  if (isPie.value) {
    const codes = activeMetrics.value.filter(c => PIE_METRICS.includes(c))
    return codes.map(code => ({ id: `pie-${code}`, title: metricLabel(code), metric: code, pie: true }))
  }
  return [{ id: 'main', title: '', series: series.value }]
})

/**
 * 系列配色：同一张图内按系列顺序取色。
 *
 * <p>合并模式下对象是叠加的分量、单独模式下对象是并排的组，
 * 两种情形都要求「不同系列不同色」，所以统一按 series 下标取色。
 */
function seriesColor(s) {
  const i = series.value.findIndex(x => x.key === s.key)
  return palette(i < 0 ? 0 : i)
}

/**
 * 某指标在当前对象 / 区间内全为 0 时补一句解释。
 *
 * <p>现场产线上「检测总数很大、缺陷数恒为 0」很常见（相机只在跑心跳，没有图片上传），
 * 不给解释就会被当成图表坏了。
 */
const zeroMetricHints = computed(() => {
  if (!series.value.length) return []
  return activeMetrics.value
    .filter(code => {
      const list = series.value.filter(s => s.metric === code)
      return list.length > 0 && list.every(s => (s.values || []).every(v => !Number(v)))
    })
    .map(code => zeroMetricHintText(code))
})

/** 全 0 的解释要按指标分开写 —— 检测总数为 0 和缺陷数为 0 是两种完全不同的现场问题。 */
function zeroMetricHintText(code) {
  const label = metricLabel(code)
  if (code === 'DEFECT' || code === 'IMAGE') {
    return `「${label}」在当前对象 / 区间内为 0 —— 这些相机大概率只上报心跳、没有缺陷图，换个对象或维度再核对。`
  }
  if (code === 'OK') {
    return `「${label}」在当前对象 / 区间内为 0 —— 良品数 = 检测总数 − 缺陷数，为 0 说明当前区间没有可用检测记录。`
  }
  if (code === 'DETECT') {
    return `「${label}」在当前对象 / 区间内为 0 —— 该对象没有心跳累计计数，检查相机是否在线、选中的工位 / 相机是否正确。`
  }
  return `「${label}」在当前对象 / 区间内为 0 —— 比率类指标的分母（检测总数 / 缺陷图片数）为 0 时按「—」处理，此处恒为 0 属正常。`
}

// ==================== 汇总卡 ====================

/** 汇总卡：单指标时就是 4 个纯数值（保持旧版观感）；多指标时每张卡内按指标分行 */
const summaryCards = computed(() => {
  const codes = activeMetrics.value
  const byMetric = summary.value.byMetric || {}
  const pick = (key) => {
    if (!codes.length) return []
    return codes.map(code => {
      const bag = byMetric[code] || (codes.length === 1 ? summary.value : {})
      const v = bag[key]
      return {
        key: code,
        prefix: codes.length > 1 ? metricLabel(code) : '',
        text: fmtSummary(code, key, v)
      }
    })
  }
  return [
    { key: 'total', label: '合计', tone: '', parts: pick('total') },
    { key: 'peak', label: '峰值', tone: 'warning', parts: pick('peak') },
    { key: 'avg', label: '均值', tone: '', parts: pick('avg') },
    { key: 'mom', label: '环比', tone: '', parts: pick('mom') }
  ]
})

function fmtSummary(code, key, v) {
  if (v == null) return '—'
  if (key === 'mom') return (v > 0 ? '+' : '') + v + '%'
  const unit = metricUnit(code)
  return fmtNum(Number(v)) + unit
}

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

/**
 * 后端硬限：单次查询区间跨度不得超过 400 天（StatsCompareController.MAX_RANGE_DAYS）。
 * 前端必须自己先守住，否则用户会对着一条「参数错误」的红条发愣。
 */
const MAX_RANGE_DAYS = 400

/**
 * 各粒度的默认回看跨度（天）。
 *
 * <p>★ 两个约束同时满足才算合格：① ≤ {@link MAX_RANGE_DAYS}（后端区间硬限）；
 * ② 对齐后的桶数 ≤ 该粒度 maxBuckets（周从周一、月从月初对齐会多出 1 个桶）。
 * 2026-12-12 之前「季」的默认是 730 天 —— 桶数没超，但区间撞破 400 天，
 * 于是「所有时间维度都变灰、点了就报参数错误」。
 */
const DEFAULT_SPAN = {
  HOUR: 0,        // 今天 24 桶 / 上限 48（留一半余量，多拉一天也不会撞墙）
  SHIFT: 30,      // 61 桶 / 上限 124
  DAY: 91,        // 92 桶 / 上限 124
  WEEK: 168,      // 25 桶 / 上限 27（半年，按周看最常用）
  MONTH: 365,     // 13 桶 / 上限 24（一年）
  QUARTER: 365    // 5 桶 / 上限 12（365 天才不撞 400 天硬限）
}

const DEFAULT_SPAN_LABEL = {
  HOUR: '今天', SHIFT: '近 1 个月', DAY: '近 3 个月',
  WEEK: '近半年', MONTH: '近 1 年', QUARTER: '近 1 年'
}

/** 区间跨度（含首尾），与后端 ChronoUnit 口径一致 */
function spanDays(startStr, endStr) {
  const s = new Date(startStr + 'T00:00:00')
  const e = new Date(endStr + 'T00:00:00')
  return Math.round((e - s) / 86400000) + 1
}

/**
 * 程序内部改区间时的「静默深度」。
 *
 * <p>watch 靠它区分「用户手动改区间」和「切粒度/自愈时程序自己改区间」——
 * 后者不能再触发一次查询，否则一次点击会发两个请求（还会来回抖动）。
 */
let quietDepth = 0

function quiet(fn) {
  quietDepth++
  try {
    fn()
  } finally {
    quietDepth--
  }
}

/**
 * 某粒度在给定区间内会产生多少个时间桶。
 *
 * <p>★ 必须与后端 buildBuckets **逐条对齐**（周从周一算、月从月初算），
 * 否则前端说「能点」、后端却拒 —— 用户看到的就是那条红条报错。
 * 2026-12-12：后端旧上限（周 12 / 月 12）正是被「按自然周对齐会多出 1 个桶」
 * 顶破的：83 天区间 → 13 个周桶 → 一点「周」就报错。
 */
function bucketCount(gran, startStr, endStr) {
  if (!startStr || !endStr) return 0
  const s = new Date(startStr + 'T00:00:00')
  const e = new Date(endStr + 'T00:00:00')
  if (e < s) return 0
  const days = Math.round((e - s) / 86400000) + 1
  switch (gran) {
    case 'HOUR':
      return days * 24
    case 'SHIFT':
      return days * 2
    case 'DAY':
      return days
    case 'WEEK': {
      // 与后端一致：cursor 从 start 所在周的周一（Java 的周一 = 1）开始，每 7 天一格
      const dow = (s.getDay() + 6) % 7  // 0=周一
      const first = new Date(s)
      first.setDate(first.getDate() - dow)
      const total = Math.round((e - first) / 86400000)
      return Math.floor(total / 7) + 1
    }
    case 'MONTH':
      return (e.getFullYear() - s.getFullYear()) * 12 + (e.getMonth() - s.getMonth()) + 1
    case 'QUARTER': {
      const sq = s.getFullYear() * 4 + Math.floor(s.getMonth() / 3)
      const eq = e.getFullYear() * 4 + Math.floor(e.getMonth() / 3)
      return eq - sq + 1
    }
    default:
      return days
  }
}

/** 当前区间下，每个粒度会产生多少桶、是否装得下（供提示文案 + 自动降级用，不再用于置灰） */
const granCapacity = computed(() => {
  const map = {}
  meta.granularities.forEach(g => {
    const n = bucketCount(g.code, state.start, state.end)
    map[g.code] = { count: n, max: g.maxBuckets || 0, ok: n > 0 && n <= (g.maxBuckets || 0) }
  })
  return map
})

/** 能装下当前区间的最细粒度（按 meta 里的顺序，即由细到粗） */
const finestFitGran = computed(() => {
  const g = meta.granularities.find(x => granCapacity.value[x.code]?.ok)
  return g ? g.code : ''
})

/**
 * 切换粒度时重置区间。
 *
 * <p>★ 2026-12-12（第二版）：原来各粒度的默认跨度是手写的（周 = 83 天、月 = 335 天），
 * 而周/月要按自然周期对齐 → 83 天的周桶实际是 **13 个**，335 天的月桶也是 13 个，
 * 双双顶破当时 12 的上限：**点「周」或「月」粒度 100% 报错**。
 * 后来又踩到第二层坑：跨度本身还有后端 400 天的硬限，而「季」的默认 730 天
 * 直接把 400 天撞破 → 切到季就红条报错。
 *
 * <p>现在默认跨度都由「后端 400 天硬限」和「该粒度桶数上限」双向约束，
 * 保证切过去一定发得出去（400 天硬限 + 桶数上限双重校验）。
 */
function applyDefaultRange(gran) {
  const end = todayStr()
  // ★ 必须用 ?? 不能用 || —— 「时」的默认跨度是 0（只看今天），
  //   0 || 30 会静默变成 30 天，于是点「时」实际拿到「班」的区间。
  const span = DEFAULT_SPAN[gran] ?? 30
  quiet(() => {
    state.end = end
    state.start = shiftDate(end, -span)
  })
}

/** 点粒度按钮时，这个粒度会切到哪个区间（用于按钮 title，别让用户猜） */
function granTitle(g) {
  const span = DEFAULT_SPAN[g.code] ?? 30
  const end = todayStr()
  const start = shiftDate(end, -span)
  const n = bucketCount(g.code, start, end)
  return `切到「${g.label}」：${DEFAULT_SPAN_LABEL[g.code] || span + ' 天'}（${start} ~ ${end}，${n} 个时间桶）`
}

/**
 * 区间自愈 —— 所有非法区间都在这里收敛掉，而不是等后端回一条红条。
 *
 * <p>两条约束按顺序处理：
 * <ol>
 *   <li><b>跨度 ≤ {@link MAX_RANGE_DAYS} 天</b>（后端硬限）。超了就整段重置回当前粒度的
 *       默认区间，而不是把结束日截掉：截断会留下一个「停在半年前」的空窗口，
 *       用户以为没数据，其实是区间被悄悄改了；</li>
 *   <li><b>当前粒度装得下</b>：桶数超了就退到能装下的最细粒度（用户选的区间保留）。</li>
 * </ol>
 * 返回是否发生了调整。内部改值一律走 {@link quiet}，避免 watch 递归重查。
 */
function normalizeRange() {
  if (!state.start || !state.end) return false
  let changed = false
  // 起止颠倒（手动输入）先摆正
  if (state.end < state.start) {
    quiet(() => { state.end = state.start })
    changed = true
  }
  if (spanDays(state.start, state.end) > MAX_RANGE_DAYS) {
    const label = (meta.granularities.find(g => g.code === state.granularity) || {}).label || ''
    applyDefaultRange(state.granularity)
    changed = true
    ElMessage.warning(`查询区间不得超过 ${MAX_RANGE_DAYS} 天，已重置为「${label}」默认区间 ${state.start} ~ ${state.end}`)
  }

  // 粒度装不下 → 退到能装下的最细粒度（meta 顺序即由细到粗）
  const cap = granCapacity.value[state.granularity]
  if (cap && !cap.ok && meta.granularities.length) {
    const fit = finestFitGran.value
    if (fit) {
      const oldLabel = (meta.granularities.find(g => g.code === state.granularity) || {}).label
      const fitLabel = (meta.granularities.find(g => g.code === fit) || {}).label
      state.granularity = fit
      ElMessage.info(`区间较长：「${oldLabel}」需 ${cap.count} 个时间桶（上限 ${cap.max}），已切到「${fitLabel}」`)
      changed = true
    }
  }
  return changed
}

const granHint = computed(() => {
  const g = meta.granularities.find(x => x.code === state.granularity)
  if (!g) return ''
  const cap = granCapacity.value[state.granularity]
  if (cap && !cap.ok) {
    const fit = finestFitGran.value
    const fitLabel = (meta.granularities.find(x => x.code === fit) || {}).label
    return `当前区间需 ${cap.count} 个桶，超过上限 ${g.maxBuckets}${fit ? ` · 已自动切到「${fitLabel}」` : ''}`
  }
  const tail = g.realtimeCapable ? '' : ' · 超出水位部分无法实时补齐'
  return `${cap ? cap.count : '-'} 个时间桶 / 上限 ${g.maxBuckets}${tail}`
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

/** 对比维度回到「工位」（工位不可用时退到第一个可用维度）。 */
function applyDefaultDimension() {
  const dims = availableDimensions.value
  state.dimension = dims.includes('STATION') ? 'STATION' : dims[0]
}

/** 默认只勾选第一个对象 —— 切换报表 / 维度后不留空白图。 */
function pickFirstObject() {
  state.objectIds = availableObjects.value.slice(0, 1).map(o => o.id)
}

/**
 * ★ 勾选 / 取消一个数量或比率指标（多选）。
 *
 * <p>三条规则：
 * <ol>
 *   <li>至少留 1 个 —— 全取消会让右侧变成空图，不如直接不让取消；</li>
 *   <li>最多 {@code maxMetrics} 个 —— 再多图例与坐标轴都读不出来（后端同样硬拒绝）；</li>
 *   <li>与「缺陷类型统计」互斥 —— 那是构成口径，混进数量/比率会得到两种形状的系列。</li>
 * </ol>
 * 另外顺带把对应表格列打开（选了指标却看不到它的数，是最常见的困惑）。
 */
function toggleMetric(code) {
  if (isTypeMetric.value) {
    // 从缺陷类型切回数量口径：直接替换
    state.metrics = [code]
  } else if (state.metrics.includes(code)) {
    if (state.metrics.length === 1) {
      ElMessage.warning('至少保留 1 个统计维度')
      return
    }
    state.metrics = state.metrics.filter(c => c !== code)
  } else {
    if (state.metrics.length >= maxMetrics.value) {
      ElMessage.warning(`最多同时选 ${maxMetrics.value} 个统计维度`)
      return
    }
    state.metrics = [...state.metrics, code]
  }
  enableColumnFor(code)
  runQuery()
}

/** 切到「缺陷类型统计」（构成口径，单选） */
function selectTypeMetric() {
  if (isTypeMetric.value) return
  state.metrics = ['DEFECT_TYPE']
  if (!state.defectTypes.length && meta.defectTypes.length) {
    state.defectTypes = meta.defectTypes.slice(0, 3).map(t => t.defectType)
  }
  runQuery()
}

/** 指标 ↔ 表格列 的对应关系：选中指标时把对应列打开 */
function enableColumnFor(code) {
  const colOf = {
    DETECT: 'DETECT', OK: 'OK', DEFECT: 'DEFECT', IMAGE: 'IMAGE',
    NG_RATE: 'NG_RATE', DEFECT_RATE: 'DEFECT_RATE', DEFECT_DENSITY: 'DENSITY'
  }
  const col = colOf[code]
  if (col && col in state.cols) state.cols[col] = true
}

/**
 * 切时间维度。
 *
 * <p>★ 2026-12-12（第二版）：改前是「装不下就置灰」，结果用户一拉长区间，
 * 六个维度全变灰、一个都点不了，页面等于锁死。现在**任何粒度都可点**：
 * 点下去先把日期控件换成该粒度的默认区间（见 {@link DEFAULT_SPAN}），再查询。
 * 这样「当前区间装不下」这个状态根本不会出现，用户也就不会看到一串灰按钮。
 */
function setGranularity(code) {
  state.granularity = code
  applyDefaultRange(code)
  runQuery()
}

/**
 * 改区间后重新查询（区间自愈由下面那个 watch 统一负责）。
 */
function onRangeChange() {
  normalizeRange()
  runQuery()
}

/** 「单独」按钮不可点时的具体原因（置灰 + title 说明，避免用户反复点） */
const sideDisabledReason = computed(() => {
  if (isTypeMetric.value) return '缺陷类型统计看的是构成，不支持并排对比'
  if (isPie.value) return '环形图看的是占比，不支持并排对比'
  if (objectCount.value < 2) return '至少选 2 个对比对象才能并排对比'
  return ''
})

function onDimensionChange() {
  pickFirstObject()
  runQuery()
}

function onScopeChange() {
  // 范围变了：可选维度与可选对象都可能失效，先收敛再重新拉元数据
  const dims = availableDimensions.value
  if (!dims.includes(state.dimension)) {
    state.dimension = dims[0]
  }
  const valid = availableObjects.value.map(o => o.id)
  const kept = state.objectIds.filter(id => valid.includes(id))
  state.objectIds = kept.length ? kept : availableObjects.value.slice(0, 1).map(o => o.id)
  loadMetadata().then(() => runQuery())
}

// ==================== 数据加载 ====================

function scopeParams() {
  const f = scope.value
  const p = {}
  if (f.factoryId != null) p.factoryId = f.factoryId
  if (f.lineIds.length) p.lineIds = f.lineIds.join(',')
  if (f.stationIds.length) p.stationIds = f.stationIds.join(',')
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
    meta.metrics = d.metrics || []
    meta.limits = d.limits || { maxObjects: 8, maxTypes: 8, maxMetrics: 3 }
    watermark.value = meta.watermark.quality || ''
    // 缺陷类型清单变了：已选的类型若不在新范围内就剔除，避免查不到数据
    const valid = new Set(meta.defectTypes.map(t => t.defectType))
    state.defectTypes = state.defectTypes.filter(t => valid.has(t))
    // 指标目录变了（旧后端没有 metrics 字段）：把不在目录里的已选指标换成第一个可用
    const codes = new Set(metricCatalog.value.map(m => m.code))
    const kept = state.metrics.filter(c => codes.has(c))
    state.metrics = kept.length ? kept : [metricCatalog.value[0].code]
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
    renderCharts()
    return
  }
  if (isTypeMetric.value && !state.defectTypes.length) {
    series.value = []
    renderCharts()
    return
  }
  loading.value = true
  try {
    const res = await queryStatsCompare({
      metrics: state.metrics.join(','),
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
    renderCharts()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '查询失败')
  } finally {
    loading.value = false
  }
}

// ==================== 图表 ====================

/**
 * 渲染图表。
 *
 * <p>★ 2026-12-12：从「N 个面板 = N 个 ECharts 实例（多个 canvas）」改为
 * **始终只有一个 ECharts 实例**。分面（单独展示）用同一实例内的多 grid 排版，
 * 好处不只是少几个 div：① 各小图共用一条 axisPointer，鼠标在任一小图上移动，
 * 其它小图会同步高亮同一天 → 这才是「单独展示」真正想要的横向对照；
 * ② 各小图刻度、字号、间距完全一致，不会一高一低。
 */
function renderCharts() {
  disposeCharts()
  const el = chartWrap.value ? chartWrap.value.querySelector('.chart') : null
  if (!el) return
  const opt = buildOption()
  if (!opt) return
  const inst = echarts.init(el)
  chartInstances.push(inst)
  inst.setOption(opt, true)
}

/**
 * 按当前形态组装唯一的 option。
 *
 * <p>环形 = 多环同图；趋势 = 一张图，「合并 / 单独」不再改变画布个数，
 * 只改变系列是否 stack（合并=叠加求和，单独=并排各画各的）。
 */
function buildOption() {
  const list = panels.value
  if (!list.length) return null
  if (isPie.value) return pieOption(list)
  return trendOption(list[0])
}

/** 图表容器高度：固定 340 —— 叠加后柱顶 / 线顶还要给图例和数值标签留位置 */
const chartHeight = computed(() => 340)

function disposeCharts() {
  chartInstances.forEach(c => {
    try { c.dispose() } catch (e) { /* 已销毁的实例重复 dispose 会抛，忽略 */ }
  })
  chartInstances = []
}

function unitOf(metric) {
  return metricUnit(metric)
}

/**
 * 时间序列图（折线 / 面积 / 柱状），多指标自动双轴。
 *
 * <p>★ 2026-12-12：「合并 / 单独」就在这里落地 —— 画布永远只有一张，
 * 两者的区别是**系列要不要 stack**：
 * <ul>
 *   <li>合并：数量类按指标分组 stack，柱高 / 面积上沿 = 该时间点的合计；</li>
 *   <li>单独：全部不 stack，同一天里各对象各占一组柱 / 各画一条线，高低差即差异。</li>
 * </ul>
 * 比率类（NG 率 / 缺陷率 / 密度）合并时**不叠加** —— 0.5% + 0.3% 不是任何真实口径，
 * 合并比率的正确做法是 Σ分子 ÷ Σ分母（汇总卡已按加权算），不是图上能叠出来的。
 */
function trendOption(panel) {
  const list = panel.series || []
  const hasCount = list.some(s => s.axis !== 1)
  const hasRate = list.some(s => s.axis === 1)
  const isBar = state.chartType === 'bar'
  const isArea = state.chartType === 'area'
  /** 合并 = 叠加求和；单独 = 并排（不叠加） */
  const stacked = !isSide.value
  const showLegend = list.length > 1
  const rateUnit = unitOf((list.find(s => s.axis === 1) || {}).metric) || '%'
  // 并排时同一天要塞下「对象数 × 数量指标数」根柱，柱宽必须收窄，否则互相压住看不清
  const groups = Math.max(1, objectCount.value) * Math.max(1, list.filter(s => s.axis !== 1).length)
  const barMaxWidth = stacked ? 30 : Math.max(8, Math.min(22, Math.floor(140 / groups)))

  const yAxis = [{
    type: 'value',
    name: hasRate && hasCount ? '数量' : (hasRate ? rateUnit : '数量'),
    nameTextStyle: { color: NEUTRAL.axis, fontSize: 11 },
    splitLine: { lineStyle: { color: NEUTRAL.bgMuted, type: 'dashed' } },
    axisLabel: { color: NEUTRAL.textMuted }
  }]
  if (hasRate) {
    yAxis.push({
      type: 'value',
      name: rateUnit,
      nameTextStyle: { color: NEUTRAL.axis, fontSize: 11 },
      position: 'right',
      splitLine: { show: false },
      axisLabel: { color: NEUTRAL.textMuted }
    })
  }

  return {
    color: list.map(s => seriesColor(s)),
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: isBar ? 'shadow' : 'line' },
      formatter: params => {
        if (!params.length) return ''
        const idx = params[0].dataIndex
        let html = `<b>${params[0].axisValue}</b>`
        params.forEach(p => {
          const s = list[p.seriesIndex]
          const unit = s ? unitOf(s.metric) : ''
          html += `<br/>${p.marker}${p.seriesName}：${p.value == null ? '—' : p.value + unit}`
        })
        // 合并模式补一行「合计」：图上看到的是叠起来的高度，只列分量会与柱高对不上
        if (stacked && objectCount.value > 1) {
          activeMetrics.value.filter(isCountMetric).forEach(code => {
            const total = series.value
              .filter(s => s.metric === code)
              .reduce((sum, s) => sum + (Number((s.values || [])[idx]) || 0), 0)
            html += `<br/><span style="color:${NEUTRAL.axis}">${metricLabel(code)}合计</span>：<b>${fmtNum(total)}${metricUnit(code)}</b>`
          })
        }
        return html
      }
    },
    legend: showLegend
      ? { data: list.map(s => s.name), top: 0, type: 'scroll', textStyle: { color: NEUTRAL.textMuted } }
      : { show: false },
    grid: { left: 60, right: hasRate ? 58 : 24, top: showLegend ? 44 : 28, bottom: 44 },
    xAxis: {
      type: 'category',
      data: buckets.value.map(b => b.label),
      axisLine: { lineStyle: { color: NEUTRAL.border } },
      axisLabel: { color: NEUTRAL.textMuted, hideOverlap: true }
    },
    yAxis,
    series: list.map((s, i) => {
      const seriesType = isBar ? 'bar' : 'line'
      const countSeries = s.axis !== 1
      const insideLabel = stacked && seriesType === 'bar'
      /**
       * 单独（并排）时两条线经常会贴在一起 —— 两个工位 / 相机的量级本来就接近，
       * 只用颜色区分的话重合段会被上面那条完全盖住，看起来「还是只有一条线」。
       * 所以第 2 条起用虚线 + 异形点，即使完全重合也能看出是两条。
       */
      const dashed = !stacked && i > 0
      const opt = {
        name: s.name,
        type: seriesType,
        yAxisIndex: countSeries ? 0 : 1,
        data: s.values,
        connectNulls: false,
        symbol: !stacked && seriesType === 'line'
          ? ['circle', 'rect', 'triangle', 'diamond'][i % 4]
          : 'circle',
        symbolSize: 6,
        smooth: seriesType === 'line' && !stacked,
        barMaxWidth,
        barGap: '12%',
        itemStyle: { color: seriesColor(s) },
        label: {
          show: state.showValues,
          position: insideLabel ? 'inside' : 'top',
          color: insideLabel ? NEUTRAL.white : NEUTRAL.textStrong,
          fontSize: 10,
          formatter: p => (p.value == null ? '' : p.value + unitOf(s.metric))
        },
        emphasis: { focus: 'series' }
      }
      if (seriesType === 'line') {
        opt.lineStyle = { width: 2, type: dashed ? 'dashed' : 'solid' }
      }
      if (isArea && seriesType === 'line') {
        opt.areaStyle = { opacity: stacked ? 0.42 : 0.14 }
      }
      // ★ 只叠数量类；比率类各自成线，叠在一起会得到没有意义的百分比
      if (stacked && countSeries) opt.stack = 'sum:' + s.metric
      return opt
    })
  }
}

/**
 * 环形图：按对象看构成占比（可多指标，多环并排画在同一张图上）。
 *
 * <p>数据取自 series 本身（按指标筛出该指标的各对象系列再求和），
 * 与「趋势」用的是同一份数，切形态时不会出现「表格有值、饼图全是 0」。
 * 比率类指标没有占比含义，PIE_METRICS 里只保留数量类。
 */
function pieOption(list) {
  const nameOf = key => {
    const obj = availableObjects.value.find(o => String(o.id) === String(key))
    return obj ? obj.name : String(key || '')
  }
  // 每个面板（= 一个数量指标）算一组数据
  const groups = list.map(p => {
    const rows = series.value.filter(s => s.metric === p.metric)
    const data = rows.map(s => ({
      name: nameOf(s.objectKey),
      value: (s.values || []).reduce((sum, v) => sum + (Number(v) || 0), 0)
    }))
    const total = data.reduce((s, d) => s + (Number(d.value) || 0), 0)
    return { title: p.title, data, total }
  })
  const anyData = groups.some(g => g.total > 0)
  // 全 0 时画空环会让人以为「各占一半」，直接说明没数据
  if (!anyData) {
    return {
      title: {
        text: '所选区间无数据',
        left: 'center', top: '44%',
        textStyle: { color: NEUTRAL.axis, fontSize: 12, fontWeight: 'normal' }
      },
      series: []
    }
  }

  const n = groups.length
  // 多环时横向均分；单环居中。半径按环数收缩，保证标签不重叠
  const centerX = i => (n === 1 ? '50%' : `${((i + 0.5) / n) * 100}%`)
  const radius = n === 1 ? ['42%', '64%'] : (n === 2 ? ['34%', '54%'] : ['26%', '42%'])
  const singleObj = groups[0].data.length <= 1

  return {
    color: PALETTE,
    title: groups.length > 1
      ? groups.map((g, i) => ({
        text: g.total > 0 ? g.title : `${g.title}（无数据）`,
        left: centerX(i), top: 6,
        textAlign: 'center',
        textStyle: { color: NEUTRAL.text, fontSize: 12, fontWeight: 700 }
      }))
      : { show: false },
    tooltip: {
      trigger: 'item',
      formatter: p => {
        const g = groups[p.seriesIndex] || groups[0]
        return `${p.marker}${p.name}<br/>${p.value == null ? '—' : Number(p.value).toLocaleString()}`
          + `（${g.total > 0 ? ((p.value / g.total) * 100).toFixed(1) : '0.0'}%）`
      }
    },
    // 图例只列真实对象：占位环的「无数据」不该混进图例（会多出一个假对象）
    legend: {
      bottom: 0,
      type: 'scroll',
      textStyle: { color: NEUTRAL.textMuted, fontSize: 11 },
      data: ((groups.find(g => g.total > 0) || groups[0]).data || []).map(d => d.name)
    },
    series: groups.map((g, i) => {
      // ★ 该指标在本区间全为 0（现场很常见：相机只跑心跳、没传缺陷图）。
      //   直接拿 [0,0] 去画，ECharts 的饼图会把总值 0 当成「等分」硬画出两个扇区，
      //   看起来像真有数据（还会把上一个环的百分比标签混进来）——
      //   这里显式画一个灰色空环 + 标题「（无数据）」，语义才不骗人。
      if (g.total <= 0) {
        return {
          type: 'pie',
          radius,
          center: [centerX(i), '50%'],
          silent: true,
          itemStyle: { color: NEUTRAL.bgMuted, borderColor: NEUTRAL.white, borderWidth: 2 },
          label: { show: false },
          labelLine: { show: false },
          emphasis: { disabled: true },
          data: [{ name: '无数据', value: 1 }]
        }
      }
      return {
        type: 'pie',
        radius,
        center: [centerX(i), '50%'],
        avoidLabelOverlap: true,
        itemStyle: { borderColor: NEUTRAL.white, borderWidth: 2 },
        // 百分比自己算：按需构建的 echarts-core 里 ECharts 回传的 percent 恒为 0（实测）
        // 只有一片（单对象）时 100% 没有信息量，且会跟底部图例打架，直接不显示
        label: {
          show: !singleObj,
          color: NEUTRAL.text,
          fontSize: 11,
          formatter: q => ((q.value / g.total) * 100).toFixed(1) + '%'
        },
        data: g.data
      }
    })
  }
}

function onResize() {
  chartInstances.forEach(c => c.resize())
}

// ★ 图形形态 / 展示方式 / 指标集合 变化都会改变「面板个数」，必须等 DOM patch 完
//   再初始化 —— 否则新面板还没有 .chart 元素，取到的是上一轮的旧节点（环形图曾因此空白）
watch(
  () => [state.chartType, state.showValues, state.viewMode, state.metrics.join(',')],
  async () => {
    await nextTick()
    renderCharts()
  }
)
// ★ 顶部筛选变化 → 重新收敛范围、拉元数据并查询（与相机状态页 watch filterParams 一致）
watch(filterParams, () => onScopeChange(), { deep: true })

// ★ 单对象 / 环形 / 缺陷类型下「单独」按钮会置灰：这时若状态还停在单独，
//   要主动收回合并态，否则用户看到「合并」高亮、内部状态却仍是并排
watch(canSide, ok => { if (!ok && state.viewMode === 'side') state.viewMode = 'merge' })

// ★ 区间一变长就可能既撞后端 400 天硬限、又装不下当前粒度（200 天 + 日粒度 = 201 桶 > 124）。
//   这里兜住**所有**改区间的路径（日期面板、快捷键、代码重置），先自愈再查，
//   而不是发一个必然 400 的请求，让用户对着红条自己猜。
//   quiet 深度：切粒度时 applyDefaultRange 自己改的区间不算「用户手动改」，不重复查。
watch([() => state.start, () => state.end], () => {
  if (quietDepth > 0) return
  normalizeRange()
  runQuery()
})

// ==================== 生命周期 ====================

onMounted(async () => {
  applyDefaultRange(state.granularity)
  await loadMetadata()
  applyDefaultDimension()
  pickFirstObject()
  await runQuery()
  window.addEventListener('resize', onResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  disposeCharts()
  chartInstances = []
})
</script>

<style scoped>
/* 与其余 Tab 页同款外壳：16px 纵向间距 / 22px 标题 / 14px 圆角卡片 / 12-14px 辅助文字 */
.stats-compare-page { display: flex; flex-direction: column; gap: 16px; }
.page-head { display: flex; justify-content: space-between; gap: 16px; align-items: flex-start; }
.page-head h2 { margin: 0 0 4px; font-size: 20px; font-weight: 700; line-height: 1.3; color: var(--color-text); }
.page-head p { margin: 0; color: var(--color-text-secondary); font-size: 12px; }
.head-actions { display: flex; align-items: center; gap: 10px; }

.layout { display: flex; gap: 16px; align-items: flex-start; }
.side { width: 186px; flex: none; background: var(--color-bg-card); border: 1px solid var(--color-border);
  border-radius: 14px; padding: 12px 10px; }
.side-title { font-size: 12px; color: var(--color-text-secondary); padding: 2px 8px 10px; font-weight: 700; }
.side-head { display: flex; align-items: baseline; justify-content: space-between; gap: 6px;
  font-size: 12px; color: var(--color-text-secondary); font-weight: 700; padding: 2px 8px 8px; }
.side-head span { font-weight: 400; font-size: 11px; color: var(--color-text-placeholder); }
.side-head.sub-head { padding-top: 10px; margin-top: 6px; border-top: 1px dashed var(--color-divider); }
.side-note { font-size: 11px; color: var(--color-text-placeholder); padding: 8px 8px 2px; line-height: 1.5; }
.side-item { display: flex; align-items: center; gap: 9px; width: 100%; text-align: left; padding: 8px 10px;
  border: 1px solid transparent; background: transparent; border-radius: 10px; cursor: pointer;
  color: var(--color-text-regular); margin-bottom: 3px; font-size: 13px; }
.side-item:hover { background: var(--color-bg-page); }
.side-item.active { background: var(--color-primary-bg); border-color: var(--color-primary-lighter); color: var(--color-primary-active); font-weight: 700; }
.side-item .radio { width: 14px; height: 14px; border: 2px solid var(--color-border-light); border-radius: 50%; flex: none; }
.side-item.active .radio { border-color: var(--color-primary); background: radial-gradient(circle, var(--color-primary) 45%, transparent 50%); }
/* 多选项：方形勾选框，与上方单选的圆点区分开 */
.side-item .check { width: 14px; height: 14px; border: 2px solid var(--color-border-light); border-radius: 4px; flex: none; position: relative; }
.side-item.active .check { border-color: var(--color-primary); background: var(--color-primary); }
.side-item.active .check::after { content: ''; position: absolute; left: 3px; top: 0; width: 4px; height: 8px;
  border: solid var(--color-white); border-width: 0 2px 2px 0; transform: rotate(42deg); }
.side-item .unit { margin-left: auto; font-style: normal; font-size: 11px; color: var(--color-text-placeholder); font-weight: 400; }

.content { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 16px; }
.panel { border-radius: 14px; border: 1px solid var(--color-border); }
.card-title { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
.card-title span { font-size: 14px; font-weight: 700; color: var(--color-text); }
.card-title small { color: var(--color-text-placeholder); font-size: 12px; font-weight: 400; }

.set-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.set-row + .set-row, .chips + .set-row { margin-top: 12px; padding-top: 12px; border-top: 1px dashed var(--color-divider); }
.field-label { font-size: 12px; color: var(--color-text-secondary); font-weight: 600; }
.dim-select { width: 132px; }
.date-item { width: 138px; }
.date-sep { font-size: 12px; color: var(--color-text-secondary); }
.sub { font-size: 12px; color: var(--color-text-secondary); }
.divider-v { width: 1px; height: 18px; background: var(--color-border); margin: 0 2px; }

.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 12px; }
.chip { display: inline-flex; align-items: center; gap: 6px; padding: 5px 10px; border: 1px solid var(--color-border);
  border-radius: 999px; font-size: 12px; cursor: pointer; background: var(--color-bg-card); color: var(--color-text-regular); }
.chip:hover { border-color: var(--color-primary); }
.chip.on { background: var(--color-primary); border-color: var(--color-primary); color: var(--color-white); }
.chip .dot { width: 8px; height: 8px; border-radius: 50%; background: var(--color-border-light); display: inline-block; }
.chip.sm { padding: 3px 9px; }
.empty-hint { margin-top: 12px; font-size: 12px; color: var(--color-text-placeholder); }

.type-select { width: 300px; }
.seg { display: inline-flex; border: 1px solid var(--color-border); border-radius: 8px; overflow: hidden; }
.seg button { padding: 5px 12px; border: none; background: var(--color-bg-card); cursor: pointer; font-size: 12px; color: var(--color-text-regular); }
.seg button + button { border-left: 1px solid var(--color-border); }
.seg button.on { background: var(--color-primary); color: var(--color-white); }
/* ★ 不可用的粒度 / 展示方式必须看得出「点不了」：置灰 + 禁用光标 + 不再高亮 */
.seg button:disabled { color: var(--color-text-placeholder); background: var(--color-bg-page); cursor: not-allowed; }
.seg button:disabled.on { background: var(--color-text-placeholder); color: var(--color-white); opacity: .55; }

.chart-panel :deep(.el-card__body) { padding: 12px; }
.chart-wrap { position: relative; }
/* 始终一张 canvas；高度由 chartHeight 控制（合并/单独都是同一张图） */
.chart { width: 100%; height: 340px; }
.chart-empty { position: absolute; inset: 0; display: flex; align-items: center; justify-content: center;
  color: var(--color-text-placeholder); font-size: 14px; pointer-events: none; }
.ds-tag { margin-top: 6px; font-size: 12px; color: var(--color-text-secondary); }
.ds-tag b { color: var(--color-primary-active); }
.ds-tag.rt b { color: var(--color-warning-dark); }
.caliber-inline { color: var(--color-text-placeholder); }
.notes { margin: 6px 0 0; padding-left: 18px; font-size: 12px; color: var(--color-warning-dark); }

.cmp-table { margin-bottom: 12px; }
.rate { color: var(--color-primary-active); font-weight: 600; }
.top { font-size: 12px; color: var(--color-text-regular); }
.muted { color: var(--color-text-placeholder); font-size: 12px; }

.kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.kpi { border: 1px solid var(--color-border); border-radius: 14px; }
.kpi :deep(.el-card__body) { padding: 12px 14px; }
.kpi span { display: block; color: var(--color-text-secondary); font-size: 12px; margin-bottom: 6px; }
.kpi strong { display: block; color: var(--color-text); font-size: 24px; font-weight: 700; line-height: 1; }
.kpi.warning strong { color: var(--color-warning-dark); }
/* 多指标：一张卡里按指标分行，字号相应收小，避免撑破卡片 */
.kpi strong.part { line-height: 1.45; }
.kpi strong.part + strong.part { margin-top: 2px; }
.kpi strong.part i { font-style: normal; font-weight: 400; font-size: 11px; color: var(--color-text-placeholder); margin-right: 6px; }
.kpi-grid.multi .kpi strong { font-size: 15px; }

@media (max-width: 1280px) { .kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 1024px) { .layout { flex-direction: column; } .side { width: 100%; } }
</style>
