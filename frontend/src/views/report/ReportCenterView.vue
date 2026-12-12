<template>
  <div class="report-center">
    <!-- 页面头：标题 + 全局筛选。全局筛选只有一份，各 Tab 不再各放一套 ——
         这是原型评审的第一个结论（四个页面四套筛选器是"对不上"的直接原因）。 -->
    <div class="page-head">
      <div class="head-main">
        <h2>{{ pageTitle }}</h2>
        <p>
          计数口径 · REAL 相机 · {{ caliberVersion }} 版口径
          <span v-if="options.latestDate" class="watermark">
            数据水位 <b>{{ options.latestDate }}</b>
          </span>
        </p>
      </div>
      <div class="head-actions">
        <el-date-picker
          v-model="dateRange"
          type="daterange"
          size="small"
          value-format="YYYY-MM-DD"
          range-separator="→"
          start-placeholder="开始"
          end-placeholder="结束"
          :clearable="false"
          :disabled-date="disabledDate"
          class="range-picker"
          @change="onRangeChange"
        />
        <el-select
          v-model="filters.lineIds"
          size="small"
          multiple
          collapse-tags
          collapse-tags-tooltip
          placeholder="全部产线"
          class="line-select"
          @change="bump"
        >
          <el-option
            v-for="l in options.lines"
            :key="l.line_id"
            :label="`${l.line_code}${l.report_enabled ? '' : '（无 REAL 数据）'}`"
            :value="l.line_id"
            :disabled="!l.report_enabled"
          />
        </el-select>
        <el-button size="small" :loading="loadingOptions" @click="reload">刷新</el-button>
      </div>
    </div>

    <!-- Tab 条 -->
    <div class="tab-bar">
      <button
        v-for="t in TABS"
        :key="t.key"
        class="tab"
        :class="{ active: activeTab === t.key }"
        @click="activeTab = t.key"
      >
        <span class="tab-name">{{ t.name }}</span>
        <span class="tab-desc">{{ t.desc }}</span>
      </button>
    </div>

    <!-- 内容：v-if + key 保证切 Tab 重新挂载（每个 Tab 自己拉数，互不等待） -->
    <div class="tab-body" v-loading="loadingOptions && !options.lines.length">
      <component :is="currentComponent" v-if="currentComponent" :key="activeTab" />
    </div>
  </div>
</template>

<script setup>
/**
 * 报表中心容器（2026-12-12 新增）
 *
 * 设计取舍：
 *   ① **只有一套全局筛选**（日期区间 + 产线多选），各 Tab 不再各放一套。
 *      旧的四页各有一套筛选器，同一个"NG率"在不同页面上算的是不同区间，
 *      这是"数据对不上"投诉的最大来源。
 *   ② **Tab 用 v-if + key 重新挂载**，不用 keep-alive：报表数据以"点开那一刻"
 *      为准，缓存住反而让人看到过期的数。
 *   ③ **组件异步加载**：8 个 Tab 一次性打包会让首屏 chunk 大出 300KB 以上，
 *      而这 8 个页面里用户一次只看一个。
 */
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, provide, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportOptions } from '@/api/report-center'
import { usePageTitle } from '@/composables/usePageTitle'

// 页面标题 = 顶部页签名称（沿用全站约定，管理员改库后标题同步变）
const { title: pageTitle } = usePageTitle('报表中心')

/**
 * Tab 定义与组件映射分开：
 *   · TABS 只放纯数据（名称/描述），用于渲染 Tab 条；
 *   · COMPONENTS 在 setup 期一次性建好异步组件定义。
 *
 * 不把 defineAsyncComponent 写进 computed —— computed 里创建组件会触发
 * vue/no-side-effects-in-computed-properties，而且每次重算都会生成新定义，
 * 让 Vue 误以为组件类型变了从而整棵子树重建（点个刷新就白屏一下）。
 * defineAsyncComponent 本身不加载 chunk，真正加载发生在首次渲染，所以
 * 一次性建 8 个定义不会拖慢首屏。
 */
