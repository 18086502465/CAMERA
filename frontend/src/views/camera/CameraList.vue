<template>
  <div class="page-shell camera-list-page">
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>相机设备台账与运行指标：与「相机在线」同一套口径（在线判定、图片/缺陷统计），点缩略图看采集图片，点详情看近 10 条。</p>
      </div>
      <div class="head-actions">
        <span v-if="lastUpdatedText" class="last-updated">更新于 {{ lastUpdatedText }}</span>
        <el-button type="primary" :loading="loading" @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <!-- ★ 2026-12-12：本页不再放「选择工厂 / 选择产线」下拉。
         全局筛选（顶栏）是本系统唯一的范围真源，页面再放一套必然出现
         「顶栏 ZK65+ZK19、页面只看 ZK65」的错位。这里只**回显**顶栏已选范围。 -->
    <div class="scope-chips">
      <span>当前范围</span>
      <span class="scope-chip" :class="{ 'is-muted': !scope.factoryName }">{{ scope.factoryName || '全部工厂' }}</span>
      <span v-for="name in scope.lineNames" :key="name" class="scope-chip">{{ name }}</span>
      <span v-if="!scope.lineNames.length" class="scope-chip is-muted">全部产线</span>
      <span v-for="name in scope.stationNames" :key="name" class="scope-chip is-muted">{{ name }}</span>
      <span class="scope-chip is-muted">共 {{ rows.length }} 台 · 在线 {{ stats.online }} · 离线 {{ stats.offline }} · 累计图片 {{ stats.imageCount }}</span>
    </div>

    <div class="data-card">
      <div class="data-toolbar">
        <el-input
          v-model="keyword"
          clearable
          class="toolbar-search"
          placeholder="搜索相机名称、设备编号、产线、工位、检测产品"
          @input="currentPage = 1"
        >
          <template #prefix><el-icon><Search /></el-icon></template>
        </el-input>
        <el-select v-model="statusFilter" class="toolbar-select" placeholder="运行状态" @change="currentPage = 1">
          <el-option label="全部状态" value="all" />
          <el-option label="运行" value="1" />
          <el-option label="故障" value="2" />
          <el-option label="停止" value="0" />
          <el-option label="待机" value="3" />
          <el-option label="离线" value="9" />
        </el-select>
        <el-select v-model="uploadFilter" class="toolbar-select" placeholder="上传状态" @change="currentPage = 1">
          <el-option label="全部上传" value="all" />
          <el-option label="正常" value="normal" />
          <el-option label="延迟" value="delay" />
          <el-option label="离线" value="offline" />
          <el-option label="暂无" value="none" />
        </el-select>
        <el-switch v-model="abnormalFirst" inline-prompt active-text="异常优先" inactive-text="台账顺序" @change="currentPage = 1" />
        <span class="toolbar-spacer" />
        <span class="pager-tip">共 {{ filteredRows.length }} 台 · 每页 {{ pageSize }}</span>
      </div>

      <EmptyState v-if="loadError && !loading" type="error" title="相机清单加载失败" :text="loadError" />
      <el-table v-else :data="pagedRows" v-loading="loading" stripe border style="width: 100%">
        <el-table-column label="产线" min-width="100" fixed show-overflow-tooltip>
          <template #default="{ row }"><span :class="{ muted: !row.lineName }">{{ row.lineName || '未配置产线' }}</span></template>
        </el-table-column>
        <el-table-column prop="cameraName" label="相机名称" min-width="118" fixed show-overflow-tooltip>
          <template #default="{ row }">
            <el-button v-if="detailIdOf(row)" link type="primary" @click="goDetail(row)">{{ row.cameraName }}</el-button>
            <span v-else>{{ row.cameraName }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="cameraCode" label="设备编号" width="118" />
        <el-table-column prop="stationName" label="工位" min-width="112" show-overflow-tooltip />
        <el-table-column prop="productName" label="当前检测产品" min-width="112" show-overflow-tooltip />
        <!-- 采集图片：缩略图**本身**就是入口（原来的「查看图片」按钮已按需求删除） -->
        <el-table-column label="采集图片" width="86" align="center">
          <template #default="{ row }">
            <button v-if="latestImageOf(row)" type="button" class="thumb-btn" title="点击查看采集图片" @click="openImage(row)">
              <el-image :src="latestImageOf(row).imageUrl" fit="cover" class="thumb" lazy>
                <template #error><span class="thumb-missing">缺图</span></template>
              </el-image>
            </button>
            <span v-else class="muted">暂无</span>
          </template>
        </el-table-column>
        <el-table-column prop="recognizeCount" label="检测总数" width="92" align="right" sortable />
        <el-table-column label="OK数" width="84" align="right" sortable :sort-method="(a, b) => a.correctCount - b.correctCount">
          <template #default="{ row }"><span class="ok-count">{{ row.correctCount }}</span></template>
        </el-table-column>
        <el-table-column label="缺陷数" width="84" align="right" sortable :sort-method="(a, b) => a.abnormalCount - b.abnormalCount">
          <template #default="{ row }"><span class="defect-count">{{ row.abnormalCount }}</span></template>
        </el-table-column>
        <el-table-column label="准确率" width="84" align="right" sortable :sort-method="(a, b) => accuracyOf(a) - accuracyOf(b)">
          <template #default="{ row }"><span :style="{ color: accuracyColor(row) }">{{ accuracyText(row) }}</span></template>
        </el-table-column>
        <el-table-column label="运行状态" width="86" align="center">
          <template #default="{ row }"><el-tag :type="runStatusType(row.statusCode)" size="small">{{ runStatusText(row.statusCode) }}</el-tag></template>
        </el-table-column>
        <!-- 与「相机在线」同款：心跳/上传合并一列、最近心跳/上传合并一列 -->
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
        <el-table-column label="图像/缺陷" width="96" align="center">
          <template #default="{ row }"><span class="count-stack"><span>图 {{ row.imageCount }}</span><span>缺 {{ row.defectCount }}</span></span></template>
        </el-table-column>
        <el-table-column label="严重度" width="148" align="center">
          <template #default="{ row }"><span class="severity-stack"><em class="high">高 {{ row.highCount }}</em><em class="medium">中 {{ row.mediumCount }}</em><em class="low">低 {{ row.lowCount }}</em></span></template>
        </el-table-column>
        <el-table-column label="操作" width="76" align="center" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="goDetail(row)">详情</el-button>
          </template>
        </el-table-column>
        <template #empty><EmptyState text="当前筛选条件下暂无相机" /></template>
      </el-table>

      <div class="table-pager">
        <span class="pager-tip">每页 {{ pageSize }} 台 · 共 {{ filteredRows.length }} 台</span>
        <BasePagination v-model:current-page="currentPage" v-model:page-size="pageSize" :total="filteredRows.length" :page-sizes="[10, 20, 50]" small />
      </div>
    </div>

    <!-- 采集图片预览：点缩略图直接看大图 + 拍摄时间；需要看近 10 条就点「详情」 -->
    <el-dialog v-model="imageVisible" :title="imageTitle" width="760px" destroy-on-close>
      <div v-if="currentImage" class="image-preview">
        <el-image :src="currentImage.imageUrl" fit="contain" class="image-big" :preview-src-list="[currentImage.imageUrl]" preview-teleported />
        <div class="image-meta">
          <div><span>文件名</span><strong>{{ currentImage.fileName || '-' }}</strong></div>
          <div><span>拍摄时间</span><strong>{{ currentImage.captureTimeText || '-' }}</strong></div>
          <div><span>上传时间</span><strong>{{ currentImage.uploadTimeText || '-' }}</strong></div>
          <div><span>缺陷数</span><strong>{{ currentImage.defectCount || 0 }}</strong></div>
        </div>
        <div class="image-actions">
          <span class="muted">该相机近 10 条采集图片可在详情页查看</span>
          <el-button type="primary" size="small" @click="goDetailFromDialog">查看近 10 条</el-button>
        </div>
      </div>
      <EmptyState v-else text="该相机暂无采集图片" />
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { Search } from '@element-plus/icons-vue'
import { getCameraOptions } from '@/api/camera'
import EmptyState from '@/components/EmptyState.vue'
import BasePagination from '@/components/common/BasePagination.vue'
import { useCameraStatusTable } from './useCameraStatusTable'
import { usePageTitle } from '@/composables/usePageTitle'
import { fetchCameraSummaries } from '@/utils/summary-memo'
import { ELEMENT } from '@/styles/chart-palette'
import {
  normalizeCameraRows,
  runStatusText,
  runStatusType,
  severityTag,
  timelinessText,
  timelinessType,
  uploadStateTip
} from '@/utils/camera-rows'

const router = useRouter()
const { title: pageTitle } = usePageTitle('相机清单')

const rows = ref([])
const loading = ref(false)
const loadError = ref('')
const lastUpdated = ref(null)
const keyword = ref('')
const statusFilter = ref('all')
const uploadFilter = ref('all')
const abnormalFirst = ref(false)
const currentPage = ref(1)
const pageSize = ref(20)
const imageVisible = ref(false)
const currentImage = ref(null)
const currentRow = ref(null)
const filterParams = inject('filterParams', ref({ factoryId: null, lineIds: [], stationIds: [] }))
const filterLabels = inject('filterLabels', ref({ factoryName: '', lineNames: [], stationNames: [] }))
let timer = null

const scope = computed(() => ({
  factoryName: filterLabels.value?.factoryName || '',
  lineNames: filterLabels.value?.lineNames || [],
  stationNames: filterLabels.value?.stationNames || []
}))

const sameId = (a, b) => String(a ?? '') === String(b ?? '')
const { filteredRows, pagedRows, stats } = useCameraStatusTable({
  rows, tablePage: currentPage, tablePageSize: pageSize,
  searchKeyword: keyword, statusFilter, uploadFilter, abnormalFirst, filterParams, sameId
})

const lastUpdatedText = computed(() => lastUpdated.value
  ? `${String(lastUpdated.value.getHours()).padStart(2, '0')}:${String(lastUpdated.value.getMinutes()).padStart(2, '0')}:${String(lastUpdated.value.getSeconds()).padStart(2, '0')}`
  : '')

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

const latestImageOf = (row) => (row.latestImage && row.latestImage.imageUrl ? row.latestImage : null)
const detailIdOf = (row) => {
  const n = Number(row && row.id)
  return Number.isFinite(n) && n > 0 ? n : null
}
const goDetail = (row) => {
  const id = detailIdOf(row)
  if (id) router.push(`/cameras/${id}`)
}
const goDetailFromDialog = () => {
  imageVisible.value = false
  if (currentRow.value) goDetail(currentRow.value)
}
const openImage = (row) => {
  currentRow.value = row
  currentImage.value = latestImageOf(row)
  imageVisible.value = true
}
const imageTitle = computed(() => {
  const name = currentRow.value?.cameraName || '相机'
  return `${name} · 采集图片`
})

/**
 * 加载：与「相机在线」同源（/cameras/options + /defect-images/camera-summaries），
 * 因此同一台相机在两页的在线状态、图片数、缺陷数完全一致。
 * 进页吃缓存，刷新才 force 回源。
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
  } catch (e) {
    console.error('加载相机清单失败', e)
    if (!silent) {
      rows.value = []
      loadError.value = e?.response?.data?.message || e?.message || '请检查后端服务与数据库连接。'
    }
  } finally {
    if (!silent) loading.value = false
  }
}
const refreshAll = () => loadData({ force: true })

const startPolling = () => {
  if (timer) window.clearInterval(timer)
  timer = window.setInterval(() => {
    if (!document.hidden) loadData({ silent: true })
  }, 60000)
}

onMounted(() => {
  loadData()
  startPolling()
})
onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer)
})
watch(filterParams, () => { currentPage.value = 1; loadData() }, { deep: true })
watch(filteredRows, () => {
  const maxPage = Math.max(1, Math.ceil(filteredRows.value.length / pageSize.value))
  if (currentPage.value > maxPage) currentPage.value = maxPage
  if (currentPage.value < 1) currentPage.value = 1
})
watch(pageSize, () => { currentPage.value = 1 })
</script>

<style scoped>
.toolbar-search { width: 320px; max-width: 100%; }
.toolbar-select { width: 132px; }
.table-pager { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 8px 14px; }
.pager-tip, .muted { color: var(--color-text-placeholder); font-size: 12px; }
.ok-count { color: var(--color-success); font-weight: 600; }
.defect-count { color: var(--color-error); font-weight: 600; }
.count-stack { display: inline-flex; flex-direction: column; gap: 1px; font-size: 12px; line-height: 1.25; }
.tag-pair { display: inline-flex; align-items: center; gap: 3px; }
.tag-pair :deep(.el-tag) { padding: 0 4px; }
.time-stack { display: inline-flex; flex-direction: column; gap: 1px; font-size: 12px; line-height: 1.3; }
.severity-stack { display: inline-flex; flex-direction: row; gap: 3px; }
.severity-stack em { font-style: normal; padding: 1px 5px; border-radius: 999px; font-size: 12px; }
.severity-stack .high { color: var(--color-error-dark); background: var(--color-error-bg); }
.severity-stack .medium { color: var(--color-warning-text); background: var(--color-warning-bg); }
.severity-stack .low { color: var(--color-primary-active); background: var(--color-primary-lighter); }
.thumb-btn { padding: 0; border: 1px solid var(--color-border); background: var(--color-bg-subtle); border-radius: 6px; width: 52px; height: 40px; cursor: zoom-in; overflow: hidden; display: inline-flex; align-items: center; justify-content: center; }
.thumb-btn:hover { border-color: var(--color-primary); }
.thumb { width: 50px; height: 38px; display: block; }
.thumb-missing { font-size: 12px; color: var(--color-text-placeholder); }
.image-preview { display: flex; flex-direction: column; gap: 12px; }
.image-big { width: 100%; max-height: 460px; background: var(--color-viewer-bg); border-radius: 10px; cursor: zoom-in; }
.image-meta { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
.image-meta div { padding: 8px 10px; border-radius: 10px; background: var(--color-bg-page); border: 1px solid var(--color-bg-hover); min-width: 0; }
.image-meta span { display: block; font-size: 12px; color: var(--color-text-secondary); margin-bottom: 4px; }
.image-meta strong { display: block; font-size: 13px; color: var(--color-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.image-actions { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
@media (max-width: 768px) { .toolbar-search, .toolbar-select { width: 100%; } .image-meta { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
