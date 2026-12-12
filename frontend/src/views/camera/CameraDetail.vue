<template>
  <div class="page-shell camera-detail-page">
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p v-if="camera.id">{{ camera.name }} · {{ camera.line || '未配置产线' }} · {{ camera.station || '未配置工位' }} · {{ camera.cameraCode || '-' }}</p>
        <p v-else>加载中…</p>
      </div>
      <div class="head-actions">
        <el-button @click="goBack">返回</el-button>
        <el-button type="primary" :loading="loading" @click="loadAll(true)">刷新</el-button>
      </div>
    </div>

    <EmptyState v-if="loadError" type="error" title="相机详情加载失败" :text="loadError" />

    <template v-else>
      <!-- 运行状态：判定口径与「相机在线」完全一致（后端 onlineState + heartbeatAgeSeconds） -->
      <div class="kpi-grid">
        <div class="kpi-card" :class="statusKpiClass">
          <span class="kpi-label">运行状态</span>
          <strong class="kpi-value">{{ runStatusText(camera.statusCode) }}</strong>
        </div>
        <div class="kpi-card" :class="heartbeatKpiClass">
          <span class="kpi-label">心跳</span>
          <strong class="kpi-value">{{ timelinessText(camera.heartbeatState) }}</strong>
          <span v-if="row.heartbeatAgeText" class="kpi-unit">{{ row.heartbeatAgeText }}</span>
        </div>
        <div class="kpi-card" :class="uploadKpiClass">
          <span class="kpi-label">上传</span>
          <strong class="kpi-value" :title="uploadStateTip(camera)">{{ timelinessText(camera.uploadState) }}</strong>
        </div>
        <div class="kpi-card">
          <span class="kpi-label">检测总数</span>
          <strong class="kpi-value">{{ camera.recognizeCount }}</strong>
        </div>
        <div class="kpi-card is-success">
          <span class="kpi-label">OK 数</span>
          <strong class="kpi-value">{{ camera.correctCount }}</strong>
        </div>
        <div class="kpi-card is-danger">
          <span class="kpi-label">缺陷数</span>
          <strong class="kpi-value">{{ camera.abnormalCount }}</strong>
        </div>
        <div class="kpi-card">
          <span class="kpi-label">准确率</span>
          <strong class="kpi-value">{{ accuracyText }}<span class="kpi-unit">%</span></strong>
        </div>
        <div class="kpi-card">
          <span class="kpi-label">累计图片</span>
          <strong class="kpi-value">{{ summary.imageCount }}</strong>
        </div>
      </div>

      <div class="detail-grid">
        <div class="data-card">
          <div class="data-card-head"><span class="title">设备信息</span><small class="hint">来自 dim_camera / camera_status</small></div>
          <div class="data-card-body">
            <el-descriptions :column="2" size="small" border>
              <el-descriptions-item label="相机名称">{{ camera.name }}</el-descriptions-item>
              <el-descriptions-item label="设备编号">{{ camera.cameraCode || '-' }}</el-descriptions-item>
              <el-descriptions-item label="所属工厂">{{ camera.factoryName || '-' }}</el-descriptions-item>
              <el-descriptions-item label="所属产线">{{ camera.line || '-' }}</el-descriptions-item>
              <el-descriptions-item label="所属工位">{{ camera.station || '-' }}</el-descriptions-item>
              <el-descriptions-item label="设备类型">{{ camera.cameraType || '-' }}</el-descriptions-item>
              <el-descriptions-item label="当前检测产品">{{ camera.productName || '-' }}</el-descriptions-item>
              <el-descriptions-item label="最后心跳">{{ camera.lastHeartbeat || '--' }}</el-descriptions-item>
              <el-descriptions-item label="CPU">{{ formatPercent(camera.cpuUsage) }}</el-descriptions-item>
              <el-descriptions-item label="内存">{{ formatPercent(camera.memoryUsage) }}</el-descriptions-item>
              <el-descriptions-item label="温度">{{ formatTemperature(camera.temperature) }}</el-descriptions-item>
              <el-descriptions-item label="故障信息">{{ camera.errorMessage && camera.errorMessage !== '-' ? camera.errorMessage : '-' }}</el-descriptions-item>
            </el-descriptions>
            <div class="severity-row">
              <span class="label">缺陷严重度</span>
              <span class="severity-stack">
                <em class="high">高 {{ summary.highCount }}</em>
                <em class="medium">中 {{ summary.mediumCount }}</em>
                <em class="low">低 {{ summary.lowCount }}</em>
              </span>
              <span class="muted">最近上传 {{ camera.lastUploadTime || '-' }}</span>
            </div>
          </div>
        </div>

        <div class="data-card">
          <div class="data-card-head">
            <span class="title">近 10 条采集图片</span>
            <small class="hint">点任意一张看大图，左右键切换；共 {{ images.length }} 条</small>
          </div>
          <div class="data-card-body">
            <div v-if="images.length" class="image-grid">
              <button
                v-for="(img, idx) in images"
                :key="img.imageId || img.fileName || idx"
                type="button"
                class="image-cell"
                :title="img.fileName"
                @click="openViewer(idx)"
              >
                <el-image :src="img.imageUrl" fit="cover" class="image-thumb" lazy>
                  <template #error><span class="thumb-missing">图片文件缺失</span></template>
                </el-image>
                <span class="image-time">{{ shortTime(img.captureTimeText || img.createTimeText) }}</span>
                <span v-if="img.defectCount" class="image-defects">缺 {{ img.defectCount }}</span>
              </button>
            </div>
            <EmptyState v-else :text="loading ? '加载中…' : '该相机暂无采集图片（图片文件可能未入库或已归档）'" />
          </div>
        </div>
      </div>
    </template>

    <ImageViewer
      :visible="viewerVisible"
      :index="viewerIndex"
      :images="viewerImages"
      :title="viewerTitle"
      :subtitle="viewerSubtitle"
      @update:visible="viewerVisible = $event"
      @update:index="viewerIndex = $event"
    />
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import EmptyState from '@/components/EmptyState.vue'
import ImageViewer from '@/components/common/ImageViewer.vue'
import { getCameraDetail } from '@/api/camera'
import { usePageTitle } from '@/composables/usePageTitle'
import { fetchCameraSummaries } from '@/utils/summary-memo'
import {
  deriveUploadState,
  formatPercent,
  formatTemperature,
  normalizeImage,
  runStatusText,
  stationLabel,
  timelinessText,
  uploadStateTip,
  toTimeText,
  toStatusCode
} from '@/utils/camera-rows'

