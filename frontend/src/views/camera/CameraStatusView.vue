<template>
  <div class="camera-status-page">
    <div class="page-head">
      <div>
        <h2>相机状态</h2>
        <p>按相机汇总运行状态、资源指标、心跳与上传时效。</p>
      </div>
      <div class="head-actions">
        <router-link to="/stats/images" class="image-link">图像记录</router-link>
        <el-button type="primary" :loading="loading" @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <div class="kpi-grid">
      <el-card shadow="never" class="kpi"><span>相机总数</span><strong>{{ stats.total }}</strong></el-card>
      <!-- ★ 2026-12-12：原「运行中」取的是库里的 status 列，而该列只在心跳到达时更新，
           掉线相机永远停留在最后一次自报的 RUNNING → 页面长期"全部运行中"。
           改为按心跳判定：在线 / 离线两张卡，合计等于总数。
           「在线」按通信算，因此包含停机/待机/在线故障（它们仍能与服务器通信）；
           「离线」只含心跳超时或从未上报，设备最后一次自报的工况不予采信。 -->
      <el-card shadow="never" class="kpi success" title="心跳正常（含停机/待机/在线故障，它们仍能与服务器通信）"><span>在线</span><strong>{{ stats.online }}</strong></el-card>
      <el-card shadow="never" class="kpi danger" title="心跳超时或从未上报；设备最后一次自报的工况不予采信"><span>离线</span><strong>{{ stats.offline }}</strong></el-card>
      <el-card shadow="never" class="kpi warning"><span>上传延迟/离线</span><strong>{{ stats.uploadDelay + stats.uploadOffline }}</strong></el-card>
      <!-- 「累计图片」取自 camera-summaries，该接口不带时间参数 → 统计全部历史。
           文案必须写「累计」：曾叫「近批次」，与产线统计的时间窗口径对不上（4337 vs 2411）。 -->
      <el-card shadow="never" class="kpi" title="该相机自首次上报以来的全部图片数（不受时间窗限制）"><span>累计图片</span><strong>{{ stats.imageCount }}</strong></el-card>
    </div>

    <p class="kpi-note">「累计图片」为相机自首次上报以来的全部历史，不受「产线统计」时间范围限制。</p>
    <!-- ★ 2026-12-11：原「累计高危缺陷」卡片与随附的严重度说明已按需求删除。
         现场设备端上报的 severity 恒为 HIGH（实测近 7 天 100%），该指标等于缺陷总数、
         没有信息量；逐相机的严重度仍可在下方表格「严重度」列查看。 -->

    <el-card shadow="never" class="table-card">
      <template #header>
        <div class="card-title">
          <span>相机上传</span>
          <small>实时状态 · 资源指标 · 最近上传</small>
        </div>
      </template>

      <div class="table-toolbar">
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
      </div>

      <EmptyState v-if="loadError && !loading" type="error" title="相机状态加载失败" :text="loadError" />
      <el-table v-else :data="pagedRows" v-loading="loading" stripe border style="width: 100%">
        <!-- ★ 2026-12-11：产线列置于第一字段。数据来自 /cameras/options 的 lineName
             （后端 enrichCameraDimensions 已按 dim_production_line 填充），未配置时显示「未配置产线」。 -->
        <el-table-column label="产线" min-width="130" fixed show-overflow-tooltip>
          <template #default="{ row }"><span :class="{ muted: !row.lineName }">{{ row.lineName || '未配置产线' }}</span></template>
        </el-table-column>
        <el-table-column prop="cameraName" label="相机名称" min-width="130" fixed />
        <el-table-column prop="stationName" label="工位名称" min-width="130" />
        <el-table-column prop="cameraCode" label="相机编号" width="130" />
        <el-table-column prop="productName" label="当前检测产品" min-width="140" show-overflow-tooltip />
        <el-table-column prop="recognizeCount" label="检测总数" width="96" align="center" />
        <el-table-column label="OK数" width="86" align="center"><template #default="{ row }"><span class="ok-count">{{ row.correctCount }}</span></template></el-table-column>
        <el-table-column label="缺陷数" width="86" align="center"><template #default="{ row }"><span class="defect-count">{{ row.abnormalCount }}</span></template></el-table-column>
        <el-table-column label="运行状态" width="96" align="center"><template #default="{ row }"><el-tag :type="runStatusType(row.statusCode)" size="small">{{ runStatusText(row.statusCode) }}</el-tag></template></el-table-column>
        <el-table-column label="CPU" width="92" align="center"><template #default="{ row }"><span class="metric-pill" :class="metricClass(row.cpuUsage, 'usage')">{{ formatPercent(row.cpuUsage) }}</span></template></el-table-column>
        <el-table-column label="内存" width="92" align="center"><template #default="{ row }"><span class="metric-pill" :class="metricClass(row.memoryUsage, 'usage')">{{ formatPercent(row.memoryUsage) }}</span></template></el-table-column>
        <el-table-column label="温度" width="92" align="center"><template #default="{ row }"><span class="metric-pill" :class="metricClass(row.temperature, 'temperature')">{{ formatTemperature(row.temperature) }}</span></template></el-table-column>
        <el-table-column label="故障信息" min-width="180" show-overflow-tooltip><template #default="{ row }"><span v-if="row.errorMessage && row.errorMessage !== '-'" class="fault-text">{{ row.errorMessage }}</span><span v-else class="muted">-</span></template></el-table-column>
        <el-table-column label="心跳状态" width="96" align="center"><template #default="{ row }"><el-tag :type="timelinessType(row.heartbeatState)" size="small" :title="row.heartbeatAgeText ? '最后心跳 ' + row.heartbeatAgeText : ''">{{ timelinessText(row.heartbeatState) }}</el-tag></template></el-table-column>
        <el-table-column label="上传状态" width="96" align="center"><template #default="{ row }"><el-tag :type="timelinessType(row.uploadState)" size="small">{{ timelinessText(row.uploadState) }}</el-tag></template></el-table-column>
        <el-table-column prop="reportTime" label="最近心跳" width="160" />
        <el-table-column prop="lastUploadTime" label="最近上传" width="160" />
        <el-table-column label="图像/缺陷" width="112" align="center"><template #default="{ row }"><span class="count-stack"><span>图 {{ row.imageCount }}</span><span>缺 {{ row.defectCount }}</span></span></template></el-table-column>
        <el-table-column label="严重度" width="150" align="center"><template #default="{ row }"><span class="severity-stack"><em class="high">高 {{ row.highCount }}</em><em class="medium">中 {{ row.mediumCount }}</em><em class="low">低 {{ row.lowCount }}</em></span></template></el-table-column>
        <el-table-column label="最近图像" width="170" align="center" fixed="right"><template #default="{ row }"><div class="image-actions"><el-button v-if="row.latestImage" link type="primary" @click="openPreview(row)">查看</el-button><el-button link type="success" @click="goImageRecords(row)">图像记录</el-button></div></template></el-table-column>
        <template #empty>
          <EmptyState text="当前筛选条件下暂无相机状态数据" />
        </template>
      </el-table>

      <div class="table-pager">
        <span class="pager-tip">每页 {{ tablePageSize }} 台</span>
        <BasePagination v-model:current-page="tablePage" v-model:page-size="tablePageSize" :total="filteredRows.length" small />
      </div>
    </el-card>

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
import { getCameraOptions, getDefectImageCameraSummaries } from '@/api/camera'
import EmptyState from '@/components/EmptyState.vue'
import BasePagination from '@/components/common/BasePagination.vue'
import ImageViewer from '@/components/common/ImageViewer.vue'
import { useCameraStatusTable } from './useCameraStatusTable'
import { buildCameraSummaryIndex, countCameraNames, findCameraSummary } from '@/utils/camera-identity'

