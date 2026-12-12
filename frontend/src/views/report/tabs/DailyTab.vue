<template>
  <div v-loading="loading">
    <!-- 日期与锁版状态 -->
    <div class="rc-card">
      <div class="rc-card-head">
        <div class="rc-card-title">
          生产日报
          <span class="sub">点开即看当日真实数据 · 历史日自动落库并锁版</span>
        </div>
        <div class="head-right">
          <el-date-picker
            v-model="curDate"
            type="date"
            size="small"
            value-format="YYYY-MM-DD"
            :clearable="false"
            :disabled-date="disabledDate"
            style="width: 136px"
            @change="loadDaily"
          />
          <span :class="statusTag.cls"><i class="dot"></i>{{ statusTag.text }}</span>
        </div>
      </div>
    </div>

    <div class="rc-grid-32" style="margin-top: 10px">
      <!-- 月历 -->
      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            {{ calTitle }}
            <span class="sub">格子颜色越深 NG率越高 · 点击切换日期</span>
          </div>
          <div class="cal-nav">
            <el-button size="small" text @click="shiftMonth(-1)">‹ 上月</el-button>
            <el-button size="small" text @click="gotoMonth('')">本月</el-button>
            <el-button size="small" text @click="shiftMonth(1)">下月 ›</el-button>
          </div>
        </div>
        <div class="rc-card-body tight">
          <div class="cal-head">
            <span v-for="w in WEEK" :key="w">{{ w }}</span>
          </div>
          <div class="cal-grid">
            <div
              v-for="(cell, i) in calCells"
              :key="i"
              class="cal-cell"
              :class="{
                blank: !cell,
                active: cell && cell.date === curDate,
                future: cell && cell.state === 'FUTURE',
                nodata: cell && cell.state === 'NO_DATA'
              }"
              :style="cell ? cellStyle(cell) : null"
              @click="cell && cell.state === 'OK' && (curDate = cell.date, loadDaily())"
            >
              <template v-if="cell">
                <span class="cd">{{ cell.day }}</span>
                <span v-if="cell.rate != null" class="cr">{{ cell.rate.toFixed(1) }}‰</span>
                <span v-else-if="cell.state === 'FUTURE'" class="cr">—</span>
                <span v-else class="cr">无数据</span>
              </template>
            </div>
          </div>
        </div>
        <div class="rc-note-foot">
          色阶只从<b>真实有数据的日期</b>取值，缺数据日保持浅灰。未来日期不可点 ——
          点开只会看到空白，让人误以为系统坏了。
        </div>
      </div>

      <!-- 当日合计 -->
      <div class="rc-card">
        <div class="rc-card-head">
          <div class="rc-card-title">
            当日合计
            <span class="sub">{{ d.date }}</span>
          </div>
        </div>
        <div class="rc-card-body tight">
          <div class="mini-grid">
            <div class="mini">
              <span class="ml">检测量</span>
              <b>{{ fmtW(d.totals?.detect) }}</b><i>张</i>
            </div>
            <div class="mini">
              <span class="ml">NG 张数</span>
              <b>{{ fmtW(d.totals?.ng) }}</b><i>张</i>
            </div>
            <div class="mini">
              <span class="ml">NG率</span>
              <b>{{ fmtRate(d.totals?.rate) }}</b><i>‰</i>
            </div>
            <div class="mini">
              <span class="ml">缺陷框数</span>
              <b>{{ fmtW(d.totals?.defect) }}</b><i>个</i>
            </div>
            <div class="mini">
              <span class="ml">缺陷密度</span>
              <b>{{ d.totals?.density ?? '—' }}</b><i>框/张</i>
            </div>
            <div class="mini">
              <span class="ml">缺陷图片</span>
              <b>{{ fmtW(d.totals?.image) }}</b><i>张</i>
            </div>
          </div>

          <div class="defect-top">
            <div class="dt-head">缺陷类型 TOP（上报原值，不做归并）</div>
            <div v-for="t in (d.defectTop || []).slice(0, 6)" :key="t.type" class="dt-row">
              <span class="dt-name" :title="t.type">{{ t.type }}</span>
              <span class="dt-bar"><i :style="{ width: barPct(t) }"></i></span>
              <span class="dt-val">{{ fmtW(t.v) }}</span>
            </div>
            <div v-if="!(d.defectTop || []).length" class="rc-empty" style="padding: 10px">当日无缺陷记录</div>
          </div>
        </div>
      </div>
    </div>

    <!-- 产线明细 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          产线明细
          <span class="sub">差异告警阈值按线配置（读到该线生效值）</span>
        </div>
        <span v-if="d.savedRows" class="rc-tag info">已自动保存 {{ d.savedRows }} 行</span>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
              <th>产线</th>
              <th class="num">检测量</th>
              <th class="num">良品</th>
              <th class="num">NG 张数</th>
              <th class="num">NG率</th>
              <th class="num">缺陷框数</th>
              <th class="num">缺陷图</th>
              <th class="num">密度</th>
              <th class="ctr">NG/框差异</th>
              <th class="ctr">相机</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in d.lines || []" :key="r.lineId" :class="{ 'is-warn': r.diffAlert }">
              <td><b>{{ r.lineCode }}</b> <span class="muted">{{ r.lineName }}</span></td>
              <td class="num">{{ fmtW(r.detect) }}</td>
              <td class="num">{{ fmtW(r.ok) }}</td>
              <td class="num">{{ fmtW(r.ng) }}</td>
              <td class="num"><b>{{ fmtRate(r.rate) }}</b></td>
              <td class="num">{{ fmtW(r.defect) }}</td>
              <td class="num">{{ fmtW(r.image) }}</td>
              <td class="num">{{ r.density ?? '—' }}</td>
              <td class="ctr">
                <span :class="r.diffAlert ? 'rc-tag err' : 'rc-tag plain'">
                  {{ r.diffPct == null ? '—' : r.diffPct.toFixed(1) + '%' }}
                  <span style="opacity: 0.65">/ {{ (r.threshold ?? 10).toFixed(0) }}%</span>
                </span>
              </td>
              <td class="ctr">{{ r.camActive }} / {{ r.camTotal }}</td>
            </tr>
            <tr class="is-total">
              <td>合计</td>
              <td class="num">{{ fmtW(d.totals?.detect) }}</td>
              <td class="num">{{ fmtW(d.totals?.ok) }}</td>
              <td class="num">{{ fmtW(d.totals?.ng) }}</td>
              <td class="num">{{ fmtRate(d.totals?.rate) }}‰</td>
              <td class="num">{{ fmtW(d.totals?.defect) }}</td>
              <td class="num">{{ fmtW(d.totals?.image) }}</td>
              <td class="num">{{ d.totals?.density ?? '—' }}</td>
              <td class="ctr">—</td>
              <td class="ctr">—</td>
            </tr>
            <tr v-if="!(d.lines || []).length">
              <td colspan="10" class="rc-empty">该日无生产数据</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="rc-note-foot">
        「相机」列 = 当日有数据的 REAL 相机 / 该线 REAL 相机总数。为 0 说明相机装了但没上报，
        这时候表里的 0 不是「质量好」，是「没数据」。
      </div>
    </div>

    <!-- 工位明细 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          工位明细
          <span class="sub">{{ (d.stations || []).length }} 个工位有数据</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x" style="max-height: 320px; overflow-y: auto">
        <table class="rc-table">
          <thead>
            <tr>
              <th>产线</th>
              <th>工位</th>
              <th>工艺名称</th>
              <th class="num">检测量</th>
              <th class="num">NG 张数</th>
              <th class="num">NG率</th>
              <th class="num">缺陷框数</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="s in d.stations || []" :key="s.lineId + '-' + s.workstationId">
              <td>{{ s.lineCode }}</td>
              <td><b>{{ s.stationCode }}</b></td>
              <td class="muted">{{ s.stationName }}</td>
              <td class="num">{{ fmtW(s.detect) }}</td>
              <td class="num">{{ fmtW(s.ng) }}</td>
              <td class="num"><b>{{ fmtRate(s.rate) }}</b></td>
              <td class="num">{{ fmtW(s.defect) }}</td>
            </tr>
            <tr v-if="!(d.stations || []).length">
              <td colspan="7" class="rc-empty">该日无工位数据</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 生产日报 Tab
 *
 * 三档数据状态在页面右上角显式呈现，这是本次决策「自动保存」的可视化落点：
 *   · 已锁（历史日）    —— 读快照，不可变；
 *   · 实时（当日/未锁） —— 每次请求重算，并自动落草稿；
 *   · 无数据            —— 日期超出水位。
 * 用户不需要知道"锁版"是什么，只需要知道"这个数会不会再变"。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportCalendar, getReportDaily } from '@/api/report-center'