const route = useRoute()
const router = useRouter()
const { title: pageTitle } = usePageTitle('相机详情')

const cameraId = Number(route.params.id)
const loading = ref(false)
const loadError = ref('')
const row = ref({})
const summary = ref({ imageCount: 0, defectCount: 0, highCount: 0, mediumCount: 0, lowCount: 0 })
const images = ref([])
const viewerVisible = ref(false)
const viewerIndex = ref(0)

/**
 * 相机对象。
 * ★ 这里不再"拉全量列表再本地 find"，而是走单台详情端点；
 *   随机生成的假趋势图（Math.random）也一并删掉了 —— 生产页面上
 *   假数据比没有数据更危险（会被人当成真实产量拿去做决策）。
 */
const camera = computed(() => ({
  id: cameraId,
  name: row.value.cameraName || row.value.cameraCode || `CAM-${cameraId}`,
  cameraCode: row.value.cameraCode || '',
  factoryName: row.value.factoryName || '',
  line: row.value.lineName || row.value.lineCode || '',
  station: stationLabel(row.value),
  cameraType: row.value.cameraType || '',
  productName: row.value.productName || '',
  statusCode: toStatusCode(row.value),
  heartbeatState: row.value.onlineState
    ? String(row.value.onlineState).toUpperCase() === 'OFFLINE'
      ? 'offline'
      : (Number(row.value.heartbeatAgeSeconds) > 30 ? 'delay' : 'normal')
    : 'none',
  // 上传时效与列表页同口径：与该相机自身节奏比（P90/P99 由后端每 30 分钟学习）
  expectedUploadP90Seconds: Number(row.value.expectedUploadP90Seconds) || 0,
  expectedUploadP99Seconds: Number(row.value.expectedUploadP99Seconds) || 0,
  uploadState: deriveUploadState(row.value.lastUploadAt, {
    p90: Number(row.value.expectedUploadP90Seconds) || 0,
    p99: Number(row.value.expectedUploadP99Seconds) || 0
  }),
  cpuUsage: row.value.cpuUsage ?? null,
  memoryUsage: row.value.memoryUsage ?? null,
  temperature: row.value.temperature ?? null,
  lastHeartbeat: toTimeText(row.value.lastHeartbeatAt || row.value.reportTime) || '--',
  lastUploadTime: toTimeText(row.value.lastUploadAt),
  errorMessage: row.value.errorMessage || '-',
  recognizeCount: Number(row.value.recognizeCount ?? row.value.totalCount ?? 0),
  correctCount: Number(row.value.correctCount ?? row.value.okCount ?? 0),
  abnormalCount: Number(row.value.abnormalCount ?? row.value.ngCount ?? 0)
}))

const accuracyText = computed(() => {
  const total = camera.value.recognizeCount
  if (!total) return '0.0'
  return (camera.value.correctCount / total * 100).toFixed(1)
})

const statusKpiClass = computed(() => ({ 1: '', 2: 'is-danger', 3: 'is-warning', 9: 'is-danger' }[camera.value.statusCode] || ''))
const heartbeatKpiClass = computed(() => ({ normal: 'is-success', delay: 'is-warning', offline: 'is-danger' }[camera.value.heartbeatState] || ''))
const uploadKpiClass = computed(() => ({ normal: 'is-success', delay: 'is-warning', offline: 'is-danger' }[camera.value.uploadState] || ''))

