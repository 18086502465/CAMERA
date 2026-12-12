<template>
  <div class="page" tabindex="0" @keydown="onKeydown">
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>选产线 → 点日期 → 看当天各维度；月历按缺陷框量着色。</p>
      </div>
    </div>

    <!-- ========== 段① 产线切换（最上面，决定下面看谁；可多选，多选为合并汇总） ========== -->
    <div class="scope-bar">
      <span class="scope-label">产线</span>
      <div class="scope-tabs">
        <button v-for="l in lines" :key="l.lineId" type="button"
          :class="['scope-tab', { active: isActiveLine(l.lineId) }]"
          :title="l.lineId === 0 ? '全厂（清空产线多选）' : '点一下加入 / 再点一下移出对比'"
          @click="selectLine(l.lineId)">
          {{ l.lineName }}
        </button>
      </div>
      <span v-if="lineIds.length > 1" class="scope-multi-tip" :title="`已选 ${lineIds.length} 条产线，月历与 KPI 为合计值`">
        合计 {{ lineIds.length }} 条
      </span>
      <div class="scope-actions">
        <el-button size="small" plain :loading="exporting" @click="handleExport">导出本月</el-button>
        <el-button size="small" type="primary" plain :loading="loading" @click="loadAll">刷新</el-button>
      </div>
    </div>
    <!-- 多选时把口径写在页面上：合计不等于「随便挑一个代表值」 -->
    <div v-if="lineIds.length > 1" class="scope-note">
      当前：<b>{{ scopeName }}</b> —— 检测数 / 缺陷数按所选产线<b>相加</b>，缺陷率按
      <b>Σ缺陷 ÷ Σ检测</b> 加权，不是各产线缺陷率的平均值；TOP 缺陷类型与最差相机为单产线语义，合计时不给。
    </div>

    <!-- ========== 段② 月历（点日期 → 下面换成那天） ========== -->
    <div class="panel">
      <div class="panel-head">
        <el-button link class="month-nav" @click="shiftMonth(-1)">‹</el-button>
        <b class="month-label">{{ monthLabel }}</b>
        <el-button link class="month-nav" @click="shiftMonth(1)">›</el-button>
        <el-button link size="small" class="today-btn" @click="goToday">回到今天</el-button>
        <span class="head-spacer"></span>
        <span class="legend">
          <span class="legend-label">缺陷量</span>
          <i class="lv lv1"></i><i class="lv lv2"></i><i class="lv lv3"></i><i class="lv lv4"></i>
          <span class="legend-label">多</span>
        </span>
        <span class="target-setting">
          <span class="legend-label">目标</span>
          <input class="target-input" type="number" min="0" step="100" v-model.number="targetBoxes"
            @change="persistTarget" title="每日缺陷框数目标线；留空或 0 表示未设目标" />
          <span class="legend-label">框/天</span>
        </span>
      </div>

      <div class="panel-body">
        <div class="weekday-row">
          <span v-for="w in WEEKDAYS" :key="w">{{ w }}</span>
        </div>
        <div class="calendar" v-loading="loading">
          <div v-for="(blank, i) in leadingBlanks" :key="'b' + i" class="day-cell blank"></div>
          <div v-for="c in calendarDays" :key="c.date"
            :class="['day-cell', cellClass(c)]"
            :title="cellTitle(c)"
            @click="pickDate(c)">
            <div class="day-num">{{ Number(c.date.slice(8, 10)) }}</div>
            <span v-if="isBest(c)" class="day-badge best" title="本月最佳日（缺陷框最少，已排除今天）">优</span>
            <span v-else-if="isWorst(c)" class="day-badge worst" title="本月最差日（缺陷框最多，已排除今天）">差</span>
            <template v-if="!c.isFuture">
              <template v-if="c.hasData">
                <div class="day-rate">{{ fmt(c.defectCount) }} 框</div>
                <div class="day-sub" :class="{ muted: c.counterRateKilo == null }">{{ rateText(c) }}</div>
                <div v-if="dodOf(c) != null" class="day-dod" :class="dodOf(c)>0?'up':(dodOf(c)<0?'down':'flat')"
                  :title="dodTitle(c)">
                  {{ dodText(c) }}
                </div>
                <div v-if="overTarget(c)" class="day-over" title="缺陷框数超过设定的目标线">超标</div>
              </template>
              <div v-else class="day-empty">{{ c.missingSnapshot ? '无快照' : '无数据' }}</div>
            </template>
            <span v-if="c.isToday" class="today-dot">今</span>
          </div>
        </div>
        <div class="cal-foot">
          <span>本月有数据 <b>{{ summary.dataDays || 0 }}</b> 天</span>
          <span>累计检测 <b>{{ fmt(summary.totalDetect) }}</b></span>
          <span>累计缺陷框 <b>{{ fmt(summary.totalDefect) }}</b></span>
          <span v-if="summary.avgCounterRateKilo != null">平均缺陷率 <b>{{ summary.avgCounterRateKilo }}‰</b></span>
          <span v-if="summary.worstDate">最多 <b>{{ summary.worstDate }}</b>（{{ fmt(summary.worstDefect) }} 框）</span>
          <span v-if="summary.bestDate">最少 <b>{{ summary.bestDate }}</b>（{{ fmt(summary.bestDefect) }} 框）</span>
        </div>
      </div>
    </div>

    <!-- ========== 段③ 当日维度（换日期只刷这一段） ========== -->
    <div class="panel">
      <div class="panel-head">
        <b>{{ selectedDate || '—' }}</b>
        <span class="head-scope">{{ scopeName }}</span>
        <el-tag v-if="breakdown && !breakdown.missing" size="small" style="margin-left:8px" disable-transitions
          :type="breakdown.dataSource === 'REALTIME' ? 'warning' : 'info'">
          {{ breakdown.dataSource === 'REALTIME' ? '实时（当天未完）' : '日终快照' }}
        </el-tag>
        <span class="head-spacer"></span>
        <el-button v-if="isAdmin && selectedDate && selectedDate <= todayStr" link type="primary" size="small"
          :loading="regenerating" @click="handleRegenerate">补算这一天</el-button>
      </div>

      <div class="panel-body" v-loading="detailLoading">
        <el-empty v-if="breakdown && breakdown.missing" description="这一天没有日报快照（服务上线前或生成失败），可用「补算这一天」生成" />
        <template v-else-if="breakdown">
          <!-- ★ P1-3：明细筛选（工位 / 相机 / 缺陷类型），真正落到四个明细块 -->
          <div class="detail-filter">
            <span class="df-label">明细筛选</span>
            <el-select v-model="detailFilters.workstationId" clearable placeholder="全部工位" size="small"
              style="width:130px" @change="loadBreakdown">
              <el-option v-for="w in workstationOptions" :key="w.workstationId" :label="w.workstationName || w.stationName || w.workstationId" :value="w.workstationId" />
            </el-select>
            <el-select v-model="detailFilters.cameraId" clearable filterable placeholder="全部相机" size="small"
              style="width:150px" @change="loadBreakdown">
              <el-option v-for="c in cameraOptions" :key="c.id ?? c.cameraId" :label="c.cameraName || c.cameraCode || c.label" :value="c.id ?? c.cameraId" />
            </el-select>
            <el-select v-model="detailFilters.shiftId" clearable placeholder="全部班次" size="small"
              style="width:120px" @change="loadBreakdown">
              <el-option v-for="s in shiftOptions" :key="s.shiftId" :label="s.shiftName" :value="s.shiftId" />
            </el-select>
            <el-select v-model="detailFilters.defectType" clearable filterable allow-create placeholder="全部缺陷类型" size="small"
              style="width:150px" @change="loadBreakdown">
              <el-option v-for="t in defectTypeOptions" :key="t.value" :label="t.label" :value="t.value" />
            </el-select>
            <el-button link size="small" @click="resetDetailFilters">清除</el-button>
            <span v-if="breakdown.detailFilterMessage" class="df-note">{{ breakdown.detailFilterMessage }}</span>
          </div>
          <!-- 今日质量判断条：把散落的 KPI 收敛成一句可拍板结论；数据不足时诚实说不确定 -->
          <div class="verdict" :class="verdict.level">
            <span class="verdict-dot"></span>
            <b class="verdict-label">{{ verdict.label }}</b>
            <span class="verdict-text">{{ verdict.text }}</span>
          </div>
          <!-- 明细筛选激活时标注 KPI 口径边界，避免误以为 KPI 已按筛选收敛 -->
          <div v-if="detailFilterActive" class="kpi-scope-note">
            下方 KPI 与月历为<b>{{ scopeName }}</b>，未随上方筛选（
            <template v-if="breakdown.detailFilterNames">{{ breakdown.detailFilterNames.join('、') }}</template>
            <template v-else>工位/相机/班次/缺陷类型</template>）变化；筛选结果见四宫格。
          </div>
          <div class="kpi-row">
            <div class="kpi-card">
              <span class="kpi-label">检测总数（日增）</span>
              <strong class="kpi-value">{{ deltaText(kpi.inspDelta) }}</strong>
              <small>心跳计数差分</small>
            </div>
            <div class="kpi-card">
              <span class="kpi-label">缺陷数（日增）</span>
              <strong class="kpi-value err">{{ deltaText(kpi.ngDelta) }}</strong>
              <small>NG 计数差分</small>
            </div>
            <div class="kpi-card" :title="caliber.ratePlain">
              <span class="kpi-label">缺陷率（‰ · 计数）<span class="plain-tag">?</span></span>
              <strong class="kpi-value">{{ deltaText(kpi.counterRateKilo) }}</strong>
              <!-- ★ 2026-11-20 复测 D-4：计数列为 null 时原来只显示「待积累」，
                   用户会以为「这天没数据」。后端现在如实回传原因，这里显示出来。 -->
              <small>{{ kpi.counterPendingReason || 'NG 日增 / 检测日增 × 1000' }}</small>
            </div>
            <div class="kpi-card">
              <span class="kpi-label">在线相机</span>
              <strong class="kpi-value">{{ kpi.cameraOnline ?? 0 }}/{{ kpi.cameraTotal ?? 0 }}</strong>
              <small>当日有上传的 REAL 相机</small>
            </div>
            <!-- ★ P1-2：心跳口径直通率（设备 correctCount 差分；语义待校准，绝不当良率显示） -->
            <div class="kpi-card" :title="caliber.passPlain">
              <span class="kpi-label">直通率 <span class="plain-tag">?</span> <span class="calib-tag">心跳口径·待校准</span></span>
              <strong class="kpi-value">{{ kpi.heartbeatPassRate != null ? kpi.heartbeatPassRate + '%' : '待积累' }}</strong>
              <small>{{ caliber.heartbeatPassNote || '识别正确计数差分，非终检良率' }}</small>
            </div>
          </div>

          <div class="grid4">
            <!-- 缺陷类型 TOP5 -->
            <div class="mini-card">
              <div class="mini-head">缺陷类型 TOP5<span class="mini-hint">按缺陷框数</span></div>
              <div v-if="(breakdown.typeBreakdown || []).length" class="bar-list">
                <div v-for="t in breakdown.typeBreakdown" :key="t.type" class="bar-item">
                  <span class="bar-name" :title="t.type">{{ t.type }}</span>
                  <span class="bar-track"><i :style="{ width: barWidth(t.count, maxTypeCount) }"></i></span>
                  <span class="bar-val">{{ fmt(t.count) }}<small v-if="t.share != null">{{ t.share }}%</small></span>
                </div>
              </div>
              <div v-else class="mini-empty">{{ detailsAvailable ? '当天无缺陷框' : '明细已归档（仅保留汇总）' }}</div>
              <!-- ★ D-3：TOP5 排行只列出前 5 种，这里补一句全量，
                   避免把「列出的几根柱子之和」误当成当日总量。 -->
              <div v-if="(breakdown.typeBreakdown || []).length" class="mini-foot">
                全量 {{ fmt(breakdown.detailDetectCountTotal ?? 0) }} 张 /
                {{ breakdown.detailCameraTotal ?? 0 }} 台相机有上传
              </div>
            </div>

            <!-- 相机维度 -->
            <div class="mini-card">
              <div class="mini-head">相机维度 TOP5
                <span class="mini-hint">
                  <!-- ★ 2026-11-20 复测 D-3：TOP10 是有上限的，
                       原来「明细合计」其实是 TOP10 之和，与上方「检测图片数」对不上
                       （实测 19812 vs 16455，差 16.9%）。后端现在回传全量与截断标记。 -->
                  <template v-if="breakdown.detailTruncated">
                    已列 {{ (breakdown.cameraBreakdown || []).length }}/{{ breakdown.detailCameraTotal }} 台（明细上限截断）
                  </template>
                  <template v-else>按缺陷框数</template>
                </span>
              </div>
              <div v-if="(breakdown.cameraBreakdown || []).length" class="bar-list">
                <div v-for="c in topCameras" :key="c.cameraCode" class="bar-item">
                  <span class="bar-name" :title="c.cameraName || c.cameraCode">{{ c.cameraName || c.cameraCode }}</span>
                  <span class="bar-track"><i :style="{ width: barWidth(c.defectCount, maxCameraCount) }"></i></span>
                  <span class="bar-val">{{ fmt(c.defectCount) }}<small>{{ fmt(c.detectCount) }} 张</small></span>
                </div>
              </div>
              <div v-else class="mini-empty">{{ detailsAvailable ? '当天无相机上传' : '明细已归档（仅保留汇总）' }}</div>
            </div>

            <!-- 时段分布 -->
            <div class="mini-card">
              <div class="mini-head">时段分布<span class="mini-hint">每根=1 小时缺陷框数</span></div>
              <div v-if="(breakdown.hourly || []).length" class="spark">
                <div v-for="h in breakdown.hourly" :key="h.hour" class="spark-col" :title="`${h.hour} 时：${h.count} 框`">
                  <i :style="{ height: barWidth(h.count, maxHourCount, 6) }"></i>
                </div>
                <div class="spark-axis">
                  <span>0</span><span>6</span><span>12</span><span>18</span><span>23</span>
                </div>
              </div>
              <div v-else class="mini-empty">{{ detailsAvailable ? '当天无上传' : '明细已归档（仅保留汇总）' }}</div>
            </div>

            <!-- 当日异常 -->
            <div class="mini-card">
              <div class="mini-head">异常全景<span class="mini-hint">五类相机告警 · 只能当线索，不当结论</span></div>
              <!-- ★ P0-4：五类告警当日数 + 近 7 日趋势迷你条 -->
              <div v-if="alertTypes.length" class="alert-types">
                <div v-for="t in alertTypes" :key="t.type" class="alert-type-row">
                  <span class="alert-name" :title="t.type">{{ t.label }}</span>
                  <span class="alert-spark" :title="alertTrendTitle(t)">
                    <i v-for="(n, i) in t.daily" :key="i" :style="{ height: barWidth(n, alertMax, 2) }"
                      :class="{ hot: n > 0 }"></i>
                  </span>
                  <b class="alert-total" :class="{ err: t.total > 0 }">{{ t.total }}</b>
                </div>
                <div class="alert-axis"><span>7 日前</span><span>今日</span></div>
              </div>
              <div v-else class="mini-empty">{{ alertNote || '近 7 日无相机告警' }}</div>
              <ul class="anomaly-list">
                <li>
                  <span>温度告警（当日）</span>
                  <b :class="{ err: (anomalies.tempAlarmCount || 0) > 0 }">{{ anomalies.tempAlarmCount || 0 }} 条</b>
                </li>
                <li>
                  <span>未上报相机</span>
                  <b :class="{ err: (anomalies.offlineCameras || 0) > 0 }">{{ anomalies.offlineCameras || 0 }} 台</b>
                </li>
                <li>
                  <span>白天 0 上传</span>
                  <b :class="{ warn: idleRanges.length > 0 }">{{ idleText }}</b>
                </li>
                <li>
                  <span>样本</span>
                  <b>{{ fmt(kpi.detectCount) }} 张<span v-if="kpi.sampleInsufficient" class="muted">（不足 100，仅供参考）</span></b>
                </li>
              </ul>
            </div>
          </div>

          <!-- ★ P1-1：设备健康趋势（心跳历史采样，分钟级；无历史时诚实提示） -->
          <div class="device-trend">
            <div class="mini-head">
              设备健康趋势
              <el-select v-model="trendCameraCode" clearable filterable size="small" placeholder="选相机看趋势"
                style="width:170px" @change="loadHeartbeatTrend">
                <el-option v-for="c in cameraOptions" :key="c.cameraCode || c.code || c.id"
                  :label="c.cameraName || c.cameraCode || c.label" :value="c.cameraCode || c.code" />
              </el-select>
              <span class="mini-hint">近 24h · 心跳每分钟采样，无数据不伪造</span>
            </div>
            <div v-if="trendCameraCode && trendPoints.length" class="trend-chart">
              <svg viewBox="0 0 600 90" preserveAspectRatio="none" class="trend-svg">
                <polyline :points="trendLinePoints" fill="none" stroke="var(--color-primary)" stroke-width="2" />
                <line v-if="trendWarnY != null" x1="0" :y1="trendWarnY" x2="600" :y2="trendWarnY"
                  stroke="var(--color-error)" stroke-width="1" stroke-dasharray="4 3" />
              </svg>
              <div class="trend-axis"><span>24 小时前</span><span>温度峰值 {{ trendMax }}℃ · 最低 {{ trendMin }}℃</span><span>现在</span></div>
            </div>
            <div v-else class="mini-empty">
              {{ trendCameraCode ? trendNote || '该相机近 24h 暂无心跳历史采样（功能刚上线需积累，或该时段未上报）' : '选择一台相机查看温度趋势' }}
            </div>
          </div>

          <div class="caliber">
            口径：{{ caliber.rateFormula }} ｜ 相机范围：{{ caliber.cameraType }}
            ｜ 排名最低样本：{{ caliber.rankMinSample }} 张 ｜ 数据源：{{ breakdown.dataSource === 'REALTIME' ? '实时计算（当天）' : '日终快照' }}
            <template v-if="breakdown.idleNote"> ｜ {{ breakdown.idleNote }}</template>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<script setup>
