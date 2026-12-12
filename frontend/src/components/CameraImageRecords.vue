<template>
  <section class="image-records" :class="{ embedded }">
    <div v-if="!embedded" class="page-header page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>按相机聚合缺陷图片，默认展示近 30 天；展开相机可按库分页查历史。</p>
      </div>
      <span class="range-badge">{{ rangeText }}</span>
    </div>
    <div v-else class="section-header">
      <div>
        <h3>{{ title }}</h3>
        <p>复用图像记录能力，展示最近缺陷图、严重度和缺陷框明细。</p>
      </div>
      <router-link v-if="showMoreLink" to="/stats/images" class="more-link">进入图像记录</router-link>
    </div>

    <!-- 筛选区重构（2026-12-12）：
         原先是「页头右侧一个只读徽标 + 一行挤 6 个控件」，两个问题：
         ① 从相机在线跳进来时那个「当前筛选：相机 XXX」既不能取消也不能更换，
            与工具栏构成两套筛选机制，用户不知道哪个说了算；
         ② 一行塞下 搜索框+3 下拉+双日历+2 按钮，1080 视口下日历被压扁、按钮换行。
         现在改成：范围行（相机/关键字/时间）+ 属性行（严重度/类型/分辨率/动作/统计），
         已选条件统一落到下方 chips，每个 chip 自带取消，相机维度可换可加。 -->
    <div v-if="!embedded" class="records-toolbar">
      <div class="filter-row filter-row--scope">
        <el-select
          v-model="selectedCameraCodes"
          multiple
          collapse-tags
          collapse-tags-tooltip
          filterable
          clearable
          class="camera-select"
          placeholder="全部相机（可多选）"
          :multiple-limit="8"
          @change="onCameraFilterChange"
        >
          <el-option v-for="opt in cameraOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </el-select>
        <el-input
          v-model="searchKeyword"
          clearable
          class="image-search"
          placeholder="搜索工位、文件名、缺陷类型"
          @keyup.enter="loadData"
          @clear="loadData"
        />
        <el-date-picker
          v-model="dateRange"
          type="daterange"
          range-separator="至"
          start-placeholder="开始日期"
          end-placeholder="结束日期"
          value-format="YYYY-MM-DD"
          :shortcuts="dateShortcuts"
          :clearable="false"
          unlink-panels
          class="date-range"
          @change="loadData"
        />
      </div>

      <div class="filter-row filter-row--attr">
        <el-select v-model="imageFilters.severity" clearable placeholder="严重度" class="filter-sev" @change="loadData">
          <el-option
            v-for="opt in severityOptions"
            :key="opt.value"
            :label="opt.count ? `${opt.label}（${opt.count}）` : `${opt.label}（当前无）`"
            :value="opt.value"
            :disabled="!opt.count"
          />
        </el-select>
        <el-select v-model="imageFilters.defectType" clearable filterable placeholder="缺陷类型" class="filter-type" @change="loadData">
          <el-option v-for="t in defectTypeOptions" :key="t.defectType" :label="`${t.defectType}（${t.imageCount}）`" :value="t.defectType" />
        </el-select>
        <el-select v-model="imageFilters.resolution" clearable placeholder="分辨率" class="filter-res" @change="loadData">
          <el-option v-for="r in resolutionOptions" :key="r.resolution" :label="`${r.resolution}（${r.imageCount}）`" :value="r.resolution" />
        </el-select>
        <div class="toolbar-actions">
          <el-button type="primary" plain @click="loadData">查询</el-button>
          <el-button @click="resetImageFilters">重置</el-button>
        </div>
        <div class="toolbar-summary">
          <span>相机 {{ shownCameraCount }} 台</span>
          <span>图片 {{ filteredImageCount }} 张</span>
        </div>
      </div>

      <div v-if="activeChips.length" class="filter-chips">
        <span class="chips-label">已选条件</span>
        <span
          v-for="chip in activeChips"
          :key="chip.key"
          class="filter-chip"
          :class="{ 'is-readonly': chip.readonly }"
        >
          {{ chip.label }}
          <button
            v-if="!chip.readonly"
            type="button"
            class="chip-x"
            :title="`移除「${chip.label}」`"
            @click="removeChip(chip)"
          >×</button>
        </span>
        <button v-if="hasRemovableChip" type="button" class="chip-clear" @click="resetImageFilters">清空条件</button>
      </div>
    </div>

    <el-alert
      v-if="historyQueryHint"
      type="info"
      :closable="false"
      show-icon
      title="查询范围包含 31 天前的历史数据：将自动查询月度归档表，结果可能较慢（默认查询近一个月为毫秒级）"
      class="history-query-hint"
    />

    <EmptyState v-if="loading" type="loading" title="图像记录加载中" text="正在加载相机和缺陷图片，请稍候" />

    <!-- v-if 链必须连续，故把「收窄提示 + 列表 + 空态」包进同一个 template -->
    <template v-else>
    <!-- 收窄提示（2026-12-12）：
         缺陷类型/分辨率/严重度/关键字是**行级**条件，只作用于图片。
         它们生效后，/cameras/options 仍返回全部 35 台相机，于是列表摊开 35 张卡片，
         命中那 2 台被埋在下面几屏 —— 用户看到的全是「共 0 张」，自然会问「这筛选项是不是无效」。
         实测：缺陷类型「左右贴反包」命中 2 台 62841 张，但前 5 屏全是 0 张的空卡片。
         现在行级条件生效时默认只留有匹配记录的相机，并显式告知隐藏了多少台。 -->
    <div v-if="rowLevelFilterActive && hiddenCount > 0" class="match-hint">
      <span class="match-hint-main">
        {{ matchedCameras.length
          ? `已收窄：${matchedCameras.length} 台相机在当前条件下有记录`
          : '当前条件下没有任何相机命中' }}
      </span>
      <span class="match-hint-sub">其余 {{ hiddenCount }} 台无匹配记录，已隐藏</span>
      <button type="button" class="match-hint-toggle" @click="showAllCameras = !showAllCameras">
        {{ showAllCameras ? '只看有记录的' : '显示全部相机' }}
      </button>
    </div>

    <el-row :gutter="16" v-if="displayCameras.length > 0">
      <el-col :xs="24" :md="24" v-for="cam in displayCameras" :key="cam.id" class="cam-col">
        <div class="cam-card">
          <div class="cam-hd" @click="toggleExpand(cam)">
            <div class="cam-hd-left">
              <span class="cam-status" :class="`st-${cam.statusKey}`"><span class="st-dot" />{{ cam.statusName }}</span>
              <strong class="cam-name">{{ cam.name }}</strong>
              <!-- ★ 2026-11-20：相机身份与归属要一次看全 ——
                   相机编号（camera_code，唯一标识）、工位、产线、工厂。
                   之前只有「名称 + 工位」，且工位因后端未填充而显示「未配置工位」。 -->
              <span v-if="cam.cameraCode" class="cam-code" :title="`相机编号 ${cam.cameraCode}`">{{ cam.cameraCode }}</span>
              <span class="cam-dim" :title="`工位：${cam.station}`">工位 {{ cam.station }}</span>
              <span v-if="cam.lineName" class="cam-dim" :title="`产线：${cam.lineName}`">产线 {{ cam.lineName }}</span>
              <span v-if="cam.factoryName" class="cam-dim" :title="`工厂：${cam.factoryName}`">工厂 {{ cam.factoryName }}</span>
            </div>
            <div class="cam-hd-right">
              <span class="severity-pill high">高 {{ cam.highCount }}</span>
              <span class="severity-pill medium">中 {{ cam.mediumCount }}</span>
              <span class="severity-pill low">低 {{ cam.lowCount }}</span>
              <span class="image-total">共 {{ cam.historyTotal }} 张</span>
              <span class="cam-expand-icon">{{ isExpanded(cam.id) ? '收起' : '展开' }}</span>
            </div>
          </div>

          <div class="cam-body">
            <!-- ★ 2026-12-11 版式精简：0 张的相机原来也铺 5 个空占位框（35 台里占一半），
                 整页被撑出大量空白。现在无图时压成一行说明，有图才铺缩略图。 -->
            <template v-if="hasThumb(cam)">
              <div class="thumb-label">最近 5 张有效缺陷图</div>
              <div class="thumb-row">
                <div v-for="(img, i) in cam.recentImages" :key="img.imageId || i" class="thumb-item" @click="previewImage(cam, img)" :title="imageTitle(img)">
                  <div class="thumb-img-wrap">
                    <img v-if="img.imageUrl && !isInvalidImage(img)" :src="img.imageUrl" alt="缺陷图" @error="markImageError(img)" />
                    <div v-else class="thumb-placeholder invalid">{{ img.imageUrl ? '加载失败' : '无图' }}</div>
                    <span class="thumb-severity" :class="severityKey(img.mainSeverity)">{{ severityText(img.mainSeverity) }}</span>
                  </div>
                </div>
                <div v-for="n in emptyThumbCount(cam)" :key="`empty-${cam.id}-${n}`" class="thumb-item empty">
                  <div class="thumb-img-wrap empty-thumb">—</div>
                </div>
              </div>
            </template>
            <div v-else class="thumb-none">
              暂无有效缺陷图<span v-if="cam.historyTotal">（历史 {{ cam.historyTotal }} 张均无可用图片）</span>
            </div>
          </div>

          <div v-show="isExpanded(cam.id)" class="cam-history">
            <div class="history-divider" />
            <div class="history-title">历史记录 <span>共 {{ cam.historyTotal }} 条</span></div>
            <el-table :data="historyPageRows(cam)" size="small" stripe class="hist-table">
              <!-- 相机级字段（整卡恒定）：放最前，便于截图/导出后仍能对应到具体设备 -->
              <el-table-column label="相机编号" width="110" show-overflow-tooltip>
                <template #default>{{ cam.cameraCode || '-' }}</template>
              </el-table-column>
              <!-- 当前检测产品 = 该相机心跳上报的当前值，属相机级快照；历史图片当时的产品未落库 -->
              <el-table-column label="当前检测产品" width="150" show-overflow-tooltip>
                <template #default>{{ cam.productName || '-' }}</template>
              </el-table-column>
              <el-table-column label="图片" width="76">
                <template #default="{ row }">
                  <div class="hist-thumb" @click="previewImage(cam, row)">
                    <img v-if="row.imageUrl && !isInvalidImage(row)" :src="row.imageUrl" alt="缺陷图" @error="markImageError(row)" />
                    <span v-else>加载失败</span>
                  </div>
                </template>
              </el-table-column>
              <el-table-column prop="fileName" label="文件名" min-width="170" show-overflow-tooltip />
              <el-table-column label="缺陷类型" min-width="120" show-overflow-tooltip>
                <template #default="{ row }">
                  <span v-if="row.defectTypeText">{{ row.defectTypeText }}</span>
                  <span v-else class="cell-empty">-</span>
                </template>
              </el-table-column>
              <el-table-column label="分辨率" width="100">
                <template #default="{ row }">
                  <span v-if="row.resolutionText">{{ row.resolutionText }}</span>
                  <span v-else class="cell-empty">-</span>
                </template>
              </el-table-column>
              <el-table-column label="大小" width="90" align="right">
                <template #default="{ row }">
                  <span v-if="row.fileSizeText">{{ row.fileSizeText }}</span>
                  <span v-else class="cell-empty">-</span>
                </template>
              </el-table-column>
              <el-table-column prop="captureTimeText" label="拍摄时间" width="160" />
              <!-- 延迟 = 服务器接收时间 - 设备拍摄时间。跨两台机器的时钟，
                   相机未做 NTP 时该值会失真；实测当前 0 条倒挂，可作补传/积压信号 -->
              <el-table-column label="延迟" width="95" align="right">
                <template #default="{ row }">
                  <span v-if="row.delayText" :class="{ 'delay-slow': row.delaySeconds > 600 }" :title="row.delayTitle">{{ row.delayText }}</span>
                  <span v-else class="cell-empty">-</span>
                </template>
              </el-table-column>
              <el-table-column prop="batchId" label="批次" width="80" align="right" />
              <el-table-column label="操作" width="80" fixed="right">
                <template #default="{ row }"><el-button link type="primary" @click.stop="previewImage(cam, row)">查看</el-button></template>
              </el-table-column>
            </el-table>
            <BasePagination :current-page="historyPageOf(cam)" :page-size="historyPageSize" :total="cam.historyTotal" small class="pager" @change="payload => handleHistoryPaginationChange(cam, payload)" />
          </div>
        </div>
      </el-col>
    </el-row>

    <EmptyState v-else :text="emptyText" />
    </template>

    <el-dialog v-model="previewVisible" :title="previewTitle" width="820px" :close-on-click-modal="false">
      <div v-if="previewData" class="preview-content">
        <div class="preview-img-wrap">
          <el-button class="preview-nav prev" circle :disabled="!hasPrevImage" @click.stop="switchPreview(-1)">‹</el-button>
          <img v-if="previewData.imageUrl && !isInvalidImage(previewData)" :src="previewData.imageUrl" alt="缺陷图预览" @error="markImageError(previewData)" @dblclick="openZoomViewer" />
          <div v-else class="preview-empty">
            <strong>{{ imageFailureReason(previewData) }}</strong>
            <span>{{ imageFailureAdvice(previewData) }}</span>
            <ul>
              <li>检查图片 URL 是否可访问，服务端文件接口是否返回 200。</li>
              <li>检查 metadata.images[].fileName 与实际上传文件名是否完全一致。</li>
              <li>检查图片是否为空文件、占位图、损坏文件或扩展名与内容不一致。</li>
            </ul>
          </div>
          <el-button class="preview-nav next" circle :disabled="!hasNextImage" @click.stop="switchPreview(1)">›</el-button>
          <el-button class="preview-zoom" plain size="small" @click.stop="openZoomViewer">
            <span class="preview-zoom-icon">⤢</span> 放大查看
          </el-button>
          <div v-if="previewList.length" class="preview-counter">{{ previewIndex + 1 }} / {{ previewList.length }}</div>
        </div>
        <div class="preview-info-grid">
          <div class="info-item"><span>相机</span><strong>{{ previewData.cameraName }}</strong></div>
          <div class="info-item"><span>工位</span><strong>{{ previewData.station }}</strong></div>
          <div class="info-item"><span>文件名</span><strong>{{ previewData.fileName }}</strong></div>
          <div class="info-item"><span>拍摄时间</span><strong>{{ previewData.captureTimeText || '-' }}</strong></div>
        </div>
        <el-table :data="previewData.defects || []" size="small" border class="defect-table">
          <el-table-column prop="type" label="缺陷类型" min-width="120" />
          <el-table-column label="严重度" width="90">
            <template #default="{ row }"><el-tag :type="tagType(row.severity)" size="small">{{ severityText(row.severity) }}</el-tag></template>
          </el-table-column>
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
      :index="zoomIndex"
      :images="zoomImages"
      :title="zoomTitle"
      :subtitle="zoomSubtitle"
      @update:visible="zoomVisible = $event"
      @update:index="syncZoomIndex"
    />
  </section>
