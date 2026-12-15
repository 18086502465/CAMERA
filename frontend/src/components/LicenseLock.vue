<template>
  <div v-if="info" class="lock-screen" role="alertdialog" aria-modal="true" aria-label="服务器授权不可用">
    <div class="lock-card">
      <div class="lock-icon">⛔</div>
      <h1 class="lock-title">{{ title }}</h1>
      <p class="lock-msg">{{ info.message || '授权不可用，请更新授权后继续使用' }}</p>
      <div class="lock-rule"></div>
      <p class="lock-line">系统已锁定：<b>不能切换页面，也不能操作。</b></p>
      <p class="lock-line">{{ deviceText }}</p>
      <p class="lock-line">更新有效授权后会自动恢复，无需重启服务。</p>

      <p v-if="!isAdmin" class="lock-contact">
        请联系系统管理员更新授权。
        <template v-if="info.machineCode">
          本机机器码：<span class="lock-mono">{{ info.machineCode }}</span>
        </template>
      </p>

      <div class="lock-actions">
        <el-button v-if="isAdmin" type="primary" @click="goLicense">前往授权页</el-button>
        <el-button :type="isAdmin ? 'default' : 'primary'" @click="logout">退出登录</el-button>
      </div>
      <p v-if="isAdmin" class="lock-hint">在「授权管理」页导入新的授权包即可恢复全部页面。</p>
    </div>
  </div>
</template>

<script setup>
/**
 * 授权不可用时的整站锁屏（2026-12-15）。
 *
 * 由 App.vue 用 `v-if` 直接替换掉 `<router-view />`：
 * 锁定期间 Layout、侧边栏、页内按钮都不渲染，键盘 Tab 也摸不到任何业务控件，
 * 从根上做到「不能切页、不能操作」。
 * 管理员可从本页进入 /system/license 导入新授权，生效后自动解锁。
 */
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { useLicenseStore } from '../stores/license'
import { useUserStore } from '../stores/user'

const router = useRouter()
const licenseStore = useLicenseStore()
const userStore = useUserStore()

const info = computed(() => licenseStore.info)
const isAdmin = computed(() => userStore.isAdmin)

const TITLE_MAP = {
  MISSING: '未安装正式授权',
  INVALID: '授权文件无效',
  MACHINE_MISMATCH: '授权与本机不符',
  NOT_YET: '授权尚未生效',
  EXPIRED: '服务器授权已到期'
}
const title = computed(() => TITLE_MAP[info.value?.status] || '服务器授权不可用')

const deviceText = computed(() => info.value?.writeBlocked
  ? '设备图片上传和心跳也已暂停，相机暂时无法上报数据。'
  : '设备图片上传和心跳不受影响，仍会照常接收并保存数据。')

const goLicense = () => {
  router.push('/system/license').catch(() => {})
}

const logout = () => {
  userStore.logout()
  router.replace('/login').catch(() => {})
}
</script>

<style scoped>
.lock-screen {
  position: fixed;
  inset: 0;
  z-index: 5000;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: var(--color-bg-page);
  overflow: auto;
}
.lock-card {
  width: min(560px, 100%);
  background: var(--color-bg-card);
  border: 1px solid var(--el-color-danger-light-5);
  border-top: 4px solid var(--color-error);
  border-radius: 12px;
  padding: 28px 32px;
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.12);
}
.lock-icon { font-size: 34px; line-height: 1; margin-bottom: 10px; }
.lock-title { margin: 0 0 8px; font-size: 22px; font-weight: 700; color: var(--color-error); }
.lock-msg { margin: 0 0 14px; font-size: 14px; line-height: 1.7; color: var(--color-text-regular); }
.lock-rule { height: 1px; background: var(--color-border); margin: 0 0 14px; }
.lock-line { margin: 0 0 6px; font-size: 13px; line-height: 1.8; color: var(--color-text-regular); }
.lock-contact { margin: 12px 0 0; font-size: 13px; line-height: 1.8; color: var(--color-text-regular); }
.lock-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-weight: 600; color: var(--color-text); }
.lock-actions { display: flex; gap: 10px; margin-top: 20px; }
.lock-hint { margin: 14px 0 0; font-size: 12px; color: var(--color-text-secondary); }
</style>