const router = useRouter()

const loading = ref(false)
const loadError = ref('')
const rows = ref([])
const recentImages = ref([])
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

const toTimeText = (value) => {
  if (!value) return ''
  if (typeof value === 'string') return value.replace('T', ' ')
  if (Array.isArray(value)) {
    const [y, m, d, hh = 0, mm = 0, ss = 0] = value
    return `${y}-${String(m).padStart(2, '0')}-${String(d).padStart(2, '0')} ${String(hh).padStart(2, '0')}:${String(mm).padStart(2, '0')}:${String(ss).padStart(2, '0')}`
  }
  return String(value)
}

const parseTime = (value) => {
  const text = toTimeText(value)
  if (!text) return null
  const date = new Date(text.replace(/-/g, '/'))
  return Number.isNaN(date.getTime()) ? null : date
}

const deriveTimeliness = (value) => {
  const date = parseTime(value)
  if (!date) return 'none'
  const diff = (Date.now() - date.getTime()) / 1000
  if (diff <= 30) return 'normal'
  if (diff <= 120) return 'delay'
  return 'offline'
}

// ★ 2026-12-12：心跳状态改由**后端下发的 onlineState 与 heartbeatAgeSeconds** 判定，
//   不再在前端另写一套 30s/120s 阈值。
//   原先前端自算、后端离线告警按 5 分钟算 —— 同一台相机可以"页面显示离线、系统不告警"，
//   也会出现"离线 4 分钟仍被算作运行"的错位。现在全系统只有一个阈值来源
//   （sys_alert_rule.camera.heartbeat-timeout.timeoutMinutes，现场 5 分钟），
//   页面拿到的就是告警用的那个判定结果。
//   保留本地兜底：老版本后端不返回该字段时仍按时间差估算，不至于显示空白。
const HEARTBEAT_NORMAL_SECONDS = 30
const deriveHeartbeatState = (item, reportTime) => {
  const onlineState = String(item.onlineState || '').toUpperCase()
  if (onlineState === 'OFFLINE') return 'offline'
  if (onlineState === 'ONLINE') {
    const age = Number(item.heartbeatAgeSeconds)
    // 在线但超过 30 秒未更新：链路仍在，显示「延迟」提示而不是「离线」
    return Number.isFinite(age) && age > HEARTBEAT_NORMAL_SECONDS ? 'delay' : 'normal'
  }
  return deriveTimeliness(reportTime)
}

