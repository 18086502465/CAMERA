<template>
  <div class="page-shell camera-status-page">
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>相机台账与运行状态一张表：在线判定、心跳/上传时效、检测与缺陷统计、资源指标、采集图片，行内直接进详情。</p>
      </div>
      <div class="head-actions">
        <span v-if="lastUpdatedText" class="last-updated">更新于 {{ lastUpdatedText }}</span>
        <router-link to="/stats/images" class="image-link">图片记录</router-link>
        <el-button type="primary" :loading="loading" @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <!-- 范围回显：顶栏筛选是本系统唯一的范围真源，这里只回显 + 汇总，页面内不再放第二套下拉 -->
    <div class="scope-chips">
      <span>当前范围</span>
      <span class="scope-chip" :class="{ 'is-muted': !scope.factoryName }">{{ scope.factoryName || '全部工厂' }}</span>
      <span v-for="name in scope.lineNames" :key="name" class="scope-chip">{{ name }}</span>
      <span v-if="!scope.lineNames.length" class="scope-chip is-muted">全部产线</span>
      <span v-for="name in scope.stationNames" :key="name" class="scope-chip is-muted">{{ name }}</span>
      <span class="scope-chip is-muted">共 {{ rows.length }} 台 · 在线 {{ stats.online }} · 离线 {{ stats.offline }} · 累计图片 {{ stats.imageCount }}</span>
    </div>

    <!-- KPI：全站同款 .kpi-grid / .kpi-card（styles/page-shell.css）
         「在线」按通信算，包含停机/待机/在线故障；「离线」只含心跳超时或从未上报。
         「累计图片」取自 camera-summaries，不带时间参数 → 是全部历史，文案必须写「累计」。 -->
    <div class="kpi-grid">
      <div class="kpi-card" :title="stats.testCount ? `其中 ${stats.testCount} 台为 TEST 测试相机（不上传图片、不计入产能）` : ''">
        <span class="kpi-label">相机总数</span>
        <strong class="kpi-value">{{ stats.total }}</strong>
        <span v-if="stats.testCount" class="kpi-unit">含测试 {{ stats.testCount }} 台</span>
      </div>
      <div class="kpi-card is-success" title="心跳正常（含停机/待机/在线故障，它们仍能与服务器通信）">
        <span class="kpi-label">在线</span>
        <strong class="kpi-value">{{ stats.online }}</strong>
      </div>
      <div class="kpi-card is-danger" title="心跳超时或从未上报；设备最后一次自报的工况不予采信">
        <span class="kpi-label">离线</span>
        <strong class="kpi-value">{{ stats.offline }}</strong>
      </div>
      <div class="kpi-card is-warning">
        <span class="kpi-label">上传延迟 / 离线</span>
        <strong class="kpi-value">{{ stats.uploadDelay + stats.uploadOffline }}</strong>
      </div>
      <div class="kpi-card" title="仅统计 REAL 相机；TEST 测试相机不计入产能">
        <span class="kpi-label">整体准确率</span>
        <strong class="kpi-value">{{ overallAccuracy }}<span class="kpi-unit">%</span></strong>
        <span class="kpi-unit">真实检测 {{ stats.realRecognizeCount }} 次</span>
      </div>
      <div class="kpi-card" title="该范围下所有相机自首次上报以来的图片总数（不受时间窗限制）">
        <span class="kpi-label">累计图片</span>
        <strong class="kpi-value">{{ stats.imageCount }}</strong>
      </div>
    </div>

    <div class="data-card">
      <div class="data-card-head">
        <span class="title">相机运行与台账</span>
        <small class="hint">实时状态 · 资源指标 · 台账字段 · 采集图片（每 30 秒静默刷新，切到后台暂停）</small>
      </div>

      <div class="data-toolbar">
        <el-input
          v-model="searchKeyword"
          clearable
          class="toolbar-search"
          placeholder="搜索产线、相机名称、设备编号、工位、故障信息"
          @input="tablePage = 1"
        />
        <el-select v-model="statusFilter" class="toolbar-select" placeholder="运行状态" @change="tablePage = 1">
          <el-option label="全部状态" value="all" />
          <el-option label="运行" value="1" />
          <el-option label="故障" value="2" />
          <el-option label="停止" value="0" />
          <el-option label="待机" value="3" />
          <el-option label="离线" value="9" />
        </el-select>
        <el-select v-model="uploadFilter" class="toolbar-select" placeholder="上传状态" @change="tablePage = 1">
          <el-option label="全部上传" value="all" />
          <el-option label="正常" value="normal" />
          <el-option label="延迟" value="delay" />
          <el-option label="离线" value="offline" />
          <el-option label="暂无" value="none" />
        </el-select>
        <el-switch
          v-model="abnormalFirst"
          inline-prompt
          active-text="异常优先"
          inactive-text="台账顺序"
          @change="tablePage = 1"
        />
        <span class="toolbar-spacer" />
        <span class="pager-tip">{{ filteredRows.length }} 台符合筛选，当前第 {{ tablePage }} 页</span>
      </div>

      <EmptyState v-if="loadError && !loading" type="error" title="相机状态加载失败" :text="loadError" />
      <el-table v-else :data="pagedRows" v-loading="loading" stripe border style="width: 100%">
        <!-- 列顺序按「现场先看什么」排：范围 → 是谁 → 现况（状态/心跳/上传/资源/故障）→ 产量 → 图片。
             2026-12-12 合并后共有 13 列、固定宽合计 ~1400px，1600 视口下**不需要横向滚动**
             （上一版 18 列溢出到 2000px，资源列被推到可视区外，等于没合并）。 -->
        <el-table-column label="产线" width="90" fixed show-overflow-tooltip>
          <template #default="{ row }"><span :class="{ muted: !row.lineName }">{{ row.lineName || '未配置产线' }}</span></template>
        </el-table-column>
        <!-- 相机名称+设备编号合并一列：台账里这两个字段永远一起看，分两列白占 100px -->
        <el-table-column label="相机 / 编号" width="146" fixed show-overflow-tooltip>
          <template #default="{ row }">
            <span class="stack">
              <span class="camera-name-line">
                <el-button v-if="detailIdOf(row)" link type="primary" class="camera-name-link" @click="goDetail(row)">{{ row.cameraName }}</el-button>
                <span v-else>{{ row.cameraName }}</span>
                <el-tag :type="row.isTestCamera ? 'warning' : 'info'" size="mini" class="camera-type-tag"
                  :title="row.isTestCamera ? 'TEST 测试相机：不上传图片、不计入产能统计' : 'REAL 真实产线相机'">
                  {{ row.isTestCamera ? 'TEST' : 'REAL' }}
                </el-tag>
              </span>
              <span class="muted">{{ row.cameraCode }}</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="工位 / 产品" width="116" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="stack">
              <span>{{ row.stationName }}</span>
              <span class="muted">{{ row.productName }}</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="运行状态" width="74" align="center">
          <template #default="{ row }"><el-tag :type="runStatusType(row.statusCode)" size="small">{{ runStatusText(row.statusCode) }}</el-tag></template>
        </el-table-column>
        <el-table-column label="心跳 / 上传" width="114" align="center">
          <template #default="{ row }">
            <span class="tag-pair">
              <el-tag :type="timelinessType(row.heartbeatState)" size="small" :title="row.heartbeatAgeText ? '最后心跳 ' + row.heartbeatAgeText : ''">心 {{ timelinessText(row.heartbeatState) }}</el-tag>
              <el-tag :type="timelinessType(row.uploadState)" size="small" :title="uploadStateTip(row)">传 {{ timelinessText(row.uploadState) }}</el-tag>
            </span>
          </template>
        </el-table-column>
        <!-- 绝对时间只到分钟（秒对现场没用、却要多占 60px），完整值在原生 tooltip 里 -->
        <el-table-column label="最近心跳 / 上传" width="98">
          <template #default="{ row }">
            <span class="stack">
              <span :title="row.reportTime || '-'">{{ shortTime(row.reportTime) }}</span>
              <span class="muted" :title="row.lastUploadTime || '-'">{{ shortTime(row.lastUploadTime) }}</span>
            </span>
          </template>
        </el-table-column>
        <!-- 资源：来自设备**最后一次心跳**自报（不是服务器探活），离线时降饱和度 + tooltip 说明快照时间 -->
        <el-table-column label="资源 CPU/内存/温度" width="156" align="center">
          <template #default="{ row }">
            <span class="resource-stack" :class="{ 'is-stale': isResourceStale(row) }">
              <em class="metric-pill" :class="metricClass(row.cpuUsage, 'usage')" :title="resourceTip(row, 'CPU')">{{ formatPercent(row.cpuUsage) }}</em>
              <em class="metric-pill" :class="metricClass(row.memoryUsage, 'usage')" :title="resourceTip(row, '内存')">{{ formatPercent(row.memoryUsage) }}</em>
              <em class="metric-pill" :class="metricClass(row.temperature, 'temperature')" :title="resourceTip(row, '温度')">{{ formatTemperature(row.temperature) }}</em>
            </span>
          </template>
        </el-table-column>
        <!-- ★ 2026-12-13 修遗留溢出：13 列 width 合计原为 1416，而容器 1398，
             表头 wrapper 因此出现 18px 横向滚动（表体被压缩所以看起来没事）。
             本列内容多数是「-」，且有 show-overflow-tooltip 兜底，从它身上让出 20px 最不影响信息。 -->
        <el-table-column label="故障信息" min-width="100" show-overflow-tooltip>
          <template #default="{ row }"><span v-if="row.errorMessage && row.errorMessage !== '-'" class="fault-text">{{ row.errorMessage }}</span><span v-else class="muted">-</span></template>
        </el-table-column>
        <!-- 采集图片：缩略图**本身**就是入口（原「查看图片」按钮已按需求删除） -->
        <el-table-column width="82" align="center">
          <template #header>
            <span title="历史累计图片（不受上电/重启影响）；TEST 测试相机不上传图片，故可能为空">采集图片 <el-tooltip content="历史累计，与检测计数不同源" placement="top"><i class="el-icon-question count-hint" /></el-tooltip></span>
          </template>
          <template #default="{ row }">
            <!-- ★ 2026-12-13 P0-2：TEST 相机的图每小时被清理任务删除，
                 所以「没有缩略图」是**设计如此**，不是故障。若与 REAL 一样显示「缺图」，
                 运维会把正常状态当故障，而 REAL 真出问题时的「缺图」也就失去警示意义。 -->
            <button v-if="row.latestImage && row.latestImage.imageUrl" type="button" class="thumb-btn"
              :title="row.isTestCamera ? '点击查看采集图片（TEST 相机图像每小时清理，可能已被删除）' : '点击查看采集图片'"
              @click="openPreview(row)">
              <el-image :src="row.latestImage.imageUrl" fit="cover" class="thumb" lazy>
                <template #error><span class="thumb-missing">{{ row.isTestCamera ? '测试机' : '缺图' }}</span></template>
              </el-image>
            </button>
            <span v-else-if="row.isTestCamera" class="muted thumb-test-none"
              title="TEST 测试相机：图像由每小时清理任务删除，不长期保留">不存图</span>
            <span v-else class="muted">暂无</span>
          </template>
        </el-table-column>
        <!-- 检测总数 / OK / 缺陷 合成一列：三个数永远一起读，分三列要占 200px。
             口径：本次上电累计，设备重启会归零（与「累计图片」历史口径不同源）。 -->
        <el-table-column width="128" align="center" sortable :sort-method="(a, b) => a.recognizeCount - b.recognizeCount">
          <template #header>
            <span title="本次上电以来的心跳累计计数；设备重启会归零，与累计图片（历史全量）不同源">检测 总/OK/缺 <el-tooltip content="本次上电累计；重启归零" placement="top"><i class="el-icon-question count-hint" /></el-tooltip></span>
          </template>
          <template #default="{ row }">
            <span class="stack">
              <strong class="count-strong" :class="{ 'count-reset': isCountReset(row) }">{{ row.recognizeCount }}</strong>
              <span v-if="isCountReset(row)" class="reset-note" :title="`本次上电累计；上次 ${row.lastRecognizeCount}（截至 ${row.lastReportTime}），设备重启后归零`">已重置 · 上次 {{ row.lastRecognizeCount }}</span>
              <span class="sub-count"><em class="ok-count">OK {{ row.correctCount }}</em><em class="defect-count">缺 {{ row.abnormalCount }}</em></span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="准确率" width="70" align="right" sortable :sort-method="(a, b) => accuracyOf(a) - accuracyOf(b)">
          <template #default="{ row }"><span :style="{ color: accuracyColor(row) }">{{ accuracyText(row) }}</span></template>
        </el-table-column>
        <el-table-column label="图像 / 严重度" width="140" align="center">
          <template #default="{ row }">
            <span class="stack">
              <span class="sub-count"><em>图 {{ row.imageCount }}</em><em>缺 {{ row.defectCount }}</em></span>
              <span class="severity-stack"><em class="high">高 {{ row.highCount }}</em><em class="medium">中 {{ row.mediumCount }}</em><em class="low">低 {{ row.lowCount }}</em></span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="82" align="center" fixed="right">
          <template #default="{ row }">
            <span class="row-actions">
              <el-button link type="primary" size="small" @click="goDetail(row)">详情</el-button>
              <el-button link type="info" size="small" @click="goImageRecords(row)">记录</el-button>
            </span>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState text="当前筛选条件下暂无相机状态数据" />
        </template>
      </el-table>

      <div class="table-pager">
        <span class="pager-tip">每页 {{ tablePageSize }} 台 · 共 {{ filteredRows.length }} 台</span>
        <BasePagination v-model:current-page="tablePage" v-model:page-size="tablePageSize" :total="filteredRows.length" :page-sizes="[10, 20, 50]" small />
      </div>
    </div>

    <el-dialog v-model="previewVisible" :title="previewTitle" width="820px" destroy-on-close>
      <div v-if="previewImageData" class="preview-content">
        <div class="preview-box" :class="{ invalid: isInvalidImage(previewImageData) }">
          <img v-if="previewImageData.imageUrl && !isInvalidImage(previewImageData)" :src="previewImageData.imageUrl" alt="最近图像" @error="markImageError(previewImageData)" @dblclick="openZoomViewer" />
          <div v-else class="preview-empty">
            <strong>{{ imageFailureReason(previewImageData) }}</strong>
            <span>{{ imageFailureAdvice(previewImageData) }}</span>
            <ul class="failure-checklist">
              <li>确认上传文件是真实 JPEG / PNG / BMP / WebP 图片，不是空文件或占位图。</li>
              <li>确认文件名与 metadata.images[].fileName 完全一致，包含扩展名。</li>
              <li>确认图片宽高大于 2px，且文件未被传输截断。</li>
            </ul>
          </div>
          <el-button v-if="previewImageData.imageUrl && !isInvalidImage(previewImageData)" class="preview-zoom" plain size="small" @click.stop="openZoomViewer">
            <span class="preview-zoom-icon">⤢</span> 放大查看
          </el-button>
        </div>
        <div class="preview-meta">
          <div><span>文件名</span><strong>{{ previewImageData.fileName }}</strong></div>
          <div><span>拍摄时间</span><strong>{{ previewImageData.captureTimeText || '-' }}</strong></div>
          <div><span>上传时间</span><strong>{{ previewImageData.uploadTimeText || '-' }}</strong></div>
          <div><span>缺陷数</span><strong>{{ previewImageData.defectCount || 0 }}</strong></div>
        </div>
        <div class="preview-actions">
          <span class="muted">该相机近 10 条采集图片可在详情页查看</span>
          <span class="preview-buttons">
            <el-button size="small" @click="goImageRecords(previewImageData)">查看图片记录</el-button>
            <el-button type="primary" size="small" @click="goDetailFromDialog">查看近 10 条</el-button>
          </span>
        </div>
        <el-table :data="previewImageData.defects || []" size="small" border>
          <el-table-column prop="type" label="缺陷类型" min-width="120" />
          <el-table-column label="严重度" width="90"><template #default="{ row }"><el-tag :type="severityTag(row.severity)" size="small">{{ severityText(row.severity) }}</el-tag></template></el-table-column>
          <el-table-column prop="x" label="X" width="80" align="right" />
          <el-table-column prop="y" label="Y" width="80" align="right" />
          <el-table-column prop="width" label="宽" width="80" align="right" />
          <el-table-column prop="height" label="高" width="80" align="right" />
          <el-table-column prop="area" label="面积" width="100" align="right" />
        </el-table>
      </div>
    </el-dialog>

    <ImageViewer
      :visible="zoomVisible"
      :index="0"
      :images="zoomImages"
      :title="zoomTitle"
      :subtitle="zoomSubtitle"
      @update:visible="zoomVisible = $event"
    />
  </div>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { getCameraOptions } from '@/api/camera'