import { usePageTitle } from '@/composables/usePageTitle'
// 页面标题 = 顶部页签名称（2026-12-12 统一，避免页签与页面各叫一套）
const { title: pageTitle } = usePageTitle('生产日报')
/**
 * 日报页视图（2026-12-12 拆分，1074 → 560 行）
 *
 * 分工（规范 N3 §2）：
 *   · 本文件：模板 + 事件绑定 + 只属于 UI 的状态（当前 tab、展开状态）
 *   · composables/useDailyReport.js        范围/月历/当日维度的状态与取数
 *   · composables/useDailyReportCells.js   展示层派生值（KPI、分档、环比、判断条）
 *   · composables/useDailyReportActions.js 补算与导出（会改服务端状态，单独放）
 *   · composables/useDailyReportFilters.js 明细筛选候选 + 相机心跳趋势（旁路数据）
 *   · utils/daily-report.js                纯函数，有单测（tests/daily-report.test.mjs）
 *
 * 拆分原则：业务逻辑一行未改，只改「谁拥有它」。每层都能单独读、单独测。
 */
import { computed, onMounted } from 'vue'
import { useUserStore } from '@/stores/user'
import { useDailyReport } from '@/composables/useDailyReport'
import { useDailyReportCells } from '@/composables/useDailyReportCells'
import { useDailyReportFilters } from '@/composables/useDailyReportFilters'

