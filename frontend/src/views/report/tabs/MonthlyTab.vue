<template>
  <div v-loading="loading">
    <div class="rc-card">
      <div class="rc-card-head">
        <div class="rc-card-title">
          生产月报
          <span class="sub">月级趋势 + 产线×月质量矩阵 · 覆盖率不足会显式标注</span>
        </div>
        <div class="head-right">
          <el-date-picker
            v-model="monthPick"
            type="month"
            size="small"
            value-format="YYYY-MM"
            :clearable="false"
            style="width: 116px"
            @change="load"
          />
          <el-select v-model="monthsBack" size="small" style="width: 96px" @change="load">
            <el-option :value="3" label="近 3 月" />
            <el-option :value="6" label="近 6 月" />
            <el-option :value="12" label="近 12 月" />
          </el-select>
        </div>
      </div>
    </div>

    <div class="rc-kpi-grid" style="margin-top: 10px">
      <div class="rc-kpi">
        <span class="k-label">本月检测量</span>
        <div class="k-value">{{ fmtW(cur.detect) }}<span class="k-unit">张</span></div>
        <div class="k-foot">日均 {{ fmtW(dayAvg) }} 张 · {{ cur.coveredDays ?? 0 }} 天</div>
      </div>
      <div class="rc-kpi" :class="rateLevel">
        <span class="k-label">本月 NG率</span>
        <div class="k-value">{{ fmtRate(cur.rate) }}<span class="k-unit">‰</span></div>
        <div class="k-foot">Σng ÷ Σdetect（加权）</div>
      </div>
      <div class="rc-kpi">
        <span class="k-label">缺陷框数</span>
        <div class="k-value">{{ fmtW(cur.defect) }}<span class="k-unit">个</span></div>
        <div class="k-foot">密度 {{ cur.density ?? '—' }} 框/张</div>
      </div>
      <div class="rc-kpi" :class="coverageLevel">
        <span class="k-label">数据覆盖</span>
        <div class="k-value">{{ cur.coveredDays ?? 0 }}<span class="k-unit">/ {{ cur.expectedDays ?? 0 }} 天</span></div>
        <div class="k-foot">{{ coverageText }}</div>
      </div>
    </div>

    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          月度趋势
          <span class="sub">柱 = 检测量 · 折线 = 加权 NG率</span>
        </div>
        <div class="rc-tag info">{{ d.from }} → {{ d.month }}</div>
      </div>
      <div class="rc-card-body tight">
        <div ref="trendEl" class="rc-chart" style="height: 258px"></div>
      </div>
      <div class="rc-note-foot">
        当月未过完，柱子天然偏短 —— 比月度请看日均或只看整月。
      </div>
    </div>

    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          质量矩阵
          <span class="sub">行 = 产线 · 列 = 月份 · 单元格 = NG率(‰)</span>
        </div>
        <div class="legend">
          <span>低</span>
          <i v-for="(c, i) in legendColors" :key="i" :style="{ background: c }"></i>
          <span>高</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table matrix">
          <thead>
            <tr>
              <th style="min-width: 96px">产线</th>
              <th v-for="t in d.trend || []" :key="t.m" class="ctr">{{ t.m.slice(2) }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in d.matrix || []" :key="row.lineId">
              <td>
                <b>{{ row.lineCode }}</b>
                <span v-if="!row.reportEnabled" class="rc-tag plain" style="margin-left: 5px">{{ disabledReason(row) }}</span>
              </td>
              <td v-for="(c, i) in row.cells || []" :key="i" class="ctr">
                <span
                  class="mx-cell"
                  :style="cellStyle(c.rate)"
                  :title="c.rate == null ? '无数据' : `${row.lineCode} ${c.m}：${c.rate}‰（检测 ${fmtW(c.detect)} 张）`"
                >
                  {{ c.rate == null ? '—' : c.rate.toFixed(1) }}
                </span>
              </td>
            </tr>
            <tr v-if="!(d.matrix || []).length">
              <td :colspan="(d.trend || []).length + 1" class="rc-empty">无数据</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 生产月报 Tab
 *
 * 关键判断：月报的「覆盖率」必须区分两种情况，否则页面会每天骗人一次：
 *   · 当月（未过完）：coveredDays < expectedDays 是正常的，文案说「截至 N 日」；
 *   · 历史月：coveredDays < expectedDays 才是真的缺数据，要标黄甚至标红。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportMonthly } from '@/api/report-center'
import { dispose, fmtRate, fmtW, paint, resizeAll, trendOption } from '../report-charts'
import { BRAND, NEUTRAL, STATUS } from '@/styles/chart-palette'

const filters = inject('reportFilters')
const options = inject('reportOptions')

const loading = ref(false)
const d = reactive({})

/**
 * 不可报表的原因要写对：三种原因对应三拨完全不同的排查动作
 * （查配置 / 查相机安装 / 查上报链路），笼统写「无 REAL」会指错方向。
 */
