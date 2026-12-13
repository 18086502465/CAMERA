<template>
  <div class="server-monitor-page">
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>本机 CPU、内存、磁盘容量与 I/O 指标，默认看最近 1 小时趋势。</p>
      </div>
      <div class="head-actions">
        <el-select v-model="historyWindow" class="window-select" @change="onWindowChange">
          <el-option value="10m" label="最近 10 分钟" />
          <el-option value="1h" label="最近 1 小时" />
          <el-option value="6h" label="最近 6 小时" />
          <el-option value="24h" label="最近 24 小时" />
        </el-select>
        <el-select v-model="interval" class="interval-select" @change="restartTimer">
          <el-option :value="5000" label="5 秒" />
          <el-option :value="10000" label="10 秒" />
          <el-option :value="30000" label="30 秒" />
          <el-option :value="60000" label="60 秒" />
        </el-select>
        <el-switch v-model="autoRefresh" active-text="自动" @change="onAutoRefreshChange" />
        <el-button type="primary" :loading="loading" @click="loadData">刷新</el-button>
      </div>
    </div>

    <!-- 采集不可用时的提示 -->
    <el-alert
      v-if="errorCode"
      type="error"
      show-icon
      :closable="false"
      class="error-alert"
      title="服务器指标采集不可用"
      :description="lastError || '采集器初始化失败，请检查 JNA native 库是否可正常加载（java.io.tmpdir 需可写）。'"
    />

    <!-- 数据过期提示（保留上一次成功值） -->
    <el-alert
      v-else-if="stale"
      type="warning"
      show-icon
      :closable="false"
      class="error-alert"
      title="数据可能不是最新的"
      :description="`最近一次采集失败：${lastError || '未知原因'}。当前展示的是上一次成功采集的数据。`"
    />

    <!-- KPI 卡片 -->
    <div class="kpi-grid">
      <el-card shadow="never" class="kpi">
        <span>CPU 使用率</span>
        <strong>{{ fmtPercent(cpuUsage) }}</strong>
        <el-progress
          v-if="cpuUsage !== null"
          :percentage="Math.min(100, Math.round(cpuUsage))"
          :color="progressColor(cpuUsage)"
          :show-text="false"
          class="kpi-bar"
        />
        <small v-else>等待首个采样点</small>
      </el-card>

      <el-card shadow="never" class="kpi">
        <span>内存使用率</span>
        <strong>{{ fmtPercent(memoryUsage) }}</strong>
        <el-progress
          v-if="memoryUsage !== null"
          :percentage="Math.min(100, Math.round(memoryUsage))"
          :color="progressColor(memoryUsage)"
          :show-text="false"
          class="kpi-bar"
        />
        <small v-else>等待首个采样点</small>
      </el-card>

      <el-card shadow="never" class="kpi" :class="{ danger: maxDiskUsage > 85 }">
        <span>磁盘最大占用</span>
        <strong>{{ fmtPercent(maxDiskUsage) }}</strong>
        <small v-if="maxDiskMount">{{ maxDiskMount }}</small>
        <small v-else>无分区信息</small>
      </el-card>

      <el-card shadow="never" class="kpi">
        <span>磁盘写入速率</span>
        <strong>{{ fmtRate(writeBytesPerSec) }}</strong>
        <small v-if="sampleInterval > 0">读 {{ fmtRate(readBytesPerSec) }} · 写 {{ fmtRate(writeBytesPerSec) }}</small>
        <small v-else>首次采样，速率需下次刷新后有效</small>
      </el-card>
    </div>

    <!-- 图表区 -->
    <div class="chart-grid">
      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-title">
            <span>CPU 使用率趋势</span>
            <small>{{ historyWindowLabel }}</small>
          </div>
        </template>
        <EChart :option="cpuChartOption" height="240px" />
      </el-card>

      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-title">
            <span>内存使用率趋势</span>
            <small>{{ historyWindowLabel }}</small>
          </div>
        </template>
        <EChart :option="memoryChartOption" height="240px" />
      </el-card>

      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-title">
            <span>磁盘读写速率</span>
            <small>{{ historyWindowLabel }}</small>
          </div>
        </template>
        <EChart :option="ioRateChartOption" height="240px" />
      </el-card>

      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-title">
            <span>磁盘 IOPS</span>
            <small>{{ historyWindowLabel }}</small>
          </div>
        </template>
        <EChart :option="iopsChartOption" height="240px" />
      </el-card>
    </div>

    <!-- 分区容量表 -->
    <el-card shadow="never" class="table-card">
      <template #header>
        <div class="card-title">
          <span>磁盘分区容量</span>
          <small>各挂载点的总量、可用量与使用率</small>
        </div>
      </template>
      <el-table :data="fileSystems" size="small" style="width: 100%" empty-text="暂无分区信息">
        <el-table-column prop="mount" label="挂载点" min-width="140" />
        <el-table-column prop="type" label="类型" width="100" />
        <el-table-column label="总量" width="120" align="right">
          <template #default="{ row }">{{ fmtBytes(row.totalBytes) }}</template>
        </el-table-column>
        <el-table-column label="已用" width="120" align="right">
          <template #default="{ row }">{{ fmtBytes(row.usedBytes) }}</template>
        </el-table-column>
        <el-table-column label="可用" width="120" align="right">
          <template #default="{ row }">{{ fmtBytes(row.usableBytes) }}</template>
        </el-table-column>
        <el-table-column label="使用率" min-width="200">
          <template #default="{ row }">
            <el-progress
              :percentage="Math.min(100, Math.round(row.usagePercent || 0))"
              :color="progressColor(row.usagePercent)"
              :format="(p) => p + '%'"
            />
          </template>
        </el-table-column>
        <el-table-column label="读写" width="90" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.writable" type="success" size="small">读写</el-tag>
            <el-tag v-else type="info" size="small">只读</el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 服务器信息 -->
    <el-card shadow="never" class="info-card">
      <template #header>
        <div class="card-title">
          <span>服务器信息</span>
          <small v-if="collectedAt">采集时刻 {{ collectedAt }}</small>
        </div>
      </template>
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="主机名">{{ server.hostName || '--' }}</el-descriptions-item>
        <el-descriptions-item label="操作系统">{{ server.osName || '--' }}</el-descriptions-item>
        <el-descriptions-item label="架构">{{ server.arch || '--' }}</el-descriptions-item>
        <el-descriptions-item label="CPU 型号">{{ server.cpuModel || '--' }}</el-descriptions-item>
        <el-descriptions-item label="核心数">
          {{ server.cpuCores || '--' }} 物理 / {{ server.cpuLogical || '--' }} 逻辑
        </el-descriptions-item>
        <el-descriptions-item label="JVM 进程 CPU">{{ fmtPercent(server.processCpuLoad) }}</el-descriptions-item>
        <el-descriptions-item label="系统负载">
          <span v-if="cpu.loadAverage1 !== null && cpu.loadAverage1 !== undefined">
            {{ cpu.loadAverage1 }} / {{ cpu.loadAverage5 }} / {{ cpu.loadAverage15 }}
          </span>
          <span v-else>不适用（Windows 无此指标）</span>
        </el-descriptions-item>
        <el-descriptions-item label="物理内存">{{ fmtBytes(memory.totalBytes) }}</el-descriptions-item>
        <el-descriptions-item label="可用内存">{{ fmtBytes(memory.availableBytes) }}</el-descriptions-item>
        <el-descriptions-item label="系统运行时长">{{ fmtDuration(server.uptimeSeconds) }}</el-descriptions-item>
        <el-descriptions-item label="JVM 运行时长">{{ fmtDuration(server.jvmUptimeSeconds) }}</el-descriptions-item>
        <el-descriptions-item label="磁盘累计写入">{{ fmtBytes(diskIo.writeTotalBytes) }}</el-descriptions-item>
      </el-descriptions>
    </el-card>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount, onActivated, onDeactivated } from 'vue'
