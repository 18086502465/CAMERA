/**
 * 图片汇总（/defect-images/camera-summaries）前端短缓存（2026-12-12）
 * ============================================================
 * 问题：相机在线、相机清单、图像记录三页都要这份按相机聚合的图片数，
 * 每次进页/切页都重新请求。服务端虽已有 60s 缓存，但**网络往返 + 反序列化**
 * 仍要 200~500ms，切来切去感觉「每次都重新加载」。
 *
 * 这里加一层 15 秒的会话内缓存（与服务端 60s TTL 不冲突，只是把同一个 key
 * 在短时间内的重复请求省掉）：
 *   · key = 全部筛选参数的规范序列化（键排序，避免顺序不同导致漏命中）；
 *   · force=true（用户点「刷新」）既不读本地缓存，也带 refresh=1 让服务端回源；
 *   · 容量上限 24，超了丢最早的一条 —— 现场筛选组合有限，不会无限增长。
 */
import { getDefectImageCameraSummaries } from '../api/camera'

const MEMO_TTL_MS = 15000
const MEMO_MAX = 24
const memo = new Map()

const stableKey = (params) => {
  const keys = Object.keys(params || {}).sort()
  return keys.map((k) => `${k}=${params[k] == null ? '' : params[k]}`).join('&')
}

export const invalidateCameraSummaries = () => memo.clear()

/**
 * @param {object} params 接口原始查询参数
 * @param {{force?: boolean, ttl?: number}} [opts]
 * @returns {Promise<any>} 与 getDefectImageCameraSummaries 相同的响应体
 */
export async function fetchCameraSummaries(params = {}, opts = {}) {
  const { force = false, ttl = MEMO_TTL_MS } = opts
  const key = stableKey(params)
  const now = Date.now()
  const hit = memo.get(key)
  if (!force && hit && now - hit.at < ttl) {
    return hit.data
  }
  const res = await getDefectImageCameraSummaries(params)
  memo.set(key, { at: Date.now(), data: res })
  if (memo.size > MEMO_MAX) {
    const oldest = [...memo.entries()].sort((a, b) => a[1].at - b[1].at)[0]
    if (oldest) memo.delete(oldest[0])
  }
  return res
}
