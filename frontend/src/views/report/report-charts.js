/**
 * 报表中心图表工具（2026-12-12 新增）
 *
 * 统一三件事，避免 7 个 Tab 各写一遍：
 *   ① 实例复用与销毁 —— 同一个 DOM 反复 init 会叠加 canvas（现场表现为「图越切越多层」）；
 *   ② 统一的色板与坐标轴样式 —— 与 tokens.css / chart-palette.js 同源；
 *   ③ 「无数据」的统一表达 —— 返回 null 的点画成断线，绝不当 0 处理。
 *
 * 实例放在 Map 而不是 WeakMap：需要在窗口 resize 时遍历全部实例。
 * 代价是必须显式 dispose（Tab 的 onBeforeUnmount 里调用），否则 DOM 被移除后
 * 实例仍被 Map 强引用 → 内存泄漏。dispose 时会从 Map 里删掉。
 */
import * as echarts from '@/utils/echarts-core'
import { BRAND, NEUTRAL, SERIES, STATUS } from '@/styles/chart-palette'

/** 产线配色（与 chart-palette.js 的主序列一致，蓝→青→橙→紫循环） */
export const SERIES_COLORS = [
  BRAND.primary, STATUS.infoDeep, BRAND.accent, SERIES.violetDeep,
  STATUS.successDeep, STATUS.errorDeep, STATUS.infoSky, SERIES.amberDeep
]

const instances = new Map()

/** DOM 变化后 key 会失效，所以用 el 本身作 key */
export function paint(el, option) {
  if (!el) return null
  let ins = instances.get(el)
  if (!ins || ins.isDisposed()) {
    ins = echarts.init(el)
    instances.set(el, ins)
  }
  ins.setOption(option, true)
  // 切 Tab 时容器宽度变化，setOption 后立即 resize 一次，
  // 否则图会按旧宽度画完再被压缩（现场看到的就是「图挤在左边一半」）
  ins.resize()
  return ins
}

/** 销毁某个容器上的实例（组件卸载时调用）。 */
export function dispose(el) {
  const ins = instances.get(el)
  if (ins) {
    ins.dispose()
    instances.delete(el)
  }
}

/**
 * 清空一个图表容器。
 *
 * 无数据时必须显式清掉：`paint` 不调用时画布还留着上一次的图，
 * 于是「切到无数据的产线」会看到上一条产线的柱子 —— 比空白危险得多，
 * 因为读者会把它当成当前产线的数据。
 */
export function clearChart(el) {
  if (!el) return
  dispose(el)
  el.innerHTML = ''
}

/** 窗口尺寸变化时统一 resize。 */
export function resizeAll() {
  instances.forEach((ins, el) => {
    if (!el.isConnected) {
      ins.dispose()
      instances.delete(el)
      return
    }
    ins.resize()
  })
}

/** 千分位整数。 */
export function nf(n) {
  if (n == null || Number.isNaN(n)) return '—'
  return Math.round(n).toLocaleString('zh-CN')
}

/** 紧凑数字：1.2万 / 1.34亿。 */
export function fmtW(n) {
  if (n == null || Number.isNaN(n)) return '—'
  if (Math.abs(n) >= 1e8) return (n / 1e8).toFixed(2) + '亿'
  if (Math.abs(n) >= 1e4) return (n / 1e4).toFixed(1) + '万'
  return nf(n)
}

/** 千分号比率。null → 「无数据」。 */
export function fmtRate(v, digits = 2) {
  if (v == null || Number.isNaN(v)) return '无数据'
  return Number(v).toFixed(digits)
}

/** 百分比变化，带正负号。 */
export function fmtDelta(v, digits = 1, unit = '%') {
  if (v == null || Number.isNaN(v)) return '—'
  const s = v > 0 ? '+' : ''
  return s + Number(v).toFixed(digits) + unit
}

/**
 * 通用「柱 + 折线双轴」趋势图。
 *
 * @param {object} cfg
 *   labels      x 轴标签
 *   bars        [{name, data, color, stack}] 左轴柱
 *   lines       [{name, data, color, dashed, yAxisIndex}] 折线（默认右轴）
 *   leftUnit/rightUnit  轴单位（写在轴名里，避免 tooltip 之外还要看图例）
 *   leftMax/rightMax    可选硬上限
 *   height      容器高度
 */