import EChart from '@/components/common/EChart.vue'
import { getServerMetrics } from '@/api/server-metrics'
import { ELEMENT } from '@/styles/chart-palette'
import { usePageTitle } from '@/composables/usePageTitle'
// 页面标题 = 顶部页签名称（2026-12-12 统一，避免页签与页面各叫一套）
const { title: pageTitle } = usePageTitle('系统运行')

// ---------- 状态 ----------
const loading = ref(false)
const autoRefresh = ref(true)
const interval = ref(5000)
const stale = ref(false)
const lastError = ref('')
const errorCode = ref('')
const collectedAt = ref('')

const server = ref({})
const cpu = ref({})
const memory = ref({})
const diskIo = ref({})
const fileSystems = ref([])
const history = ref([])
// 折线图时间窗口：10m=原始5秒点；1h/6h/24h 由后端降采样到约 120 点
const historyWindow = ref('1h')
const windowMeta = ref({ window: '1h', bucketSeconds: 0 })

let timer = null
let inFlight = false

// ---------- 派生数据 ----------
const cpuUsage = computed(() => (cpu.value ? cpu.value.usagePercent : null))
const memoryUsage = computed(() => (memory.value ? memory.value.usagePercent : null))

// 磁盘速率：首次采样为 null，必须显示 '--' 而不是 0
const readBytesPerSec = computed(() => (diskIo.value ? diskIo.value.readBytesPerSec : null))
const writeBytesPerSec = computed(() => (diskIo.value ? diskIo.value.writeBytesPerSec : null))
const readOpsPerSec = computed(() => (diskIo.value ? diskIo.value.readOpsPerSec : null))
const writeOpsPerSec = computed(() => (diskIo.value ? diskIo.value.writeOpsPerSec : null))
const sampleInterval = computed(() => (diskIo.value ? diskIo.value.sampleIntervalMillis : 0))