const TABS = [
  { key: 'overview', name: '报表概览', desc: '经营全貌' },
  { key: 'daily', name: '生产日报', desc: '按日明细' },
  { key: 'monthly', name: '生产月报', desc: '月度趋势' },
  { key: 'line', name: '产线分析', desc: '单线下钻' },
  { key: 'station', name: '工位横比', desc: '跨线对齐' },
  { key: 'compare', name: '数据对比', desc: '多维比对' },
  { key: 'defect', name: '缺陷分析', desc: '类型构成' },
  { key: 'gov', name: '口径与入库', desc: '技术说明' }
]

const COMPONENTS = {
  overview: defineAsyncComponent(() => import('./tabs/OverviewTab.vue')),
  daily: defineAsyncComponent(() => import('./tabs/DailyTab.vue')),
  monthly: defineAsyncComponent(() => import('./tabs/MonthlyTab.vue')),
  line: defineAsyncComponent(() => import('./tabs/LineTab.vue')),
  station: defineAsyncComponent(() => import('./tabs/StationTab.vue')),
  compare: defineAsyncComponent(() => import('./tabs/CompareTab.vue')),
  defect: defineAsyncComponent(() => import('./tabs/DefectTab.vue')),
  gov: defineAsyncComponent(() => import('./tabs/GovTab.vue'))
}

const activeTab = ref('overview')
const loadingOptions = ref(false)
const options = reactive({
  lines: [],
  stations: [],
  latestDate: '',
  earliestDate: '',
  today: '',
  caliberVersion: 2,
  maxRangeDays: 400,
  health: null,
  caliber: null
})

/** 全局筛选。tick 用来"强制刷新"——区间和产线都没变时点刷新也要重拉 */
const filters = reactive({
  start: '',
  end: '',
  lineIds: [],
  tick: 0
})

const dateRange = ref([])

const currentComponent = computed(() => COMPONENTS[activeTab.value] || null)

/** 供各 Tab 注入：filters 只读使用，改动请走容器 */
provide('reportFilters', filters)
provide('reportOptions', options)
/** 产线 ID → 展示名 */
provide('reportLineName', (id) => {
  const l = options.lines.find((x) => Number(x.line_id) === Number(id))
  return l ? l.line_code : '线#' + id
})

function bump() {
  filters.tick += 1
}

function onRangeChange(v) {
  if (Array.isArray(v) && v.length === 2) {
    filters.start = v[0]
    filters.end = v[1]
    bump()
  }
}

/** 不允许选到未来：未来没有数据，选了只会得到一个空白页 */
function disabledDate(d) {
  if (!options.latestDate) return false
  return d.getTime() > new Date(options.latestDate + 'T23:59:59').getTime()
}

async function loadOptions() {
  loadingOptions.value = true
  try {
    const { data } = await getReportOptions()
    const d = data.data || {}
    options.lines = d.lines || []
    options.stations = d.stations || []
    options.latestDate = d.latestDate || ''
    options.earliestDate = d.earliestDate || ''
    options.today = d.today || ''
    options.caliberVersion = d.caliberVersion || 2
    options.maxRangeDays = d.maxRangeDays || 400
    options.health = d.health || null
    options.caliber = d.caliber || null

    if (!filters.end) {
      // 默认区间以**数据水位**为终点，不是今天 —— 聚合跑到 T-1 时，
      // 以今天为终点会让趋势图右端永远空一截，看起来像坏了。
      // 起点同样不能无条件 back-90：agg 表只有 30 余天历史时，
      // 「有效天数 21/90 + 左边三分之二空白」会被当成数据丢失。
      const end = options.latestDate || options.today
      if (end) {
        const e = new Date(end + 'T00:00:00')
        let s = new Date(e.getTime() - 89 * 86400000)
        if (options.earliestDate) {
          const earliest = new Date(options.earliestDate + 'T00:00:00')
          if (s.getTime() < earliest.getTime()) s = earliest
        }
        filters.end = end
        filters.start = fmtDate(s)
        dateRange.value = [filters.start, filters.end]
      }
    }
  } catch (e) {
    ElMessage.error('报表元数据加载失败：' + (e?.message || '未知错误'))
  } finally {
    loadingOptions.value = false
  }
}