import EmptyState from '@/components/EmptyState.vue'
import BasePagination from '@/components/common/BasePagination.vue'
import ImageViewer from '@/components/common/ImageViewer.vue'
import { useCameraStatusTable } from './useCameraStatusTable'
import { usePageTitle } from '@/composables/usePageTitle'
import { fetchCameraSummaries } from '@/utils/summary-memo'
import { ELEMENT } from '@/styles/chart-palette'
import {
  formatPercent,
  formatTemperature,
  isResourceStale,
  metricClass,
  normalizeCameraRows,
  resourceTip,
  runStatusText,
  runStatusType,
  severityTag,
  severityText,
  timelinessText,
  timelinessType,
  uploadStateTip
} from '@/utils/camera-rows'

const router = useRouter()
// 页面标题 = 顶部页签名称（改库改名后这里跟着变，不再各写一套叫法）
const { title: pageTitle } = usePageTitle('相机在线')

const loading = ref(false)
const loadError = ref('')
const rows = ref([])
const lastUpdated = ref(null)
const previewVisible = ref(false)
const previewImageData = ref(null)
const previewRow = ref(null)
const zoomVisible = ref(false)
const tablePage = ref(1)
const tablePageSize = ref(10)
const searchKeyword = ref('')
const statusFilter = ref('all')
const uploadFilter = ref('all')
const abnormalFirst = ref(false)
const filterParams = inject('filterParams', ref({ factoryId: null, lineIds: [], stationIds: [] }))
const filterLabels = inject('filterLabels', ref({ factoryName: '', lineNames: [], stationNames: [] }))
let timer = null