const maxDiskUsage = computed(() => {
  let max = null
  let mount = ''
  for (const fs of fileSystems.value || []) {
    if (fs.usagePercent !== null && fs.usagePercent !== undefined) {
      if (max === null || fs.usagePercent > max) {
        max = fs.usagePercent
        mount = fs.mount
      }
    }
  }
  return max
})
const maxDiskMount = computed(() => {
  let max = null
  let mount = ''
  for (const fs of fileSystems.value || []) {
    if (fs.usagePercent !== null && fs.usagePercent !== undefined) {
      if (max === null || fs.usagePercent > max) {
        max = fs.usagePercent
        mount = fs.mount
      }
    }
  }
  return mount
})

const WINDOW_TEXT = { '10m': '10 分钟', '1h': '1 小时', '6h': '6 小时', '24h': '24 小时' }

/**
 * 图表副标题必须说清「多长窗口 + 多粗粒度」。
 * 旧实现用 history.length × 前端轮询间隔 推算窗口 —— 后端实际按 5 秒采样，
 * 用户把轮询切到 60 秒时，10 分钟的数据会被标成「2 小时」，是假的。
 * 现在直接读后端返回的 window / bucketSeconds。
 */
const historyWindowLabel = computed(() => {
  const n = history.value.length
  if (n === 0) return '暂无数据'
  const w = windowMeta.value.window || historyWindow.value
  const label = WINDOW_TEXT[w] || w
  const bucket = Number(windowMeta.value.bucketSeconds || 0)
  if (bucket <= 0) return `最近 ${label} · 原始采样`
  return `最近 ${label} · ${bucket >= 60 ? `${bucket / 60} 分钟` : `${bucket} 秒`}粒度`
})

// ---------- 图表配置 ----------
const axisBase = {
  axisLine: { lineStyle: { color: ELEMENT.border } },
  axisLabel: { color: ELEMENT.text, fontSize: 11 },
  splitLine: { lineStyle: { color: ELEMENT.borderLight } }
}

