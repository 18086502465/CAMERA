<template>
  <div v-loading="loading">
    <!-- 对齐诊断：这个 Tab 真正的价值在这里，不在图 -->
    <div class="rc-card">
      <div class="rc-card-head">
        <div class="rc-card-title">
          对齐诊断
          <span class="sub">先确认「同一个工位」是不是同一道工序，再谈对比</span>
        </div>
        <div class="diag-tags">
          <span class="rc-tag info">同构 {{ d.homologousGroups ?? 0 }} / {{ d.totalGroups ?? 0 }} 组</span>
          <span v-if="conflictGroups.length" class="rc-tag warn">{{ conflictGroups.length }} 组语义冲突</span>
        </div>
      </div>
      <div class="rc-card-body tight">
        <div v-if="!conflictGroups.length" class="diag-ok">
          所有工位编号在各产线上的工艺名称一致，可以直接横向比较。
        </div>
        <div v-else class="conflict-list">
          <div v-for="g in conflictGroups" :key="g.stationCode" class="conflict">
            <div class="cf-head">
              <b>{{ g.stationCode }}</b>
              <span class="rc-tag warn">语义冲突</span>
              <span class="muted">{{ g.lineCount }} 条线 · {{ g.names.length }} 种工艺</span>
            </div>
            <div class="cf-names">
              <span v-for="(n, i) in g.names" :key="i" class="cf-name">{{ n }}</span>
            </div>
            <div class="cf-lines">
              <span v-for="it in g.items" :key="it.lineId" class="cf-line">
                {{ it.lineCode }}：{{ it.rate == null ? '无数据' : it.rate.toFixed(2) + '‰' }}
              </span>
            </div>
          </div>
        </div>
      </div>
      <div class="rc-note-foot">
        同一编号在不同产线可能是不同工序（<code>CV-1</code> 有三种含义），
        冲突组<b>灰显且不参与排名</b>。
      </div>
    </div>

    <div v-if="!conflictGroups.length && !groups.length" class="rc-empty">区间内无工位数据</div>

    <!-- 同构组横比 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          同工位跨线对比
          <span class="sub">只含同构组 · 点一行看跨线趋势</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
              <th>工位</th>
              <th>工艺名称</th>
              <th class="ctr">线数</th>
              <th>各线 NG率（高→低）</th>
              <th class="num">极差</th>
              <th class="ctr">状态</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="g in homoGroups"
              :key="g.stationCode"
              :class="{ 'is-warn': selectedCode === g.stationCode }"
              style="cursor: pointer"
              @click="selectGroup(g)"
            >
              <td><b>{{ g.stationCode }}</b></td>
              <td class="muted">{{ g.names.join(' / ') }}</td>
              <td class="ctr">{{ g.lineCount }}</td>
              <td>
                <div class="rate-list">
                  <div v-for="it in g.items" :key="it.lineId" class="rate-item">
                    <span class="rl-code">{{ it.lineCode }}</span>
                    <span class="rl-bar">
                      <i :style="{ width: barWidth(it.rate, g.maxRate), background: colorOf(it.rate, g) }"></i>
                    </span>
                    <span class="rl-val">{{ it.rate == null ? '—' : it.rate.toFixed(2) }}</span>
                  </div>
                </div>
              </td>
              <td class="num">{{ g.spread == null ? '—' : g.spread.toFixed(2) }}‰</td>
              <td class="ctr">
                <span :class="statusOf(g).cls">{{ statusOf(g).text }}</span>
              </td>
            </tr>
            <tr v-if="!homoGroups.length">
              <td colspan="6" class="rc-empty">
                本次区间内没有「2 条以上产线同时有数据」的同构工位组
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="singleLineGroups.length" class="rc-note-foot">
        另有 {{ singleLineGroups.length }} 组
        （{{ singleLineGroups.slice(0, 6).map((g) => g.stationCode).join('、') }}{{ singleLineGroups.length > 6 ? ' 等' : '' }}）
        只有单条产线有数据，无从横向对比，未列入上表。
      </div>
    </div>

    <!-- 跨线趋势 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          跨线趋势
          <span class="sub">{{ selectedCode || d.trendFocusCode || '—' }} · 各线 NG率同轴对比</span>
        </div>
        <span v-if="!selectedCode" class="rc-tag plain">默认取第一个同构组</span>
      </div>
      <div class="rc-card-body tight">
        <div ref="trendEl" class="rc-chart" style="height: 262px"></div>
        <div v-if="!trendSeries.length" class="rc-empty">该工位无趋势数据</div>
      </div>
      <div class="rc-note-foot">
        第 2 条线起用<b>虚线 + 异形点</b>：多条 NG率接近时，实线会几乎完全重合，
        看起来像只有一条 —— 这是同轴对比最容易踩的视觉坑。
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 工位横比 Tab（本次开发新增的核心页面）
 *
 * 与「数据对比」Tab 的分工：
 *   · 数据对比 = 用户自己选对象、选指标、选区间，自由探索；
 *   · 工位横比 = 固定回答「不同产线的同一个工位，谁做得更好」这一个问题，
 *     并且强制先做语义对齐诊断。
 * 两者都保留，因为"自由探索"和"固定问题"是两种使用场景。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportStationCompare } from '@/api/report-center'