/** 顶栏已选范围（只回显，不在本页再放一套下拉 —— 两套必然错位） */
const scope = computed(() => ({
  factoryName: filterLabels.value?.factoryName || '',
  lineNames: filterLabels.value?.lineNames || [],
  stationNames: filterLabels.value?.stationNames || []
}))

const sameId = (a, b) => String(a ?? '') === String(b ?? '')
const { filteredRows, pagedRows, stats } = useCameraStatusTable({ rows, tablePage, tablePageSize, searchKeyword, statusFilter, uploadFilter, abnormalFirst, filterParams, sameId })

const lastUpdatedText = computed(() => lastUpdated.value
  ? `${String(lastUpdated.value.getHours()).padStart(2, '0')}:${String(lastUpdated.value.getMinutes()).padStart(2, '0')}:${String(lastUpdated.value.getSeconds()).padStart(2, '0')}`
  : '')

/** 整体准确率 = 真实相机 OK 数 / 真实相机检测总数；TEST 不计入产能；无检测记录显示 0.0 */
const overallAccuracy = computed(() => {
  const total = Number(stats.value.realRecognizeCount || 0)
  if (!total) return '0.0'
  return (Number(stats.value.realCorrectCount || 0) / total * 100).toFixed(1)
})

/** 计数器归零：当前累计=0，但存在上次非零值（设备重启清零，非数据丢失） */
const isCountReset = (row) => Number(row.recognizeCount || 0) === 0 && Number(row.lastRecognizeCount || 0) > 0

