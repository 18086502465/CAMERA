import { defineStore } from 'pinia'
import { login as loginApi, register as registerApi, getProfile } from '../api/auth'
import { getToken, setToken, clearToken, setUser, getUser } from '../utils/auth'
import { getPageTabs } from '../api/page-tab'
import { readStoredTabs, writeStoredTabs, clearStoredTabs, resolveTabs } from '../utils/page-tabs'
import { useLicenseStore } from './license'

export const useUserStore = defineStore('user', {
  state: () => ({
    token: getToken() || '',
    user: getUser() || null,
    // 页签缓存：null = 还没加载过（需要拉一次），[] = 已配置但全部隐藏
    pageTabs: readStoredTabs()?.tabs ?? null,
    isLoggedIn: !!getToken() && !isTokenExpired()
  }),

  getters: {
    isAdmin: (state) => state.user?.role === 1 || state.user?.role === 'ADMIN',
    userName: (state) => state.user?.realName || state.user?.username || '',
    userRole: (state) => state.user?.role ?? 0
  },

  actions: {
    async login(username, password) {
      const res = await loginApi({ username, password })
      const data = res.data.data
      const user = data.user || {
        userId: data.userId,
        username: data.username,
        realName: data.realName || data.username,
        role: data.role,
        factoryId: data.factoryId
      }
      this.token = data.token
      this.user = user
      this.isLoggedIn = true
      setToken(data.token, data.expiresIn || 86400)
      setUser(user)
      // 页签在登录后拉一次 —— 「改库后重新登录生效」就落在这里
      await this.loadPageTabs()
      return data
    },

    async register(data) {
      return registerApi(data)
    },

    async fetchProfile() {
      const res = await getProfile()
      this.user = res.data.data
      setUser(res.data.data)
      return res.data.data
    },

    /**
     * 拉取页签配置并写本地缓存。
     *
     * 失败时**不抛错**：页签是导航装饰，接口挂了也必须能进系统，
     * 此时退回内置默认页签（保证用户至少能点页面，而不是空导航栏）。
     */
    async loadPageTabs() {
      try {
        const res = await getPageTabs()
        const payload = res.data?.data || res.data || {}
        this.pageTabs = resolveTabs(payload)
        writeStoredTabs(payload)
      } catch (e) {
        console.warn('[page-tabs] 拉取页签配置失败，使用内置默认页签', e)
        if (!this.pageTabs || !this.pageTabs.length) {
          this.pageTabs = resolveTabs({ configured: false })
        }
      }
      return this.pageTabs
    },

    logout() {
      this.token = ''
      this.user = null
      this.isLoggedIn = false
      this.pageTabs = null
      clearToken()
      // 不清会串号：换一个 min_role 更高的账号登录会先看到上一个账号的页签
      clearStoredTabs()
      // 授权状态同理：换账号必须重新拉一次，不能用上一个会话的缓存
      useLicenseStore().reset()
    }
  }
})

function isTokenExpired() {
  const expireAt = localStorage.getItem('camera_token_expire')
  if (!expireAt) return true
  return Date.now() > Number(expireAt)
}