function fmtDate(d) {
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

function reload() {
  loadOptions()
  bump()
}

onMounted(loadOptions)
onBeforeUnmount(() => {
  // 图表实例由各 Tab 自己 dispose，这里没有需要清理的全局资源
})
</script>

<style scoped>
.report-center {
  padding: 0 0 12px;
}

.page-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 12px;
  padding: 4px 2px 10px;
  flex-wrap: wrap;
}
.page-head h2 {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
  color: var(--color-text);
  letter-spacing: 0.2px;
}
.page-head p {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--color-text-secondary);
}
.watermark {
  margin-left: 10px;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--color-primary-bg);
  color: var(--color-primary);
  font-size: 11.5px;
}
.watermark b {
  font-weight: 700;
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.range-picker {
  width: 232px;
}
.line-select {
  width: 168px;
}

/* Tab 条：白底 + 下边框，与现网顶栏同一视觉语言 */
.tab-bar {
  display: flex;
  gap: 2px;
  background: var(--color-bg-card);
  border: 1px solid var(--color-border);
  border-radius: 12px 12px 0 0;
  padding: 6px 8px 0;
  overflow-x: auto;
  scrollbar-width: thin;
}
.tab {
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
  gap: 1px;
  align-items: flex-start;
  border: none;
  background: transparent;
  padding: 7px 13px 9px;
  border-radius: 8px 8px 0 0;
  cursor: pointer;
  position: relative;
  transition: background 0.15s;
}
.tab:hover {
  background: var(--color-bg-subtle);
}
.tab-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--color-text-regular);
  white-space: nowrap;
}
.tab-desc {
  font-size: 10.5px;
  color: var(--color-text-placeholder);
  white-space: nowrap;
}
.tab.active {
  background: var(--color-primary-bg);
}
.tab.active .tab-name {
  color: var(--color-primary);
  font-weight: 700;
}
.tab.active .tab-desc {
  color: var(--color-primary);
  opacity: 0.7;
}
.tab.active::after {
  content: '';
  position: absolute;
  left: 10px;
  right: 10px;
  bottom: 0;
  height: 2px;
  border-radius: 2px;
  background: var(--color-primary);
}

.tab-body {
  background: var(--color-bg-page);
  border: 1px solid var(--color-border);
  border-top: none;
  border-radius: 0 0 12px 12px;
  padding: 12px;
  min-height: 420px;
}

@media (max-width: 900px) {
  .head-actions {
    width: 100%;
  }
  .range-picker,
  .line-select {
    width: 100%;
  }
}
</style>

<!--
  公共卡片样式（非 scoped，全局生效但全部带 .rc- 前缀）。

  为什么不做成 scoped 或独立 css 文件：
    · 8 个子组件都要用同一套卡片/表格/KPI 样式，各自复制一遍 scoped 会让
      改一个圆角要改 8 处（这正是旧四页「同一个卡片三种圆角」的由来）；
    · 放进独立 .css 文件需要在 main.js 引入 → 不进报表中心也会加载；
    · 挂在本组件的非 scoped style 块里，随路由 chunk 加载，只在进入报表中心时生效。
  前缀 .rc- 足够特殊，不会与外层 Element Plus 或现有页面冲突。
-->
<style>
.rc-card {
  background: var(--color-bg-card);
  border: 1px solid var(--color-border);
  border-radius: 12px;
  overflow: hidden;
}
.rc-card + .rc-card {
  margin-top: 10px;
}
.rc-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 9px 14px;
  border-bottom: 1px solid var(--color-bg-subtle);
  flex-wrap: wrap;
}
.rc-card-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--color-text);
  display: flex;
  align-items: center;
  gap: 8px;
}
.rc-card-title .sub {
  font-size: 11.5px;
  font-weight: 400;
  color: var(--color-text-placeholder);
}
.rc-card-body {
  padding: 12px 14px;
}
.rc-card-body.tight {
  padding: 8px 12px;
}
.rc-card-body.flush {
  padding: 0;
}