// 心跳年龄 → 「N 分钟前」提示，用于离线时长显示（后端判定，前端只做格式化）
const heartbeatAgeText = (item) => {
  const age = Number(item.heartbeatAgeSeconds)
  if (!Number.isFinite(age)) return ''
  if (age < 60) return `${age} 秒前`
  if (age < 3600) return `${Math.floor(age / 60)} 分钟前`
  if (age < 86400) return `${Math.floor(age / 3600)} 小时前`
  return `${Math.floor(age / 86400)} 天前`
}

const toStatusCode = (row) => {
  // ★ 2026-12-12：在线状态**优先于**设备自报工况。
  //   库里的 status 只在心跳到达时被覆盖，设备掉线后永久冻结在最后一次自报值
  //   （现场 35 台全 RUNNING，其中 10 天前失联的 DA6560407 也显示"运行中"）。
  //   通信断了就无法断言它在运行，统一按离线显示。
  if (String(row.onlineState || '').toUpperCase() === 'OFFLINE') return 9
  if (typeof row.cameraStatus === 'number') return row.cameraStatus
  if (typeof row.cameraStatusCode === 'number') return row.cameraStatusCode
  const status = String(row.status || '').toUpperCase()
  if (status === 'RUNNING' || status === 'ONLINE') return 1
  if (status === 'STOPPED') return 0
  if (status === 'FAULT') return 2
  if (status === 'STANDBY' || status === 'PAUSED') return 3
  if (status === 'OFFLINE') return 9
  return 9
}

const severityKey = (severity) => {
  const s = String(severity || '').toUpperCase()
  if (s === 'HIGH' || s === '高' || s === '严重') return 'high'
  if (s === 'MEDIUM' || s === '中' || s === '重大') return 'medium'
  return 'low'
}
const severityText = (severity) => ({ high: '高', medium: '中', low: '低' }[severityKey(severity)] || '低')
const severityTag = (severity) => ({ high: 'danger', medium: 'warning', low: 'info' }[severityKey(severity)] || 'info')

