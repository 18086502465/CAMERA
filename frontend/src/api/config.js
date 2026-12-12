import request from '../utils/request'

/**
 * 基础配置资源 API（2026-12-12 新增）。
 *
 * <p><b>背景</b>：{@code ConfigView.vue} 原来直接 {@code import request}，
 * 在页面里拼 {@code '/' + apiPath(type)} 做工厂/产线/工位/相机/用户的通用 CRUD。
 * 端点路径散落在视图里，违反规范 N3 §5。</p>
 *
 * <p><b>为什么要保留「按 type 动态取路径」</b>：配置页是一个通用表格，
 * 五个资源共用同一套列表/新增/编辑/删除交互。硬编码成 5 组函数会让
 * ConfigView 的判断分支从 1 处变 5 处，反而更乱。因此这里保留
 * {@link getResourcePath} 的映射表 —— 路径仍只有一处定义，页面不再持有。</p>
 */

/**
 * 资源类型 → 后端路径段。
 *
 * <p>与后端 Controller 的 {@code @RequestMapping} 一一对应，**改后端路径只改这里**。
 * 相机与用户走各自的 Controller（{@code /cameras}、{@code /user}），
 * 工厂/产线/工位走 {@code /factories}、{@code /lines}、{@code /workstations}。</p>
 */
const RESOURCE_PATH = {
  factory: 'factories',
  line: 'lines',
  workstation: 'workstations',
  camera: 'cameras',
  user: 'user'
}

/** 该类型是否支持通用 CRUD（未知类型返回 undefined，调用方据此兜底） */
export function getResourcePath(type) {
  return RESOURCE_PATH[type]
}

/** 通用列表（分页） */
export function listResource(type, params) {
  return request({
    url: '/' + getResourcePath(type),
    method: 'get',
    params
  })
}

/** 通用新增 */
export function createResource(type, body) {
  return request({
    url: '/' + getResourcePath(type),
    method: 'post',
    data: body
  })
}

/** 通用更新 */
export function updateResource(type, id, body) {
  return request({
    url: '/' + getResourcePath(type) + '/' + id,
    method: 'put',
    data: body
  })
}

/** 通用删除 */
export function deleteResource(type, id) {
  return request({
    url: '/' + getResourcePath(type) + '/' + id,
    method: 'delete'
  })
}

/**
 * 删除/更新前的依赖探测（风险确认用）。
 *
 * <p>返回该资源被引用的条数（如工厂下的产线数、相机的心跳数），
 * 前端的「阻断删除」判定与后端 DELETE 的实际拦截条件严格一致 ——
 * 前端不得比后端更严（表现为按钮点了没反应），也不得更松（白跑一趟请求）。</p>
 *
 * <p>用户类型没有依赖端点，调用方不应调用本函数（见 {@code useConfigRiskConfirm}）。</p>
 */
export function getResourceDependencies(type, id) {
  return request({
    url: '/' + getResourcePath(type) + '/' + id + '/dependencies',
    method: 'get'
  })
}

/**
 * 用户列表（配置页的下拉与表格用）。
 *
 * <p>注意与 {@link listResource}('user') 的区别：这里固定了前端期望的分页参数形状，
 * 因为用户列表要一次性拿够选项（现场仅 2 个用户，200 足够）。</p>
 */
export function listUsers(params = { page: 1, size: 200 }) {
  return request({
    url: '/' + RESOURCE_PATH.user,
    method: 'get',
    params
  })
}