const WEEKDAYS = ['一', '二', '三', '四', '五', '六', '日']

const userStore = useUserStore()
const isAdmin = computed(() => userStore.isAdmin)

const {
  month, lineIds, lines, calendarDays, summary, caliber, selectedDate, breakdown,
  loading, detailLoading, exporting, regenerating, targetBoxes, detailFilters, detailFilterActive,
  todayStr, monthLabel, scopeName, leadingBlanks,
  fmt, deltaText, barWidth, rateText,
  init, loadAll, loadBreakdown, pickDate, isActiveLine, selectLine, shiftMonth,
  goToday, onKeydown, persistTarget, resetDetailFilters, handleRegenerate, handleExport
} = useDailyReport()

// 展示层派生值：只依赖上面四个数据源，不重复请求
const {
  kpi, anomalies, alertTypes, alertNote, alertMax, alertTrendTitle,
  detailsAvailable, topCameras, maxTypeCount, maxCameraCount, maxHourCount,
  idleRanges, idleText, verdict,
  cellClass, cellTitle, dodOf, dodText, dodTitle, isBest, isWorst, overTarget
} = useDailyReportCells({ breakdown, calendarDays, summary, targetBoxes, selectedDate })

const {
  workstationOptions, cameraOptions, defectTypeOptions, shiftOptions, loadFilterOptions,
  trendCameraCode, trendPoints, trendNote, trendMax, trendMin, trendLinePoints, trendWarnY,
  loadHeartbeatTrend
} = useDailyReportFilters()