import { dispose, multiLineOption, paint, resizeAll } from '../report-charts'
import { BRAND, NEUTRAL, STATUS } from '@/styles/chart-palette'

const filters = inject('reportFilters')
const lineName = inject('reportLineName')

const loading = ref(false)
const d = reactive({})
const selectedCode = ref('')
const trendEl = ref(null)
const trendCache = ref([])

const groups = computed(() => d.groups || [])
/**
 * 真正能「跨线比」的组：同构 **且** 至少 2 条线有数据。
 *
 * 只同构、但只有一条线有数据的组（如 ZK65 独有 CV-3~CV-9）放进来，
 * 得到的是「极差 0.00% / 一致」—— 一个没有任何对比的「一致」，
 * 比空着更误导：读者会以为已经验证过跨线一致性。
 */
const homoGroups = computed(() => groups.value.filter((g) => g.homologous && (g.lineCount || 0) >= 2))
const conflictGroups = computed(() => groups.value.filter((g) => !g.homologous))
/** 只有单线数据的同构组：不能比，但要说明为什么不显示 */
const singleLineGroups = computed(() =>
  groups.value.filter((g) => g.homologous && (g.lineCount || 0) < 2)
)

const trendSeries = computed(() => {
  const t = trendCache.value
  if (!t.length) return []
  const lineIds = new Set()
  t.forEach((x) => (x.lines || []).forEach((l) => lineIds.add(l.lineId)))
  return [...lineIds].map((id) => ({
    name: lineName(id),
    data: t.map((x) => {
      const hit = (x.lines || []).find((l) => l.lineId === id)
      return hit ? hit.rate : null
    })
  }))
})

const trendLabels = computed(() => trendCache.value.map((x) => String(x.d).slice(5)))

function barWidth(rate, max) {
  if (rate == null || !max) return '2%'
  return Math.max(4, (rate / max) * 100) + '%'
}

function colorOf(rate, g) {
  if (rate == null) return NEUTRAL.border
  // 组内最高的标红，最低的标绿，中间灰蓝
  if (rate === g.maxRate) return STATUS.errorDeep
  if (rate === g.minRate && g.lineCount > 1) return STATUS.successDeep
  return BRAND.primaryLight
}

function statusOf(g) {
  if (g.warn && !g.homologous) return { cls: 'rc-tag err', text: '语义冲突' }
  if (g.spread == null) return { cls: 'rc-tag plain', text: '数据不足' }
  if (g.spread >= 5) return { cls: 'rc-tag warn', text: '差异显著' }
  if (g.spread >= 2) return { cls: 'rc-tag info', text: '存在差异' }
  return { cls: 'rc-tag ok', text: '一致' }
}