</template>

<script setup>
import { computed, inject, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getCameraOptions, getDefectImageCameraSummaries, getDefectImageFilterOptions, getDefectImageHistory } from '@/api/camera'
import EmptyState from '@/components/EmptyState.vue'
import BasePagination from '@/components/common/BasePagination.vue'
import ImageViewer from '@/components/common/ImageViewer.vue'
// ★ 2026-11-05：相机身份匹配统一走 code-first 工具（名称重名会导致错配）
import { buildCameraSummaryIndex, countCameraNames, findCameraSummary } from '@/utils/camera-identity'
import { usePageTitle } from '@/composables/usePageTitle'

const props = defineProps({
  embedded: { type: Boolean, default: false },
  title: { type: String, default: '图像记录' },
  showMoreLink: { type: Boolean, default: true }
})

// 页面标题 = 顶部页签名称（2026-12-12 统一，避免页签与页面各叫一套）
// embedded=true 时（被别的页面内嵌）用传入的 title，不抢页签名
const { title: tabTitle } = usePageTitle('图片记录')
const pageTitle = computed(() => (props.embedded ? props.title : tabTitle.value))

const route = useRoute()
const router = useRouter()

/**
 * 时间范围默认值（2026-12-12）：
 * 原来 `imageTimeRange` 初始为 `[]`，进页面看到两个空 placeholder，
 * 用户不知道到底查了哪一段（后端不加 startTime/endTime 就是不限时间）。
 * 而主表本身只保留近 31 天，更早的在月归档表（查询会变慢）。
 * 所以默认显式给「近 30 天」，既符合数据实际保留期，也避免误查归档。
 */
