/**
 * 工位轴标签：跨产线时统一带上产线代码。
 *
 * 为什么必须带 —— `station_code` 是**产线内顺序编号**，7 条产线各自都有 CV-1：
 *   · ZK54 的 CV-1 = 棉芯污点检测
 *   · ZK65 的 CV-1 = 芯体检测
 *   · ZK06/ZK09/ZK22 的 CV-1 = 产品正面胶污检测
 * 跨线视图（类型×工位热力、多线工位明细）如果只显示 CV-1，两种后果都是错的：
 *   a) 按 station_code 聚合 → 三道完全不同的工序被加成同一个数；
 *   b) 按 workstation_id 分开但同名显示 → 出现两列 CV-1，读者无从分辨。
 *
 * 单产线页（产线分析）不加前缀 —— 线内编号唯一，多 5 个字符只是噪音。
 */

/** @param {string} lineCode 产线编码，如 ZK65；缺省时不加前缀 */
export function stationLabel(lineCode, stationCode, workstationId) {
  const code = stationCode || (workstationId != null ? 'WS' + workstationId : '未知工位')
  return lineCode ? `${lineCode}·${code}` : code
}

/**
 * 跨线工位排序：先产线、再工位。
 *
 * 热力图不排序会让同一产线的工位被其它线切成碎片（数据按缺陷量降序来），
 * 读者看到的是「ZK65·CV-3 / ZK06·CV-1 / ZK65·CV-1」这种跳动的列顺序，
 * 同一条线的颜色块连不成片，等于白给。
 */
export function sortByLineThenStation(a, b) {
  const la = String(a.lineCode || '')
  const lb = String(b.lineCode || '')
  if (la !== lb) return la < lb ? -1 : 1
  const wa = Number(a.workstationId ?? 0)
  const wb = Number(b.workstationId ?? 0)
  if (wa !== wb) return wa - wb
  return String(a.stationCode || '').localeCompare(String(b.stationCode || ''))
}
