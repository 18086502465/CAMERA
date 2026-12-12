<template>
  <div v-loading="loading">
    <!-- KPI：全部按"日均 + 环比"给，不按区间总量 —— 区间长度不同时比总量会得出假信号 -->
    <div class="rc-kpi-grid">
      <div class="rc-kpi">
        <span class="k-label">检测量（日均）</span>
        <div class="k-value">{{ fmtW(d.kpi?.detectDayAvg) }}<span class="k-unit">张</span></div>
        <div class="k-foot">
          <span :class="deltaClass(d.kpi?.detectDeltaPct)">{{ fmtDelta(d.kpi?.detectDeltaPct) }}</span>
          较前一等长区间
        </div>
      </div>
      <div class="rc-kpi" :class="rateClass">
        <span class="k-label">NG率 <span class="rc-tag plain">加权</span></span>
        <div class="k-value">{{ fmtRate(d.kpi?.rate) }}<span class="k-unit">‰</span></div>
        <div class="k-foot">
          <span :class="deltaClass(d.kpi?.rateDelta, true)">{{ fmtDelta(d.kpi?.rateDelta, 2, '‰') }}</span>
          前区间 {{ fmtRate(d.kpi?.prevRate) }}‰
        </div>
      </div>
      <div class="rc-kpi">
        <span class="k-label">NG 张数</span>
        <div class="k-value">{{ fmtW(d.kpi?.ng) }}<span class="k-unit">张</span></div>
        <div class="k-foot">占检测量 {{ pct(d.kpi?.ng, d.kpi?.detect) }}</div>
      </div>
      <div class="rc-kpi">
        <span class="k-label">缺陷框数</span>
        <div class="k-value">{{ fmtW(d.kpi?.defect) }}<span class="k-unit">个</span></div>
        <div class="k-foot">
          <span :class="deltaClass(d.kpi?.defectDeltaPct)">{{ fmtDelta(d.kpi?.defectDeltaPct) }}</span>
          日均环比 · 密度 {{ d.kpi?.density ?? '—' }} 框/张
        </div>
      </div>
      <div class="rc-kpi">
        <span class="k-label">有数据天数</span>
        <div class="k-value">{{ d.kpi?.daysWithData ?? 0 }}<span class="k-unit">/ {{ dayCount }} 天</span></div>
        <div class="k-foot">前区间 {{ d.kpi?.prevDaysWithData ?? 0 }} 天</div>
      </div>
      <div class="rc-kpi" :class="healthClass">
        <span class="k-label">数据健康</span>
        <div class="k-value">{{ d.health?.pass ?? 0 }}<span class="k-unit">/ {{ d.health?.total ?? 5 }}</span></div>
        <div class="k-foot">{{ healthBrief }}</div>
      </div>
    </div>

    <!-- 趋势：堆叠柱 = 各线检测量，折线 = 全厂 NG率 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          日趋势
          <span class="sub">
            柱 = 各产线检测量叠加（合并口径）· 折线 = 全厂加权 NG率（比率不叠加）
          </span>
        </div>
        <div class="rc-tag info">{{ d.start }} → {{ d.end }}</div>
      </div>
      <div class="rc-card-body tight">
        <div ref="trendEl" class="rc-chart" style="height: 268px"></div>
      </div>
      <div class="rc-note-foot">
        <b>口径</b>：NG率 = <code>Σng ÷ Σdetect × 1000</code>，比率类指标不做叠加。
        缺数据的日子折线断开、柱子留空 —— 补 0 会被误读成「那天质量完美」。
      </div>
    </div>

    <div class="rc-grid-32" style="margin-top: 10px">
      <!-- 产线风险排名 -->
      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            产线风险排名
            <span class="sub">按 NG率降序 · 差异告警阈值按线配置</span>
          </div>
        </div>
        <div class="rc-card-body flush rc-scroll-x">
          <table class="rc-table">
            <thead>
              <tr>
                <th>产线</th>
                <th class="num">检测量</th>
                <th class="num">NG 张数</th>
                <th class="num">NG率</th>
                <th class="ctr">NG/框数差异</th>
                <th class="ctr">状态</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in d.risk || []" :key="r.lineId" :class="{ 'is-warn': r.diffAlert }">
                <td>
                  <b>{{ r.lineCode }}</b>
                  <span v-if="r.sampleInsufficient" class="rc-tag plain" style="margin-left: 6px">样本不足</span>
                </td>
                <td class="num">{{ fmtW(r.detect) }}</td>
                <td class="num">{{ fmtW(r.ng) }}</td>
                <td class="num"><b>{{ fmtRate(r.rate) }}</b> ‰</td>
                <td class="ctr">
                  <span :class="r.diffAlert ? 'rc-tag err' : 'rc-tag plain'">
                    {{ r.diffPct == null ? '—' : r.diffPct.toFixed(1) + '%' }}
                    <span style="opacity: 0.65">/ {{ (r.threshold ?? 10).toFixed(0) }}%</span>
                  </span>
                </td>
                <td class="ctr">
                  <span :class="r.sampleInsufficient ? 'rc-tag plain' : r.diffAlert ? 'rc-tag err' : 'rc-tag ok'">
                    <i class="dot"></i>{{ r.sampleInsufficient ? '样本不足' : r.diffAlert ? '差异超阈值' : '正常' }}
                  </span>
                </td>
              </tr>
              <tr v-if="!(d.risk || []).length">
                <td colspan="6" class="rc-empty">区间内无产线数据</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="rc-note-foot">
          「NG/框数差异」= <code>|NG − 框数| ÷ 两者均值</code>。一条线上两张口径长期偏离，
          通常意味着相机规则误判或上报链路丢帧。阈值<b>按产线配置</b>（本页读
          <code>dim_report_line_config</code>），不用全厂统一值 —— ZK65 九工位串联与
          ZK06 两工位单机位的正常波动带宽本就不同。
        </div>
      </div>

      <!-- 数据健康 -->
      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            数据健康
            <span class="sub">{{ d.health?.date || '—' }}</span>
          </div>
          <span :class="healthClass === 'is-danger' ? 'rc-tag err' : healthClass === 'is-warn' ? 'rc-tag warn' : 'rc-tag ok'">
            <i class="dot"></i>{{ d.health?.pass ?? 0 }} / {{ d.health?.total ?? 5 }} 通过
          </span>
        </div>
        <div class="rc-card-body tight">
          <div v-for="it in d.health?.items || []" :key="it.name" class="dq-row">
            <span :class="it.ok ? 'rc-tag ok' : 'rc-tag err'">
              <i class="dot"></i>{{ it.ok ? '通过' : '异常' }}
            </span>
            <div class="dq-main">
              <div class="dq-name">{{ it.name }}</div>
              <div class="dq-desc">{{ it.desc }}</div>
            </div>
          </div>
          <div v-if="!(d.health?.items || []).length" class="rc-empty">暂无判定</div>
        </div>
        <div class="rc-note-foot">
          五项全部是<b>可验证的等式或覆盖关系</b>，不是拍脑袋的阈值：恒等式、伪影行、
          相机覆盖率、按线差异阈值、聚合时效。
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 报表概览 Tab
 *
 * 与原型 v2 的差异：把「KPI 用区间总量」改成「日均」。
 * 原因：默认区间 90 天，而上一个等长区间可能只有 11 天有数据（系统 10-18 上线）。
 * 直接比总量会显示「暴跌 80%」，那是区间长度造成的，不是产量下降。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportOverview } from '@/api/report-center'