function timeAxis() {
  return {
    type: 'category',
    boundaryGap: false,
    // 粒度达到分钟级时不再显示秒，24 小时图上 12 分钟一个点无需秒位
    data: history.value.map((p) => formatTime(p.timestamp, Number(windowMeta.value.bucketSeconds || 0) >= 60)),
    ...axisBase,
    splitLine: { show: false }
  }
}

/**
 * 数值轴：必须由本函数合并，不要在调用处写 `{ ...axisBase }`。
 *
 * <p>★ 2026-12-11 现场截图复核：原来四处写的是
 * `{ type:'value', axisLabel:{ formatter }, ...axisBase }` —— axisBase 里的
 * axisLabel 展开在后面，把带单位的 formatter 整块覆盖掉了。结果 CPU / 内存左轴
 * 丢了 `%`、磁盘读写速率直接显示 10,000,000 这种原始字节数（还撑爆左边距被截断）。
 * 这里把 axisLabel 放在最后合并，顺序固定，避免再次被覆盖。
 */
function valueAxis(axisLabel = {}, extra = {}) {
  return {
    ...axisBase,
    type: 'value',
    ...extra,
    axisLabel: { ...axisBase.axisLabel, ...axisLabel }
  }
}

const cpuChartOption = computed(() => ({
  tooltip: { trigger: 'axis', valueFormatter: (v) => (v === null ? '--' : `${v}%`) },
  legend: { bottom: 0, textStyle: { fontSize: 11 } },
  grid: { left: 46, right: 20, top: 20, bottom: 48 },
  xAxis: timeAxis(),
  yAxis: valueAxis({ formatter: '{value}%' }, { min: 0, max: 100 }),
  series: [
    {
      name: 'CPU 使用率',
      type: 'line',
      smooth: true,
      showSymbol: false, itemStyle: { color: ELEMENT.primary }, // 图例图标取 itemStyle.color，不设会跟 lineStyle 撞色
      lineStyle: { width: 2, color: ELEMENT.primary },
      areaStyle: { color: 'rgba(64,158,255,0.12)' },
      data: history.value.map((p) => p.cpuUsagePercent)
    }
  ]
}))

const memoryChartOption = computed(() => ({
  tooltip: { trigger: 'axis' },
  legend: { bottom: 0, textStyle: { fontSize: 11 } },
  grid: { left: 46, right: 60, top: 20, bottom: 48 },
  xAxis: timeAxis(),
  yAxis: [
    valueAxis({ formatter: '{value}%' }, { min: 0, max: 100 }),
    valueAxis({ formatter: (v) => fmtBytes(v) }, { splitLine: { show: false } })
  ],
  series: [
    {
      name: '内存使用率',
      type: 'line',
      smooth: true,
      showSymbol: false, itemStyle: { color: ELEMENT.success }, // 图例图标取 itemStyle.color，不设会跟 lineStyle 撞色
      lineStyle: { width: 2, color: ELEMENT.success },
      areaStyle: { color: 'rgba(103,194,58,0.12)' },
      data: history.value.map((p) => p.memoryUsagePercent)
    },
    {
      name: '已用内存',
      type: 'line',
      yAxisIndex: 1,
      smooth: true,
      showSymbol: false, itemStyle: { color: ELEMENT.warning }, // 图例图标取 itemStyle.color，不设会跟 lineStyle 撞色
      lineStyle: { width: 1.5, type: 'dashed', color: ELEMENT.warning },
      data: history.value.map((p) => p.memoryUsedBytes)
    }
  ]
}))

