import request from '../utils/request'

/**
 * 异常告警中心 API（2026-12-08 新增）。
 *
 * 数据源是新表 sys_exception_event，与旧告警页（/api/alerts，读 fact_anomaly_alert）
 * 并存：第一期双写，旧页不受影响。
 *
 * 权限：读接口登录即可；resolve / resolve-batch 需要 ADMIN（后端 @PreAuthorize 双保险）。
 */

/**
 * 分页查询异常事件。
 *
 * @param {Object} params
 * @param {string} [params.category]   SERVER / CAMERA / IMAGE / BUSINESS / SECURITY（对应五个 tab）
 * @param {string} [params.eventType]  细分类型
 * @param {string} [params.severity]   CRITICAL / HIGH / WARNING / INFO
 * @param {boolean} [params.resolved]  true=已解决 false=未解决 不传=全部
 * @param {string} [params.cameraCode] 相机编码
 * @param {string} [params.startTime]  yyyy-MM-dd HH:mm:ss
 * @param {string} [params.endTime]
 * @param {string} [params.keyword]
 * @param {number} [params.page]       页码（1 起）
 * @param {number} [params.size]       每页条数（后端上限 500，超出截断并回显 truncated）
 */
export function getExceptionList(params) {
  return request.get('/v1/exceptions', { params })
}

/** 五个 tab 的角标：{SERVER:{...}, CAMERA:{...}, IMAGE:{...}, BUSINESS:{...}, SECURITY:{...}, todayNewTotal} */
export function getExceptionSummary() {
  return request.get('/v1/exceptions/summary')
}

/** 事件类型分布（tab 内小统计）。 */
export function getExceptionTypeDistribution(params) {
  return request.get('/v1/exceptions/type-distribution', { params })
}

/** 详情（含 detail_json 原文，前端自行解析渲染）。 */
export function getExceptionDetail(id) {
  return request.get(`/v1/exceptions/${id}`)
}

/** 认领事件（ADMIN）：未解决 → 处理中，状态列显示认领人（P1-8 三态） */
export function acknowledgeException(id) {
  return request.post(`/v1/exceptions/${id}/acknowledge`)
}

/** 标记已解决（ADMIN）。data: {comment} */
export function resolveException(id, data) {
  return request.post(`/v1/exceptions/${id}/resolve`, data)
}

/** 批量标记已解决（ADMIN，单次上限 200）。data: {ids:[], comment} */
export function resolveExceptionBatch(data) {
  return request.post('/v1/exceptions/resolve-batch', data)
}

/**
 * 上传失败率窗口汇总。
 *
 * ★ 返回的 failureRate 在无样本时是 null ——「无数据 ≠ 0」，前端要显示「未接入」
 * 而不是 0%，否则现场会误以为一切正常。
 */
export function getUploadRateWindow(params) {
  return request.get('/v1/upload-rate/window', { params })
}

/** 上传失败率趋势（ECharts）。params: {hours, bucketMinutes} */
export function getUploadRateTrend(params) {
  return request.get('/v1/upload-rate/trend', { params })
}

/**
 * 下载隔离样本原始字节（ADMIN）。
 *
 * 后端强制 Content-Disposition: attachment —— 样本是未通过校验的设备端原始字节，
 * 内联渲染有内容嗅探/XSS 风险。
 */
export function downloadQuarantineSample(relativePath) {
  return request.get('/v1/defect-images/quarantine/file', {
    params: { path: relativePath },
    responseType: 'blob'
  })
}