import {
  SERIES_COLORS, dispose, fmtDelta, fmtRate, fmtW, paint, resizeAll, trendOption
} from '../report-charts'
import { STATUS } from '@/styles/chart-palette'

const filters = inject('reportFilters')
const loading = ref(false)
const d = reactive({})

const trendEl = ref(null)

const dayCount = computed(() => {
  if (!d.start || !d.end) return 0
  return Math.round((new Date(d.end) - new Date(d.start)) / 86400000) + 1
})

const healthClass = computed(() => {
  const p = d.health?.pass ?? 0
  const t = d.health?.total ?? 5
  if (p === t) return ''
  if (p >= t - 2) return 'is-warn'
  return 'is-danger'
})

const healthBrief = computed(() => {
  const items = d.health?.items || []
  const bad = items.filter((x) => !x.ok)
  if (!bad.length) return '全部通过'
  return bad.map((x) => x.name).join(' · ') + ' 异常'
})

/** 红涨绿跌 —— 报表里「上升」不一定是好事：NG率上升是红的，检测量上升也是红的 */
const rateClass = computed(() => {
  const v = d.kpi?.rate
  if (v == null) return ''
  if (v >= 8) return 'is-danger'
  if (v >= 6) return 'is-warn'
  return ''
})

function deltaClass(v, inverse = false) {
  if (v == null) return 'flat'
  if (inverse) {
    // 比率类：上升是坏消息
    return v > 0 ? 'up' : v < 0 ? 'down' : 'flat'
  }
  return v > 0 ? 'up' : v < 0 ? 'down' : 'flat'
}

function pct(a, b) {
  if (!b) return '—'
  return ((a / b) * 100).toFixed(2) + '%'
}

function renderTrend() {
  const trend = d.trend || []
  if (!trendEl.value || !trend.length) return
  const labels = trend.map((t) => t.d.slice(5))
  // 按产线把检测量拆成并列堆叠柱
  const codes = []
  trend.forEach((t) => (t.lines || []).forEach((l) => {
    if (l.lineCode && !codes.includes(l.lineCode)) codes.push(l.lineCode)
  }))
  const bars = codes.map((code, i) => ({
    name: code,
    stack: true,
    color: SERIES_COLORS[i % SERIES_COLORS.length],
    data: trend.map((t) => {
      const hit = (t.lines || []).find((l) => l.lineCode === code)
      return hit ? hit.detect : null
    })
  }))
  const lines = [{
    name: '全厂 NG率',
    data: trend.map((t) => t.rate),
    color: STATUS.errorDeep,
    dashed: true,
    yAxisIndex: 1
  }]
  paint(trendEl.value, trendOption({
    labels, bars, lines, leftUnit: '张', rightUnit: '‰', height: 268
  }))
}

async function load() {
  if (!filters.start || !filters.end) return
  loading.value = true
  try {
    const { data: res } = await getReportOverview({
      start: filters.start,
      end: filters.end,
      lineIds: (filters.lineIds || []).join(',')
    })
    Object.keys(d).forEach((k) => delete d[k])
    Object.assign(d, res.data || {})
    await nextTick()
    renderTrend()
  } catch (e) {
    ElMessage.error('概览加载失败：' + (e?.message || '未知错误'))
  } finally {
    loading.value = false
  }
}

watch(() => [filters.start, filters.end, filters.lineIds, filters.tick], load, { deep: true })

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
.dq-row {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  padding: 6px 0;
  border-bottom: 1px dashed var(--color-bg-subtle);
}
.dq-row:last-child {
  border-bottom: none;
}
.dq-main {
  flex: 1;
  min-width: 0;
}
.dq-name {
  font-size: 12px;
  font-weight: 600;
  color: var(--color-text-regular);
}
.dq-desc {
  font-size: 11px;
  color: var(--color-text-placeholder);
  margin-top: 1px;
  line-height: 1.5;
  white-space: normal;
}
</style>
