/**
 * 统一提取后端错误文案（2026-12-12 从 DailyReportView.vue 的局部函数迁出）
 *
 * 为什么迁出来：日报页拆分时这个函数被两个 composable 同时需要
 * （查询失败要走它，导出失败也要走它），留在任一 composable 里都会让另一个
 * 引用到「别人作用域里的局部函数」—— 那正是本次评审发现的真实缺陷：
 * useDailyReport 调了 errorMessage 却没导入，catch 分支必抛 ReferenceError。
 * 放在 utils 里只有一份实现，谁都能 import，也才有单元测试可写。
 *
 * ★ 2026-11-20 复测：导出用 `responseType: 'blob'` → **错误响应体也是 Blob**
 *   （不是 JSON 对象）→ `e.response.data.message` 是 undefined
 *   → 只能显示「未知错误」，用户完全不知道哪里错了。
 *   这里对 Blob 类型先读出文本再解析 JSON，取出 message。
 *
 * ★ 2026-12-12 评审顺手修：原实现末档是 `String(e)`，当 e 为 null/undefined 时
 *   会把字面量「undefined」弹给用户。改成显式兜底「未知错误」。
 *
 * @param {any} e 捕获到的异常（axios 错误 / Error / 其它）
 * @returns {Promise<string>} 可直接展示的中文错误文案；永不为空串
 */
export async function errorMessage(e) {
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
  const text = data?.message || e?.message
  if (text) return text
  return e == null ? '未知错误' : String(e)
}