/* KPI 网格 */
.rc-kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(148px, 1fr));
  gap: 10px;
}
.rc-kpi {
  background: var(--color-bg-card);
  border: 1px solid var(--color-border);
  border-radius: 12px;
  padding: 10px 12px;
  position: relative;
  overflow: hidden;
}
.rc-kpi .k-label {
  font-size: 11.5px;
  color: var(--color-text-secondary);
  display: flex;
  align-items: center;
  gap: 5px;
}
.rc-kpi .k-value {
  font-size: 22px;
  font-weight: 700;
  color: var(--color-text);
  line-height: 1.25;
  margin-top: 2px;
  font-variant-numeric: tabular-nums;
}
.rc-kpi .k-unit {
  font-size: 12px;
  font-weight: 600;
  color: var(--color-text-secondary);
  margin-left: 3px;
}
.rc-kpi .k-foot {
  font-size: 11px;
  color: var(--color-text-placeholder);
  margin-top: 3px;
  line-height: 1.5;
}
.rc-kpi .k-foot .up {
  color: var(--color-error);
  font-weight: 600;
}
.rc-kpi .k-foot .down {
  color: var(--color-success);
  font-weight: 600;
}
.rc-kpi .k-foot .flat {
  color: var(--color-text-secondary);
  font-weight: 600;
}
.rc-kpi.is-warn {
  background: #fffdf5;
  border-color: #fde68a;
}
.rc-kpi.is-warn .k-value {
  color: var(--color-warning-dark);
}
.rc-kpi.is-danger {
  background: #fffafa;
  border-color: #fecaca;
}
.rc-kpi.is-danger .k-value {
  color: var(--color-error);
}

/* 紧凑表格 */
.rc-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.rc-table thead th {
  text-align: left;
  font-weight: 600;
  color: var(--color-text-secondary);
  background: var(--color-bg-subtle);
  padding: 6px 10px;
  white-space: nowrap;
  font-size: 11.5px;
  position: sticky;
  top: 0;
  z-index: 1;
}
.rc-table tbody td {
  padding: 5px 10px;
  border-top: 1px solid var(--color-bg-subtle);
  color: var(--color-text-regular);
  white-space: nowrap;
}
.rc-table tbody tr:hover {
  background: #fafcff;
}
.rc-table tbody tr.is-total {
  background: var(--color-bg-subtle);
  font-weight: 700;
}
.rc-table tbody tr.is-warn {
  background: #fffdf5;
}
.rc-table .num {
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.rc-table .ctr {
  text-align: center;
}
.rc-table .muted {
  color: var(--color-text-placeholder);
}

/* 标签 */
.rc-tag {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  height: 19px;
  padding: 0 7px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}
.rc-tag .dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}
.rc-tag.ok {
  background: var(--color-success-bg);
  color: #15803d;
}
.rc-tag.warn {
  background: var(--color-warning-bg);
  color: var(--color-warning-dark);
}
.rc-tag.err {
  background: var(--color-error-bg);
  color: #b91c1c;
}
.rc-tag.info {
  background: var(--color-primary-bg);
  color: var(--color-primary);
}
.rc-tag.plain {
  background: var(--color-bg-subtle);
  color: var(--color-text-secondary);
}

/* 说明条 */
.rc-note {
  font-size: 11.5px;
  color: var(--color-text-secondary);
  line-height: 1.65;
}
.rc-note b {
  color: var(--color-text-regular);
}
.rc-note code {
  background: var(--color-bg-subtle);
  padding: 1px 4px;
  border-radius: 3px;
  font-size: 11px;
  font-family: "SF Mono", Consolas, monospace;
  color: #0f172a;
}
.rc-note-foot {
  padding: 8px 14px;
  border-top: 1px solid var(--color-bg-subtle);
  background: #fcfdff;
  font-size: 11.5px;
  color: var(--color-text-secondary);
  line-height: 1.7;
}

/* 图表容器：固定最小高度，避免加载瞬间塌陷引起布局抖动 */
.rc-chart {
  width: 100%;
}
.rc-empty {
  padding: 26px 12px;
  text-align: center;
  font-size: 12px;
  color: var(--color-text-placeholder);
}

/* 两列布局 */
.rc-grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
.rc-grid-32 {
  display: grid;
  grid-template-columns: 1.55fr 1fr;
  gap: 10px;
}
@media (max-width: 1080px) {
  .rc-grid-2,
  .rc-grid-32 {
    grid-template-columns: 1fr;
  }
}

.rc-scroll-y {
  overflow-y: auto;
  scrollbar-width: thin;
}
.rc-scroll-x {
  overflow-x: auto;
  scrollbar-width: thin;
}
</style>