const accuracyOf = (row) => {
  const total = Number(row.recognizeCount || 0)
  return total === 0 ? 0 : Number(row.correctCount || 0) / total * 100
}
const accuracyText = (row) => `${accuracyOf(row).toFixed(1)}%`
const accuracyColor = (row) => {
  const rate = accuracyOf(row)
  if (rate >= 98) return ELEMENT.success
  if (rate >= 95) return ELEMENT.warning
  return ELEMENT.danger
}

/**
 * 列表里的绝对时间只到分钟：「2026-12-12 20:37:13」→「12-12 20:37」。
 * 秒、年份在监控列表里没有决策价值，但每个单元格要多占 55~60px ——
 * 合并后列多，这点宽度直接决定要不要横向滚动。完整值放 title（原生 tooltip）。
 */
const shortTime = (text) => {
  const s = String(text || '')
  if (!s) return '-'
  const m = s.match(/^\d{4}-(\d{2}-\d{2})[ T](\d{2}:\d{2})/)
  return m ? `${m[1]} ${m[2]}` : s
}

const isInvalidImage = (img) => {
  if (!img || !img.imageUrl || img.loadError) return true
  const w = Number(img.width || 0)
  const h = Number(img.height || 0)
  return (w > 0 && w <= 2) || (h > 0 && h <= 2)
}
const markImageError = (img) => { if (img) img.loadError = true }
const imageFailureReason = (img) => {
  if (!img || !img.imageUrl) return '未找到可展示的图片文件'
  if (img.loadError) return '浏览器加载图片失败'
  const w = Number(img.width || 0)
  const h = Number(img.height || 0)
  if ((w > 0 && w <= 2) || (h > 0 && h <= 2)) return `图片尺寸异常：${w || '-'} x ${h || '-'}`
  return '图片解析失败或文件内容异常'
}
const imageFailureAdvice = (img) => {
  if (!img || !img.imageUrl) return '处理建议：检查 metadata 中的 fileName 是否与 multipart 文件名一致，并确认后端上传目录存在该文件。'
  if (img.loadError) return '处理建议：检查图片 URL 是否可访问、文件是否已被清理，或服务端 /api/v1/defect-images/file/** 是否返回 200。'
  return '处理建议：请设备端重新上传未损坏的原始图片，避免上传空文件、占位图或已损坏图片。'
}

