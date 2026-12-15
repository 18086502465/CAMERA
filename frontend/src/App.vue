<template>
  <!-- 授权不可用时用整屏锁屏直接替换 router-view：页面与按钮都不渲染，不能切页也不能操作 -->
  <LicenseLock v-if="showLock" />
  <router-view v-else />
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import LicenseLock from './components/LicenseLock.vue'
import { shouldShowLockScreen } from './utils/license-lock'
import { useLicenseStore } from './stores/license'
import { useUserStore } from './stores/user'
import { getToken, isTokenExpired } from './utils/auth'

const route = useRoute()
const licenseStore = useLicenseStore()
const userStore = useUserStore()

const showLock = computed(() => shouldShowLockScreen({
  state: licenseStore.info,
  routePath: route.path,
  isPublic: !!route.meta?.public,
  isAdmin: userStore.isAdmin
}))

// 登录后每 30 秒拉一次授权状态：到期自动锁屏，续期后自动解锁（无需刷新页面）
let timer = null
const poll = () => {
  if (getToken() && !isTokenExpired()) licenseStore.refresh()
}
onMounted(() => {
  poll()
  timer = setInterval(poll, 30_000)
})
onBeforeUnmount(() => {
  if (timer) clearInterval(timer)
})
</script>

<style>
* { margin: 0; padding: 0; box-sizing: border-box; }
body {
  font-family: 'Microsoft YaHei', 'PingFang SC', sans-serif;
  background: #f0f2f5;
  color: var(--color-chart-ink);
}
</style>