import { fmtRate, fmtW } from '../report-charts'
import { NEUTRAL } from '@/styles/chart-palette'

const WEEK = ['一', '二', '三', '四', '五', '六', '日']
const filters = inject('reportFilters')
const options = inject('reportOptions')

const loading = ref(false)
const d = reactive({})
const cal = reactive({ days: [] })
const curDate = ref('')
const curMonth = ref('')

const calTitle = computed(() => {
  if (!curMonth.value) return ''
  const [y, m] = curMonth.value.split('-')
  return `${y} 年 ${Number(m)} 月`
})

const statusTag = computed(() => {
  if (d.dataSource === 'SNAPSHOT') return { cls: 'rc-tag ok', text: '已锁快照' }
  if (d.dataSource === 'REALTIME') return { cls: 'rc-tag warn', text: '实时（自动保存中）' }
  if (d.dataSource === 'EMPTY') return { cls: 'rc-tag plain', text: '无数据' }
  return { cls: 'rc-tag plain', text: '—' }
})

/** 月历格子：补齐月初空位，周一为首日 */
const calCells = computed(() => {
  const days = cal.days || []
  if (!days.length) return []
  const first = days[0]
  // weekday: 1=周一 ... 7=周日
  const pad = (first.weekday || 1) - 1
  const out = new Array(pad).fill(null)
  days.forEach((x) => out.push(x))
  return out
})

