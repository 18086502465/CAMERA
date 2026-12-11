import request from '../utils/request'

// 产品品牌管理 API
//
// 路径说明（2026-12-11 更新）：
//   getBrandList / getAllBrands 走 StatsController.getBrands（GET /api/stats/brands，一次返回全部）。
//   getBrandDetail / createBrand / updateBrand / deleteBrand 走 DimProductBrandController
//   （/api/dim-product-brand/**）—— 后端 CRUD 已于 2026-12-11 补齐，写操作需 ADMIN。
//   品牌表只有 brand_id / brand_code / brand_name 三字段，无分页/排序/系统内置/创建时间。

// 获取品牌列表（后端实现：StatsController.getBrands，返回全部）
export function getBrandList(params) {
  return request({
    url: '/stats/brands',
    method: 'get',
    params
  })
}

// 获取品牌详情（DimProductBrandController，2026-12-11 补齐）
export function getBrandDetail(id) {
  return request({
    url: `/dim-product-brand/${id}`,
    method: 'get'
  })
}

// 创建品牌（ADMIN，2026-12-11 补齐）
export function createBrand(data) {
  return request({
    url: '/dim-product-brand',
    method: 'post',
    data
  })
}

// 更新品牌（ADMIN，2026-12-11 补齐）
export function updateBrand(id, data) {
  return request({
    url: `/dim-product-brand/${id}`,
    method: 'put',
    data
  })
}

// 删除品牌（ADMIN，2026-12-11 补齐；被检测记录引用时后端拒绝）
export function deleteBrand(id) {
  return request({
    url: `/dim-product-brand/${id}`,
    method: 'delete'
  })
}

// 获取所有品牌（用于下拉选择）
// 后端实现：StatsController.getBrands —— 该接口不接受分页参数，一次返回全部
export function getAllBrands() {
  return request({
    url: '/stats/brands',
    method: 'get'
  })
}