onMounted(() => {
  loadFilterOptions()
  init()
})
</script>

<style scoped>
/* 与其余 Tab 页同款外壳：Layout 已有 24px 内边距，这里不再叠加 */
.page { outline: none; display: flex; flex-direction: column; gap: 14px; }
.page-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; }
.page-head h2 { margin: 0 0 4px; font-size: 20px; font-weight: 700; line-height: 1.3; color: var(--color-text); }
.page-head p { margin: 0; font-size: 12px; color: var(--color-text-secondary); }

/* ---------- 段① 产线切换 ---------- */
.scope-bar {
  display: flex; align-items: center; gap: 12px; flex-wrap: wrap;
  background: var(--color-bg-card); border: 1px solid var(--color-border);
  border-radius: 14px; padding: 10px 14px;
}
.scope-label { font-size: 12px; color: var(--color-text-secondary); }
.scope-tabs { display: flex; gap: 6px; flex-wrap: wrap; flex: 1; }
.scope-tab {
  border: 1px solid var(--color-border); background: var(--color-bg-card);
  color: var(--tab-color); border-radius: 999px; padding: 7px var(--tab-pad-x);
  font-size: var(--tab-font-size); font-weight: var(--tab-font-weight);
  line-height: var(--tab-line-height); cursor: pointer;
  transition: color .15s, background .15s, border-color .15s;
}
.scope-tab:hover { border-color: var(--color-border-hover); color: var(--tab-color-active); }
.scope-tab:focus-visible { outline: 2px solid var(--color-primary); outline-offset: 2px; }
.scope-tab.active { background: var(--color-primary); border-color: var(--color-primary); color: var(--color-white); font-weight: var(--tab-font-weight-active); }
.scope-actions { display: flex; gap: 8px; }
/* 多选产线：右上角计数 + 下方口径说明（合并 ≠ 取某一条代表） */
.scope-multi-tip {
  font-size: 12px; font-weight: 600; color: var(--color-primary);
  background: var(--color-primary-light-9); border-radius: 12px; padding: 3px 10px;
}
.scope-note {
  margin-top: -6px; font-size: 12px; line-height: 1.6; color: var(--color-text-secondary);
  background: var(--color-bg-card); border: 1px dashed var(--color-border);
  border-radius: 10px; padding: 8px 12px;
}
.scope-note b { color: var(--color-text); }

