/**
 * 上传时效「与自身节奏比」—— 单元测试（2026-12-12）
 *
 * 回归的现场问题：页面里 19 台有图相机**全部**显示「上传 离线」。
 * 根因不是相机不动，而是判据写死「30 秒正常 / 120 秒延迟」，
 * 而各台相机按工位节拍触发上传，实测 P90 从 10 秒到 28 分钟不等。
 *
 * 本测试锁死四条规则：
 *   ① 有基线时一律与自身 P90/P99 比，不再看固定秒数；
 *   ② 无基线（从未上传 / 样本不足）时退回保守常量，宁松不误报；
 *   ③ 设备时钟超前（age ≤ 0）不许判成异常；
 *   ④ 无上传时间 → none（显示「暂无」），不能算离线。
 *
 * 运行：node --test frontend/tests/upload-cadence.test.mjs
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  deriveUploadState,
  uploadCadenceText,
  uploadStateTip,
} from '../src/utils/camera-rows.js'

/** 生成「ageSeconds 秒之前」的时间串（格式与后端一致：yyyy-MM-dd HH:mm:ss） */
const ago = (ageSeconds) => {
  const d = new Date(Date.now() - ageSeconds * 1000)
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

test('有基线时按自身 P90/P99 判定，不看固定秒数', () => {
  // DA5443647 实测：P50 40 秒、P90 400 秒
  const c = { p90: 400, p99: 2890 }
  assert.equal(deriveUploadState(ago(30), c), 'normal', '30 秒远小于基线')
  // 关键回归：542 秒在旧口径（120 秒）下是「离线」，实际仍在该相机正常空档内
  // 正常线 = max(1.5×400, 300) = 600；旧口径 120 秒时 542 秒就已经红了
  assert.equal(deriveUploadState(ago(700), c), 'delay', '542~600 秒之间已不再判离线')
  assert.equal(deriveUploadState(ago(2885), c), 'delay', 'P99 以内仍是延迟')
  // 离线线 = max(P99, 10×P90, 30 分钟) = max(2890, 4000, 1800) = 4000
  assert.equal(deriveUploadState(ago(4005), c), 'offline', '超出离线线才算离线')
})

test('快节奏相机有下限保护：停 2 分钟不判延迟（批量入库把 P90 压到 60 秒的场景）', () => {
  // DA9200622 实测：P90 被入库批量压到 60 秒（真实是 9 秒一张的突发上传）
  const c = { p90: 60, p99: 600 }
  assert.equal(deriveUploadState(ago(120), c), 'normal', '2 分钟仍在 5 分钟下限内')
  assert.equal(deriveUploadState(ago(299), c), 'normal')
  assert.equal(deriveUploadState(ago(1000), c), 'delay', '超过下限进入延迟')
  // 离线线 = max(600, 600, 1800) = 1800
  assert.equal(deriveUploadState(ago(1810), c), 'offline', '30 分钟以上才离线')
})

test('节奏慢的相机不再被一律判离线', () => {
  // DB1615354 实测：P50 80 秒、P90 1560 秒
  const c = { p90: 1560, p99: 4921 }
  assert.equal(deriveUploadState(ago(2042), c), 'normal', '34 分钟对它仍是正常（P90 26 分钟）')
  assert.equal(deriveUploadState(ago(3600), c), 'delay')
  assert.equal(deriveUploadState(ago(20000), c), 'offline', '超过 10×P90 才离线')
})

test('P99 缺失时用 10×P90 兜底，避免「延迟」档位消失', () => {
  const c = { p90: 100 }
  // 正常线 max(150,300)=300；离线线 max(0,1000,1800)=1800
  assert.equal(deriveUploadState(ago(400), c), 'delay')
  assert.equal(deriveUploadState(ago(1850), c), 'offline')
})

test('无基线时退回保守常量（300 秒 / 1800 秒），宁松不误报', () => {
  assert.equal(deriveUploadState(ago(200), {}), 'normal')
  assert.equal(deriveUploadState(ago(600), {}), 'delay')
  assert.equal(deriveUploadState(ago(1900), {}), 'offline')
})

test('设备时钟超前（age ≤ 0）不判异常', () => {
  assert.equal(deriveUploadState(ago(-120), { p90: 40, p99: 100 }), 'normal')
})

test('没有上传记录 → none，不能算离线', () => {
  assert.equal(deriveUploadState('', { p90: 40, p99: 100 }), 'none')
  assert.equal(deriveUploadState(null, {}), 'none')
  assert.equal(deriveUploadState('not-a-time', {}), 'none')
})

test('节奏文案：秒/分秒/分钟/小时四档', () => {
  assert.equal(uploadCadenceText(40), '40 秒一传')
  assert.equal(uploadCadenceText(90), '1 分 30 秒一传')
  assert.equal(uploadCadenceText(120), '2 分钟一传')
  assert.equal(uploadCadenceText(7200), '2 小时一传')
  assert.equal(uploadCadenceText(0), '')
  assert.equal(uploadCadenceText(null), '')
})

test('tooltip 说清「最近何时 + 正常节奏」，否则使用者无从判断该不该管', () => {
  const tip = uploadStateTip({ lastUploadTime: ago(542), expectedUploadP90Seconds: 400 })
  assert.match(tip, /最近上传/)
  assert.match(tip, /分钟前/)
  assert.match(tip, /该相机近 7 天通常 .+一传/)

  const noCadence = uploadStateTip({ lastUploadTime: '', expectedUploadP90Seconds: null })
  assert.equal(noCadence, '暂无上传记录')
})
