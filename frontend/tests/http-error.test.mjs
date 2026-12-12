/**
 * 错误文案提取单测（2026-12-12）
 *
 * 这个函数的来源是本次评审发现的缺陷：它原来只活在 useDailyReportActions 的
 * 内部作用域里，另一个 composable 调它却没导入 —— 因为只有接口失败才走到那个
 * catch 分支，18 项浏览器回归、像素比对、构建门禁全部是绿的。
 *
 * 所以这里不只测「正常 JSON 错误」，还把三条现场真出过的形态锁死：
 *   ① 普通 JSON 错误体（后端 ResultVO）；
 *   ② blob 响应下的错误体（导出失败，最容易只显示「未知错误」）；
 *   ③ 连 response 都没有的网络层异常。
 *
 * 运行：node frontend/tests/http-error.test.mjs
 */
import { errorMessage } from '../src/utils/http-error.js'

let passed = 0
let failed = 0

function assert(name, ok, detail) {
  if (ok) { passed++; console.log(`  ✓ ${name}${detail ? ' → ' + detail : ''}`) }
  else { failed++; console.log(`  ✗ ${name}${detail ? ' → ' + detail : ''}`) }
}

async function run() {
  // ① 后端标准错误体
  assert(
    '取 ResultVO 的 message',
    (await errorMessage({ response: { data: { code: 500, message: '产线不存在' } } })) === '产线不存在'
  )

  // ② Blob 错误体（导出失败）
  {
    const e = { response: { data: new Blob([JSON.stringify({ code: 500, message: '导出范围过大' })], { type: 'application/json' }) } }
    assert('Blob 里的 JSON 也能解出 message', (await errorMessage(e)) === '导出范围过大')
  }
  {
    // 注意：Blob 不是 JSON 时**不**返回原始文本 —— 那可能是整页 HTML 错误页。
    // 这是 2026-11-20 定下的取舍（宁可给「未知错误」也不把 HTML 甩给用户），此处锁死以防被"顺手改好"。
    const e = { response: { data: new Blob(['服务暂时不可用'], { type: 'text/plain' }) } }
    assert('Blob 里是纯文本（非 JSON）→ 回退「未知错误」', (await errorMessage(e)) === '未知错误')
  }
  {
    const long = 'x'.repeat(400)
    const e = { response: { data: new Blob([long], { type: 'text/plain' }), }, message: 'Request failed with status code 502' }
    assert('Blob 非 JSON 且过长 → 退回 axios 文案', (await errorMessage(e)) === 'Request failed with status code 502')
  }

  // ③ 无 response 的网络异常 / 非 Error
  assert('无 response 用 e.message', (await errorMessage(new Error('Network Error'))) === 'Network Error')
  assert('非 Error 对象转字符串', (await errorMessage('oops')) === 'oops')
  assert('空值兜底为「未知错误」而非字面量 undefined', (await errorMessage(undefined)) === '未知错误')
  assert('有 data 但无 message → 退回 e.message', (await errorMessage({ response: { data: {} }, message: 'boom' })) === 'boom')

  console.log(`\n结果：${passed} 通过 / ${failed} 失败`)
  process.exit(failed === 0 ? 0 : 1)
}

run()
