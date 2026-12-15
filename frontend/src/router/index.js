import { createRouter, createWebHistory } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getToken } from '../utils/auth'
import { useUserStore } from '../stores/user'
import { useLicenseStore } from '../stores/license'
import { handleResourceLoadError } from '../utils/resource-version'
import { readStoredTabs } from '../utils/page-tabs'

/**
 * 站点根路径的落点（2026-12-11 页签配置化）。
 *
 * 原先是硬编码 redirect: '/camera-status'。页签可由 sys_page_tab 配置隐藏后，
 * 若管理员藏掉了「相机状态」，访问 / 就会落到一个导航里没有入口的页面。
 * 这里改为优先取本地缓存里的第一个可见页签；缓存缺失时再回退旧行为，
 * 保证任何情况下都不会因为读不到配置而导航失败。
 */
function firstVisibleTabPath() {
  try {
    const stored = readStoredTabs()
    const first = stored && stored.tabs && stored.tabs[0]
    if (first && first.routePath) return first.routePath
  } catch {
    // 忽略：读取缓存失败按默认处理
  }
  return '/camera-status'
}

const routes = [
  {
    path: '/login',
    name: 'Login',
    component: () => import('../views/auth/Login.vue'),
    meta: { public: true }
  },
  {
    path: '/register',
    name: 'Register',
    component: () => import('../views/auth/Register.vue'),
    meta: { public: true }
  },
  {
    path: '/',
    component: () => import('../components/Layout.vue'),
    redirect: () => firstVisibleTabPath(),
    children: [
      {
        path: 'camera-status',
        name: 'CameraStatus',
        component: () => import('../views/camera/CameraStatusView.vue'),
        meta: { title: '相机在线' }
      },
      {
        path: 'dashboard',
        name: 'Dashboard',
        component: () => import('../views/Dashboard.vue'),
        meta: { title: '产线总览' }
      },
      {
        // ★ 2026-12-12 合并：原「相机清单」整表并入「相机在线」（两页同源同字段，
        //   保留两个页签只会让同一台相机在两处显示不同口径）。
        //   路由保留为**重定向**，现场收藏的旧直链 / 代码里的老链接不会 404。
        path: 'cameras',
        name: 'CameraList',
        redirect: (to) => ({ path: '/camera-status', query: to.query }),
        meta: { title: '相机在线' }
      },
      {
        path: 'detection',
        name: 'DetectionList',
        component: () => import('../views/detection/DetectionList.vue'),
        meta: { title: '检测记录' }
      },
      {
        path: 'anomaly',
        name: 'AnomalyList',
        component: () => import('../views/anomaly/AnomalyList.vue'),
        meta: { title: '异常告警' }
      },
      // 异常告警中心（2026-12-08 新增）：服务器/相机/图片上报三类异常统一入口。
      // 读新表 sys_exception_event，与旧 anomaly 页（读 fact_anomaly_alert）第一期并存。
      {
        path: 'exceptions',
        name: 'ExceptionCenter',
        component: () => import('../views/exception/ExceptionCenter.vue'),
        meta: { title: '异常告警' }
      },
      // 统计报表
      {
        path: 'stats/overview',
        name: 'StatsOverview',
        redirect: '/dashboard',
        meta: { title: '统计总览' }
      },
      {
        path: 'stats/line-dashboard',
        name: 'LineDashboard',
        redirect: '/dashboard',
        meta: { title: '单产线看板' }
      },
      // 基础数据管理（仅管理员）
      {
        path: 'companies',
        name: 'CompanyList',
        redirect: '/system/config',
        meta: { title: '公司管理', requiresAdmin: true }
      },
      {
        path: 'factories',
        name: 'FactoryList',
        redirect: '/system/config',
        meta: { title: '工厂管理', requiresAdmin: true }
      },
      {
        path: 'lines',
        name: 'LineList',
        redirect: '/system/config',
        meta: { title: '产线管理', requiresAdmin: true }
      },
      {
        path: 'workstations',
        name: 'WorkstationList',
        redirect: '/system/config',
        meta: { title: '工位管理', requiresAdmin: true }
      },
      // 系统管理（仅管理员）
      {
        path: 'users',
        name: 'UserList',
        redirect: '/system/config',
        meta: { title: '用户管理', requiresAdmin: true }
      },
      {
        path: 'brands',
        name: 'BrandList',
        redirect: '/system/config',
        meta: { title: '产品品牌管理', requiresAdmin: true }
      },
      {
        path: 'defect-types',
        name: 'DefectTypeList',
        redirect: '/system/config',
        meta: { title: '缺陷分类管理', requiresAdmin: true }
      },
      {
        path: 'holidays',
        name: 'HolidayConfig',
        redirect: '/system/config',
        meta: { title: '节假日配置', requiresAdmin: true }
      },
      {
        path: 'operation-logs',
        name: 'OperationLog',
        redirect: '/system/config?tab=operationLog',
        meta: { title: '操作日志', requiresAdmin: true }
      },
      {
        path: 'profile',
        name: 'Profile',
        component: () => import('../views/profile/Profile.vue'),
        meta: { title: '个人中心' }
      },
      // ===== Phase 2 新增看板页 =====
      {
        path: 'stats/defects',
        name: 'StatsDefects',
        component: () => import('../views/stats/DefectsView.vue'),
        meta: { title: '缺陷统计' }
      },
      {
        path: 'stats/yield',
        name: 'StatsYield',
        component: () => import('../views/stats/YieldView.vue'),
        meta: { title: '良率分析' }
      },
      {
        path: 'stats/images',
        name: 'StatsImages',
        component: () => import('../views/stats/ImagesView.vue'),
        meta: { title: '图片记录' }
      },
      {
        // 统计对比（2026-12-11）：读 agg_stats_* 预聚合表，越过水位回退明细
        path: 'stats/compare',
        name: 'StatsCompare',
        component: () => import('../views/stats/StatsCompareView.vue'),
        meta: { title: '数据对比' }
      },
      {
        path: 'line-analytics',
        name: 'LineAnalytics',
        component: () => import('../views/stats/LineAnalyticsView.vue'),
        meta: { title: '产线分析' }
      },
      {
        // 报表中心（2026-12-12 新增）
        //
        // 与旧的「产线分析 / 生产日报 / 数据对比」三页的关系：
        //   新页把三页 + 月报 + 工位横比 + 缺陷分析 + 口径说明合成 8 个 Tab，
        //   口径统一为计数口径。旧三页的路由**保留但页签隐藏**
        //   （sys_page_tab.is_visible=0），因为：
        //     ① 现场有人收藏了 /daily-report 这类直链，删路由会让他们看到 404；
        //     ② 旧页面口径是图片口径，已经算错，留着只是"能打开但别用"；
        //     ③ 万一新页出问题，运维还能临时改 is_visible 回滚到旧页。
        path: 'report-center',
        name: 'ReportCenter',
        component: () => import('../views/report/ReportCenterView.vue'),
        meta: { title: '报表中心' }
      },
      {
        path: 'daily-report',
        name: 'DailyReport',
        component: () => import('../views/stats/DailyReportView.vue'),
        meta: { title: '生产日报' }
      },
      {
        path: 'cameras/:id',
        name: 'CameraDetail',
        component: () => import('../views/camera/CameraDetail.vue'),
        meta: { title: '相机详情' }
      },
      {
        path: 'defects/gallery',
        name: 'DefectGallery',
        component: () => import('../views/defect/GalleryView.vue'),
        meta: { title: '缺陷图库' }
      },
      {
        path: 'system-config',
        name: 'SystemConfigLegacy',
        redirect: '/system/config',
        meta: { title: '系统配置', requiresAdmin: true }
      },
      {
        path: 'system/config',
        name: 'SystemConfig',
        component: () => import('../views/system/ConfigView.vue'),
        meta: { title: '系统配置', requiresAdmin: true }
      },
      {
        // 服务器监控（2026-11-02 新增）
        // 不设 requiresAdmin —— 按决策所有登录用户都能看服务器负载，
        // 现场运维人员排查时也需要这个页面。
        // 后端接口 /api/v1/system/server/metrics 由 SecurityConfig 的
        // /api/v1/system/** → authenticated() 规则保护。
        path: 'server-monitor',
        name: 'ServerMonitor',
        component: () => import('../views/system/ServerMonitorView.vue'),
        meta: { title: '系统运行' }
      },
      {
        // 服务器授权（2026-11-12 新增）
        // 不设 requiresAdmin：剩余天数/机器码所有登录用户都该能看（现场运维要能自查）。
        // 上传与重载按钮在页面内按 isAdmin 控制，后端另有 @PreAuthorize 兜底。
        // 页面路由已加入 SecurityConfig 的 SPA 白名单，直接刷新不会 403。
        path: 'system/license',
        name: 'SystemLicense',
        component: () => import('../views/system/LicenseView.vue'),
        meta: { title: '授权管理' }
      }
    ]
  }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

// 路由守卫
router.beforeEach(async (to, from, next) => {
  const token = getToken()
  const isPublic = to.meta.public

  // 已登录访问登录/注册页 → 跳转首页（首页 = 第一个可见页签）
  if (token && (to.path === '/login' || to.path === '/register')) {
    next(firstVisibleTabPath())
    return
  }

  // 公开路由 → 直接放行
  if (isPublic) {
    next()
    return
  }

  // 未登录 → 跳转登录页
  if (!token) {
    next('/login')
    return
  }

  // 需要管理员权限
  if (to.meta.requiresAdmin) {
    const user = JSON.parse(localStorage.getItem('camera_user') || '{}')
    if (!(user.role === 1 || user.role === 'ADMIN')) {
      next(firstVisibleTabPath())
      return
    }
  }

  // 授权锁（2026-12-15）：授权不可用（usable=false）时只能进入授权页，
  // 其他页面一律拦回授权页。App.vue 会用整屏锁屏替代路由视图，两者同一口径。
  // 状态未加载时在这里同步等一次；接口失败返回 null 时放行（不因网络抖动锁门）。
  if (to.path !== '/system/license') {
    const licenseStore = useLicenseStore()
    const lic = await licenseStore.ensureFresh()
    if (lic && lic.usable === false) {
      ElMessage.warning('服务器授权不可用，系统已锁定，请先更新授权')
      next('/system/license')
      return
    }
  }

  next()
})

// ============================================================
// 路由错误兜底：动态 import 失败（2026-11-04）
// ============================================================
// 现场故障：页面是部署前打开的旧版本，懒加载的 chunk 已被新构建替换，
// 请求 404 → "Failed to fetch dynamically imported module" →
// vue-router 的导航 Promise 被 reject → **导航静默中断**。
// 表现为点击【图像记录】【系统配置】URL 完全不变、页面不刷新、也没有后端请求。
//
// 这里统一捕获并交给版本守卫自愈（刷新页面后即可拿到新 chunk）。
router.onError((error, to) => {
  console.warn('[router] 路由加载失败：', to?.fullPath, error)
  handleResourceLoadError(error)
})

export default router