const unwrapPage = (res) => {
  const data = res?.data?.data ?? res?.data ?? {}
  if (Array.isArray(data)) return data
  if (Array.isArray(data.records)) return data.records
  return []
}
const unwrapList = (res) => {
  const data = res?.data?.data ?? res?.data ?? []
  return Array.isArray(data) ? data : []
}
const buildScopedParams = (base = {}) => {
  const f = filterParams.value || {}
  const params = { ...base }
  if (f.factoryId) params.factoryId = f.factoryId
  if ((f.lineIds || []).length === 1) params.lineId = f.lineIds[0]
  if ((f.stationIds || []).length === 1) params.stationId = f.stationIds[0]
  return params
}

/**
 * 加载数据（2026-12-12 性能与体感修正）
 *
 * 三处改动，都是为了「别让用户等」：
 *  ① 进页面**不再强制回源**。原实现 onMounted 就发 refresh=1，把服务端 60s 缓存
 *    白白旁路掉 —— 每次进页都付一次 0.45~2 秒的聚合。现在默认吃缓存，
 *    只有点「刷新」才 refresh=1；数据延迟上限就是服务端 TTL 60 秒。
 *  ② 轮询**静默**：silent=true 时不动 loading，表格不盖遮罩。
 *    原先每 30 秒整块表格闪一次 spinner，看起来像"一直在加载"。
 *  ③ 失败分支区分静默/显式：静默失败保留上一份数据，只记一条提示，
 *    不会把已有表格清空成空态。
 *
 * @param {{force?: boolean, silent?: boolean}} opts
 */