/* ---------- 段② 月历 ---------- */
.panel { background: var(--color-bg-card); border: 1px solid var(--color-border); border-radius: 14px; overflow: hidden; }
.panel-head { padding: 10px 14px; display: flex; align-items: center; gap: 6px; border-bottom: 1px solid var(--color-divider); }
.month-nav { font-size: 18px; padding: 0 4px; }
.month-label { font-size: 15px; color: var(--color-text); }
.today-btn { margin-left: 8px; }
.head-spacer { flex: 1; }
.head-scope { font-size: 12px; color: var(--color-text-secondary); margin-left: 8px; }
.legend { display: flex; align-items: center; gap: 4px; font-size: 12px; color: var(--color-text-secondary); }
.legend-label { margin: 0 2px; }
.legend .lv { display: inline-block; width: 14px; height: 12px; border-radius: 2px; }
.target-setting { display: flex; align-items: center; gap: 3px; margin-left: 4px; font-size: 12px; color: var(--color-text-secondary); }
.target-input {
  width: 62px; padding: 2px 5px; font-size: 12px; text-align: right;
  border: 1px solid var(--color-border); border-radius: 4px;
  background: var(--color-bg-card); color: var(--color-text);
}
.panel-body { padding: 12px 14px; }

.weekday-row { display: grid; grid-template-columns: repeat(7, 1fr); gap: 6px; margin-bottom: 6px; }
.weekday-row span { text-align: center; font-size: 12px; color: var(--color-text-secondary); }
.calendar { display: grid; grid-template-columns: repeat(7, 1fr); gap: 6px; }
.day-cell {
  position: relative; min-height: 74px; border-radius: 6px; padding: 6px 8px;
  border: 1px solid var(--color-border); background: var(--color-bg-card);
  cursor: pointer; transition: box-shadow .15s, border-color .15s;
}
.day-cell.blank { border: none; background: transparent; cursor: default; }
.day-cell.future { background: var(--color-bg-subtle); border-style: dashed; cursor: default; color: var(--color-text-placeholder); }
.day-cell.nodata { background: var(--color-bg-subtle); border-color: var(--color-border); cursor: pointer; }
.day-cell.hasdata:hover { border-color: var(--color-border-hover); }
.day-cell.selected { border-color: var(--color-primary); box-shadow: 0 0 0 2px var(--color-primary-bg) inset, 0 0 0 1px var(--color-primary); }
.day-num { font-size: 12px; color: var(--color-text-secondary); }
.day-rate { font-size: 15px; font-weight: 700; color: var(--color-text); margin-top: 2px; }
.day-sub { font-size: 11px; color: var(--color-text-secondary); }
.day-empty { font-size: 11px; color: var(--color-text-placeholder); margin-top: 6px; }
.today-dot {
  position: absolute; top: 4px; right: 6px; font-size: 10px; color: var(--color-white);
  background: var(--color-primary); border-radius: 8px; padding: 0 4px; line-height: 14px;
}
/* 最佳/最差角标：仅历史日标记，今天不参与（后端已排除） */
.day-badge {
  position: absolute; top: 4px; left: 6px; font-size: 10px; line-height: 14px;
  border-radius: 3px; padding: 0 4px; color: var(--color-white);
}
.day-badge.best { background: var(--color-success, var(--color-success)); }
.day-badge.worst { background: var(--color-error); }
/* 日环比：缺陷量上升用红、下降用绿（缺陷语义，非涨跌语义） */
.day-dod { font-size: 11px; font-weight: 600; margin-top: 1px; }
.day-dod.up { color: var(--color-error); }
.day-dod.down { color: var(--color-success, var(--color-success)); }
.day-dod.flat { color: var(--color-text-secondary); }
/* 超标：叠加在分位色阶上的绝对目标判断，用下划线+角标区分于「相对分位异常」 */
.day-cell.over { outline: 2px solid var(--color-error); outline-offset: -2px; }
.day-over { font-size: 10px; font-weight: 700; color: var(--color-error); margin-top: 1px; }
/* 热力档位：色阶由数据分位驱动，只能用 error 色的透明度梯度表达，文字保持深色可读 */
.day-cell.lv1 { background: color-mix(in srgb, var(--color-error) 7%, var(--color-bg-card)); }
.day-cell.lv2 { background: color-mix(in srgb, var(--color-error) 16%, var(--color-bg-card)); }
.day-cell.lv3 { background: color-mix(in srgb, var(--color-error) 30%, var(--color-bg-card)); }
.day-cell.lv4 { background: color-mix(in srgb, var(--color-error) 48%, var(--color-bg-card)); }
.day-cell.lv4 .day-num, .day-cell.lv4 .day-sub { color: var(--color-text-regular); }
.lv1 { background: color-mix(in srgb, var(--color-error) 7%, var(--color-bg-card)); }
.lv2 { background: color-mix(in srgb, var(--color-error) 16%, var(--color-bg-card)); }
.lv3 { background: color-mix(in srgb, var(--color-error) 30%, var(--color-bg-card)); }
.lv4 { background: color-mix(in srgb, var(--color-error) 48%, var(--color-bg-card)); }

