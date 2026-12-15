/**
 * 授权锁判定单元测试（2026-12-15）
 *
 * 锁定口径只有一处：`utils/license-lock.js`。路由守卫、App 整屏锁屏都调它。
 * 这里锁死四条硬规则：
 *   ① 只有 usable === false 才锁；状态没拿到 / 接口失败（null）一律放行；
 *   ② 公开页（登录 / 注册）永不锁；
 *   ③ 管理员在授权页不锁（要导入新授权），其他页面锁；
 *   ④ 普通用户在授权页也锁（他改不了授权，只能看锁屏提示找管理员）。
 */
import { isLicenseLocked, lockScreenTitle, shouldShowLockScreen } from '../src/utils/license-lock.js'

let passed = 0
let failed = 0

function eq(name, actual, expected) {
  const ok = actual === expected
  if (ok) passed++
  else failed++
  console.log(`  ${ok ? '✓' : '✗'} ${name}${ok ? '' : ` → 期望 ${JSON.stringify(expected)}，实际 ${JSON.stringify(actual)}`}`)
}

const EXPIRED = { status: 'EXPIRED', usable: false }
const MISSING = { status: 'MISSING', usable: false }
const INVALID = { status: 'INVALID', usable: false }
const MISMATCH = { status: 'MACHINE_MISMATCH', usable: false }
const NOT_YET = { status: 'NOT_YET', usable: false }
const TRIAL = { status: 'TRIAL', usable: true, trial: true, trialDaysLeft: 59 }
const TRIAL_OVER = { status: 'MISSING', usable: false, trial: true, trialDaysLeft: 0 }
const VALID = { status: 'VALID', usable: true, daysLeft: 1063 }
const EXPIRING = { status: 'EXPIRING', usable: true, daysLeft: 12 }

console.log('=== 授权锁判定单元测试 ===\n')

// ① 锁定条件
console.log('-- 锁定条件 --')
eq('状态为 null（未加载/接口失败）不锁', isLicenseLocked(null), false)
eq('usable=true 不锁', isLicenseLocked(VALID), false)
eq('试用中不锁', isLicenseLocked(TRIAL), false)
eq('试用期到期（MISSING + trial）锁定', isLicenseLocked(TRIAL_OVER), true)
eq('即将到期（仍可用）不锁', isLicenseLocked(EXPIRING), false)
eq('已过期锁定', isLicenseLocked(EXPIRED), true)
eq('未安装授权锁定', isLicenseLocked(MISSING), true)
eq('授权无效锁定', isLicenseLocked(INVALID), true)
eq('机器码不符锁定', isLicenseLocked(MISMATCH), true)
eq('尚未生效锁定', isLicenseLocked(NOT_YET), true)
eq('状态缺字段（usable=undefined）不锁（fail-open）', isLicenseLocked({ status: 'EXPIRED' }), false)

// ② 公开页
console.log('-- 公开页 --')
eq('登录页永不锁（已过期）', shouldShowLockScreen({
  state: EXPIRED, routePath: '/login', isPublic: true, isAdmin: true
}), false)
eq('注册页永不锁（已过期）', shouldShowLockScreen({
  state: EXPIRED, routePath: '/register', isPublic: true, isAdmin: false
}), false)

// ③ 管理员
console.log('-- 管理员 --')
eq('管理员在授权页不锁（要导入新授权）', shouldShowLockScreen({
  state: EXPIRED, routePath: '/system/license', isPublic: false, isAdmin: true
}), false)
eq('管理员在首页锁定', shouldShowLockScreen({
  state: EXPIRED, routePath: '/camera-status', isPublic: false, isAdmin: true
}), true)
eq('管理员在异常中心锁定', shouldShowLockScreen({
  state: MISSING, routePath: '/exceptions', isPublic: false, isAdmin: true
}), true)
eq('管理员授权正常时不锁', shouldShowLockScreen({
  state: VALID, routePath: '/camera-status', isPublic: false, isAdmin: true
}), false)

// ④ 普通用户
console.log('-- 普通用户 --')
eq('普通用户在授权页也锁', shouldShowLockScreen({
  state: EXPIRED, routePath: '/system/license', isPublic: false, isAdmin: false
}), true)
eq('普通用户在首页锁定', shouldShowLockScreen({
  state: INVALID, routePath: '/camera-status', isPublic: false, isAdmin: false
}), true)
eq('普通用户授权正常时不锁', shouldShowLockScreen({
  state: TRIAL, routePath: '/system/license', isPublic: false, isAdmin: false
}), false)

// ⑤ 锁屏标题（试用期结束与未安装同为 MISSING，标题要区分）
console.log('-- 锁屏标题 --')
eq('试用期到期标题', lockScreenTitle(TRIAL_OVER), '试用期已结束')
eq('全新未安装标题', lockScreenTitle(MISSING), '未安装正式授权')
eq('正式授权到期标题', lockScreenTitle(EXPIRED), '服务器授权已到期')
eq('授权文件无效标题', lockScreenTitle(INVALID), '授权文件无效')
eq('机器码不符标题', lockScreenTitle(MISMATCH), '授权与本机不符')
eq('尚未生效标题', lockScreenTitle(NOT_YET), '授权尚未生效')
eq('无状态标题兜底', lockScreenTitle(null), '服务器授权不可用')

console.log(`\n结果：${passed} 通过 / ${failed} 失败`)
process.exit(failed === 0 ? 0 : 1)
