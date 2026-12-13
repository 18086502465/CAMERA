/**
 * 定时任务心跳覆盖率契约测试（2026-12-13 P1-2 配套门禁）。
 *
 * <p><b>要防的是什么</b>：一个 {@code @Scheduled} 任务静默停摆，现场完全无感知。
 * 2026-12 实测就有 9 个任务（数据清理、图片归档、上传流水清理、两个缓存预热等）
 * 一个心跳都没写 —— 清理不跑了，磁盘涨到满才发现，而那时已经很难分辨
 * 「是清理没跑」还是「清理跑了但删不动」。</p>
 *
 * <p><b>为什么写成前端测试而不是后端单测</b>：这条断言要同时读
 * 「任务类源码」和「巡检期望周期表」，属于跨文件契约；
 * 本仓库已有先例（{@code page-tab-admin.test.mjs} 直接解析
 * {@code PageTabController.ICON_WHITELIST}）。放进 {@code npm test}
 * 就能随前端门禁一起跑，成本最低。</p>
 *
 * <p><b>两条断言</b>：</p>
 * <ol>
 *   <li>每个含 {@code @Scheduled} 的任务类都必须上报心跳 —— 漏一个就红；</li>
 *   <li>{@code EXPECTED_MINUTES} 里登记的每个键都必须真有对应 {@code touch()} ——
 *       登记了却没人报，巡检会永久刷假告警，比不监控更糟（噪声会让告警失去作用）。</li>
 * </ol>
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const REPO = path.resolve(HERE, '..', '..')
const JAVA_ROOT = path.join(REPO, 'fact-product', 'src', 'main', 'java')

/**
 * 豁免名单（每个都必须写明理由，不接受「暂时跳过」）。
 *
 * <p>两者都不是「漏了」，而是不该按周期监视：</p>
 */
const EXEMPT = new Map([
  // 巡检自己监视自己：它停摆时正是没人能发现它的时候，加了也只是自欺。
  // 它自身的存活性由「其它任务的心跳是否被及时发现」间接体现。
  ['com/wms/system/infra/task/TaskStaleWatchTask.java', '自监视无意义：巡检停摆时没有第三方能读取它的心跳'],
  // 每 5 秒采集一次服务器指标，写心跳的频次会与业务写入同量级；
  // 且它是否在跑，ServerMonitor 页面本身就是可观测入口（指标时间戳即心跳）。
  ['com/wms/device/app/ServerMetricsServiceImpl.java', '5 秒一次的高频采集，写心跳成本与收益不成比例']
])

function walkJava(dir, out = []) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name)
    if (e.isDirectory()) walkJava(p, out)
    else if (e.name.endsWith('.java')) out.push(p)
  }
  return out
}

/** 类里出现的所有心跳键：字面量调用 + 「常量 → 字符串」再间接调用 */
function collectTouchedKeys(src) {
  const keys = new Set()
  for (const m of src.matchAll(/\.touch\(\s*"([^"]+)"\s*\)/g)) keys.add(m[1])
  const consts = new Map()
  for (const m of src.matchAll(/static\s+final\s+String\s+(\w+)\s*=\s*"([^"]+)"/g)) consts.set(m[1], m[2])
  for (const m of src.matchAll(/\.touch\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)/g)) {
    const v = consts.get(m[1])
    if (v) keys.add(v)
  }
  return keys
}

const scheduledClasses = walkJava(JAVA_ROOT)
  .map((abs) => ({ abs, rel: path.relative(JAVA_ROOT, abs).split(path.sep).join('/') }))
  .filter(({ abs }) => /^\s*@Scheduled\(/m.test(fs.readFileSync(abs, 'utf8')))

test('每个 @Scheduled 任务类都上报心跳', () => {
  assert.ok(scheduledClasses.length >= 19, `定时任务类数量异常偏少：${scheduledClasses.length}`)
  const missing = []
  for (const { abs, rel } of scheduledClasses) {
    if (EXEMPT.has(rel)) continue
    const src = fs.readFileSync(abs, 'utf8')
    if (!src.includes('TaskHeartbeatPort') || !/\.touch\(/.test(src)) missing.push(rel)
  }
  assert.deepEqual(missing, [],
    '以下任务没有上报心跳，停摆后无人知晓（补 TaskHeartbeatPort + touch，或写进 EXEMPT 并说明理由）：\n  ' +
    missing.join('\n  '))
})

test('巡检期望周期表里的每个键都有真实上报', () => {
  const stalePath = path.join(JAVA_ROOT, 'com', 'wms', 'system', 'infra', 'task', 'TaskStaleWatchTask.java')
  const staleSrc = fs.readFileSync(stalePath, 'utf8')
  const expected = [...staleSrc.matchAll(/m\.put\("([^"]+)",\s*\d+\)/g)].map((m) => m[1])
  assert.ok(expected.length >= 17, `期望周期表条目异常偏少：${expected.length}`)

  const touched = new Set()
  for (const { abs } of scheduledClasses) {
    for (const k of collectTouchedKeys(fs.readFileSync(abs, 'utf8'))) touched.add(k)
  }
  const ghosts = expected.filter((k) => !touched.has(k))
  assert.deepEqual(ghosts, [],
    '以下键登记在 EXPECTED_MINUTES 却没有任何任务上报，会永久刷 TASK_STALE 假告警：\n  ' +
    ghosts.join('\n  '))
})
