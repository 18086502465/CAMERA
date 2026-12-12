import request from '../utils/request'

/**
 * 报表中心接口（2026-12-12 新增）。
 *
 * 与 api/analytics.js 的区别：那个是老看板（图片口径、看板部件驱动），
 * 这个是报表中心（计数口径、固定 8 个 Tab）。两套接口刻意分开，
 * 不共用 —— 共用会让「口径切换」变成改一个接口影响两处页面。
 *
 * 参数命名约定：
 *   · 区间一律 start / end（yyyy-MM-dd）
 *   · 月一律 month（yyyy-MM）
 *   · 产线多选一律 lineIds（逗号分隔字符串，空 = 全部）
 */

const BASE = '/v1/report-center'

/** 页面元数据：产线、工位、配置、数据水位、口径摘要、数据健康 */
export const getReportOptions = () => request({ url: `${BASE}/options`, method: 'get' })

/** 概览：KPI + 日趋势 + 产线风险排名 + 数据健康 */
export const getReportOverview = (params) =>
  request({ url: `${BASE}/overview`, method: 'get', params })

/** 生产日报（当日实时 / 历史读快照，无快照自动落库） */
export const getReportDaily = (params) =>
  request({ url: `${BASE}/daily`, method: 'get', params })

/** 月历（某月每天的检测量与 NG率） */
export const getReportCalendar = (params) =>
  request({ url: `${BASE}/daily/calendar`, method: 'get', params })

/** 生产月报：近 N 月趋势 + 产线×月矩阵 + 覆盖率 */
export const getReportMonthly = (params) =>
  request({ url: `${BASE}/monthly`, method: 'get', params })

/** 单产线分析：工位贡献 + 工位×日热力 + 日趋势 */
export const getReportLine = (params) =>
  request({ url: `${BASE}/line`, method: 'get', params })

/** 工位横比：跨产线同工位 + 对齐诊断 */
export const getReportStationCompare = (params) =>
  request({ url: `${BASE}/station-compare`, method: 'get', params })

/** 缺陷分析：类型帕累托 + 类型×工位 + 类型×月 */
export const getReportDefect = (params) =>
  request({ url: `${BASE}/defect`, method: 'get', params })

/** 产线配置 + 锁版审计 */
export const getReportConfig = () => request({ url: `${BASE}/config`, method: 'get' })

/** 更新单条产线配置（ADMIN） */
export const updateReportConfig = (lineId, data) =>
  request({ url: `${BASE}/config/${lineId}`, method: 'put', data })

/** 手动补锁某日（ADMIN） */
export const lockReportDay = (date) =>
  request({ url: `${BASE}/daily/${date}/lock`, method: 'post' })

/** 锁版审计记录 */
export const getReportLockLogs = (limit = 30) =>
  request({ url: `${BASE}/lock-logs`, method: 'get', params: { limit } })