const DEFAULT_RANGE_DAYS = 30
const pad2 = n => String(n).padStart(2, '0')
const toDateText = date => `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())}`
const shiftDays = days => {
  const date = new Date()
  date.setHours(0, 0, 0, 0)
  date.setDate(date.getDate() + days)
  return date
}
/** 默认近 30 天（含今天，共 30 个自然日） */
const buildDefaultRange = () => [toDateText(shiftDays(-(DEFAULT_RANGE_DAYS - 1))), toDateText(shiftDays(0))]
const dateRange = ref(buildDefaultRange())
const dateShortcuts = [
  { text: '今天', value: () => [shiftDays(0), shiftDays(0)] },
  { text: '近 7 天', value: () => [shiftDays(-6), shiftDays(0)] },
  { text: '近 30 天', value: () => [shiftDays(-29), shiftDays(0)] },
  { text: '近 3 个月', value: () => {
    const end = shiftDays(0)
    const start = new Date(end)
    start.setMonth(start.getMonth() - 3)
    return [start, end]
  } }
]
const isDefaultRange = () => {
  const now = buildDefaultRange()
  const cur = dateRange.value || []
  return cur.length === 2 && cur[0] === now[0] && cur[1] === now[1]
}
/** 页头只读说明：让「查的是哪一段」始终可读，而不是靠日期控件里的文字去猜 */
const rangeText = computed(() => {
  const cur = dateRange.value || []
  if (cur.length !== 2) return '全部时间'
  const days = Math.round((parseTime(cur[1]) - parseTime(cur[0])) / 86400000) + 1
  const suffix = isDefaultRange() ? '（默认）' : ''
  return `${cur[0]} ~ ${cur[1]} · 共 ${days} 天${suffix}`
})

/**
 * 相机维度筛选（2026-12-12 新增）：
 * 从相机在线点「记录」跳过来时 route.query.cameraId 只能当初始值 ——
 * 原来它被渲染成页头一个只读徽标，用户既取消不掉也换不了相机。
 * 现在作为选择器的初始选中项，可多选、可清空，删空即回到全部相机。
 */
const initialCameraId = String(route.query.cameraId || '').trim()
const routeCameraName = ref(String(route.query.cameraName || '').trim())
const selectedCameraCodes = ref(initialCameraId ? [initialCameraId] : [])
/** 相机下拉选项：直接复用已加载的 /cameras/options，不额外发请求 */
const cameraOptions = computed(() => {
  const list = cameras.value.map(cam => ({
    value: cam.cameraCode || cam.cameraId || String(cam.id || ''),
    label: cam.cameraName && cam.cameraCode ? `${cam.cameraName} · ${cam.cameraCode}` : (cam.cameraName || cam.cameraCode || '')
  })).filter(opt => opt.value)
  // 跳转带入的相机可能被顶栏范围挡在 /cameras/options 之外，补一个占位项，避免选择器显示成裸编号
  selectedCameraCodes.value.forEach(code => {
    if (!list.some(opt => opt.value === code)) {
      list.unshift({ value: code, label: routeCameraName.value || code })
    }
  })
  return list
})
/** route.query 只作初始值；本地改动时置位，避免 replace 回写 query 触发第二次 loadData */
let skipRouteReload = false

const loading = ref(false)
const cameras = ref([])
const summaries = ref([])
const searchKeyword = ref('')
const imageFilters = reactive({ severity: '', defectType: '', resolution: '' })
/**
 * 筛选下拉选项：由后端从**实际上报数据**聚合而来。
 * 不用静态清单 —— dim_defect_type 里配的 15 个标准类型与现场口径（接头/小污点/胶滴）
 * 完全不相交，硬编码或不查数据都会让下拉选了等于 0 条。
 */
const defectTypeOptions = ref([])
const resolutionOptions = ref([])

/**
 * 历史查询提示（2026-11-05 月度归档）：
 * 主表只保留近 31 天，更早数据在月表。选到 31 天前时后端自动路由到归档表，
 * 结果正确但可能较慢，这里给用户一个预期。
 */
const historyQueryHint = computed(() => {
  const range = dateRange.value
  if (!range || range.length !== 2) return false
  const start = new Date(String(range[0]).replace(/-/g, '/')).getTime()
  if (Number.isNaN(start)) return false
  return start < Date.now() - 31 * 24 * 3600 * 1000
})
const expandedMap = reactive({})
const cameraPages = reactive({})
const cameraHistoryState = reactive({})
const previewVisible = ref(false)
const previewData = ref(null)
const previewList = ref([])
const previewIndex = ref(-1)
const previewCamera = ref(null)
const zoomVisible = ref(false)
const zoomIndex = ref(0)
const historyPageSize = ref(10)
const filterParams = inject('filterParams', ref({ factoryId: null, lineIds: [], stationIds: [] }))
const filterLabels = inject('filterLabels', ref({ factoryName: '', lineNames: [], stationNames: [] }))