export function trendOption(cfg) {
  const {
    labels = [], bars = [], lines = [], leftUnit = '', rightUnit = '',
    height = 260, leftMax, rightMax, legend = true, showRight = lines.length > 0
  } = cfg

  const series = []
  bars.forEach((b, i) => {
    series.push({
      name: b.name,
      type: 'bar',
      stack: b.stack ? 'total' : undefined,
      data: b.data,
      // 同组堆叠用同一色系深浅，靠 data 里的 itemStyle 无法区分，改为各自配色
      itemStyle: { color: b.color || SERIES_COLORS[i % SERIES_COLORS.length], borderRadius: [2, 2, 0, 0] },
      barMaxWidth: 26,
      emphasis: { focus: 'series' },
      yAxisIndex: 0
    })
  })
  lines.forEach((l, i) => {
    series.push({
      name: l.name,
      type: 'line',
      data: l.data,
      // connectNulls:false 是关键 —— 缺数据要断开，不能连过去假装连续
      connectNulls: false,
      smooth: 0.2,
      symbol: l.symbol || (l.dashed ? 'rect' : 'circle'),
      symbolSize: l.dashed ? 5 : 6,
      showSymbol: l.showSymbol !== false,
      lineStyle: {
        width: 2,
        type: l.dashed ? 'dashed' : 'solid',
        color: l.color || SERIES_COLORS[(bars.length + i) % SERIES_COLORS.length]
      },
      itemStyle: { color: l.color || SERIES_COLORS[(bars.length + i) % SERIES_COLORS.length] },
      yAxisIndex: l.yAxisIndex != null ? l.yAxisIndex : (showRight ? 1 : 0),
      emphasis: { focus: 'series' }
    })
  })

  const yAxis = [{
    type: 'value',
    name: leftUnit,
    nameTextStyle: { fontSize: 10, color: NEUTRAL.axis },
    max: leftMax,
    axisLabel: { fontSize: 10, color: NEUTRAL.axis, formatter: (v) => fmtW(v) },
    splitLine: { lineStyle: { color: NEUTRAL.bgSubtle } },
    axisLine: { show: false },
    axisTick: { show: false }
  }]
  if (showRight) {
    yAxis.push({
      type: 'value',
      name: rightUnit,
      nameTextStyle: { fontSize: 10, color: NEUTRAL.axis },
      max: rightMax,
      axisLabel: { fontSize: 10, color: NEUTRAL.axis, formatter: (v) => v },
      splitLine: { show: false },
      axisLine: { show: false },
      axisTick: { show: false }
    })
  }

  return {
    animation: false,
    grid: { left: 8, right: 12, top: legend ? 32 : 16, bottom: 4, containLabel: true },
    legend: legend && series.length > 1
      ? { top: 0, left: 0, itemWidth: 10, itemHeight: 10, textStyle: { fontSize: 11, color: NEUTRAL.textMuted } }
      : { show: false },
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      textStyle: { fontSize: 11 },
      valueFormatter: (v) => (v == null ? '无数据' : fmtW(v))
    },
    xAxis: {
      type: 'category',
      data: labels,
      axisLabel: { fontSize: 10, color: NEUTRAL.axis, hideOverlap: true },
      axisLine: { lineStyle: { color: NEUTRAL.grid } },
      axisTick: { show: false }
    },
    yAxis,
    series
  }
}

/**
 * 横向条形（工位贡献 / 缺陷类型排名）。
 *
 * 横排而不是竖排：中文工位名短则 4 字长则 10 字，竖排 x 轴必然旋转 45°，
 * 读起来比横排累一倍。
 */
export function hBarOption(cfg) {
  const { items = [], color = BRAND.primary, height = 240, unit = '', valueKey = 'value', labelKey = 'label' } = cfg
  // ECharts 横向条形是从下往上画，倒序让第一名在顶部
  const rows = [...items].reverse()
  return {
    animation: false,
    grid: { left: 8, right: 56, top: 4, bottom: 4, containLabel: true },
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      textStyle: { fontSize: 11 },
      formatter: (p) => `${p[0].name}<br/>${fmtW(p[0].value)}${unit}`
    },
    xAxis: {
      type: 'value',
      axisLabel: { fontSize: 10, color: NEUTRAL.axis, formatter: (v) => fmtW(v) },
      splitLine: { lineStyle: { color: NEUTRAL.bgSubtle } },
      axisLine: { show: false },
      axisTick: { show: false }
    },
    yAxis: {
      type: 'category',
      data: rows.map((r) => r[labelKey]),
      axisLabel: { fontSize: 10.5, color: NEUTRAL.textMuted },
      axisLine: { show: false },
      axisTick: { show: false }
    },
    series: [{
      type: 'bar',
      data: rows.map((r) => ({
        value: r[valueKey],
        itemStyle: { color: r.color || color, borderRadius: [0, 3, 3, 0] }
      })),
      barMaxWidth: 14,
      label: {
        show: true,
        position: 'right',
        fontSize: 10,
        color: NEUTRAL.textStrong,
        formatter: (p) => fmtW(p.value) + unit
      }
    }]
  }
}

