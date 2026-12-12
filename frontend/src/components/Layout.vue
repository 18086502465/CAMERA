<template>
  <div class="app">
    <div class="topbar-sticky">
      <header class="hdr">
      <div class="hdr-left">
        <span class="hdr-logo">产线缺陷在线 AI 检测系统</span>
        <span class="shift-badge" :class="shiftClass">{{ shiftLabel }} {{ shiftTime }}</span>
      </div>
      <div class="hdr-center">
        <div class="hdr-select">
          <span class="hs-label">工厂</span>
          <el-select v-model="selectedFactory" class="sel-factory" size="default" placeholder="选择工厂" @change="onFactoryChange">
            <el-option v-for="f in factories" :key="f.value" :label="f.label" :value="f.value" />
          </el-select>
        </div>
        <div class="hdr-select">
          <span class="hs-label">产线 <span v-if="selectedLines.length" class="badge">{{ selectedLines.length }}</span></span>
          <el-select v-model="selectedLines" class="sel-line" multiple collapse-tags collapse-tags-tooltip size="default" placeholder="全部产线" @change="onLineChange">
            <el-option v-for="l in availableLines" :key="l.value" :label="l.label" :value="l.value" />
          </el-select>
        </div>
        <div class="hdr-select">
          <span class="hs-label">工位 <span v-if="selectedStations.length" class="badge">{{ selectedStations.length }}</span></span>
          <el-select v-model="selectedStations" class="sel-station" multiple collapse-tags collapse-tags-tooltip size="default" placeholder="全部工位">
            <el-option v-for="s in availableStations" :key="s.value" :label="s.label" :value="s.value" />
          </el-select>
        </div>
        <el-button class="cascade-refresh" :loading="cascadeLoading" :icon="Refresh" @click="loadCascade(true)">
          刷新配置
        </el-button>
      </div>
      <div class="hdr-right">
        <router-link v-if="isAdmin" to="/system/config" class="syscfg-btn">
          <el-icon><Setting /></el-icon> 系统配置
        </router-link>
        <el-dropdown @command="handleUserCmd">
          <span class="user-trigger">
            <span class="user-role">{{ userRoleLabel }}</span>
            <span class="user-sep">·</span>
            <span class="user-name">{{ loginUserName }}</span> ▾
          </span>
          <template #dropdown>
            <el-dropdown-menu>
              <!-- ★ 2026-11-25 深度评审：Profile 页面有路由 (/profile) 却无入口，
                   用户只能靠手输 URL 才能看到个人信息。补进用户下拉菜单。 -->
              <el-dropdown-item command="profile">个人中心</el-dropdown-item>
              <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
      </header>

      <!-- 顶部页签：由 sys_page_tab 表驱动（2026-12-11 配置化）
           改库 → 重新登录生效；表未初始化时回退 utils/page-tabs.js 的内置默认。
           icon 走白名单常量 SVG（v-html 的内容不来自数据库，只来自常量映射），
           页签名称用插值渲染（Vue 自动转义），避免脏配置造成 XSS。 -->
      <nav class="tb">
        <router-link
          v-for="tab in pageTabs"
          :key="tab.tabKey"
          :to="tab.routePath"
          class="tb-item"
          active-class="active"
        >
          <span class="tb-icon" v-html="tabIcon(tab.iconKey)"></span>
          {{ tab.tabName }}
        </router-link>
        <span v-if="!pageTabs.length" class="tb-empty">
          未配置任何页面页签，请联系管理员在 sys_page_tab 中开启
        </span>
      </nav>
    </div>

    <main class="cnt">
      <router-view />
    </main>
  </div>
</template>