const loadData = async ({ force = false, silent = false } = {}) => {
  if (!silent) loading.value = true
  loadError.value = ''
  try {
    const summaryParams = buildScopedParams({ latestLimit: 1 })
    if (force) summaryParams.refresh = 1
    const [camRes, imgRes] = await Promise.all([
      getCameraOptions(buildScopedParams({})),
      fetchCameraSummaries(summaryParams, { force })
    ])
    rows.value = normalizeCameraRows(unwrapPage(camRes), unwrapList(imgRes))
    lastUpdated.value = new Date()
  } catch (error) {
    console.error('加载相机状态失败', error)
    if (!silent) {
      rows.value = []
      loadError.value = error?.response?.data?.message || error?.message || '请检查后端服务、数据库连接和相机状态接口。'
    }
  } finally {
    if (!silent) loading.value = false
  }
}
const refreshAll = async () => { await loadData({ force: true }) }

/**
 * 轮询只在页面可见时进行：浏览器切后台 / 用户切走页签后，
 * 30 秒一次的全量汇总查询纯粹是浪费（后端一次冷查要扫 33 万行图片表）。
 * 恢复可见时立刻补一次，保证回来看到的是新数据。
 */
const onVisibilityChange = () => {
  if (document.hidden) {
    if (timer) { window.clearInterval(timer); timer = null }
    return
  }
  if (!timer) {
    loadData({ silent: true })
    startPolling()
  }
}
/** 轮询一律静默且吃缓存：后端 60 秒内同一筛选只回源一次 */
const startPolling = () => {
  if (timer) window.clearInterval(timer)
  timer = window.setInterval(() => loadData({ silent: true }), 30000)
}

const previewTitle = computed(() => previewImageData.value ? `${previewImageData.value.cameraName || ''} - 最近图像` : '最近图像')
const openPreview = (row) => {
  previewRow.value = row
  previewImageData.value = { ...row.latestImage, imageUrl: row.latestImage?.imageUrl, cameraName: row.cameraName, cameraCode: row.cameraCode }
  previewVisible.value = true
}

