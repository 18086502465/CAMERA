/**
 * ECharts 调色板 —— tokens.css 的 JS 镜像
 *
 * 为什么需要这个文件：
 *   ECharts 在 canvas 里绘制，读不到 CSS 自定义属性。把 `var(--color-primary)`
 *   写进 series.color 会被 ECharts 当作无效颜色静默丢弃（图表变黑或走默认色），
 *   而且不会报错，属于最难查的一类视觉回归。
 *
 * 约定（规范 N3 §6）：
 *   1. 图表/画布类色值一律从本模块取，禁止在 `<script>` 里写 hex 字面量；
 *   2. 本模块的取值必须与 tokens.css 中同名 token 逐字相同；
 *   3. 新增颜色先加 token，再加这里，两处一起改；
 *   4. `<style>` 块里仍然用 var(--color-*)，不要 import 本模块。
 *
 * 本次引入时 120 处替换均为「同值换名」，零视觉变更。
 */

/** 品牌蓝系列（对应 --color-primary 及其中性阶） */
export const BRAND = {
  primary: '#2563eb',
  primaryMid: '#3b82f6',
  primarySoft: '#60a5fa',
  primaryLight: '#93c5fd',
  primaryPale: '#bfdbfe',
  primaryUltralight: '#eff6ff',
  primaryDeep: '#1e3a8a',
  /** 工业橙，与 --color-accent 一致 */
  accent: '#f58d2e'
}

/** 业务状态色：良率达标/告警/缺陷等级 */
export const STATUS = {
  success: '#22c55e',
  successDeep: '#16a34a',
  warning: '#f59e0b',
  warningDeep: '#eab308',
  error: '#ef4444',
  errorDeep: '#dc2626',
  info: '#06b6d4',
  infoDeep: '#0891b2',
  unknown: '#94a3b8'
}

/** 中性灰：坐标轴、分割线、正文与浅底 */
export const NEUTRAL = {
  white: '#ffffff',
  grid: '#e5e7eb',
  border: '#e2e8f0',
  bgMuted: '#eef2f7',
  placeholder: '#9ca3af',
  axis: '#94a3b8',
  textMuted: '#64748b',
  text: '#475569',
  textStrong: '#334155'
}

/** 多系列分类色：饼图/多指标对比，按顺序取用 */
export const SERIES = {
  violet: '#8b5cf6',
  violetDeep: '#7c3aed',
  pink: '#ec4899',
  pinkDeep: '#db2777',
  orange: '#f97316',
  lime: '#84cc16'
}

/**
 * Element Plus 默认色。
 * 仅用于「图表要与界面上某个 el- 组件同色」的场景（如服务器监控仪表盘
 * 沿用 el-progress 的红黄绿），不用于品牌表达。
 */
export const ELEMENT = {
  primary: '#409eff',
  success: '#67c23a',
  warning: '#e6a23c',
  danger: '#f56c6c',
  info: '#909399',
  border: '#dcdfe6',
  borderLight: '#ebeef5',
  text: '#606266'
}

/**
 * 折线/柱状图默认多系列取色顺序（10 色，够一般看板用）。
 * 顺序有意义：相邻两色对比度已核对，不要随意调整。
 */
export const SERIES_ORDER = [
  BRAND.primary,
  STATUS.error,
  STATUS.successDeep,
  STATUS.warning,
  SERIES.violet,
  STATUS.info,
  SERIES.pink,
  SERIES.lime,
  SERIES.orange,
  NEUTRAL.textMuted
]
