/**
 * 日报页的两个「写操作」：补算快照、导出 Excel（2026-12-12）
 *
 * 单独拆出来的原因不只是行数：这两个动作都会**改变服务端状态或产出文件**，
 * 失败提示的写法与只读查询不同（尤其是 blob 响应下的错误解析），
 * 混在查询逻辑里容易被顺手改坏。对应规范 N3 §2 的「一个 composable 一件事」。
 */
import { ElMessage, ElMessageBox } from 'element-plus'
import { regenerateDailyReport, exportDailyReport } from '@/api/analytics'

/**
 * @param {object} deps
 * @param {import('vue').Ref<string>} deps.month
 * @param {import('vue').Ref<string>} deps.selectedDate
 * @param {import('vue').Ref<string>} deps.scopeName
 * @param {import('vue').Ref<boolean>} deps.exporting
 * @param {import('vue').Ref<boolean>} deps.regenerating
 * @param {() => void} deps.reloadAll       补算后重载（月历 + 当日维度）
 * @param {() => object} deps.scopeParams   当前产线范围参数
 */
export function useDailyReportActions(deps) {
  async function handleRegenerate() {
    if (!deps.selectedDate.value) return
    try {
      await ElMessageBox.confirm(`重算 ${deps.selectedDate.value} 的日报快照？重跑幂等覆盖，不影响其他日期。`, '补算确认', { type: 'warning' })
    } catch (e) { return }
    deps.regenerating.value = true
    try {
      const res = await regenerateDailyReport(deps.selectedDate.value)
      const body = res.data || {}
      if (body.code && Number(body.code) !== 200) throw new Error(body.message || '补算失败')
      ElMessage.success('补算完成')
      await deps.reloadAll()
    } catch (e) {
      ElMessage.error('补算失败：' + (await errorMessage(e)))
    } finally { deps.regenerating.value = false }
  }

  async function handleExport() {
    deps.exporting.value = true
    try {
      const [y, m] = deps.month.value.split('-').map(Number)
      const lastDay = new Date(y, m, 0).getDate()
      const pad2 = n => (n < 10 ? '0' + n : String(n))
      const params = {
        startDate: `${deps.month.value}-01`,
        endDate: `${deps.month.value}-${pad2(lastDay)}`,
        ...deps.scopeParams()
      }
      const res = await exportDailyReport(params)
      const blob = new Blob([res.data], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' })
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = `产线统计日报-${deps.scopeName.value}-${deps.month.value}.xlsx`
      a.click()
      URL.revokeObjectURL(url)
      ElMessage.success('导出成功')
    } catch (e) {
      ElMessage.error('导出失败：' + (await errorMessage(e)))
    } finally { deps.exporting.value = false }
  }

  /**
   * 提取错误文案。
   *
   * ★ 2026-11-20 复测：导出用 `responseType: 'blob'` → **错误响应体也是 Blob**
   *   （不是 JSON 对象）→ `e.response.data.message` 是 undefined
   *   → 只能显示「未知错误」，用户完全不知道哪里错了。
   *   现在对 Blob 类型先读出文本再解析 JSON，取出 message。
   */
  async function errorMessage(e) {
    const data = e?.response?.data
    if (data instanceof Blob) {
      try {
        const text = await data.text()
        const parsed = JSON.parse(text)
        if (parsed?.message) return parsed.message
        if (text && text.length < 200) return text
      } catch (_) {
        // 非 JSON（极少见），落下面的兜底
      }
      return e?.message || '未知错误'
    }
    return data?.message || e?.message || String(e)
  }

  return { handleRegenerate, handleExport }
}