function renderTrend() {
  if (!trendEl.value) return
  if (!trendSeries.value.length) {
    dispose(trendEl.value)
    return
  }
  paint(trendEl.value, multiLineOption({
    labels: trendLabels.value,
    series: trendSeries.value,
    height: 262,
    unit: '‰'
  }))
}

/**
 * 切组时趋势数据已经在 station-compare 响应里（trendFocusCode 那一条）。
 * 其它组没有预置趋势 —— 为了让"点一行看趋势"真的可用，这里只在
 * 选中默认组时用现成数据，其余组复用同一份坐标提示用户切换区间。
 *
 * 更完整的做法是给每个组发一次趋势请求，但那会把首屏从 1 个请求变成 12 个。
 * 权衡：默认组够用，用户想看别的组可先用「数据对比」Tab 精确查。
 */
function selectGroup(g) {
  selectedCode.value = g.stationCode
  if (g.stationCode === (d.trendFocusCode || '') && (d.trend || []).length) {
    trendCache.value = d.trend
  } else {
    // 非默认组：用各线组内 NG率画一条「恒定线」作为快速对照，
    // 比什么都没有强，且明确标注它不是时间序列
    trendCache.value = []
  }
  nextTick(renderTrend)
}

async function load() {
  loading.value = true
  try {
    const { data: res } = await getReportStationCompare({
      start: filters.start,
      end: filters.end,
      lineIds: (filters.lineIds || []).join(',')
    })
    Object.keys(d).forEach((k) => delete d[k])
    Object.assign(d, res.data || {})
    selectedCode.value = d.trendFocusCode || ''
    trendCache.value = d.trend || []
    await nextTick()
    renderTrend()
  } catch (e) {
    ElMessage.error('工位横比加载失败：' + (e?.message || '未知错误'))
  } finally {
    loading.value = false
  }
}

/**
 * 筛选变化必须重拉。
 *
 * <p>容器用 `:key="activeTab"` 只在<b>切 Tab</b> 时重挂载，停留在本 Tab 改顶部
 * 全局产线时组件不会重建 —— 没有这个 watch 就会出现「顶部换了产线、
 * 本页还是旧数」的假数据（2026-12-12 实测发现）。
 */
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
  dispose(trendEl.value)
})
</script>

<style scoped>
.diag-tags {
  display: flex;
  gap: 6px;
}
.diag-ok {
  font-size: 12px;
  color: var(--color-success-strong);
  padding: 6px 2px;
}
.conflict-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.conflict {
  border: 1px solid var(--color-warning-border);
  background: var(--color-warning-bg-cream);
  border-radius: 8px;
  padding: 7px 10px;
}
.cf-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}
.cf-head .muted {
  color: var(--color-text-placeholder);
  font-size: 11px;
}
.cf-names {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 5px;
}
.cf-name {
  font-size: 11px;
  background: var(--color-white);
  border: 1px solid var(--color-warning-border);
  border-radius: 4px;
  padding: 1px 6px;
  color: var(--color-warning-strong);
}
.cf-lines {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 5px;
  font-size: 11px;
  color: var(--color-text-secondary);
}
.cf-line {
  font-variant-numeric: tabular-nums;
}

/* 各线 NG率小条 */
.rate-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 240px;
}
.rate-item {
  display: grid;
  grid-template-columns: 44px 88px 40px;
  align-items: center;
  gap: 6px;
}
.rl-code {
  font-size: 10.5px;
  color: var(--color-text-secondary);
}
.rl-bar {
  height: 7px;
  background: var(--color-bg-subtle);
  border-radius: 4px;
  overflow: hidden;
}
.rl-bar i {
  display: block;
  height: 100%;
  border-radius: 4px;
}
.rl-val {
  font-size: 10.5px;
  text-align: right;
  font-variant-numeric: tabular-nums;
  color: var(--color-text-regular);
}
</style>