<script setup>
import { ref, computed, provide, onBeforeUnmount, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '../stores/user'
import { Refresh, Setting } from '@element-plus/icons-vue'
import { getCascadeAll } from '../api/cascade'
import { iconSvg } from '../utils/page-tabs'

const router = useRouter()
const userStore = useUserStore()

/** 顶部页签（来自 store，登录时已拉取并缓存；null 表示还没加载过） */
const pageTabs = computed(() => userStore.pageTabs || [])
const tabIcon = (key) => iconSvg(key)

const factories = ref([])
const allLines = ref([])
const allStations = ref([])
const cascadeLoading = ref(false)

const selectedFactory = ref('ALL')
const selectedLines = ref([])
const selectedStations = ref([])

const stationLabel = (s = {}) => {
  if (s.stationLabel) return s.stationLabel
  const code = String(s.stationCode || '').trim()
  const name = String(s.stationName || s.workstationName || '').trim()
  if (code && name) {
    const lowerCode = code.toLowerCase()
    const lowerName = name.toLowerCase()
    if (lowerName === lowerCode || lowerName.startsWith(lowerCode) || lowerName.startsWith(lowerCode + '-') || lowerName.startsWith(lowerCode + '_') || lowerName.startsWith(lowerCode + '/')) return name
    return `${code} ${name}`
  }
  return name || code || '未命名工位'
}

const loadCascade = async (keepSelection = false) => {
  cascadeLoading.value = true
  try {
    const res = await getCascadeAll()
    const data = res.data?.data || res.data || {}
    const tree = data.factories || []
    factories.value = [{ value: 'ALL', label: '全部工厂' }, ...tree.map(f => ({ value: f.factoryId, label: f.factoryName }))]
    allLines.value = tree.flatMap(f =>
      (f.lines || []).map(l => ({ value: l.lineId, label: l.lineName, factoryId: f.factoryId }))
    )
    allStations.value = tree.flatMap(f =>
      (f.lines || []).flatMap(l =>
        (l.stations || []).map(s => ({ value: s.stationId || s.workstationId, label: stationLabel(s), lineId: l.lineId }))
      )
    )
    if (selectedFactory.value !== 'ALL' && !factories.value.some(f => f.value === selectedFactory.value)) {
      selectedFactory.value = 'ALL'
    }
    if (!keepSelection) {
      selectedLines.value = selectedLines.value.filter(id => allLines.value.some(l => l.value === id))
      selectedStations.value = selectedStations.value.filter(id => allStations.value.some(s => s.value === id))
    }
  } catch (e) {
    console.warn('加载级联数据失败，使用空列表', e)
  } finally {
    cascadeLoading.value = false
  }
}

const onConfigCascadeRefresh = () => loadCascade(true)

onMounted(() => {
  loadCascade(true)
  // 页签缓存缺失（正常登录会写；这里兜底「升级前就已登录」的老会话），
  // 拉一次后即写入本地缓存 —— 之后刷新沿用缓存，不会每次刷页都请求后端。
  if (!userStore.pageTabs) {
    userStore.loadPageTabs()
  }
  window.addEventListener('config-cascade-refresh', onConfigCascadeRefresh)
})

onBeforeUnmount(() => {
  window.removeEventListener('config-cascade-refresh', onConfigCascadeRefresh)
})

const availableLines = computed(() => selectedFactory.value === 'ALL' ? allLines.value : allLines.value.filter(l => l.factoryId === selectedFactory.value))
const availableStations = computed(() => {
  if (selectedLines.value.length === 0) {
    const lids = availableLines.value.map(l => l.value)
    return allStations.value.filter(s => lids.includes(s.lineId))
  }
  return allStations.value.filter(s => selectedLines.value.includes(s.lineId))
})

const onFactoryChange = () => {
  selectedLines.value = []
  selectedStations.value = []
}
const onLineChange = (vals) => {
  if (!vals || vals.length === 0) {
    selectedStations.value = []
  } else {
    selectedStations.value = selectedStations.value.filter(sid => {
      const st = allStations.value.find(x => x.value === sid)
      return st && vals.includes(st.lineId)
    })
  }
}

provide('filterParams', computed(() => ({
  factoryId: selectedFactory.value === 'ALL' ? null : selectedFactory.value,
  lineIds: selectedLines.value,
  stationIds: selectedStations.value,
})))

/**
 * 页面内改产线的写回口（2026-12-12）。
 *
 * <p>统计日报页的产线胶囊是可多选的「局部控件」，但用户期望它和顶部全局筛选
 * 是同一个东西 —— 否则会出现「顶部显示 ZK65+ZK19、页面只看 ZK65」的错位。
 * 这里提供唯一写入口：同步 selectedLines，并按既有规则收敛工位选择
 * （工位必须属于所选产线，否则清掉，与 onLineChange 同口径）。
 */
provide('filterActions', {
  setLines(ids) {
    const next = (ids || []).map(Number).filter(n => Number.isFinite(n))
    selectedLines.value = next
    // 工位 id 与产线 id 都是数值，这里必须传数值（传字符串会让 onLineChange 的 includes 全部落空 → 工位被清空）
    onLineChange(next)
  },
})

provide('filterLabels', computed(() => ({
  factoryName: factories.value.find(f => f.value === selectedFactory.value)?.label || '',
  lineNames: allLines.value.filter(l => selectedLines.value.includes(l.value)).map(l => l.label),
  stationNames: allStations.value.filter(s => selectedStations.value.includes(s.value)).map(s => s.label),
})))

const handleUserCmd = (cmd) => {
  if (cmd === 'profile') {
    router.push('/profile')
  } else if (cmd === 'logout') {
    userStore.logout()
    router.push('/login')
  }
}

const loginUserName = computed(() => userStore.user?.username || userStore.userName || '用户')
const isAdmin = computed(() => userStore.user?.role === 1 || userStore.user?.role === 'ADMIN')
const userRoleLabel = computed(() => isAdmin.value ? '系统管理员' : '普通用户')

const shiftLabel = computed(() => {
  const h = new Date().getHours()
  return (h >= 8 && h < 20) ? '白班' : '夜班'
})
const shiftTime = computed(() => {
  const h = new Date().getHours()
  return (h >= 8 && h < 20) ? '08:00-20:00' : '20:00-08:00'
})
const shiftClass = computed(() => {
  const h = new Date().getHours()
  return (h >= 8 && h < 20) ? 'shift-day' : 'shift-night'
})
</script>

<style scoped>
.topbar-sticky { position: sticky; top: 0; z-index: 200; background: var(--color-bg-card); box-shadow: 0 2px 10px rgba(15,23,42,.06); }
/* ⚠️ 顶栏防压缩（2026-11-12 修）
 * 历史缺陷：工厂/产线/工位三个 select 用内联 style 固定 200/240/240px，
 * 加上标题与右侧操作区，总需求宽约 1635px。视口 1366~1600 时 flex 把
 * .hdr-right 压到 64~98px，「系统配置」四字被逐字折行、撑成 82px 高，
 * 溢出固定 52px 的头部，与下方 tab 行重叠。
 * 修法：左右两段 flex:0 0 auto 且不换行（任何情况都不许压），
 * 中间 select 改 class 控制宽度，按断点收缩。 */
.hdr { min-height: 52px; background: var(--color-bg-card); border-bottom: 1px solid var(--color-neutral-200); display: flex; align-items: center; padding: 0 20px; gap: 16px; }
.hdr-left { display: flex; align-items: center; gap: 12px; flex: 0 0 auto; }
.hdr-logo { font-size: 17px; font-weight: 700; color: var(--color-neutral-800); white-space: nowrap; }
.shift-badge { font-size: 12px; padding: 3px 14px; border-radius: 12px; font-weight: 600; white-space: nowrap; }
.shift-day { background: var(--color-warning-bg); color: var(--color-warning-strong); }
.shift-night { background: #e0e7ff; color: #3730a3; }
.hdr-center { display: flex; gap: 16px; flex: 1 1 auto; min-width: 0; }
.hdr-select { display: flex; align-items: center; gap: 8px; flex: 0 1 auto; min-width: 0; }
.sel-factory { width: 200px; flex: 0 1 auto; }
.sel-line, .sel-station { width: 240px; flex: 0 1 auto; }
.hs-label { font-size: 13px; color: var(--color-neutral-600); font-weight: 600; white-space: nowrap; }
.badge { display: inline-block; background: var(--color-primary-hover); color: var(--color-white); font-size: 10px; padding: 1px 6px; border-radius: 8px; margin-left: 4px; }
.hdr-right { display: flex; align-items: center; gap: 12px; flex: 0 0 auto; }
.syscfg-btn { display: flex; align-items: center; gap: 6px; background: var(--color-primary-hover); color: var(--color-white); padding: 7px 16px; border-radius: 6px; font-size: 13px; font-weight: 600; text-decoration: none; transition: background .2s; flex: 0 0 auto; white-space: nowrap; }
.syscfg-btn:hover { background: var(--color-primary-active); }
.user-trigger { cursor: pointer; font-size: 13px; color: var(--color-neutral-600); display: inline-flex; align-items: center; gap: 4px; white-space: nowrap; }
.user-role { font-weight: 700; color: var(--color-primary-active); }
.user-name { font-weight: 600; color: var(--color-text-regular); }
.user-sep { color: var(--color-border-light); }
/* 顶栏页签（2026-12-12 统一度量）：与页面内 tab 共用 tokens 的 --tab-*。
   padding 0 4px + item 左右 16px = 首个页签文字距左 20px，
   与 .cnt 的 20px 内容边距对齐；原来 20+28=48px，首字比页面标题多缩进 28px。 */
.tb { background: var(--color-bg-card); border-bottom: 1px solid var(--color-neutral-200); display: flex; padding: 0 4px; overflow-x: auto; scrollbar-width: thin; }
.tb-item { display: flex; align-items: center; gap: var(--tab-gap); height: 44px; padding: 0 var(--tab-pad-x); font-size: var(--tab-font-size); font-weight: var(--tab-font-weight); line-height: var(--tab-line-height); color: var(--tab-color); text-decoration: none; border-bottom: var(--tab-indicator-height) solid transparent; transition: color .15s, background .15s, border-color .15s; white-space: nowrap; }
.tb-item:hover { color: var(--tab-color-active); background: var(--color-bg-subtle); }
.tb-item.active { color: var(--tab-color-active); border-bottom-color: var(--tab-color-active); font-weight: var(--tab-font-weight-active); }
.tb-item:focus-visible { outline: 2px solid var(--color-primary); outline-offset: -3px; }
/* 配置化页签后 svg 由 v-html 注入，需要自己保证垂直居中与不参与收缩 */
.tb-icon { display: inline-flex; align-items: center; flex: 0 0 auto; }
.tb-empty { display: inline-flex; align-items: center; height: 44px; padding: 0 12px; font-size: 13px; color: var(--color-neutral-400); }
.cnt { max-width: 1440px; margin: 0 auto; padding: 24px 20px; }
/* 1635px 是原始布局的实际需求宽度，视口低于此值右侧必然被压 —— 提前收缩 */
@media (max-width: 1680px) {
  .hdr { gap: 12px; padding: 0 16px; }
  .hdr-logo { font-size: 15px; }
  .shift-badge { padding: 3px 10px; }
  .hdr-center { gap: 12px; }
  .sel-factory { width: 150px; }
  .sel-line, .sel-station { width: 170px; }
}
/* 1366/1440 笔记本：再收一档，并隐藏班次徽章（班次在相机状态页仍有展示） */
@media (max-width: 1400px) {
  .shift-badge { display: none; }
  .sel-factory { width: 130px; }
  .sel-line, .sel-station { width: 150px; }
}
@media (max-width: 1280px) {
  .hdr { min-height: auto; align-items: flex-start; flex-direction: column; padding: 12px 16px; }
  .hdr-center { flex-wrap: wrap; }
  .cnt { padding: 16px 12px; }
  /* 内容区边距收到 12px，页签首字同步收到 12px，保持与页面标题左对齐 */
  .tb { padding: 0; }
  .tb-item { padding: 0 12px; }
}
</style>