/**
 * 多线折线（工位跨线趋势）。数据接近时用虚线 + 异形点区分，
 * 否则两条几乎重合的实线看起来只有一条。
 */
export function multiLineOption(cfg) {
  const { labels = [], series = [], height = 240, unit = '‰' } = cfg
  return {
    animation: false,
    grid: { left: 8, right: 12, top: 28, bottom: 4, containLabel: true },
    legend: { top: 0, left: 0, itemWidth: 12, itemHeight: 8, textStyle: { fontSize: 11, color: NEUTRAL.textMuted } },
    tooltip: {
      trigger: 'axis',
      textStyle: { fontSize: 11 },
      valueFormatter: (v) => (v == null ? '无数据' : Number(v).toFixed(2) + unit)
    },
    xAxis: {
      type: 'category',
      data: labels,
      axisLabel: { fontSize: 10, color: NEUTRAL.axis, hideOverlap: true },
      axisLine: { lineStyle: { color: NEUTRAL.grid } },
      axisTick: { show: false }
    },
    yAxis: {
      type: 'value',
      axisLabel: { fontSize: 10, color: NEUTRAL.axis, formatter: (v) => v },
      splitLine: { lineStyle: { color: NEUTRAL.bgSubtle } },
      axisLine: { show: false },
      axisTick: { show: false }
    },
    series: series.map((s, i) => ({
      name: s.name,
      type: 'line',
      data: s.data,
      connectNulls: false,
      smooth: 0.2,
      symbol: i === 0 ? 'circle' : (i % 2 === 1 ? 'rect' : 'triangle'),
      symbolSize: 5,
      showSymbol: labels.length <= 40,
      lineStyle: {
        width: 1.8,
        type: i === 0 ? 'solid' : 'dashed',
        color: s.color || SERIES_COLORS[i % SERIES_COLORS.length]
      },
      itemStyle: { color: s.color || SERIES_COLORS[i % SERIES_COLORS.length] }
    }))
  }
}

/**
 * 热力矩阵（工位×日 / 类型×月）。
 *
 * @param xLabels 横轴
 * @param yLabels 纵轴
 * @param data    [[xIndex, yIndex, value]]，value 为 null 时跳过着色（显示为空格）
 * @param max     色阶上限；不给则取数据最大值
 * @param xRotate 横轴标签旋转角度（默认 0）。跨线工位标签形如 `ZK65·CV-3`
 *                比纯日期长一倍，24 列平铺必然重叠，需要 45° 斜排。
 */
export function heatmapOption(cfg) {
  const { xLabels = [], yLabels = [], data = [], max, height = 240, unit = '', xRotate = 0 } = cfg
  const vals = data.filter((d) => d[2] != null).map((d) => d[2])
  const vmax = max != null ? max : Math.max(1, ...vals)
  return {
    animation: false,
    grid: { left: 8, right: 8, top: 6, bottom: xRotate ? 52 : 28, containLabel: true },
    tooltip: {
      position: 'top',
      textStyle: { fontSize: 11 },
      formatter: (p) => {
        const [x, y, v] = p.value
        return `${yLabels[y]} · ${xLabels[x]}<br/>${v == null ? '无数据' : Number(v).toFixed(2) + unit}`
      }
    },
    xAxis: {
      type: 'category',
      data: xLabels,
      splitArea: { show: false },
      axisLabel: {
        fontSize: 9.5,
        color: NEUTRAL.axis,
        hideOverlap: true,
        rotate: xRotate,
        interval: xRotate ? 0 : 'auto'
      },
      axisLine: { show: false },
      axisTick: { show: false }
    },
    yAxis: {
      type: 'category',
      data: yLabels,
      splitArea: { show: false },
      axisLabel: { fontSize: 10, color: NEUTRAL.textMuted },
      axisLine: { show: false },
      axisTick: { show: false }
    },
    visualMap: {
      min: 0,
      max: vmax,
      calculable: false,
      orient: 'horizontal',
      left: 'center',
      bottom: 0,
      itemWidth: 10,
      itemHeight: 60,
      textStyle: { fontSize: 9.5, color: NEUTRAL.axis },
      inRange: { color: [NEUTRAL.bgSubtle, BRAND.primaryPale, BRAND.primarySoft, BRAND.primary, BRAND.primaryUltraDeep] }
    },
    series: [{
      type: 'heatmap',
      data,
      itemStyle: { borderColor: NEUTRAL.white, borderWidth: 1, borderRadius: 2 },
      emphasis: { itemStyle: { borderColor: NEUTRAL.ink, borderWidth: 1 } }
    }]
  }
}

