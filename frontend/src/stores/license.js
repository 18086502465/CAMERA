import { defineStore } from 'pinia'
import { getLicenseStatus } from '../api/license'
import { getToken, isTokenExpired } from '../utils/auth'

/**
 * 授权运行时状态（2026-12-15）。
 *
 * 为什么提到 store：路由守卫、App 整站锁屏、授权页三处都要看同一个「授权是否可用」，
 * 不能各拉各的、各判各的——否则会出现「页面锁了但路由还能进」的口径漂移。
 *
 * 失败策略（fail-open）：接口报错时沿用上一次结果；一次都没拿到就当作未锁定。
 * 授权锁是合规提醒，不能因为接口抖动把人挡在系统外。
 */
const FRESH_MS = 30_000

let inflight = null

export const useLicenseStore = defineStore('license', {
  state: () => ({
    info: null,
    loadedAt: 0
  }),

  getters: {
    isLocked: (s) => !!s.info && s.info.usable === false
  },

  actions: {
    setInfo(data) {
      this.info = data
      this.loadedAt = Date.now()
    },

    async refresh() {
      if (!getToken() || isTokenExpired()) return this.info
      if (inflight) return inflight
      inflight = (async () => {
        try {
          const res = await getLicenseStatus()
          const body = res?.data
          if (body && body.code === 200 && body.data) {
            this.setInfo(body.data)
          }
        } catch (e) {
          // 静默：沿用上一次状态，见文件头「失败策略」
        }
        return this.info
      })()
      try {
        return await inflight
      } finally {
        inflight = null
      }
    },

    /** 路由守卫用：首次必须拿到状态，之后 30 秒内复用缓存 */
    async ensureFresh() {
      if (this.info && Date.now() - this.loadedAt < FRESH_MS) return this.info
      return this.refresh()
    },

    reset() {
      this.info = null
      this.loadedAt = 0
    }
  }
})