const normalizeImage = (img) => ({
  ...img,
  captureTimeText: toTimeText(img.captureTime),
  uploadTimeText: toTimeText(img.uploadTime),
  receiveTimeText: toTimeText(img.receiveTime || img.createTime),
  createTimeText: toTimeText(img.createTime || img.receiveTime),
  sortTime: toTimeText(img.receiveTime || img.createTime || img.uploadTime || img.captureTime),
  defectCount: img.defectCount ?? (Array.isArray(img.defects) ? img.defects.length : 0),
  highCount: Number(img.highCount || 0),
  mediumCount: Number(img.mediumCount || 0),
  lowCount: Number(img.lowCount || 0)
})

// ★ 2026-11-05：相机身份匹配改为 **code-first**（详见 utils/camera-identity.js）。
//   现场 camera_name 跨产线重名（ZK54 的 CV1_Cam1/CV2_Cam1 与 ZK23 同名），
//   此前把 cameraName 也当匹配键 → ZK54 的相机拿到了 ZK23 的图片统计 →
//   「累计图片/累计高危缺陷」在"不筛选产线"时多算一整条产线（3133 变 6266）。
const imageSummaryIndex = computed(() => {
  const rows = []
  recentImages.value.forEach(summaryRow => {
    const latestImages = Array.isArray(summaryRow.latestImages) ? summaryRow.latestImages : []
    const latestImage = latestImages[0] || null
    rows.push({
      source: summaryRow,
      // ★ 必须透传身份字段：buildCameraSummaryIndex 靠 cameraCode/cameraId 建索引，
      //   不透传会导致 byCode 为空 → 所有相机都匹配不到 → 统计全变 0。
      cameraCode: summaryRow.cameraCode,
      cameraId: summaryRow.cameraId,
      deviceId: summaryRow.deviceId,
      cameraName: summaryRow.cameraName,
      latestImage,
      lastUploadTime: toTimeText(summaryRow.latestTime || latestImage?.receiveTime || latestImage?.createTime || latestImage?.uploadTime),
      sortTime: toTimeText(summaryRow.latestTime || latestImage?.receiveTime || latestImage?.createTime || latestImage?.uploadTime || latestImage?.captureTime),
      imageCount: Number(summaryRow.imageCount || 0),
      defectCount: Number(summaryRow.defectCount || 0),
      highCount: Number(summaryRow.highCount || 0),
      mediumCount: Number(summaryRow.mediumCount || 0),
      lowCount: Number(summaryRow.lowCount || 0)
    })
  })
  const index = buildCameraSummaryIndex(rows)
  return {
    byCode: index.byCode,
    byUniqueName: index.byUniqueName
  }
})

const stationLabel = (item = {}) => {
  if (item.stationLabel) return item.stationLabel
  const code = String(item.stationCode || '').trim()
  const name = String(item.stationName || item.workstationName || '').trim()
  if (code && name) {
    const lowerCode = code.toLowerCase()
    const lowerName = name.toLowerCase()
    if (lowerName === lowerCode || lowerName.startsWith(lowerCode) || lowerName.startsWith(lowerCode + '-') || lowerName.startsWith(lowerCode + '_') || lowerName.startsWith(lowerCode + '/')) return name
    return `${code} ${name}`
  }
  return name || code || '未配置工位'
}