/**
 * 帕累托（柱 + 累计折线，双轴）。
 */
export function paretoOption(cfg) {
  const { items = [], height = 280, barName = '数量', color = BRAND.primary } = cfg
  const labels = items.map((it) => it.label)
  return {
    animation: false,
    grid: { left: 8, right: 12, top: 30, bottom: 4, containLabel: true },
    legend: { top: 0, left: 0, itemWidth: 10, itemHeight: 10, textStyle: { fontSize: 11, color: NEUTRAL.textMuted } },
    tooltip: { trigger: 'axis', textStyle: { fontSize: 11 } },
    xAxis: {
      type: 'category',
      data: labels,
      axisLabel: {
        fontSize: 9.5,
        color: NEUTRAL.axis,
        interval: 0,
        rotate: labels.length > 6 ? 28 : 0,
        formatter: (v) => (v && v.length > 10 ? v.slice(0, 10) + '…' : v)
      },
      axisLine: { lineStyle: { color: NEUTRAL.grid } },
      axisTick: { show: false }
    },
    yAxis: [
      {
        type: 'value',
        axisLabel: { fontSize: 10, color: NEUTRAL.axis, formatter: (v) => fmtW(v) },
        splitLine: { lineStyle: { color: NEUTRAL.bgSubtle } },
        axisLine: { show: false },
        axisTick: { show: false }
      },
      {
        type: 'value',
        max: 100,
        axisLabel: { fontSize: 10, color: NEUTRAL.axis, formatter: '{value}%' },
        splitLine: { show: false },
        axisLine: { show: false },
        axisTick: { show: false }
      }
    ],
    series: [
      {
        name: barName,
        type: 'bar',
        data: items.map((it) => it.value),
        itemStyle: { color, borderRadius: [2, 2, 0, 0] },
        barMaxWidth: 34
      },
      {
        name: '累计占比',
        type: 'line',
        yAxisIndex: 1,
        data: items.map((it) => it.cumPct),
        connectNulls: false,
        smooth: 0.1,
        symbol: 'circle',
        symbolSize: 5,
        lineStyle: { width: 1.8, color: BRAND.accent },
        itemStyle: { color: BRAND.accent },
        markLine: {
          silent: true,
          symbol: 'none',
          lineStyle: { color: BRAND.accentSoft, type: 'dashed' },
          data: [{ yAxis: 80, label: { formatter: '80% 分界', fontSize: 9.5, color: STATUS.warningText } }]
        }
      }
    ]
  }
}

/** 单色柱（月度构成 / 班次对比）。 */
export function barOption(cfg) {
  const { labels = [], data = [], color = BRAND.primary, unit = '', height = 220 } = cfg
  return {
    animation: false,
    grid: { left: 8, right: 8, top: 14, bottom: 4, containLabel: true },
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      textStyle: { fontSize: 11 },
      valueFormatter: (v) => (v == null ? '无数据' : fmtW(v) + unit)
    },
    xAxis: {
      type: 'category',
      data: labels,
      axisLabel: { fontSize: 10, color: NEUTRAL.axis, hideOverlap: true },
      axisLine: { lineStyle: { color: NEUTRAL.grid } },
      axisTick: { show: false }
    },
    yAxis: {
      type: 'value',
      axisLabel: { fontSize: 10, color: NEUTRAL.axis, formatter: (v) => fmtW(v) },
      splitLine: { lineStyle: { color: NEUTRAL.bgSubtle } },
      axisLine: { show: false },
      axisTick: { show: false }
    },
    series: [{
      type: 'bar',
      data,
      itemStyle: { color, borderRadius: [2, 2, 0, 0] },
      barMaxWidth: 32
    }]
  }
}
