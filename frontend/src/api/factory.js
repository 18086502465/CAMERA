import request from '../utils/request'

export function getFactoryList(params) {
  return request.get('/factories', { params })
}

/**
 * 注册页专用：匿名可读的工厂精简列表（仅 id / factoryCode / factoryName）。
 *
 * ★ 2026-12-12 修复「注册页打不开」：原先注册页复用 getFactoryList()，
 *   即 `GET /api/factories?size=100` —— 需登录，未登录必 401；
 *   响应拦截器对 401 的处置是「清 token + 跳登录页」，
 *   于是直连 /register 一律被弹回 /login，注册功能整体不可用。
 *   后端为此单独开了只读精简端点（SecurityConfig 已单独放行）。
 */
export function getPublicFactoryOptions() {
  return request.get('/factories/public-options')
}

export function createFactory(data) {
  return request.post('/factories', data)
}

export function updateFactory(id, data) {
  return request.put(`/factories/${id}`, data)
}

export function deleteFactory(id) {
  return request.delete(`/factories/${id}`)
}