function disabledReason(r) {
  if (!r.cfgEnabled) return '已关闭'
  if (!r.realCameras) return '无 REAL 相机'
  if (!r.dataDays) return '无上报数据'
  return '不可报表'
}
const cur = computed(() => d.current || {})
const monthPick = ref('')
const monthsBack = ref(6)
const trendEl = ref(null)

const dayAvg = computed(() => {
  const days = cur.value.coveredDays || 0
  return days > 0 ? Math.round((cur.value.detect || 0) / days) : 0
})

const rateLevel = computed(() => {
  const v = cur.value.rate
  if (v == null) return ''
  if (v >= 8) return 'is-danger'
  if (v >= 6) return 'is-warn'
  return ''
})

/** 当月未过完 → 覆盖率低是正常的，不能报警 */
const isCurrentMonth = computed(() => {
  const latest = options.latestDate || ''
  return !!d.month && latest.slice(0, 7) === d.month
})

const coverageRatio = computed(() => {
  const e = cur.value.expectedDays || 0
  const c = cur.value.coveredDays || 0
  return e > 0 ? c / e : 0
})

const coverageLevel = computed(() => {
  if (isCurrentMonth.value) return ''
  if (coverageRatio.value >= 0.95) return ''
  if (coverageRatio.value >= 0.6) return 'is-warn'
  return 'is-danger'
})

const coverageText = computed(() => {
  const c = cur.value.coveredDays || 0
  const e = cur.value.expectedDays || 0
  if (isCurrentMonth.value) return `本月截至 ${c} 日（未过完）`
  const miss = Math.max(0, e - c)
  return miss === 0 ? '整月完整' : `缺 ${miss} 天数据，月合计偏低`
})

/** 色阶（仅用于表格单元格，与图表无关） */
const legendColors = [
  BRAND.primaryUltralight, BRAND.primaryPale, BRAND.primaryLight,
  BRAND.primarySoft, BRAND.primary, BRAND.primaryDeep
]

const rateRange = computed(() => {
  const vals = []
  ;(d.matrix || []).forEach((r) => (r.cells || []).forEach((c) => {
    if (c.rate != null) vals.push(c.rate)
  }))
  if (!vals.length) return { min: 0, max: 1 }
  return { min: Math.min(...vals), max: Math.max(...vals) }
})

function cellStyle(rate) {
  if (rate == null) {
    return { background: 'transparent', color: NEUTRAL.axis }
  }
  const { min, max } = rateRange.value
  const t = max > min ? (rate - min) / (max - min) : 0.5
  const idx = Math.min(5, Math.round(t * 5))
  return {
    background: legendColors[idx],
    color: idx >= 3 ? NEUTRAL.white : NEUTRAL.textStrong
  }
}

function renderTrend() {
  const trend = d.trend || []
  if (!trendEl.value || !trend.length) return
  paint(trendEl.value, trendOption({
    labels: trend.map((t) => t.m.slice(2)),
    bars: [{ name: '检测量', data: trend.map((t) => t.detect), color: BRAND.primaryLight }],
    lines: [{ name: 'NG率', data: trend.map((t) => t.rate), color: STATUS.errorDeep, yAxisIndex: 1, dashed: true }],
    leftUnit: '张',
    rightUnit: '‰',
    height: 258
  }))
}

async function load() {
  if (!monthPick.value) return
  loading.value = true
  try {
    const { data: res } = await getReportMonthly({
      month: monthPick.value,
      monthsBack: monthsBack.value,
      lineIds: (filters.lineIds || []).join(',')
    })
    Object.keys(d).forEach((k) => delete d[k])
    Object.assign(d, res.data || {})
    await nextTick()
    renderTrend()
  } catch (e) {
    ElMessage.error('月报加载失败：' + (e?.message || '未知错误'))
  } finally {
    loading.value = false
  }
}

// 用 join 而不是数组引用：容器改产线时可能原地改数组（多选控件的行为不稳定），
// 只比较引用会漏掉「内容变了但引用没变」的情况
watch(() => [filters.lineIds.join(','), filters.tick].join('|'), () => {
  if (monthPick.value) load()
})

onMounted(() => {
  const end = filters.end || options.latestDate
  monthPick.value = end ? end.slice(0, 7) : ''
  load()
  window.addEventListener('resize', resizeAll)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', resizeAll)
  dispose(trendEl.value)
})
</script>

<style scoped>
.head-right {
  display: flex;
  align-items: center;
  gap: 8px;
}
.matrix td {
  padding: 4px 6px;
}
.mx-cell {
  display: inline-block;
  min-width: 46px;
  padding: 3px 6px;
  border-radius: 5px;
  font-size: 11.5px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.legend {
  display: flex;
  align-items: center;
  gap: 2px;
  font-size: 10.5px;
  color: var(--color-text-placeholder);
}
.legend i {
  width: 12px;
  height: 10px;
  border-radius: 2px;
  display: inline-block;
}
.legend span {
  margin: 0 3px;
}
</style>