/* ---- 全屏放大查看 ---- */
const zoomImages = computed(() => {
  const img = previewImageData.value
  if (!img?.imageUrl) return []
  return [{ url: img.imageUrl, name: img.fileName || '最近图像', key: img.imageId || img.fileName || 'latest' }]
})
const zoomTitle = computed(() => `${previewImageData.value?.cameraName || '相机'} - 放大查看`)
const zoomSubtitle = computed(() => {
  const img = previewImageData.value
  if (!img) return ''
  return [img.fileName, img.captureTimeText].filter(Boolean).join('  ')
})
const openZoomViewer = () => {
  if (!zoomImages.value.length) return
  zoomVisible.value = true
}

/** 相机详情入口。id 为 dim_camera.id（options 接口返回），命中不了就不显示链接。 */
const detailIdOf = (row) => {
  const n = Number(row && row.id)
  return Number.isFinite(n) && n > 0 ? n : null
}

const goDetail = (row) => {
  const id = detailIdOf(row)
  if (id) router.push(`/cameras/${id}`)
}
const goDetailFromDialog = () => {
  previewVisible.value = false
  if (previewRow.value) goDetail(previewRow.value)
}

const goImageRecords = (row) => {
  const cameraId = row.cameraCode && row.cameraCode !== '-' ? row.cameraCode : (row.cameraId || row.deviceId || '')
  router.push({
    path: '/stats/images',
    query: {
      ...(cameraId ? { cameraId } : {}),
      cameraName: row.cameraName
    }
  })
}

onMounted(() => {
  // 首屏吃服务端缓存；点「刷新」才强制回源
  loadData()
  startPolling()
  document.addEventListener('visibilitychange', onVisibilityChange)
})
watch(filterParams, () => loadData(), { deep: true })
watch(filteredRows, () => {
  const maxPage = Math.max(1, Math.ceil(filteredRows.value.length / tablePageSize.value))
  if (tablePage.value > maxPage) tablePage.value = maxPage
  if (tablePage.value < 1) tablePage.value = 1
})
watch(tablePageSize, () => { tablePage.value = 1 })
watch([searchKeyword, statusFilter, uploadFilter, abnormalFirst], () => { tablePage.value = 1 })
onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer)
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<style scoped>
/* 页面外壳已由 styles/page-shell.css 统一（2026-12-12）：
   这里只保留本页特有的表格单元格装饰，不再重复定义标题/卡片/间距。 */