/** 色阶只从真实值取极值，避免 0 值把色阶压平 */
const rateRange = computed(() => {
  const vals = (cal.days || []).map((x) => x.rate).filter((v) => v != null)
  if (!vals.length) return { min: 0, max: 1 }
  return { min: Math.min(...vals), max: Math.max(...vals) }
})

function cellStyle(cell) {
  if (cell.rate == null) return null
  const { min, max } = rateRange.value
  const t = max > min ? (cell.rate - min) / (max - min) : 0.4
  // 浅暖白 → 深红：NG率越高越深，与"红色=要多看一眼"的直觉一致
  const hue = 28 - 28 * t
  const sat = 68 + 22 * t
  const light = 96 - 47 * t
  return {
    background: `hsl(${hue}, ${sat}%, ${light}%)`,
    color: t > 0.52 ? NEUTRAL.white : NEUTRAL.textStrong,
    borderColor: 'transparent'
  }
}

function barPct(t) {
  const max = Math.max(1, ...(d.defectTop || []).map((x) => x.v))
  return Math.max(3, (t.v / max) * 100) + '%'
}

function disabledDate(dt) {
  if (!options.latestDate) return false
  return dt.getTime() > new Date(options.latestDate + 'T23:59:59').getTime()
}

async function loadDaily() {
  if (!curDate.value) return
  loading.value = true
  try {
    const { data: res } = await getReportDaily({
      date: curDate.value,
      lineIds: (filters.lineIds || []).join(',')
    })
    Object.keys(d).forEach((k) => delete d[k])
    Object.assign(d, res.data || {})
    await nextTick()
  } catch (e) {
    ElMessage.error('日报加载失败：' + (e?.message || '未知错误'))
  } finally {
    loading.value = false
  }
}

async function loadCalendar() {
  if (!curMonth.value) return
  try {
    const { data: res } = await getReportCalendar({
      month: curMonth.value,
      lineIds: (filters.lineIds || []).join(',')
    })
    Object.assign(cal, res.data || {})
  } catch (e) {
    // 月历失败不阻断日报本体
    console.warn('[report] 月历加载失败', e?.message)
  }
}