.cal-foot {
  display: flex; gap: 18px; flex-wrap: wrap; margin-top: 10px; padding-top: 8px;
  border-top: 1px dashed var(--color-border); font-size: 12px; color: var(--color-text-secondary);
}
.cal-foot b { color: var(--color-text); }

/* ---------- 段③ 当日维度 ---------- */
/* ★ P1-1：设备健康趋势 */
.device-trend { border: 1px solid var(--color-border); border-radius: 12px; padding: 10px 12px; background: var(--color-bg-card); }
.trend-chart { margin-top: 6px; }
.trend-svg { width: 100%; height: 90px; display: block; background: var(--color-bg-subtle); border-radius: 4px; }
.trend-axis { display: flex; justify-content: space-between; font-size: 10px; color: var(--color-text-placeholder); margin-top: 2px; }
/* P1-3：明细筛选条 */
.detail-filter { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px; }
.df-label { font-size: 12px; color: var(--color-text-secondary); }
.df-note { font-size: 11px; color: var(--color-text-placeholder); flex-basis: 100%; }
/* 今日质量判断条：四档语义色，灰=不确定、绿=无信号、黄=抬头、红=需关注 */
.verdict {
  display: flex; align-items: center; gap: 10px; flex-wrap: wrap;
  border-radius: 8px; padding: 9px 14px; margin-bottom: 12px;
  font-size: 13px; border: 1px solid transparent;
}
.verdict-dot { width: 10px; height: 10px; border-radius: 50%; flex: none; }
.verdict-label { font-size: 13px; }
.verdict-text { color: var(--color-text-regular); font-size: 12px; }
.verdict.gray { background: var(--color-bg-subtle); border-color: var(--color-border); }
.verdict.gray .verdict-dot { background: var(--color-text-placeholder); }
.verdict.gray .verdict-label { color: var(--color-text-secondary); }
.verdict.green { background: color-mix(in srgb, var(--color-success, var(--color-success)) 8%, var(--color-bg-card)); border-color: color-mix(in srgb, var(--color-success, var(--color-success)) 30%, var(--color-bg-card)); }
.verdict.green .verdict-dot { background: var(--color-success, var(--color-success)); }
.verdict.green .verdict-label { color: var(--color-success, var(--color-success)); }
.verdict.yellow { background: color-mix(in srgb, var(--color-warning) 10%, var(--color-bg-card)); border-color: color-mix(in srgb, var(--color-warning) 32%, var(--color-bg-card)); }
.verdict.yellow .verdict-dot { background: var(--color-warning); }
.verdict.yellow .verdict-label { color: var(--color-warning-dark); }
.verdict.red { background: color-mix(in srgb, var(--color-error) 9%, var(--color-bg-card)); border-color: color-mix(in srgb, var(--color-error) 30%, var(--color-bg-card)); }
.verdict.red .verdict-dot { background: var(--color-error); }
.verdict.red .verdict-label { color: var(--color-error); }
.kpi-row { display: flex; gap: 10px; flex-wrap: wrap; }
.kpi-card {
  flex: 1; min-width: 150px; background: var(--color-bg-subtle); border-radius: 12px;
  padding: 10px 14px; display: flex; flex-direction: column; gap: 2px;
}
.kpi-label { font-size: 12px; color: var(--color-text-secondary); }
.kpi-value { font-size: 22px; font-weight: 700; color: var(--color-text); }
.kpi-value.err { color: var(--color-error); }
.kpi-card small { font-size: 11px; color: var(--color-text-placeholder); }
.calib-tag { font-size: 10px; font-weight: 400; color: var(--color-warning-dark); background: var(--color-warning-bg); border-radius: 3px; padding: 0 4px; margin-left: 3px; }
/* G19：白话解读标记（? 悬浮给出口径白话翻译，不改变术语本身的准确性） */
.plain-tag { display: inline-block; font-size: 9px; font-weight: 600; line-height: 12px; text-align: center;
  width: 12px; height: 12px; border-radius: 50%; margin-left: 3px; cursor: help;
  color: var(--color-primary); background: var(--color-primary-bg, #eef4fb); }
.kpi-card { position: relative; }
/* G20：明细筛选激活时的 KPI 口径边界提示条 */
.kpi-scope-note { font-size: 11px; line-height: 1.5; color: var(--color-warning-dark);
  background: var(--color-warning-bg, #fff8e6); border: 1px solid var(--color-warning, #f5a623);
  border-radius: 4px; padding: 5px 9px; margin-bottom: 10px; }
.kpi-scope-note b { font-weight: 600; }
.caliber-plain { color: var(--color-text-secondary); }
.caliber-plain b { color: var(--color-primary); }

.grid4 { display: grid; grid-template-columns: repeat(2, 1fr); gap: 12px; margin-top: 12px; }
.mini-card { border: 1px solid var(--color-border); border-radius: 12px; padding: 10px 12px; background: var(--color-bg-card); }
.mini-head { font-size: 13px; font-weight: 600; color: var(--color-text); display: flex; align-items: baseline; gap: 8px; margin-bottom: 8px; }
.mini-hint { font-size: 11px; font-weight: 400; color: var(--color-text-placeholder); }
/* ★ D-3：明细全量脚注 */
.mini-foot { margin-top: 8px; padding-top: 8px; border-top: 1px dashed var(--color-border); color: var(--color-text-placeholder); font-size: 11px; line-height: 1.5; }
.mini-empty { font-size: 12px; color: var(--color-text-placeholder); padding: 14px 0; text-align: center; }

.bar-list { display: flex; flex-direction: column; gap: 7px; }
.bar-item { display: grid; grid-template-columns: 68px 1fr 74px; align-items: center; gap: 8px; }
.bar-name { font-size: 12px; color: var(--color-text-regular); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.bar-track { height: 8px; background: var(--color-bg-subtle); border-radius: 4px; overflow: hidden; }
.bar-track i { display: block; height: 100%; background: var(--color-error-light); border-radius: 4px; }
.bar-val { font-size: 12px; color: var(--color-text); text-align: right; }
.bar-val small { color: var(--color-text-placeholder); margin-left: 4px; }

.spark { display: flex; align-items: flex-end; gap: 3px; height: 88px; position: relative; padding-bottom: 14px; }
.spark-col { flex: 1; height: 100%; display: flex; align-items: flex-end; }
.spark-col i { display: block; width: 100%; min-height: 0; background: var(--color-warning); border-radius: 2px 2px 0 0; }
.spark-axis { position: absolute; left: 0; right: 0; bottom: 0; display: flex; justify-content: space-between; font-size: 10px; color: var(--color-text-placeholder); }

/* P0-4：五类告警近 7 日迷你趋势 */
.alert-types { display: flex; flex-direction: column; gap: 6px; margin-bottom: 10px; padding-bottom: 8px; border-bottom: 1px dashed var(--color-border); }
.alert-type-row { display: grid; grid-template-columns: 56px 1fr 24px; align-items: center; gap: 6px; }
.alert-name { font-size: 11px; color: var(--color-text-regular); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.alert-spark { display: flex; align-items: flex-end; gap: 2px; height: 20px; }
.alert-spark i { flex: 1; min-height: 1px; background: var(--color-border); border-radius: 1px 1px 0 0; }
.alert-spark i.hot { background: var(--color-error-light); }
.alert-total { font-size: 12px; text-align: right; color: var(--color-text); }
.alert-total.err { color: var(--color-error); }
.alert-axis { display: flex; justify-content: space-between; font-size: 10px; color: var(--color-text-placeholder); padding-left: 62px; }
.anomaly-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 8px; }
.anomaly-list li { display: flex; justify-content: space-between; align-items: baseline; font-size: 12px; color: var(--color-text-secondary); gap: 10px; }
.anomaly-list b { font-size: 13px; color: var(--color-text); text-align: right; font-weight: 600; }
.anomaly-list b.err { color: var(--color-error); }
.anomaly-list b.warn { color: var(--color-warning-dark); }

.caliber {
  margin-top: 12px; font-size: 12px; color: var(--color-text-secondary);
  border-top: 1px dashed var(--color-border); padding-top: 8px; line-height: 1.7;
}
.muted { color: var(--color-text-placeholder); font-weight: 400; }

@media (max-width: 1100px) {
  .grid4 { grid-template-columns: 1fr; }
}
</style>