.camera-status-page :deep(.el-table) { width: 100%; }
.image-link { text-decoration: none; color: var(--color-primary); font-size: 12px; font-weight: 700; padding: 6px 10px; border-radius: 8px; background: var(--color-primary-bg); white-space: nowrap; }
.toolbar-search { width: 300px; max-width: 100%; }
.toolbar-select { width: 132px; }
.table-pager { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 8px 14px; }
.pager-tip, .muted { color: var(--color-text-placeholder); font-size: 12px; }
.ok-count { color: var(--color-success); font-weight: 600; }
.defect-count, .fault-text { color: var(--color-error); font-weight: 600; }
.count-stack { display: inline-flex; flex-direction: column; gap: 1px; font-size: 12px; line-height: 1.25; }
/* 合并列的两行堆叠：上面主字段、下面次要字段，行高 1.25 让整表行高统一 */
.stack { display: inline-flex; flex-direction: column; gap: 1px; font-size: 12px; line-height: 1.25; min-width: 0; }
.stack > span, .stack > strong { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.count-strong { font-size: 13px; font-weight: 700; color: var(--color-text); font-variant-numeric: tabular-nums; }
/* 计数器归零：数字变灰 + 一行「已重置·上次 N」说明，避免误读成数据丢失 */
.count-strong.count-reset { color: var(--color-text-placeholder); }
.reset-note { font-size: 10px; line-height: 1.2; color: var(--color-warning-text); white-space: nowrap; }
/* 相机类型标签与名称同行，不额外占一行 */
.camera-name-line { display: inline-flex; align-items: center; gap: 4px; min-width: 0; }
.camera-type-tag { height: 16px; line-height: 14px; padding: 0 3px; font-size: 10px; flex-shrink: 0; }
/* 列头口径问号 */
.count-hint { color: var(--color-text-placeholder); font-size: 12px; cursor: help; margin-left: 2px; }
.sub-count { display: inline-flex; align-items: center; gap: 6px; font-size: 11px; font-weight: 600; white-space: nowrap; }
.sub-count em { font-style: normal; }
.severity-stack { display: inline-flex; flex-direction: row; gap: 3px; }
.severity-stack em { font-style: normal; padding: 1px 5px; border-radius: 999px; font-size: 12px; }
.severity-stack .high { color: var(--color-error-dark); background: var(--color-error-bg); }
.severity-stack .medium { color: var(--color-warning-text); background: var(--color-warning-bg); }
.severity-stack .low { color: var(--color-primary-active); background: var(--color-primary-lighter); }
.metric-pill { display: inline-flex; justify-content: center; min-width: 52px; padding: 2px 6px; border-radius: 999px; font-size: 12px; font-weight: 700; }
.metric-pill.is-normal { color: var(--color-success-strong); background: var(--color-success-bg); }
.metric-pill.is-warning { color: var(--color-warning-text); background: var(--color-warning-bg); }
.metric-pill.is-danger { color: var(--color-error-dark); background: var(--color-error-bg); }
.metric-pill.is-empty { color: var(--color-text-secondary); background: var(--color-bg-subtle); }
/* 心跳已离线 → 资源值是离线前快照：降饱和而不是隐藏，避免被当成实时读数 */
.resource-stack.is-stale .metric-pill { opacity: .6; }
.resource-stack.is-stale { cursor: help; }
.row-actions { display: inline-flex; align-items: center; gap: 2px; }
.row-actions :deep(.el-button) { padding: 0 2px; font-size: 12px; }
.thumb-btn { padding: 0; border: 1px solid var(--color-border); background: var(--color-bg-subtle); border-radius: 6px; width: 52px; height: 40px; cursor: zoom-in; overflow: hidden; display: inline-flex; align-items: center; justify-content: center; }
.thumb-btn:hover { border-color: var(--color-primary); }
.thumb { width: 50px; height: 38px; display: block; }
.thumb-missing { font-size: 12px; color: var(--color-text-placeholder); }
/* TEST 相机不保留图像：用中性灰标注，刻意不与「缺图」（故障语义）同色 */
.thumb-test-none { font-size: 12px; color: var(--color-text-placeholder); }
.preview-content { display: flex; flex-direction: column; gap: 14px; }
.preview-box { position: relative; min-height: 320px; max-height: 520px; border-radius: 12px; background: var(--color-text); display: flex; align-items: center; justify-content: center; overflow: hidden; }
.preview-box img { max-width: 100%; max-height: 520px; object-fit: contain; cursor: zoom-in; }
.preview-zoom { position: absolute; right: 14px; top: 12px; z-index: 3; background: rgba(255,255,255,.94); border-color: rgba(148,163,184,.6); color: var(--color-text); font-weight: 600; box-shadow: 0 4px 12px rgba(15,23,42,.2); }
.preview-zoom:hover { background: var(--color-bg-card); color: var(--color-primary); border-color: var(--color-primary); }
.preview-zoom-icon { font-size: 14px; line-height: 1; margin-right: 2px; }
.preview-empty { min-height: 320px; width: 100%; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 10px; padding: 28px; color: var(--color-text-secondary); text-align: center; background: var(--color-bg-page); }
.failure-checklist { margin: 8px 0 0; text-align: left; line-height: 1.8; }
.preview-meta { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
.preview-meta div { padding: 8px 10px; border-radius: 10px; background: var(--color-bg-page); border: 1px solid var(--color-bg-hover); min-width: 0; }
.preview-meta span { display: block; color: var(--color-text-secondary); font-size: 12px; margin-bottom: 4px; }
.preview-meta strong { display: block; color: var(--color-text); font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.preview-actions { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.preview-buttons { display: inline-flex; gap: 8px; }
.tag-pair { display: inline-flex; align-items: center; gap: 3px; }
.tag-pair :deep(.el-tag) { padding: 0 4px; }
.time-stack { display: inline-flex; flex-direction: column; gap: 1px; font-size: 12px; line-height: 1.3; }
.resource-stack { display: inline-flex; align-items: center; gap: 4px; }
.resource-stack em { font-style: normal; }
@media (max-width: 768px) { .toolbar-search, .toolbar-select { width: 100%; } .preview-meta { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