function shiftMonth(n) {
  const [y, m] = curMonth.value.split('-').map(Number)
  const dt = new Date(y, m - 1 + n, 1)
  curMonth.value = `${dt.getFullYear()}-${String(dt.getMonth() + 1).padStart(2, '0')}`
  loadCalendar()
}

function gotoMonth() {
  const base = curDate.value || filters.end
  curMonth.value = base.slice(0, 7)
  loadCalendar()
}

function resetToFilterEnd() {
  const end = filters.end || options.latestDate
  if (!end) return
  curDate.value = end
  curMonth.value = end.slice(0, 7)
  loadDaily()
  loadCalendar()
}

watch(() => [filters.start, filters.end, filters.lineIds, filters.tick], resetToFilterEnd, { deep: true })
watch(curDate, (v) => {
  if (v && v.slice(0, 7) !== curMonth.value) {
    curMonth.value = v.slice(0, 7)
    loadCalendar()
  }
})

onMounted(resetToFilterEnd)
</script>

<style scoped>
.head-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

/* 月历 */
.cal-head {
  display: grid;
  grid-template-columns: repeat(7, 1fr);
  gap: 4px;
  margin-bottom: 4px;
}
.cal-head span {
  text-align: center;
  font-size: 10.5px;
  color: var(--color-text-placeholder);
}
.cal-grid {
  display: grid;
  grid-template-columns: repeat(7, 1fr);
  gap: 4px;
}
.cal-cell {
  aspect-ratio: 1.32;
  border: 1px solid var(--color-border);
  border-radius: 6px;
  padding: 3px 5px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  background: var(--color-bg-card);
  transition: transform 0.1s, box-shadow 0.1s;
  overflow: hidden;
}
.cal-cell:hover {
  transform: translateY(-1px);
  box-shadow: 0 2px 6px rgba(15, 23, 42, 0.08);
}
.cal-cell.blank {
  border: none;
  background: transparent;
  cursor: default;
  box-shadow: none;
}
.cal-cell.blank:hover {
  transform: none;
  box-shadow: none;
}
.cal-cell.future,
.cal-cell.nodata {
  background: var(--color-bg-subtle);
  color: var(--color-text-placeholder);
  cursor: default;
}
.cal-cell.future:hover,
.cal-cell.nodata:hover {
  transform: none;
  box-shadow: none;
}
.cal-cell.active {
  outline: 2px solid var(--color-primary);
  outline-offset: -1px;
}
.cd {
  font-size: 11px;
  font-weight: 700;
  line-height: 1;
}
.cr {
  font-size: 9.5px;
  opacity: 0.9;
  line-height: 1.1;
  white-space: nowrap;
}
.cal-nav {
  display: flex;
  gap: 2px;
}

/* 当日合计小格 */
.mini-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
}
.mini {
  background: var(--color-bg-subtle);
  border-radius: 8px;
  padding: 7px 9px;
}
.mini .ml {
  display: block;
  font-size: 10.5px;
  color: var(--color-text-secondary);
}
.mini b {
  font-size: 16px;
  font-weight: 700;
  color: var(--color-text);
  font-variant-numeric: tabular-nums;
}
.mini i {
  font-size: 10.5px;
  font-style: normal;
  color: var(--color-text-placeholder);
  margin-left: 2px;
}

/* 缺陷 TOP */
.defect-top {
  margin-top: 12px;
}
.dt-head {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--color-text-regular);
  margin-bottom: 6px;
}
.dt-row {
  display: grid;
  grid-template-columns: 1fr 62px 44px;
  align-items: center;
  gap: 7px;
  padding: 2px 0;
}
.dt-name {
  font-size: 11px;
  color: var(--color-text-regular);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.dt-bar {
  height: 6px;
  background: var(--color-bg-subtle);
  border-radius: 3px;
  overflow: hidden;
}
.dt-bar i {
  display: block;
  height: 100%;
  background: linear-gradient(90deg, #fca5a5, #dc2626);
  border-radius: 3px;
}
.dt-val {
  font-size: 11px;
  color: var(--color-text-secondary);
  text-align: right;
  font-variant-numeric: tabular-nums;
}
</style>
