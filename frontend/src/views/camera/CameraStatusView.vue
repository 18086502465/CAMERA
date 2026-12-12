<template>
  <div class="page-shell camera-status-page">
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>按相机汇总运行状态、资源指标、心跳与上传时效。</p>
      </div>
      <div class="head-actions">
        <span v-if="lastUpdatedText" class="last-updated">更新于 {{ lastUpdatedText }}</span>
        <router-link to="/stats/images" class="image-link">图片记录</router-link>
        <el-button type="primary" :loading="loading" @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <!-- KPI：全站同款 .kpi-grid / .kpi-card（styles/page-shell.css）
         「在线」按通信算，包含停机/待机/在线故障；「离线」只含心跳超时或从未上报。
         「累计图片」取自 camera-summaries，不带时间参数 → 是全部历史，文案必须写「累计」。 -->
    <div class="kpi-grid">
      <div class="kpi-card">
        <span class="kpi-label">相机总数</span>
        <strong class="kpi-value">{{ stats.total }}</strong>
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
      <div class="kpi-card" title="该相机自首次上报以来的全部图片数（不受时间窗限制）">
        <span class="kpi-label">累计图片</span>
        <strong class="kpi-value">{{ stats.imageCount }}</strong>
      </div>
    </div>

    <div class="data-card">
      <div class="data-card-head">
        <span class="title">相机上传</span>
        <small class="hint">实时状态 · 资源指标 · 最近上传（每 30 秒自动更新，切到后台时暂停）</small>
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
          inactive-text="默认排序"
          @change="tablePage = 1"
        />
        <span class="toolbar-spacer" />
        <span class="pager-tip">{{ filteredRows.length }} 台符合筛选，当前第 {{ tablePage }} 页</span>
      </div>

      <EmptyState v-if="loadError && !loading" type="error" title="相机状态加载失败" :text="loadError" />
      <el-table v-else :data="pagedRows" v-loading="loading" stripe border style="width: 100%">
        <!-- 产线列置于第一字段。数据来自 /cameras/options 的 lineName
             （后端 enrichCameraDimensions 已按 dim_production_line 填充），未配置时显示「未配置产线」。 -->
        <el-table-column label="产线" min-width="110" fixed show-overflow-tooltip>
          <template #default="{ row }"><span :class="{ muted: !row.lineName }">{{ row.lineName || '未配置产线' }}</span></template>
        </el-table-column>
        <!-- 相机名称可点进详情（/cameras/:id）。row.id 来自 /cameras/options，即 dim_camera.id。 -->
        <el-table-column prop="cameraName" label="相机名称" min-width="120" fixed show-overflow-tooltip>
          <template #default="{ row }">
            <el-button v-if="detailIdOf(row)" link type="primary" class="camera-name-link" @click="goDetail(row)">{{ row.cameraName }}</el-button>
            <span v-else>{{ row.cameraName }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="stationName" label="工位名称" min-width="130" show-overflow-tooltip />
        <el-table-column prop="cameraCode" label="相机编号" width="120" />
        <el-table-column prop="productName" label="当前检测产品" min-width="112" show-overflow-tooltip />
        <el-table-column prop="recognizeCount" label="检测总数" width="92" align="right" />
        <el-table-column label="OK数" width="82" align="right"><template #default="{ row }"><span class="ok-count">{{ row.correctCount }}</span></template></el-table-column>
        <el-table-column label="缺陷数" width="82" align="right"><template #default="{ row }"><span class="defect-count">{{ row.abnormalCount }}</span></template></el-table-column>
        <el-table-column label="运行状态" width="88" align="center"><template #default="{ row }"><el-tag :type="runStatusType(row.statusCode)" size="small">{{ runStatusText(row.statusCode) }}</el-tag></template></el-table-column>
        <!-- 心跳 / 上传合并一列（2026-12-12 密度）：两个 el-tag 并排 96px，
             原两列各 82px 合计 164px，省下 68px 给后面的资源/最近图像 -->
        <el-table-column label="心跳 / 上传" width="136" align="center">
          <template #default="{ row }">
            <span class="tag-pair">
              <el-tag :type="timelinessType(row.heartbeatState)" size="small" :title="row.heartbeatAgeText ? '最后心跳 ' + row.heartbeatAgeText : ''">心 {{ timelinessText(row.heartbeatState) }}</el-tag>
              <el-tag :type="timelinessType(row.uploadState)" size="small" :title="uploadStateTip(row)">传 {{ timelinessText(row.uploadState) }}</el-tag>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="最近心跳 / 上传" width="148">
          <template #default="{ row }">
            <span class="time-stack">
              <span>{{ row.reportTime || '-' }}</span>
              <span class="muted">{{ row.lastUploadTime || '-' }}</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="图像/缺陷" width="96" align="center"><template #default="{ row }"><span class="count-stack"><span>图 {{ row.imageCount }}</span><span>缺 {{ row.defectCount }}</span></span></template></el-table-column>
        <el-table-column label="严重度" width="150" align="center"><template #default="{ row }"><span class="severity-stack"><em class="high">高 {{ row.highCount }}</em><em class="medium">中 {{ row.mediumCount }}</em><em class="low">低 {{ row.lowCount }}</em></span></template></el-table-column>
        <el-table-column label="资源 CPU/内存/温度" width="196" align="center">
          <template #default="{ row }">
            <span class="resource-stack">
              <em class="metric-pill" :class="metricClass(row.cpuUsage, 'usage')" title="CPU">{{ formatPercent(row.cpuUsage) }}</em>
              <em class="metric-pill" :class="metricClass(row.memoryUsage, 'usage')" title="内存">{{ formatPercent(row.memoryUsage) }}</em>
              <em class="metric-pill" :class="metricClass(row.temperature, 'temperature')" title="温度">{{ formatTemperature(row.temperature) }}</em>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="故障信息" min-width="170" show-overflow-tooltip><template #default="{ row }"><span v-if="row.errorMessage && row.errorMessage !== '-'" class="fault-text">{{ row.errorMessage }}</span><span v-else class="muted">-</span></template></el-table-column>
        <el-table-column label="最近图像" width="108" align="center" fixed="right">
          <template #default="{ row }">
            <div class="image-actions">
              <el-button v-if="row.latestImage" link type="primary" @click="openPreview(row)">查看</el-button>
              <el-button link type="success" @click="goImageRecords(row)">记录</el-button>
            </div>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState text="当前筛选条件下暂无相机状态数据" />
        </template>
      </el-table>

      <div class="table-pager">
        <span class="pager-tip">每页 {{ tablePageSize }} 台</span>
        <BasePagination v-model:current-page="tablePage" v-model:page-size="tablePageSize" :total="filteredRows.length" small />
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
import {
  formatPercent,
  formatTemperature,
  metricClass,
  normalizeCameraRows,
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
const zoomVisible = ref(false)
const tablePage = ref(1)
const tablePageSize = ref(10)
const searchKeyword = ref('')
const statusFilter = ref('all')
const uploadFilter = ref('all')
const abnormalFirst = ref(false)
const filterParams = inject('filterParams', ref({ factoryId: null, lineIds: [], stationIds: [] }))
let timer = null

const sameId = (a, b) => String(a ?? '') === String(b ?? '')
const { filteredRows, pagedRows, stats } = useCameraStatusTable({ rows, tablePage, tablePageSize, searchKeyword, statusFilter, uploadFilter, abnormalFirst, filterParams, sameId })

const lastUpdatedText = computed(() => lastUpdated.value
  ? `${String(lastUpdated.value.getHours()).padStart(2, '0')}:${String(lastUpdated.value.getMinutes()).padStart(2, '0')}:${String(lastUpdated.value.getSeconds()).padStart(2, '0')}`
  : '')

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
 *     原先每 30 秒整块表格闪一次 spinner，看起来像"一直在加载"。
 *  ③ 失败分支区分静默/显式：静默失败保留上一份数据，只记一条提示，
 *     不会把已有表格清空成空态。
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
  previewImageData.value = { ...row.latestImage, cameraName: row.cameraName }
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
.toolbar-search { width: 320px; max-width: 100%; }
.toolbar-select { width: 132px; }
.table-pager { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 8px 14px; }
.pager-tip, .muted { color: var(--color-text-placeholder); font-size: 12px; }
.ok-count { color: var(--color-success); font-weight: 600; }
.defect-count, .fault-text { color: var(--color-error); font-weight: 600; }
.count-stack { display: inline-flex; flex-direction: column; gap: 1px; font-size: 12px; line-height: 1.25; }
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
.image-actions { display: inline-flex; align-items: center; justify-content: center; gap: 4px; }
.tag-pair { display: inline-flex; align-items: center; gap: 3px; }
.tag-pair :deep(.el-tag) { padding: 0 4px; }
.time-stack { display: inline-flex; flex-direction: column; gap: 1px; font-size: 12px; line-height: 1.3; }
.resource-stack { display: inline-flex; align-items: center; gap: 4px; }
.resource-stack em { font-style: normal; }
@media (max-width: 768px) { .toolbar-search, .toolbar-select { width: 100%; } .preview-meta { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