const ioRateChartOption = computed(() => ({
  tooltip: {
    trigger: 'axis',
    valueFormatter: (v) => (v === null || v === undefined ? '--' : fmtBytes(v) + '/s')
  },
  legend: { bottom: 0, textStyle: { fontSize: 11 } },
  grid: { left: 78, right: 20, top: 20, bottom: 48 },
  xAxis: timeAxis(),
  yAxis: valueAxis({ formatter: (v) => fmtBytes(v) + '/s' }),
  series: [
    {
      name: '读速率',
      type: 'line',
      smooth: true,
      showSymbol: false, itemStyle: { color: ELEMENT.info }, // 图例图标取 itemStyle.color，不设会跟 lineStyle 撞色
      lineStyle: { width: 2, color: ELEMENT.info },
      areaStyle: { color: 'rgba(144,147,153,0.12)' },
      // null 值会让 ECharts 断线，正好表达"首次采样无数据"
      data: history.value.map((p) => p.readBytesPerSec)
    },
    {
      name: '写速率',
      type: 'line',
      smooth: true,
      showSymbol: false, itemStyle: { color: ELEMENT.danger }, // 图例图标取 itemStyle.color，不设会跟 lineStyle 撞色
      lineStyle: { width: 2, color: ELEMENT.danger },
      areaStyle: { color: 'rgba(245,108,108,0.12)' },
      data: history.value.map((p) => p.writeBytesPerSec)
    }
  ]
}))

const iopsChartOption = computed(() => ({
  tooltip: {
    trigger: 'axis',
    valueFormatter: (v) => (v === null || v === undefined ? '--' : `${v} IOPS`)
  },
  legend: { bottom: 0, textStyle: { fontSize: 11 } },
  grid: { left: 56, right: 20, top: 20, bottom: 48 },
  xAxis: timeAxis(),
  yAxis: valueAxis(),
  series: [
    {
      name: '读 IOPS',
      type: 'line',
      smooth: true,
      showSymbol: false, itemStyle: { color: ELEMENT.primary }, // 图例图标取 itemStyle.color，不设会跟 lineStyle 撞色
      lineStyle: { width: 2, color: ELEMENT.primary },
      data: history.value.map((p) => p.readOpsPerSec)
    },
    {
      name: '写 IOPS',
      type: 'line',
      smooth: true,
      showSymbol: false, itemStyle: { color: ELEMENT.warning }, // 图例图标取 itemStyle.color，不设会跟 lineStyle 撞色
      lineStyle: { width: 2, color: ELEMENT.warning },
      data: history.value.map((p) => p.writeOpsPerSec)
    }
  ]
}))

// ---------- 数据加载 ----------
async function loadData() {
  // 防止请求重叠：上一次没回来就不发下一个
  if (inFlight) return
  inFlight = true
  loading.value = true
  try {
    const res = await getServerMetrics({ window: historyWindow.value })
    // 响应拦截器不解包，业务数据在 res.data.data
    const d = res.data && res.data.data
    if (!d) return
    server.value = d.server || {}
    cpu.value = d.cpu || {}
    memory.value = d.memory || {}
    diskIo.value = d.diskIo || {}
    fileSystems.value = d.fileSystems || []
    history.value = d.history || []
    windowMeta.value = {
      window: d.window || historyWindow.value,
      bucketSeconds: Number(d.bucketSeconds || 0)
    }
    stale.value = !!d.stale
    lastError.value = d.lastError || ''
    errorCode.value = d.errorCode || ''
    collectedAt.value = d.collectedAt || ''
  } catch (e) {
    stale.value = true
    lastError.value = (e && e.message) || '请求失败'
  } finally {
    loading.value = false
    inFlight = false
  }
}

// ---------- 轮询管理 ----------
function startTimer() {
  stopTimer()
  timer = setInterval(loadData, interval.value)
}

function stopTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}

function restartTimer() {
  if (autoRefresh.value) {
    startTimer()
  }
}

/** 切换时间窗口后立即回源一次，不等待下一个轮询周期 */
function onWindowChange() {
  loadData()
}

function onAutoRefreshChange(val) {
  if (val) {
    startTimer()
    loadData()
  } else {
    stopTimer()
  }
}

// 页面隐藏时暂停轮询，可见时恢复 —— 减少无意义的服务器压力
function onVisibilityChange() {
  if (document.hidden) {
    stopTimer()
  } else if (autoRefresh.value) {
    startTimer()
    loadData()
  }
}

