import request from '../utils/request'

/**
 * 统计对比 API（2026-12-11）
 *
 * 后端 StatsCompareController：/v1/analytics/stats-compare/*
 *
 * ★ 全部用 GET：SecurityConfig 里 POST /api/v1/analytics/** 是 ADMIN-only
 * （留给回补/重算这类重操作）。统计对比是纯只读页面，页签 min_role=0，
 * 用 POST 会让普通用户点开直接 403。
 */

/** 页面初始化选项：维度树、缺陷类型清单、粒度可用性、水位、上限。 */
export function getStatsCompareMetadata(params) {
  return request({ url: '/v1/analytics/stats-compare/metadata', method: 'get', params })
}

/**
 * 主查询：一次返回图表系列 + 多指标表格（两种行视角）+ 汇总。
 *
 * @param {Object} params
 * @param {string} [params.metrics]    逗号分隔的统计维度（2026-12-11 多选，最多 3 个）
 * @param {string} [params.metric]     旧的单指标参数（兼容保留，metrics 优先）
 * @param {string} params.dimension    LINE / STATION / CAMERA
 * @param {string} params.objectIds    逗号分隔的对比对象 ID（最多 8 个）
 * @param {string} [params.defectTypes] 逗号分隔的缺陷类型（仅 DEFECT_TYPE）
 * @param {string} [params.seriesBy]   TYPE / OBJECT
 * @param {string} params.granularity  HOUR / SHIFT / DAY / WEEK / MONTH / QUARTER
 * @param {string} params.start        yyyy-MM-dd
 * @param {string} params.end          yyyy-MM-dd
 */
export function queryStatsCompare(params) {
  return request({ url: '/v1/analytics/stats-compare/query', method: 'get', params })
}