const shortTime = (text) => {
  const s = String(text || '')
  // "2026-12-12 19:07:18" → "12-12 19:07"
  const m = s.match(/^\d{4}-(\d{2}-\d{2})[ T](\d{2}:\d{2})/)
  return m ? `${m[1]} ${m[2]}` : (s || '-')
}

const unwrapObj = (res) => res?.data?.data ?? res?.data ?? null
const unwrapList = (res) => {
  const data = res?.data?.data ?? res?.data ?? []
  return Array.isArray(data) ? data : []
}

const loadAll = async (force = false) => {
  loading.value = true
  loadError.value = ''
  try {
    const detailRes = await getCameraDetail(cameraId)
    row.value = unwrapObj(detailRes) || {}
    const code = row.value.cameraCode
    if (code) {
      const params = { latestLimit: 10, cameraId: code }
      if (force) params.refresh = 1
      const sumRes = await fetchCameraSummaries(params, { force })
      const list = unwrapList(sumRes)
      const hit = list[0] || null
      summary.value = hit
        ? {
            imageCount: Number(hit.imageCount || 0),
            defectCount: Number(hit.defectCount || 0),
            highCount: Number(hit.highCount || 0),
            mediumCount: Number(hit.mediumCount || 0),
            lowCount: Number(hit.lowCount || 0)
          }
        : { imageCount: 0, defectCount: 0, highCount: 0, mediumCount: 0, lowCount: 0 }
      images.value = (hit?.latestImages || []).map(normalizeImage).filter((im) => im.imageUrl)
    }
  } catch (e) {
    console.error('加载相机详情失败', e)
    loadError.value = e?.response?.data?.message || e?.message || '请检查相机详情接口与图片汇总接口。'
  } finally {
    loading.value = false
  }
}

const viewerImages = computed(() => images.value.map((im) => ({
  url: im.imageUrl,
  name: im.fileName || '采集图片',
  key: im.imageId || im.fileName
})))
const viewerTitle = computed(() => `${camera.value.name} · 采集图片`)
const viewerSubtitle = computed(() => {
  const im = images.value[viewerIndex.value]
  if (!im) return ''
  return [im.fileName, im.captureTimeText, im.defectCount ? `缺陷 ${im.defectCount}` : ''].filter(Boolean).join('  ')
})
const openViewer = (idx) => {
  viewerIndex.value = idx
  viewerVisible.value = true
}

const goBack = () => {
  if (window.history.length > 1) router.back()
  else router.push('/camera-status')
}

onMounted(() => loadAll(true))
</script>

<style scoped>
.detail-grid { display: grid; grid-template-columns: minmax(0, 1.05fr) minmax(0, 1fr); gap: 14px; align-items: start; }
.severity-row { display: flex; align-items: center; gap: 12px; margin-top: 10px; font-size: 12px; color: var(--color-text-secondary); }
.severity-row .label { font-weight: 600; color: var(--color-text-regular); }
.severity-stack { display: inline-flex; gap: 4px; }
.severity-stack em { font-style: normal; padding: 1px 6px; border-radius: 999px; font-size: 12px; }
.severity-stack .high { color: var(--color-error-dark); background: var(--color-error-bg); }
.severity-stack .medium { color: var(--color-warning-text); background: var(--color-warning-bg); }
.severity-stack .low { color: var(--color-primary-active); background: var(--color-primary-lighter); }
.muted { color: var(--color-text-placeholder); font-size: 12px; }
.image-grid { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 8px; }
.image-cell { position: relative; padding: 0; border: 1px solid var(--color-border); border-radius: 8px; overflow: hidden; background: var(--color-bg-subtle); cursor: zoom-in; aspect-ratio: 4 / 3; }
.image-cell:hover { border-color: var(--color-primary); box-shadow: 0 2px 8px rgba(37,99,235,.18); }
.image-thumb { width: 100%; height: 100%; display: block; }
.thumb-missing { display: flex; align-items: center; justify-content: center; width: 100%; height: 100%; font-size: 12px; color: var(--color-text-placeholder); background: var(--color-bg-page); }
.image-time { position: absolute; left: 0; right: 0; bottom: 0; padding: 1px 4px; font-size: 11px; color: var(--color-white); background: linear-gradient(to top, rgba(15,23,42,.78), rgba(15,23,42,0)); text-align: left; }
.image-defects { position: absolute; right: 3px; top: 3px; padding: 0 4px; border-radius: 4px; font-size: 11px; color: var(--color-white); background: rgba(220,38,38,.86); }
@media (max-width: 1280px) { .detail-grid { grid-template-columns: 1fr; } .image-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); } }
@media (max-width: 768px) { .image-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
</style>