const normalizeRows = (list) => {
  // ★ 名称唯一性必须按**相机列表**判定，而不是按 summaries 判定 ——
  //   summaries 里只有真实相机（ZK23 两台），'CV1_Cam1' 只出现 1 次会被误判为"唯一"，
  //   从而放行名称兜底 → ZK54 的同名相机又拿到 ZK23 的统计（问题依旧）。
  //   相机列表里 'CV1_Cam1' 出现 2 次（ZK54/ZK23 各一台）→ 正确判定为重名 → 不兜底。
  const nameCounts = countCameraNames(list)
  return list.map((item, index) => {
  const reportTime = toTimeText(item.reportTime || item.timestamp || item.lastHeartbeatAt)
  const cameraCode = item.cameraCode || item.deviceId || item.cameraId || '-'
  const cameraName = item.cameraName || cameraCode
  const rawDbId = Number(item.id ?? item.cameraStatusId ?? item.statusId)
  // ★ code-first 匹配：先按 code，名称仅在**两侧都唯一**时兜底
  const imageSummary = findCameraSummary(imageSummaryIndex.value, { ...item, cameraCode, cameraName }, nameCounts) || {}
  const lastUploadTime = imageSummary.lastUploadTime || toTimeText(item.lastUploadAt) || ''
  return {
    ...item,
    cameraCode,
    cameraName,
    // ★ 2026-12-11：产线列取 lineName（后端已按 dim_production_line 填充）；
    //   名称缺失时退回产线编码，都没有则留空由模板显示「未配置产线」。
    lineName: String(item.lineName || item.lineCode || '').trim(),
    stationName: stationLabel(item),
    productName: item.productName || '-',
    reportTime,
    lastUploadTime,
    latestImage: imageSummary.latestImage || null,
    statusCode: toStatusCode(item),
    recognizeCount: item.recognizeCount ?? item.totalCount ?? 0,
    correctCount: item.correctCount ?? item.okCount ?? 0,
    abnormalCount: item.abnormalCount ?? item.ngCount ?? 0,
    heartbeatState: deriveHeartbeatState(item, reportTime),
    heartbeatAgeText: heartbeatAgeText(item),
    uploadState: deriveTimeliness(lastUploadTime),
    imageCount: imageSummary.imageCount || 0,
    defectCount: imageSummary.defectCount || 0,
    highCount: imageSummary.highCount || 0,
    mediumCount: imageSummary.mediumCount || 0,
    lowCount: imageSummary.lowCount || 0,
    errorMessage: item.errorMessage || '-',
    dbSortId: Number.isFinite(rawDbId) ? rawDbId : Number.MAX_SAFE_INTEGER,
    sourceIndex: index
  }
  })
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
 * @param {boolean} force true = 跳过后端 60 秒短缓存（手动刷新 / 首次进入用）；
 *                        false = 允许命中缓存（30 秒轮询用，避免每轮都跑全量汇总聚合）
 */
const loadData = async (force = false) => {
  loading.value = true
  loadError.value = ''
  try {
    const summaryParams = buildScopedParams({ latestLimit: 1 })
    if (force) summaryParams.refresh = 1
    const [camRes, imgRes] = await Promise.all([
      getCameraOptions(buildScopedParams({})),
      getDefectImageCameraSummaries(summaryParams)
    ])
    recentImages.value = unwrapList(imgRes).map(item => ({ ...item, latestImages: Array.isArray(item.latestImages) ? item.latestImages.map(normalizeImage) : [] }))
    rows.value = normalizeRows(unwrapPage(camRes))
  } catch (error) {
    console.error('加载相机状态失败', error)
    rows.value = []
    recentImages.value = []
    loadError.value = error?.response?.data?.message || error?.message || '请检查后端服务、数据库连接和相机状态接口。'
  } finally {
    loading.value = false
  }
}
const refreshAll = async () => { await loadData(true) }

/**
 * 轮询只在页面可见时进行（2026-12-12 性能）：
 * 浏览器切到后台 / 用户切走页签后，30 秒一次的全量汇总查询纯粹是浪费
 * （后端一次冷查要扫 33 万行图片表）。恢复可见时立刻补一次，保证回来看到的是新数据。
 */
const onVisibilityChange = () => {
  if (document.hidden) {
    if (timer) { window.clearInterval(timer); timer = null }
    return
  }
  if (!timer) {
    refreshAll()
    startPolling()
  }
}
/** 轮询一律走缓存（force=false）：后端 60 秒内同一筛选只回源一次 */
const startPolling = () => {
  if (timer) window.clearInterval(timer)
  timer = window.setInterval(() => loadData(false), 30000)
}

const runStatusText = (code) => ({ 0: '停止', 1: '运行', 2: '故障', 3: '待机', 9: '离线' }[code] || '未知')
const runStatusType = (code) => ({ 0: 'info', 1: 'success', 2: 'danger', 3: 'warning', 9: 'info' }[code] || 'info')
const timelinessText = (state) => ({ normal: '正常', delay: '延迟', offline: '离线', none: '暂无' }[state] || '暂无')
const timelinessType = (state) => ({ normal: 'success', delay: 'warning', offline: 'danger', none: 'info' }[state] || 'info')
const formatPercent = (value) => value == null ? '-' : `${Number(value).toFixed(1)}%`
const formatTemperature = (value) => value == null ? '-' : `${Number(value).toFixed(1)}℃`
const metricClass = (value, type = 'usage') => {
  if (value == null || value === '') return 'is-empty'
  const num = Number(value)
  if (Number.isNaN(num)) return 'is-empty'
  if (type === 'temperature') {
    if (num > 70) return 'is-danger'
    if (num > 60) return 'is-warning'
    return 'is-normal'
  }
  if (num > 90) return 'is-danger'
  if (num > 75) return 'is-warning'
  return 'is-normal'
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
  refreshAll()
  startPolling()
  document.addEventListener('visibilitychange', onVisibilityChange)
})
watch(filterParams, () => loadData(true), { deep: true })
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
/* ===== 页面外壳基准（2026-12-12 全站统一，各 Tab 页同款）=====
   纵向 16px 间距；标题 22px；说明 13px 灰；卡片 14px 圆角 + 1px 边框 + 无阴影；
   KPI 数值 28px；表格/工具栏 12px 辅助文字。改这里之前先看其它 Tab 页是否同款。 */