onMounted(() => {
  loadData().then(() => {
    if (autoRefresh.value) startTimer()
  })
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onBeforeUnmount(() => {
  stopTimer()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})

// keep-alive 场景
onActivated(() => {
  if (autoRefresh.value && !timer) {
    startTimer()
    loadData()
  }
})

onDeactivated(() => stopTimer())

// ---------- 格式化 ----------
function fmtPercent(v) {
  if (v === null || v === undefined || Number.isNaN(v)) return '--'
  return `${Number(v).toFixed(1)}%`
}

function fmtBytes(bytes) {
  if (bytes === null || bytes === undefined || Number.isNaN(bytes)) return '--'
  const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB']
  let n = Number(bytes)
  let i = 0
  if (n === 0) return '0 B'
  while (n >= 1024 && i < units.length - 1) {
    n /= 1024
    i++
  }
  return `${n.toFixed(n >= 100 || i === 0 ? 0 : 1)} ${units[i]}`
}

function fmtRate(bytesPerSec) {
  if (bytesPerSec === null || bytesPerSec === undefined || Number.isNaN(bytesPerSec)) return '--'
  return `${fmtBytes(bytesPerSec)}/s`
}

function fmtDuration(seconds) {
  if (seconds === null || seconds === undefined || Number.isNaN(seconds)) return '--'
  const d = Math.floor(seconds / 86400)
  const h = Math.floor((seconds % 86400) / 3600)
  const m = Math.floor((seconds % 3600) / 60)
  if (d > 0) return `${d} 天 ${h} 小时`
  if (h > 0) return `${h} 小时 ${m} 分钟`
  return `${m} 分钟`
}

function formatTime(ts, short = false) {
  if (!ts) return ''
  const d = new Date(ts)
  const p = (v) => String(v).padStart(2, '0')
  return short
    ? `${p(d.getHours())}:${p(d.getMinutes())}`
    : `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

function progressColor(percent) {
  if (percent === null || percent === undefined) return ELEMENT.info
  if (percent >= 90) return ELEMENT.danger
  if (percent >= 75) return ELEMENT.warning
  return ELEMENT.success
}
</script>

<style scoped>
.server-monitor-page { display: flex; flex-direction: column; gap: 16px; }

.page-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
}

.page-head h2 {
  margin: 0 0 4px;
  font-size: 20px;
  font-weight: 700;
  color: var(--color-text);
}

.page-head p {
  margin: 0;
  font-size: 12px;
  color: var(--color-text-secondary);
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.interval-select {
  width: 96px;
}

.window-select {
  width: 132px;
}



/* KPI 卡片 —— 与相机状态页保持一致的视觉语言 */
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 12px;
}

.kpi :deep(.el-card__body) {
  padding: 16px;
}

.kpi span {
  display: block;
  font-size: 12px;
  color: var(--color-text-secondary);
  margin-bottom: 6px;
}

.kpi strong {
  display: block;
  font-size: 28px;
  font-weight: 700;
  color: var(--color-text);
  line-height: 1;
}

.kpi small {
  display: block;
  margin-top: 6px;
  font-size: 12px;
  color: var(--color-text-placeholder);
}

.kpi.danger strong {
  color: var(--color-error);
}

.kpi-bar {
  margin-top: 8px;
}

/* 图表区 */
.chart-grid {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 12px;
}

.chart-card :deep(.el-card__body) {
  padding: 12px 16px 16px;
}

.card-title {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  gap: 10px;
}

.card-title span {
  font-size: 14px;
  font-weight: 700;
  color: var(--color-text);
}

.card-title small {
  font-size: 12px;
  color: var(--color-text-placeholder);
}

/* 表格与信息卡 */
.kpi, .chart-card, .table-card, .info-card { border-radius: 14px; border: 1px solid var(--color-border); }

.table-card :deep(.el-card__body),
.info-card :deep(.el-card__body) {
  padding: 14px 16px;
}

/* 窄屏降级为单列 */
@media (max-width: 1100px) {
  .kpi-grid,
  .chart-grid {
    grid-template-columns: repeat(2, 1fr);
  }
}

@media (max-width: 720px) {
  .kpi-grid,
  .chart-grid {
    grid-template-columns: 1fr;
  }
}
</style>