const sameId = (a, b) => String(a ?? '') === String(b ?? '')
const unwrapPage = res => {
  const data = res?.data?.data ?? res?.data ?? {}
  if (Array.isArray(data)) return data
  if (Array.isArray(data.records)) return data.records
  return []
}
const unwrapList = res => {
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
const toTimeText = value => {
  if (!value) return ''
  if (typeof value === 'string') return value.replace('T', ' ')
  if (Array.isArray(value)) {
    const [y, m, d, hh = 0, mm = 0, ss = 0] = value
    return `${y}-${String(m).padStart(2, '0')}-${String(d).padStart(2, '0')} ${String(hh).padStart(2, '0')}:${String(mm).padStart(2, '0')}:${String(ss).padStart(2, '0')}`
  }
  return String(value)
}
const parseTime = value => {
  const text = toTimeText(value)
  if (!text) return 0
  const t = new Date(text.replace(/-/g, '/')).getTime()
  return Number.isNaN(t) ? 0 : t
}
const normalizeStatus = status => {
  const s = String(status || '').toUpperCase()
  if (s === 'RUNNING' || s === 'ONLINE' || s === '1') return { key: 'running', name: '运行' }
  if (s === 'STOPPED' || s === '0') return { key: 'stopped', name: '停止' }
  if (s === 'FAULT' || s === '2') return { key: 'fault', name: '故障' }
  if (s === 'STANDBY' || s === 'PAUSED' || s === '3') return { key: 'standby', name: '待机' }
  return { key: 'offline', name: '离线' }
}
const severityKey = severity => {
  const s = String(severity || '').toUpperCase()
  if (s === 'HIGH' || s === '高' || s === '严重') return 'high'
  if (s === 'MEDIUM' || s === '中' || s === '重大') return 'medium'
  return 'low'
}
const severityText = severity => ({ high: '高', medium: '中', low: '低' }[severityKey(severity)] || '低')
const tagType = severity => ({ high: 'danger', medium: 'warning', low: 'info' }[severityKey(severity)] || 'info')
const isInvalidImage = img => {
  if (!img || !img.imageUrl || img.loadError) return true
  const w = Number(img.width || 0)
  const h = Number(img.height || 0)
  return (w > 0 && w <= 2) || (h > 0 && h <= 2)
}
const markImageError = img => { if (img) img.loadError = true }
const imageFailureReason = img => {
  if (!img || !img.imageUrl) return '未找到可展示的图片文件'
  if (img.loadError) return '浏览器加载图片失败'
  const w = Number(img.width || 0)
  const h = Number(img.height || 0)
  if ((w > 0 && w <= 2) || (h > 0 && h <= 2)) return `图片尺寸异常：${w || '-'} x ${h || '-'}`
  return '图片解析失败或文件内容异常'
}
const imageFailureAdvice = img => {
  if (!img || !img.imageUrl) return '处理建议：确认本批次 metadata 与 multipart 文件齐全，必要时重新上传该图片。'
  if (img.loadError) return '处理建议：确认上传文件未被清理、文件路径未变化，或联系后端排查文件读取权限。'
  return '处理建议：请设备端重新生成原始图片，避免上传空文件、占位图或已损坏图片。'
}
/**
 * 缺陷类型展示文本。同一张图可能有多个缺陷框（当前现场恒为 1 个），
 * 去重后显示第一个，其余折叠为 +N，避免列被撑开。
 */
const formatDefectTypes = defects => {
  const names = [...new Set(defects.map(d => String(d && d.type ? d.type : '').trim()).filter(Boolean))]
  if (!names.length) return ''
  return names.length > 1 ? `${names[0]} +${names.length - 1}` : names[0]
}
/** 分辨率展示用 ×，筛选传参用 x（后端按 width/height 精确匹配）。 */
const formatResolution = img => {
  const w = Number(img && img.width)
  const h = Number(img && img.height)
  return w > 0 && h > 0 ? `${w}×${h}` : ''
}
const formatFileSize = size => {
  const n = Number(size)
  if (!Number.isFinite(n) || n <= 0) return ''
  if (n < 1024) return `${n}B`
  if (n < 1024 * 1024) return `${Math.round(n / 1024)}KB`
  return `${(n / 1024 / 1024).toFixed(1)}MB`
}
/**
 * 延迟 = 服务器接收时间 − 设备拍摄时间。
 *
 * ⚠️ 这个值跨两台机器的时钟：相机未做 NTP 对时、或时区配置不同，都会让延迟失真。
 * 因此它只作「补传/积压」的信号（>10min 值得看一眼），不能当 SLA 判据。
 * 实测当前 6426 张里 0 条倒挂，191 张 >10min。
 */
const computeDelay = img => {
  const capture = parseTime(img && img.captureTime)
  const receive = parseTime(img && (img.receiveTime || img.createTime))
  if (!capture || !receive) return { delayText: '', delaySeconds: 0, delayTitle: '' }
  const seconds = Math.round((receive - capture) / 1000)
  if (seconds < 0) {
    return { delayText: '时钟异常', delaySeconds: 0, delayTitle: `拍摄时间比接收时间晚 ${Math.abs(seconds)} 秒，请检查相机时钟是否与实际一致` }
  }
  const minutes = Math.floor(seconds / 60)
  const hours = Math.floor(minutes / 60)
  let text
  if (seconds < 60) text = `${seconds}s`
  else if (seconds < 3600) text = `${minutes}m${seconds % 60 ? `${seconds % 60}s` : ''}`
  else text = `${hours}h${minutes % 60}m`
  return {
    delayText: text,
    delaySeconds: seconds,
    delayTitle: `拍摄 ${toTimeText(img.captureTime)} → 接收 ${toTimeText(img.receiveTime || img.createTime)}，相差 ${seconds} 秒`
  }
}
const normalizeImage = (img = {}) => {
  const defects = Array.isArray(img.defects) ? img.defects : []
  const mainSeverity = defects.find(d => severityKey(d.severity) === 'high')?.severity ||
    defects.find(d => severityKey(d.severity) === 'medium')?.severity ||
    defects[0]?.severity || 'LOW'
  return {
    ...img,
    fileName: img.fileName || img.originalFileName || '-',
    captureTimeText: toTimeText(img.captureTime || img.uploadTime),
    uploadTimeText: toTimeText(img.uploadTime),
    receiveTimeText: toTimeText(img.receiveTime || img.createTime),
    createTimeText: toTimeText(img.createTime || img.receiveTime),
    sortTime: toTimeText(img.receiveTime || img.createTime || img.uploadTime || img.captureTime),
    mainSeverity,
    defectCount: img.defectCount ?? defects.length,
    defectTypeText: formatDefectTypes(defects),
    resolutionText: formatResolution(img),
    fileSizeText: formatFileSize(img.fileSize),
    ...computeDelay(img),
    defects
  }
}
const cameraIdentityKey = item => item?.cameraCode || item?.deviceId || item?.cameraId || item?.cameraName || 'unknown'
const latestTimeOfGroup = (group = []) => group.reduce((max, img) => Math.max(max, parseTime(img.sortTime || img.receiveTime || img.createTime || img.uploadTime || img.captureTime)), 0)
const buildImageQueryParams = (base = {}) => {
  const params = buildScopedParams(base)
  // 相机维度：后端只接受单个 cameraId（f.camera_id = ?），
  // 因此单选时下推给库（省传输），多选时不下推、由 filteredCameras 在前端取交集。
  const chosen = selectedCameraCodes.value
  if (chosen.length === 1) params.cameraId = chosen[0]
  const keyword = searchKeyword.value.trim()
  if (keyword) params.keyword = keyword
  if (imageFilters.severity) params.severity = imageFilters.severity
  if (imageFilters.defectType && imageFilters.defectType.trim()) params.defectType = imageFilters.defectType.trim()
  if (imageFilters.resolution) params.resolution = imageFilters.resolution
  // 日期控件只到天，接口要秒级：起点取 00:00:00、终点取 23:59:59（含当天最后一秒）
  if (dateRange.value && dateRange.value.length === 2) {
    params.startTime = `${dateRange.value[0]} 00:00:00`
    params.endTime = `${dateRange.value[1]} 23:59:59`
  }
  return params
}
const clearHistoryCache = () => Object.keys(cameraHistoryState).forEach(key => delete cameraHistoryState[key])
const loadData = async () => {
  loading.value = true
  try {
    const [camRes, summaryRes] = await Promise.all([
      getCameraOptions(buildScopedParams({})),
      getDefectImageCameraSummaries(buildImageQueryParams({ latestLimit: 5 }))
    ])
    cameras.value = unwrapPage(camRes)
    summaries.value = unwrapList(summaryRes).map(summary => ({
      ...summary,
      latestImages: Array.isArray(summary.latestImages) ? summary.latestImages.map(normalizeImage) : [],
      imageCount: Number(summary.imageCount || 0),
      defectCount: Number(summary.defectCount || 0),
      highCount: Number(summary.highCount || 0),
      mediumCount: Number(summary.mediumCount || 0),
      lowCount: Number(summary.lowCount || 0),
      latestSortTime: parseTime(summary.latestTime)
    }))
    clearHistoryCache()
  } catch (e) {
    console.warn('加载图像记录失败:', e)
    cameras.value = []
    summaries.value = []
    clearHistoryCache()
  } finally {
    loading.value = false
  }
}
const resetImageFilters = () => {
  searchKeyword.value = ''
  imageFilters.severity = ''
  imageFilters.defectType = ''
  imageFilters.resolution = ''
  // 重置回到「近 30 天」，而不是清成空区间 —— 空区间等于不限时间，
  // 会连带把 31 天前的月度归档表也扫一遍，且用户无从判断查了多长。
  dateRange.value = buildDefaultRange()
  selectedCameraCodes.value = []
  syncRouteCamera(true)
  loadData()
}
/**
 * 把相机选择写回 URL，保证「刷新/分享链接」与界面一致。
 * skipReload=true 表示调用方自己会 loadData，别再让 route watch 二次触发。
 */
const syncRouteCamera = skipReload => {
  const currentId = String(route.query.cameraId || '').trim()
  const nextId = selectedCameraCodes.value.length === 1 ? selectedCameraCodes.value[0] : ''
  const hasName = !!route.query.cameraName
  if (currentId === nextId && !hasName) return
  const query = { ...route.query }
  if (nextId) query.cameraId = nextId
  else delete query.cameraId
  delete query.cameraName
  skipRouteReload = !!skipReload
  router.replace({ path: route.path, query })
}
const onCameraFilterChange = () => {
  syncRouteCamera(false)
  loadData()
}
const stationLabel = (item = {}) => {
  if (item.stationLabel) return item.stationLabel
  const code = String(item.stationCode || '').trim()
  const name = String(item.stationName || item.workstationName || '').trim()
  if (code && name) {
    const lowerCode = code.toLowerCase()
    const lowerName = name.toLowerCase()
    if (lowerName === lowerCode || lowerName.startsWith(lowerCode) || lowerName.startsWith(`${lowerCode}-`) || lowerName.startsWith(`${lowerCode}_`) || lowerName.startsWith(`${lowerCode}/`)) return name
    return `${code} ${name}`
  }
  return name || code || '未配置工位'
}
const cameraPageKey = cam => String(cam?.id || cam?.name || 'unknown')
const allCards = computed(() => {
  // ★ 2026-11-05：改为 **code-first** 索引（详见 utils/camera-identity.js）。
  //   此前把 cameraName 也当键 → 现场跨产线重名（ZK54 的 CV1_Cam1 与 ZK23 的
  //   CV1_Cam1 同名）会让一台相机拿到另一台的统计，图片数与缺陷数翻倍。
  const summaryIndex = buildCameraSummaryIndex(summaries.value)
  const summaryGroups = summaryIndex.byCode
  const cameraNameCounts = countCameraNames(cameras.value)
  const matchedSummaryKeys = new Set()
  const cards = cameras.value.map((cam, index) => {
    const name = cam.cameraName || cam.cameraCode || `相机-${index + 1}`
    // ★ code-first：先按 code，名称仅在两侧都唯一时兜底（重名宁可 0 不错配）
    const summary = findCameraSummary(summaryIndex, cam, cameraNameCounts)
    if (summary) matchedSummaryKeys.add(summary)
    const cardId = cam.id || cam.cameraId || cam.cameraCode || name
    const historyState = cameraHistoryState[cameraPageKey({ id: cardId, name })] || {}
    const group = Array.isArray(historyState.rows) ? historyState.rows : (summary?.latestImages || [])
    const displayImages = (summary?.latestImages || group).filter(img => !isInvalidImage(img)).slice(0, 5)
    const status = normalizeStatus(cam.status)
    return {
      id: cardId,
      keys: [cameraIdentityKey(cam), cam.cameraCode, cam.cameraId, name].filter(Boolean),
      historyCameraId: summary?.cameraId || cam.cameraCode || cam.cameraId,
      historyCameraName: summary?.cameraName || cam.cameraName,
      name,
      // 相机编号 / 当前检测产品属于「相机级」字段（整卡恒定），来自 /cameras 的
      // CameraStatus 实体；产品是心跳上报的**当前值**，没有历史，故只用于标识这台相机
      cameraCode: cam.cameraCode || cam.deviceId || summary?.cameraCode || '',
      productName: cam.productName || '',
      station: stationLabel(cam),
      stationId: cam.stationId || cam.workstationId,
      lineId: cam.lineId || cam.productionLineId,
      lineName: cam.lineName || '',
      factoryId: cam.factoryId,
      factoryName: cam.factoryName || '',
      statusKey: status.key,
      statusName: status.name,
      highCount: Number(summary?.highCount || 0),
      mediumCount: Number(summary?.mediumCount || 0),
      lowCount: Number(summary?.lowCount || 0),
      recentImages: displayImages,
      history: group,
      historyTotal: Number(historyState.total ?? summary?.imageCount ?? group.length ?? 0),
      latestSortTime: Number(summary?.latestSortTime || 0) || latestTimeOfGroup(group) || parseTime(cam.lastUploadAt || cam.lastHeartbeatAt || cam.updateTime)
    }
  })
  summaries.value.forEach(summary => {
    if (!matchedSummaryKeys.has(summary)) {
      const group = summary.latestImages || []
      const first = group[0] || summary
      const key = summary.cameraId || summary.cameraCode || summary.cameraName || `summary-${cards.length + 1}`
      const cardId = `image-${key}`
      const historyState = cameraHistoryState[cameraPageKey({ id: cardId, name: first.cameraName || key })] || {}
      cards.push({
        id: cardId,
        keys: [key, summary.cameraCode, summary.cameraId, summary.cameraName].filter(Boolean),
        historyCameraId: summary.cameraId || key,
        historyCameraName: summary.cameraName,
        name: first.cameraName || key,
        cameraCode: summary.cameraCode || key,
        // 此分支是「只有图片汇总、dim_camera 里查不到」的相机，拿不到心跳产品名
        productName: '',
        station: stationLabel(summary),
        stationId: summary.workstationId,
        lineId: summary.lineId,
        lineName: summary.lineName || '',
        factoryId: summary.factoryId,
        factoryName: summary.factoryName || '',
        statusKey: 'offline',
        statusName: '未配置',
        highCount: Number(summary.highCount || 0),
        mediumCount: Number(summary.mediumCount || 0),
        lowCount: Number(summary.lowCount || 0),
        recentImages: group.filter(img => !isInvalidImage(img)).slice(0, 5),
        history: Array.isArray(historyState.rows) ? historyState.rows : group,
        historyTotal: Number(historyState.total ?? summary.imageCount ?? group.length ?? 0),
        latestSortTime: Number(summary.latestSortTime || 0) || latestTimeOfGroup(group)
      })
    }
  })
  return cards.sort((a, b) => (b.latestSortTime || 0) - (a.latestSortTime || 0) || (b.historyTotal || 0) - (a.historyTotal || 0))
})
const filteredCameras = computed(() => {
  const f = filterParams.value || {}
  const lineIds = f.lineIds || []
  const stationIds = f.stationIds || []
  const keyword = searchKeyword.value.trim().toLowerCase()
  // 相机多选：命中任意一个即保留（单选走接口下推，这里仍要过滤，避免多选残留）
  const chosenCodes = selectedCameraCodes.value.map(code => String(code).toLowerCase())
  return allCards.value.filter(c => {
    const cameraKeys = [c.name, ...(c.keys || [])].filter(Boolean).map(v => String(v).toLowerCase())
    if (chosenCodes.length && !chosenCodes.some(code => cameraKeys.includes(code))) return false
    if (f.factoryId && !sameId(c.factoryId, f.factoryId)) return false
    if (lineIds.length && !lineIds.some(id => sameId(id, c.lineId))) return false
    if (stationIds.length && !stationIds.some(id => sameId(id, c.stationId))) return false
    if (keyword && !cameraMatchesKeyword(c, keyword)) return false
    return true
  })
})
const filteredImageCount = computed(() => filteredCameras.value.reduce((sum, cam) => sum + Number(cam.historyTotal || 0), 0))
/**
 * 行级条件是否生效（2026-12-12）。
 *
 * <p>「行级」= 只作用于图片、不改变相机集合的条件：严重度 / 缺陷类型 / 分辨率 / 关键字。
 * 工厂、产线、工位是「相机维度」条件，命中后相机集合本身就变了，不属于这一类。
 *
 * <p><b>为什么区分</b>：/cameras/options 永远返回范围内全部相机，行级条件只让
 * summaries 里少几台。若不加处理，筛「左右贴反包」（实测仅 2 台命中）后页面仍摊开
 * 35 张卡片，前几屏全是「共 0 张」，用户只能得出「这个筛选项没用」的结论。
 */
const rowLevelFilterActive = computed(() => !!(
  imageFilters.severity || imageFilters.defectType || imageFilters.resolution || searchKeyword.value.trim()
))
/** 用户手动切「显示全部相机」时不再隐藏空卡片 */
const showAllCameras = ref(false)
const matchedCameras = computed(() => filteredCameras.value.filter(cam => Number(cam.historyTotal || 0) > 0))
const hiddenCount = computed(() => Math.max(0, filteredCameras.value.length - matchedCameras.value.length))
const showHideEmpty = computed(() => rowLevelFilterActive.value && !showAllCameras.value)
const displayCameras = computed(() => {
  if (!showHideEmpty.value) return filteredCameras.value
  // 命中多的排前面：哪台相机真正有这类缺陷，一眼能看到
  return [...matchedCameras.value].sort((a, b) =>
    (Number(b.historyTotal || 0) - Number(a.historyTotal || 0)) || ((b.latestSortTime || 0) - (a.latestSortTime || 0)))
})
const shownCameraCount = computed(() => displayCameras.value.length)
/**
 * 严重度候选带计数（2026-12-12）。
 *
 * <p>现场数据实测：362709 张图**全部**含 HIGH 缺陷，中/低恒为 0
 * （`SUM(medium_count>0)=0`、`SUM(low_count>0)=0`）。
 * 于是「严重度」下拉原本只有两种结果：HIGH = 全部，MEDIUM/LOW = 一条没有。
 * 不加标注时用户选了中/低得到空白，同样会怀疑筛选坏了，所以把计数摆出来并对 0 项置灰。
 *
 * <p>计数取自当前 summaries 的 high/medium/low 汇总，天然跟随时间范围与顶栏范围。
 */
const severityTotals = computed(() => summaries.value.reduce((acc, summary) => {
  acc.HIGH += Number(summary.highCount || 0)
  acc.MEDIUM += Number(summary.mediumCount || 0)
  acc.LOW += Number(summary.lowCount || 0)
  return acc
}, { HIGH: 0, MEDIUM: 0, LOW: 0 }))
const severityOptions = computed(() => [
  { value: 'HIGH', label: '高' },
  { value: 'MEDIUM', label: '中' },
  { value: 'LOW', label: '低' }
].map(opt => ({ ...opt, count: severityTotals.value[opt.value] || 0 })))
const cameraMatchesKeyword = (cam, keyword) => {
  const imageText = (cam.history || []).map(img => [img.fileName, img.originalFileName, img.captureTimeText, img.uploadTimeText, img.receiveTimeText].filter(Boolean).join(' ')).join(' ')
  const haystack = [cam.name, cam.station, cam.statusName, ...(cam.keys || []), imageText].filter(Boolean).join(' ').toLowerCase()
  return haystack.includes(keyword)
}
const SEVERITY_LABEL = { HIGH: '高', MEDIUM: '中', LOW: '低' }
/**
 * 已选条件 chips（2026-12-12 取代页头「当前筛选：…」只读徽标）：
 * 徽标的问题是不告诉你哪个条件在生效、更不能撤销。
 * 现在每个生效条件都是一个带 ✕ 的 chip，点掉即失效。
 * 顶栏的工厂/产线/工位是全局范围，标记 readonly（只能回顶栏改），避免误以为能在此单独解除。
 */
const activeChips = computed(() => {
  const f = filterParams.value || {}
  const labels = filterLabels.value || {}
  const chips = []
  if (f.factoryId) chips.push({ key: 'factory', label: `工厂 ${labels.factoryName || f.factoryId}`, readonly: true })
  if ((f.lineIds || []).length) chips.push({ key: 'line', label: `产线 ${(labels.lineNames || []).join('、') || f.lineIds.length + ' 条'}`, readonly: true })
  if ((f.stationIds || []).length) chips.push({ key: 'station', label: `工位 ${(labels.stationNames || []).join('、') || f.stationIds.length + ' 个'}`, readonly: true })
  selectedCameraCodes.value.forEach(code => {
    const opt = cameraOptions.value.find(item => item.value === code)
    chips.push({ key: `camera-${code}`, label: `相机 ${opt?.label || code}`, kind: 'camera', value: code })
  })
  if (imageFilters.severity) chips.push({ key: 'severity', label: `严重度 ${SEVERITY_LABEL[imageFilters.severity] || imageFilters.severity}`, kind: 'severity' })
  if (imageFilters.defectType) chips.push({ key: 'defectType', label: `缺陷类型 ${imageFilters.defectType}`, kind: 'defectType' })
  if (imageFilters.resolution) chips.push({ key: 'resolution', label: `分辨率 ${imageFilters.resolution}`, kind: 'resolution' })
  if (searchKeyword.value.trim()) chips.push({ key: 'keyword', label: `关键字 ${searchKeyword.value.trim()}`, kind: 'keyword' })
  if (!isDefaultRange()) chips.push({ key: 'range', label: `时间 ${dateRange.value[0]} ~ ${dateRange.value[1]}`, kind: 'range' })
  return chips
})
const hasRemovableChip = computed(() => activeChips.value.some(chip => !chip.readonly))
const removeChip = chip => {
  switch (chip.kind) {
    case 'camera':
      selectedCameraCodes.value = selectedCameraCodes.value.filter(code => code !== chip.value)
      syncRouteCamera(false)
      break
    case 'severity': imageFilters.severity = ''; break
    case 'defectType': imageFilters.defectType = ''; break
    case 'resolution': imageFilters.resolution = ''; break
    case 'keyword': searchKeyword.value = ''; break
    case 'range': dateRange.value = buildDefaultRange(); break
    default: return
  }
  loadData()
}
/**
 * 空结果提示要能区分「本来就无图」和「筛选把结果筛没了」。
 * 尤其从相机在线带相机跳进来、又叠了 30 天默认范围时，
 * 只显示「当前筛选条件下暂无」会让人以为相机坏了。
 */
const emptyText = computed(() => {
  const range = `${dateRange.value[0] || ''} ~ ${dateRange.value[1] || ''}`
  // 行级条件为空时，要指名是哪个条件筛空的，否则只看到「暂无」无从下手
  if (rowLevelFilterActive.value) {
    const conditions = [
      imageFilters.defectType && `缺陷类型「${imageFilters.defectType}」`,
      imageFilters.resolution && `分辨率 ${imageFilters.resolution}`,
      imageFilters.severity && `严重度「${SEVERITY_LABEL[imageFilters.severity] || imageFilters.severity}」`,
      searchKeyword.value.trim() && `关键字「${searchKeyword.value.trim()}」`
    ].filter(Boolean).join(' + ')
    return `${conditions} 在 ${range} 内没有命中记录，可扩大时间范围或清空条件`
  }
  if (selectedCameraCodes.value.length) {
    return `所选相机在 ${range} 内没有图片记录，可扩大时间范围或清除筛选`
  }
  return '当前时间范围内暂无图像记录'
})
const isExpanded = id => !!expandedMap[id]
const emptyThumbCount = cam => Math.max(0, 5 - cam.recentImages.length)
/** 有任一最近图才铺缩略图行，否则压缩成一行说明（见 cam-body 注释） */
const hasThumb = cam => (cam.recentImages || []).length > 0
const historyPageOf = cam => cameraPages[cameraPageKey(cam)] || 1
const setHistoryPage = (cam, page) => {
  const maxPage = Math.max(1, Math.ceil(Number(cam?.historyTotal || cam?.history?.length || 0) / historyPageSize.value))
  cameraPages[cameraPageKey(cam)] = Math.min(Math.max(Number(page) || 1, 1), maxPage)
}
const loadCameraHistory = async (cam, page = historyPageOf(cam), size = historyPageSize.value) => {
  if (!cam) return
  const key = cameraPageKey(cam)
  const params = buildImageQueryParams({ page, size })
  delete params.limit
  if (cam.historyCameraId) params.cameraId = cam.historyCameraId
  if (!cam.historyCameraId && cam.historyCameraName) params.cameraName = cam.historyCameraName
  const res = await getDefectImageHistory(params)
  const data = res?.data?.data ?? res?.data ?? {}
  cameraHistoryState[key] = {
    rows: Array.isArray(data.records) ? data.records.map(normalizeImage) : [],
    total: Number(data.total || 0)
  }
  setHistoryPage({ ...cam, historyTotal: Number(data.total || 0) }, data.page || page)
}
const toggleExpand = async cam => {
  if (!cam?.id) return
  expandedMap[cam.id] = !expandedMap[cam.id]
  if (expandedMap[cam.id]) await loadCameraHistory(cam, historyPageOf(cam), historyPageSize.value)
}
/**
 * 从相机在线点「记录」跳进来的场景，用户意图就是「看这台相机的图」，
 * 落地后还要再点一次「展开」是多余动作 —— 单选一台且有记录时自动展开一次。
 * 用 key 去重：只自动展开一次，之后用户手动收起不再被强行撑开。
 */
let autoExpandedKey = ''
const maybeAutoExpand = cams => {
  if (selectedCameraCodes.value.length !== 1) return
  if (!Array.isArray(cams) || cams.length !== 1) return
  const cam = cams[0]
  const key = `${cam.id}`
  if (autoExpandedKey === key) return
  autoExpandedKey = key
  if (!Number(cam.historyTotal || 0)) return
  if (!isExpanded(cam.id)) toggleExpand(cam)
}
const handleHistoryPageSizeChange = async size => {
  historyPageSize.value = size
  await Promise.all(filteredCameras.value.filter(cam => isExpanded(cam.id)).map(cam => loadCameraHistory(cam, 1, historyPageSize.value)))
}
const handleHistoryPaginationChange = async (cam, payload = {}) => {
  if (payload.pageSize && payload.pageSize !== historyPageSize.value) {
    await handleHistoryPageSizeChange(payload.pageSize)
    return
  }
  setHistoryPage(cam, payload.currentPage || 1)
  await loadCameraHistory(cam, historyPageOf(cam), historyPageSize.value)
}
const historyPageRows = cam => cam.history || []
const imageTitle = img => `${img.fileName} / 缺陷 ${img.defectCount || 0} / ${severityText(img.mainSeverity)}`
const previewTitle = computed(() => previewData.value ? `缺陷详情 - ${previewData.value.cameraName}` : '缺陷详情')
const hasPrevImage = computed(() => previewIndex.value > 0)
const hasNextImage = computed(() => previewIndex.value >= 0 && previewIndex.value < previewList.value.length - 1)
const sameImage = (a, b) => {
  if (!a || !b) return false
  const aKey = a.imageId || a.fileName || a.imageUrl
  const bKey = b.imageId || b.fileName || b.imageUrl
  return aKey && bKey && String(aKey) === String(bKey)
}
const setPreviewData = (cam, img) => {
  if (!img) return
  previewData.value = { ...img, cameraName: cam?.name || img.cameraName || '-', station: cam?.station || stationLabel(img) }
}
const previewImage = (cam, img) => {
  const list = Array.isArray(cam?.history) && cam.history.length ? cam.history : [img]
  const index = list.findIndex(item => sameImage(item, img))
  previewCamera.value = cam
  previewList.value = list
  previewIndex.value = index >= 0 ? index : 0
  setPreviewData(cam, previewList.value[previewIndex.value] || img)
  previewVisible.value = true
}
const switchPreview = delta => {
  const nextIndex = previewIndex.value + delta
  if (nextIndex < 0 || nextIndex >= previewList.value.length) return
  previewIndex.value = nextIndex
  setPreviewData(previewCamera.value, previewList.value[nextIndex])
  if (zoomVisible.value) zoomIndex.value = nextIndex
}
/* ---- 全屏放大查看（与弹窗预览双向同步） ---- */
const zoomImages = computed(() => previewList.value.map((img, i) => ({
  url: img?.imageUrl || '',
  name: img?.fileName || `第 ${i + 1} 张`,
  key: img?.imageId || img?.fileName || i
})))
const zoomTitle = computed(() => {
  const name = previewCamera.value?.name || previewData.value?.cameraName || '缺陷图片'
  return `${name} - 放大查看`
})
const zoomSubtitle = computed(() => {
  const fileName = previewData.value?.fileName
  return fileName ? `${fileName}（${previewIndex.value + 1}/${previewList.value.length}）` : ''
})
const openZoomViewer = () => {
  if (!previewList.value.length && !previewData.value) return
  if (previewIndex.value < 0) previewIndex.value = 0
  zoomIndex.value = previewIndex.value
  zoomVisible.value = true
}
/** 放大查看中切换图片时，反向同步弹窗预览 */
const syncZoomIndex = index => {
  zoomIndex.value = index
  if (index < 0 || index >= previewList.value.length) return
  previewIndex.value = index
  setPreviewData(previewCamera.value, previewList.value[index])
}
/**
 * 拉取下拉选项。失败不影响主流程 —— 选项为空只是筛不了，页面仍可正常看记录。
 * 选项按当前数据聚合，故不随筛选条件刷新（避免"选了类型后其余类型消失"）。
 */
const loadFilterOptions = async () => {
  try {
    const res = await getDefectImageFilterOptions()
    const data = res?.data?.data ?? res?.data ?? {}
    defectTypeOptions.value = Array.isArray(data.defectTypes) ? data.defectTypes : []
    resolutionOptions.value = Array.isArray(data.resolutions) ? data.resolutions : []
  } catch {
    defectTypeOptions.value = []
    resolutionOptions.value = []
  }
}
onMounted(() => {
  loadData()
  loadFilterOptions()
})
watch(filterParams, loadData, { deep: true })
watch(() => route.query, () => {
  // 自身 syncRouteCamera 回写 URL 时不重复拉数据
  if (skipRouteReload) { skipRouteReload = false; return }
  // 支持「已在图片记录页时，从别处再次带 cameraId 跳进来」→ 同步选择器
  const nextId = String(route.query.cameraId || '').trim()
  routeCameraName.value = String(route.query.cameraName || '').trim()
  if (nextId && !selectedCameraCodes.value.includes(nextId)) selectedCameraCodes.value = [nextId]
  if (!nextId && routeCameraName.value) selectedCameraCodes.value = []
  loadData()
}, { deep: true })
watch(filteredCameras, cams => {
  cams.forEach(cam => setHistoryPage(cam, historyPageOf(cam)))
  maybeAutoExpand(cams)
})
// 行级条件一旦全部清空，「显示全部」的开关也复位，避免下次筛选又带着旧状态
watch(rowLevelFilterActive, active => { if (!active) showAllCameras.value = false })
watch(previewVisible, visible => {
  if (!visible) {
    previewList.value = []
    previewIndex.value = -1
    previewCamera.value = null
    previewData.value = null
  }
})
defineExpose({ reload: loadData })
</script>

<style scoped>
.image-records{display:flex;flex-direction:column;gap:16px}.page-header,.section-header{display:flex;align-items:flex-start;justify-content:space-between;gap:16px}.page-header h2,.section-header h3{margin:0 0 4px;color:var(--color-text);font-weight:700}.page-header h2{font-size:20px;line-height:1.3}.section-header h3{font-size:16px}.page-header p,.section-header p{margin:0;color:var(--color-text-secondary);font-size:12px}.range-badge{font-size:12px;color:var(--color-text-secondary);background:var(--color-bg-page);border:1px solid var(--color-border);padding:6px 12px;border-radius:999px;white-space:nowrap;font-variant-numeric:tabular-nums}.more-link{font-size:13px;color:var(--color-primary);background:var(--color-primary-bg);padding:6px 12px;border-radius:999px;text-decoration:none;white-space:nowrap}.records-toolbar{display:flex;flex-direction:column;gap:10px;padding:12px 14px;background:var(--color-bg-card);border:1px solid var(--color-border);border-radius:14px}.filter-row{display:flex;align-items:center;gap:10px;flex-wrap:wrap;min-width:0}.filter-row--scope{border-bottom:1px dashed var(--color-border);padding-bottom:10px}.camera-select{width:290px;flex:none}.filter-row .image-search{flex:1 1 200px;min-width:160px}.date-range{width:250px;flex:none}.filter-sev{width:104px;flex:none}.filter-type{width:172px;flex:none}.filter-res{width:148px;flex:none}.toolbar-actions{display:flex;gap:8px;flex:none}.toolbar-summary{display:flex;align-items:center;gap:8px;margin-left:auto;color:var(--color-text-secondary);font-size:12px;white-space:nowrap}.toolbar-summary span,.image-total{padding:4px 10px;border-radius:999px;background:var(--color-bg-page);border:1px solid var(--color-border)}.filter-chips{display:flex;align-items:center;gap:8px;flex-wrap:wrap;padding-top:10px;border-top:1px dashed var(--color-border)}.chips-label{font-size:12px;color:var(--color-text-placeholder);flex:none}.filter-chip{display:inline-flex;align-items:center;gap:5px;font-size:12px;line-height:1.5;padding:3px 9px;border-radius:999px;background:var(--color-primary-bg);color:var(--color-primary);border:1px solid transparent;max-width:340px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.filter-chip.is-readonly{background:var(--color-bg-page);color:var(--color-text-secondary);border-color:var(--color-border)}.chip-x{border:none;background:none;padding:0 2px;margin-left:1px;color:inherit;cursor:pointer;font-size:14px;line-height:1;opacity:.7}.chip-x:hover{opacity:1;color:var(--color-error-dark)}.chip-clear{border:none;background:none;padding:0;color:var(--color-primary);font-size:12px;cursor:pointer;text-decoration:underline}.match-hint{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:9px 14px;border-radius:12px;background:var(--color-primary-bg);border:1px solid var(--color-primary-lighter);font-size:13px}.match-hint-main{color:var(--color-primary);font-weight:600}.match-hint-sub{color:var(--color-text-secondary);font-size:12px}.match-hint-toggle{margin-left:auto;border:none;background:none;padding:0;color:var(--color-primary);font-size:12px;cursor:pointer;text-decoration:underline}.cam-col{margin-bottom:16px}.cam-card{background:var(--color-bg-card);border-radius:14px;border:1px solid var(--color-border);overflow:hidden;transition:border-color .2s}.cam-card:hover{border-color:var(--color-primary-hover)}.cam-hd{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:14px 18px;cursor:pointer;border-bottom:1px solid var(--color-bg-subtle)}.cam-hd:hover{background:var(--color-bg-page)}.cam-hd-left,.cam-hd-right{display:flex;align-items:center;gap:10px;min-width:0}.cam-hd-left{flex:1}.cam-name{color:var(--color-text);font-size:15px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.cam-station,.cam-expand-icon,.image-total{color:var(--color-text-secondary);font-size:12px;white-space:nowrap}
/* ★ 2026-11-20：相机编号用等宽字体（它是编码，不是文字）；维度标签用浅底色区分 */
.cam-code{color:var(--color-text-secondary);font-size:12px;white-space:nowrap;font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}
.cam-dim{color:var(--color-text-secondary);font-size:12px;white-space:nowrap;padding:2px 8px;border-radius:999px;background:var(--color-bg-page);border:1px solid var(--color-border)}.cam-status{display:inline-flex;align-items:center;gap:5px;font-size:12px;font-weight:700;padding:2px 9px;border-radius:999px;white-space:nowrap}.st-dot{width:6px;height:6px;border-radius:50%}.st-running{color:var(--color-success-strong);background:var(--color-success-bg)}.st-running .st-dot{background:var(--color-success-light)}.st-stopped{color:var(--color-text-muted);background:var(--color-bg-subtle)}.st-stopped .st-dot{background:var(--color-text-secondary)}.st-standby{color:var(--color-warning-text);background:var(--color-warning-bg)}.st-standby .st-dot{background:var(--color-warning)}.st-fault{color:var(--color-error-dark);background:var(--color-error-bg)}.st-fault .st-dot{background:var(--color-error-light)}.st-offline{color:var(--color-text-secondary);background:var(--color-bg-subtle)}.st-offline .st-dot{background:var(--color-text-placeholder)}.severity-pill{font-size:12px;padding:2px 8px;border-radius:999px;font-weight:700}.severity-pill.high{color:var(--color-error-dark);background:var(--color-error-bg)}.severity-pill.medium{color:var(--color-warning-text);background:var(--color-warning-bg)}.severity-pill.low{color:var(--color-primary-active);background:var(--color-primary-lighter)}.cam-body{padding:14px 18px}.thumb-none{font-size:12px;color:var(--color-text-placeholder);padding:2px 0}.thumb-label{color:var(--color-text-secondary);font-size:12px;margin-bottom:10px}.thumb-row{display:flex;gap:8px;flex-wrap:wrap}.thumb-item{cursor:pointer}.thumb-img-wrap{width:96px;height:72px;border-radius:8px;border:1px solid var(--color-border);background:var(--color-bg-page);position:relative;overflow:hidden;display:flex;align-items:center;justify-content:center;color:var(--color-border-light)}.thumb-img-wrap img{width:100%;height:100%;object-fit:cover;transition:transform .2s}.thumb-img-wrap:hover img{transform:scale(1.08)}.thumb-placeholder{font-size:12px;color:var(--color-text-placeholder)}.thumb-placeholder.invalid{color:var(--color-warning-text);background:var(--color-warning-bg-soft);width:100%;height:100%;display:flex;align-items:center;justify-content:center}.thumb-severity{position:absolute;right:4px;bottom:4px;color:var(--color-white);font-size:11px;line-height:1;padding:3px 6px;border-radius:4px}.thumb-severity.high{background:var(--color-error-light)}.thumb-severity.medium{background:var(--color-warning)}.thumb-severity.low{background:var(--color-primary-hover)}.empty-thumb{cursor:default;font-size:20px}.cam-history{padding:0 18px 16px}.history-divider{height:1px;background:var(--color-bg-subtle);margin-bottom:14px}.history-title{font-size:13px;font-weight:700;color:var(--color-neutral-700);margin-bottom:10px}.history-title span{color:var(--color-text-placeholder);font-weight:400}.hist-thumb{width:42px;height:32px;border-radius:6px;overflow:hidden;border:1px solid var(--color-border);background:var(--color-bg-page);display:flex;align-items:center;justify-content:center;cursor:pointer}.hist-thumb img{width:100%;height:100%;object-fit:cover}.pager{margin-top:12px;justify-content:center}.preview-content{display:flex;flex-direction:column;gap:16px}.preview-img-wrap{position:relative;min-height:320px;max-height:520px;background:var(--color-text);border-radius:12px;overflow:hidden;display:flex;align-items:center;justify-content:center}.preview-img-wrap img{max-width:100%;max-height:520px;object-fit:contain}.preview-nav{position:absolute;top:50%;z-index:2;transform:translateY(-50%);width:40px;height:40px;border:none;background:rgba(255,255,255,.9);color:var(--color-text);font-size:24px;font-weight:800;box-shadow:0 6px 18px rgba(15,23,42,.22)}.preview-nav.prev{left:14px}.preview-nav.next{right:14px}.preview-zoom{position:absolute;right:14px;top:12px;z-index:3;background:rgba(255,255,255,.94);border-color:rgba(148,163,184,.6);color:var(--color-text);font-weight:600;box-shadow:0 4px 12px rgba(15,23,42,.2)}.preview-zoom:hover{background:var(--color-bg-card);color:var(--color-primary);border-color:var(--color-primary)}.preview-zoom-icon{font-size:14px;line-height:1;margin-right:2px}.preview-img-wrap img{cursor:zoom-in}.preview-counter{position:absolute;left:50%;bottom:12px;transform:translateX(-50%);z-index:2;padding:4px 10px;border-radius:999px;background:rgba(15,23,42,.72);color:var(--color-white);font-size:12px;font-weight:700}.preview-empty{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:8px;padding:32px;color:var(--color-text-secondary);text-align:center;background:var(--color-bg-page);width:100%;min-height:320px}.preview-empty strong{color:var(--color-text-regular);font-size:15px}.preview-empty span{max-width:520px;font-size:13px;line-height:1.6}.preview-info-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px}.info-item{display:flex;gap:8px;padding:9px 12px;background:var(--color-bg-page);border-radius:8px;min-width:0}.info-item span{color:var(--color-text-secondary);font-size:12px;flex:none}.info-item strong{color:var(--color-neutral-900);font-size:13px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.defect-table{margin-top:2px}@media (max-width:1280px){.cam-hd{align-items:flex-start;flex-direction:column}.preview-info-grid{grid-template-columns:1fr}}@media (max-width:900px){.records-toolbar{gap:10px}.filter-row--scope{align-items:stretch;flex-direction:column}.camera-select,.filter-row .image-search,.date-range{width:100%;flex:1 1 auto}.toolbar-summary{margin-left:0}}
@media (max-width:720px){.cam-hd{align-items:flex-start;flex-direction:column}.preview-info-grid{grid-template-columns:1fr}.filter-row--attr .filter-sev,.filter-row--attr .filter-type,.filter-row--attr .filter-res{width:100%}}
.cell-empty{color:var(--color-text-placeholder)}
/* 延迟 >10min 标红：补传/积压信号。值跨两台机器时钟，仅作提示不作 SLA */
.delay-slow{color:var(--color-error);font-weight:600}
</style>