.camera-status-page { display: flex; flex-direction: column; gap: 16px; }
.page-head { display: flex; justify-content: space-between; gap: 16px; align-items: flex-start; }
.page-head h2 { margin: 0 0 4px; font-size: 22px; font-weight: 700; color: var(--color-text); }
.page-head p { margin: 0; color: var(--color-text-secondary); font-size: 13px; }
.head-actions { display: flex; align-items: center; gap: 10px; }
.image-link { text-decoration: none; color: var(--color-primary); font-size: 13px; font-weight: 700; padding: 8px 12px; border-radius: 8px; background: var(--color-primary-bg); }
.kpi-grid { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 12px; }
.kpi-note { margin: -4px 0 12px; color: var(--color-text-secondary); font-size: 12px; line-height: 1.6; }
.kpi { border: 1px solid var(--color-border); border-radius: 14px; }
.kpi span { display: block; color: var(--color-text-secondary); font-size: 12px; margin-bottom: 6px; }
.kpi strong { display: block; color: var(--color-text); font-size: 28px; font-weight: 700; line-height: 1; }
.kpi.success strong, .ok-count { color: var(--color-success); }
.kpi.warning strong { color: var(--color-warning-dark); }
.kpi.danger strong, .defect-count, .fault-text { color: var(--color-error); }
.table-card { border-radius: 14px; border: 1px solid var(--color-border); }
.card-title { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
.card-title span { font-size: 14px; font-weight: 700; color: var(--color-text); }
.card-title small { color: var(--color-text-placeholder); font-size: 12px; font-weight: 400; }
.table-toolbar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
.toolbar-search { width: 360px; max-width: 100%; }
.toolbar-select { width: 142px; }
.table-pager { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding-top: 12px; }
.pager-tip, .muted { color: var(--color-text-placeholder); font-size: 12px; }
.count-stack, .severity-stack { display: inline-flex; flex-direction: column; gap: 2px; font-size: 12px; line-height: 1.25; }
.severity-stack { flex-direction: row; gap: 4px; }
.severity-stack em { font-style: normal; padding: 2px 6px; border-radius: 999px; font-size: 12px; }
.severity-stack .high { color: var(--color-error-dark); background: var(--color-error-bg); }
.severity-stack .medium { color: var(--color-warning-text); background: var(--color-warning-bg); }
.severity-stack .low { color: var(--color-primary-active); background: var(--color-primary-lighter); }
.metric-pill { display: inline-flex; justify-content: center; min-width: 58px; padding: 3px 7px; border-radius: 999px; font-size: 12px; font-weight: 700; }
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
.preview-meta div { padding: 10px 12px; border-radius: 10px; background: var(--color-bg-page); border: 1px solid var(--color-bg-hover); min-width: 0; }
.preview-meta span { display: block; color: var(--color-text-secondary); font-size: 12px; margin-bottom: 4px; }
.image-actions { display: inline-flex; align-items: center; justify-content: center; gap: 4px; }
.preview-meta strong { display: block; color: var(--color-text); font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
@media (max-width: 1280px) { .kpi-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); } .preview-meta { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 768px) { .page-head, .table-pager { flex-direction: column; align-items: stretch; } .kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } .toolbar-search, .toolbar-select { width: 100%; } }
</style>
