/**
 * 相机行数据归一化（2026-12-12 抽出，相机在线 / 相机清单 / 相机详情共用）
 * ============================================================
 * 为什么抽出来：三个页面原本各写一套「相机 + 图片汇总」的拼装逻辑，
 * 同一台相机在三处显示的状态/心跳/上传判定会不一致，字段名也不一致
 * （识别总数 / 检测总数、正确数 / OK 数、异常数 / 缺陷数）。
 *
 * 这里把**唯一口径**收在一处：
 *   · 在线状态：后端 onlineState 优先（心跳判定），设备自报的 status 不采信；
 *   · 图片/缺陷：来自 camera-summaries，按 camera_code 匹配（名称重名不能当键）；
 *   · 上传时效：与该相机**自身节奏**比（P90 内正常 / P99 内延迟 / 超出离线）。
 *
 * 纯函数、无 Vue 依赖，便于单测与复用。
 */
import { buildCameraSummaryIndex, countCameraNames, findCameraSummary } from './camera-identity.js'

export const toTimeText = (value) => {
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

/**
 * 上传时效：与该相机**自身节奏**比。
 *
 * 历史教训（2026-12-12）：原先写死「30 秒内正常、120 秒内延迟」，而现场相机是按工位节拍
 * 触发上传，各台 P90 间隔实测从 10 秒到 28 分钟不等 —— 结果 19 台有图相机**全部**被判
 * 「上传 离线」。判据错，不是相机错。
 *
 * 现口径（后端 {@code CameraUploadCadenceTask} 每 30 分钟学习一次并落到 camera_status）：
 *   · age ≤ max(1.5 × 自身 P90, 5 分钟)      → 正常
 *   · age ≤ max(自身 P99, 10 × P90, 30 分钟) → 延迟
 *   · 更长                                   → 离线
 *
 * 为什么要那两个下限（2026-12-12 上线后第一轮实测暴露）：
 *   相机是**批量入库**的（同一秒补传几十张），P90 会被压成 60 秒甚至更低；
 *   若按 1:1 判，节奏 10 秒一张的相机一停 2 分钟就红，比旧阈值还激进 —— 换个方向误报。
 *   下限的作用是「再快的相机，5 分钟内不判延迟、30 分钟内不判离线」；
 *   真正的停采由断流告警（10 分钟巡检、按同时段基线）负责，界面标签只做一眼可读的提示。
 *
 * @param {string|Array} value    最近上传时间
 * @param {object} cadence        { p90, p99 } 秒；缺省表示该相机尚无基线
 */
const NO_BASELINE_NORMAL_SECONDS = 300
const NO_BASELINE_DELAY_SECONDS = 1800

export const deriveUploadState = (value, cadence = {}) => {
  const date = parseTime(value)
  if (!date) return 'none'
  const age = (Date.now() - date.getTime()) / 1000
  if (age <= 0) return 'normal' // 时钟漂移（设备时间超前）不该被判成异常
  const p90 = Number(cadence.p90) > 0 ? Number(cadence.p90) : 0
  const p99 = Number(cadence.p99) > 0 ? Number(cadence.p99) : 0
  if (!p90) {
    if (age <= NO_BASELINE_NORMAL_SECONDS) return 'normal'
    return age <= NO_BASELINE_DELAY_SECONDS ? 'delay' : 'offline'
  }
  const normalMax = Math.max(p90 * 1.5, NO_BASELINE_NORMAL_SECONDS)
  const offlineMax = Math.max(p99, p90 * 10, NO_BASELINE_DELAY_SECONDS)
  if (age <= normalMax) return 'normal'
  return age <= offlineMax ? 'delay' : 'offline'
}

/** 兼容旧调用（无基线版本）：相机详情/心跳兜底等处仍按保守常量判 */
export const deriveTimeliness = (value) => deriveUploadState(value, {})

/** 节奏的**人类可读**描述，用于 tooltip：「通常 40 秒一传」 */
export const uploadCadenceText = (p90) => {
  const n = Number(p90)
  if (!Number.isFinite(n) || n <= 0) return ''
  if (n < 60) return `${Math.round(n)} 秒一传`
  if (n < 3600) {
    const m = Math.floor(n / 60)
    const s = Math.round(n % 60)
    return s ? `${m} 分 ${s} 秒一传` : `${m} 分钟一传`
  }
  return `${Math.round(n / 3600)} 小时一传`
}

/** 距今多久（用于 tooltip，避免只给一个绝对时间） */
const ageText = (value) => {
  const date = parseTime(value)
  if (!date) return ''
  const age = Math.max(0, (Date.now() - date.getTime()) / 1000)
  if (age < 60) return `${Math.round(age)} 秒前`
  if (age < 3600) return `${Math.floor(age / 60)} 分钟前`
  if (age < 86400) return `${Math.floor(age / 3600)} 小时前`
  return `${Math.floor(age / 86400)} 天前`
}

/**
 * 「上传」单元格 tooltip：说清两件事 —— 最近一次何时（距今多久）、这台相机的正常节奏是多少。
 * 只给一个红/黄标签而不给基线，页面使用者无法判断该不该管。
 */
export const uploadStateTip = (row = {}) => {
  const when = row.lastUploadTime || ''
  const ago = ageText(when)
  const cadence = uploadCadenceText(row.expectedUploadP90Seconds)
  const left = when ? `最近上传 ${when}${ago ? `（${ago}）` : ''}` : '暂无上传记录'
  return cadence ? `${left}；该相机近 7 天通常 ${cadence}` : left
}

/** 在线但心跳超过 30 秒未更新 → 显示「延迟」而不是「离线」（链路仍在） */
const HEARTBEAT_NORMAL_SECONDS = 30
export const deriveHeartbeatState = (item, reportTime) => {
  const onlineState = String(item.onlineState || '').toUpperCase()
  if (onlineState === 'OFFLINE') return 'offline'
  if (onlineState === 'ONLINE') {
    const age = Number(item.heartbeatAgeSeconds)
    return Number.isFinite(age) && age > HEARTBEAT_NORMAL_SECONDS ? 'delay' : 'normal'
  }
  // 老版本后端没有 onlineState 时按时间差兜底，避免整列空白
  return deriveTimeliness(reportTime)
}

export const heartbeatAgeText = (item) => {
  const age = Number(item.heartbeatAgeSeconds)
  if (!Number.isFinite(age)) return ''
  if (age < 60) return `${age} 秒前`
  if (age < 3600) return `${Math.floor(age / 60)} 分钟前`
  if (age < 86400) return `${Math.floor(age / 3600)} 小时前`
  return `${Math.floor(age / 86400)} 天前`
}

/**
 * 运行状态码：0 停止 / 1 运行 / 2 故障 / 3 待机 / 9 离线
 * 在线状态优先于设备自报工况 —— 通信断了就无法断言它在运行。
 */
export const toStatusCode = (row) => {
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

export const RUN_STATUS_TEXT = { 0: '停止', 1: '运行', 2: '故障', 3: '待机', 9: '离线' }
export const RUN_STATUS_TYPE = { 0: 'info', 1: 'success', 2: 'danger', 3: 'warning', 9: 'info' }
export const runStatusText = (code) => RUN_STATUS_TEXT[code] || '未知'
export const runStatusType = (code) => RUN_STATUS_TYPE[code] || 'info'

export const timelinessText = (state) => ({ normal: '正常', delay: '延迟', offline: '离线', none: '暂无' }[state] || '暂无')
export const timelinessType = (state) => ({ normal: 'success', delay: 'warning', offline: 'danger', none: 'info' }[state] || 'info')

export const severityKey = (severity) => {
  const s = String(severity || '').toUpperCase()
  if (s === 'HIGH' || s === '高' || s === '严重') return 'high'
  if (s === 'MEDIUM' || s === '中' || s === '重大') return 'medium'
  return 'low'
}
export const severityText = (severity) => ({ high: '高', medium: '中', low: '低' }[severityKey(severity)] || '低')
export const severityTag = (severity) => ({ high: 'danger', medium: 'warning', low: 'info' }[severityKey(severity)] || 'info')

/**
 * 资源指标（CPU / 内存 / 温度）的出处说明。
 *
 * 为什么必须给 tooltip（2026-12-12）：这三个值来自设备**最后一次心跳**自报，
 * 不是服务器实时探活 —— 一台停报 10 天的相机，库里仍留着它掉线前的 64℃。
 * 只显示一个 64℃ 的绿药丸会让人以为"现在 64 度"，其实那是 12-02 的数字。
 * 所以：数值照旧显示（那是设备真实上报的），但必须标清"取自哪次心跳、距今多久"，
 * 心跳已离线的相机再降饱和度，一眼区分"实时"与"快照"。
 */
export const resourceTip = (row = {}, label = '') => {
  const head = label ? `${label} ` : ''
  const when = row.reportTime || ''
  if (!when) return `${head}设备未上报资源指标`
  const ago = ageText(when)
  const stale = String(row.heartbeatState || '') === 'offline'
  return `${head}取自最后心跳 ${when}${ago ? `（${ago}）` : ''}${stale ? '；该相机当前离线，数值为离线前快照' : ''}`
}

/** 心跳已离线时资源值是过期快照 → 单元格降饱和度（不隐藏，隐藏会让人以为设备没报过） */
export const isResourceStale = (row = {}) => String(row.heartbeatState || '') === 'offline'

export const formatPercent = (value) => value == null ? '-' : `${Number(value).toFixed(1)}%`
export const formatTemperature = (value) => value == null ? '-' : `${Number(value).toFixed(1)}℃`

export const metricClass = (value, type = 'usage') => {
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

/** 「CV-1 棉芯污点检测」式的工位标签：编码已在名称里时不重复拼 */
export const stationLabel = (item = {}) => {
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

/** camera-summaries 原始行 → 匹配索引所需的扁平结构 */
export const normalizeImageSummaryRow = (summaryRow) => {
  const latestImages = Array.isArray(summaryRow.latestImages) ? summaryRow.latestImages.map(normalizeImage) : []
  const latestImage = latestImages[0] || null
  const lastUploadTime = toTimeText(summaryRow.latestTime || latestImage?.receiveTime || latestImage?.createTime || latestImage?.uploadTime)
  return {
    source: summaryRow,
    // 身份字段必须透传：buildCameraSummaryIndex 靠 cameraCode/cameraId 建索引
    cameraCode: summaryRow.cameraCode,
    cameraId: summaryRow.cameraId,
    deviceId: summaryRow.deviceId,
    cameraName: summaryRow.cameraName,
    latestImages,
    latestImage,
    lastUploadTime,
    sortTime: lastUploadTime,
    imageCount: Number(summaryRow.imageCount || 0),
    defectCount: Number(summaryRow.defectCount || 0),
    highCount: Number(summaryRow.highCount || 0),
    mediumCount: Number(summaryRow.mediumCount || 0),
    lowCount: Number(summaryRow.lowCount || 0)
  }
}

export const normalizeImage = (img) => ({
  ...img,
  captureTimeText: toTimeText(img.captureTime),
  uploadTimeText: toTimeText(img.uploadTime),
  createTimeText: toTimeText(img.createTime || img.receiveTime),
  sortTime: toTimeText(img.receiveTime || img.createTime || img.uploadTime || img.captureTime),
  defectCount: img.defectCount ?? (Array.isArray(img.defects) ? img.defects.length : 0),
  highCount: Number(img.highCount || 0),
  mediumCount: Number(img.mediumCount || 0),
  lowCount: Number(img.lowCount || 0)
})

/** camera-summaries 列表 → { byCode, byUniqueName } 索引 */
export const buildSummaryIndex = (summaryList) => {
  const rows = (summaryList || []).map(normalizeImageSummaryRow)
  const index = buildCameraSummaryIndex(rows)
  return { byCode: index.byCode, byUniqueName: index.byUniqueName }
}

/**
 * 相机 options 一行 + 图片汇总索引 → 页面表格行。
 *
 * @param {object} item /cameras/options 的一行
 * @param {object} ctx  { summaryIndex, nameCounts, index, cadenceFallback }
 *                      cadenceFallback = 本页已知基线的中位数（该相机自身无基线时兜底，
 *                      避免「样本不足的相机」被一套无关常量判成离线）
 */
export const normalizeCameraRow = (item, { summaryIndex, nameCounts, index, cadenceFallback } = {}) => {
  const reportTime = toTimeText(item.reportTime || item.timestamp || item.lastHeartbeatAt)
  const cameraCode = item.cameraCode || item.deviceId || item.cameraId || '-'
  const cameraName = item.cameraName || cameraCode
  const rawDbId = Number(item.id ?? item.cameraStatusId ?? item.statusId)
  const imageSummary = (summaryIndex && nameCounts)
    ? (findCameraSummary(summaryIndex, { ...item, cameraCode, cameraName }, nameCounts) || {})
    : {}
  const lastUploadTime = imageSummary.lastUploadTime || toTimeText(item.lastUploadAt) || ''
  const latestImages = imageSummary.latestImages || []
  // 自身节奏优先；没有（近 7 天样本不足 / 从未上传）时用本页中位数兜底
  const ownP90 = Number(item.expectedUploadP90Seconds) > 0 ? Number(item.expectedUploadP90Seconds) : 0
  const p90 = ownP90 || Number(cadenceFallback) || 0
  const p99 = ownP90
    ? Number(item.expectedUploadP99Seconds) || 0
    : (p90 ? Math.max(p90 * 4, 600) : 0)
  return {
    ...item,
    cameraCode,
    cameraName,
    factoryName: String(item.factoryName || '').trim(),
    lineName: String(item.lineName || item.lineCode || '').trim(),
    stationName: stationLabel(item),
    productName: item.productName || '-',
    reportTime,
    lastUploadTime,
    latestImage: imageSummary.latestImage || null,
    latestImages,
    statusCode: toStatusCode(item),
    recognizeCount: item.recognizeCount ?? item.totalCount ?? 0,
    correctCount: item.correctCount ?? item.okCount ?? 0,
    abnormalCount: item.abnormalCount ?? item.ngCount ?? 0,
    // ★ 2026-12-13：相机类型 + 计数器归零判定（详见后端 lastNonZeroCount 注释）。
    //   TEST 相机不上传图片、不参与产能统计；累计计数=0 但有非零历史 = 设备重启后归零。
    isTestCamera: String(item.cameraType || '').toUpperCase() === 'TEST',
    lastRecognizeCount: Number(item.lastRecognizeCount || 0),
    lastReportTime: toTimeText(item.lastReportTime || ''),
    heartbeatState: deriveHeartbeatState(item, reportTime),
    heartbeatAgeText: heartbeatAgeText(item),
    expectedUploadP90Seconds: p90 || null,
    expectedUploadP99Seconds: p99 || null,
    uploadState: deriveUploadState(lastUploadTime, { p90, p99 }),
    imageCount: imageSummary.imageCount || 0,
    defectCount: imageSummary.defectCount || 0,
    highCount: imageSummary.highCount || 0,
    mediumCount: imageSummary.mediumCount || 0,
    lowCount: imageSummary.lowCount || 0,
    errorMessage: item.errorMessage || '-',
    dbSortId: Number.isFinite(rawDbId) ? rawDbId : Number.MAX_SAFE_INTEGER,
    sourceIndex: index
  }
}

/** 中位数（空数组返回 0） */
const median = (values) => {
  const list = values.filter((v) => Number(v) > 0).sort((a, b) => a - b)
  if (!list.length) return 0
  const mid = list.length >> 1
  return list.length % 2 ? list[mid] : Math.round((list[mid - 1] + list[mid]) / 2)
}

/** 一次性把 options 列表转成表格行（含重名判定，必须按相机列表而不是汇总列表） */
export const normalizeCameraRows = (optionList, summaryList) => {
  const list = Array.isArray(optionList) ? optionList : []
  const nameCounts = countCameraNames(list)
  const summaryIndex = buildSummaryIndex(summaryList)
  // 本页已知基线的中位数：给「自身样本不足」的相机兜底，比全站统一常量更贴近现场
  const cadenceFallback = median(list.map((item) => item.expectedUploadP90Seconds))
  return list.map((item, index) => normalizeCameraRow(item, { summaryIndex, nameCounts, index, cadenceFallback }))
}
