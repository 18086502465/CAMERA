import request from '../utils/request'

/**
 * 页面页签配置（2026-12-11）
 *
 * GET 返回 {configured, tabs}；configured=false 表示表未初始化，前端回退内置默认。
 * 普通用户只会拿到自己可见的页签；管理员传 all=true 可看到含隐藏项的全量列表。
 */
export const getPageTabs = (params) => request({ url: '/v1/system/page-tabs', method: 'get', params })

/** 修改单个页签（仅管理员）。保存后需重新登录才生效。 */
export const updatePageTab = (tabKey, data) =>
  request({ url: `/v1/system/page-tabs/${encodeURIComponent(tabKey)}`, method: 'put', data })
