/**
 * 授权锁判定（2026-12-15 需求变更，取代 2026-11-21「非模态浮层、不拦操作」的旧口径）。
 *
 * 规则：后端 /api/license 明确返回 usable === false（MISSING / INVALID /
 * MACHINE_MISMATCH / NOT_YET / EXPIRED）时，管理端整站锁定：
 *   ① 未登录 / 登录页等公开页不受影响；
 *   ② 管理员在授权页（/system/license）可操作 —— 需要在这里导入新授权；
 *   ③ 其余页面一律由全屏锁屏替代：不能切换页面、不能操作。
 *
 * 拿不到状态（state=null，接口失败或尚未加载）时一律放行：
 * 不能因为一次接口抖动把用户锁在门外。
 */
export function isLicenseLocked(state) {
  return !!state && state.usable === false
}

export function shouldShowLockScreen({ state, routePath, isPublic, isAdmin }) {
  if (isPublic) return false
  if (!isLicenseLocked(state)) return false
  if (routePath === '/system/license' && isAdmin) return false
  return true
}

const LOCK_TITLES = {
  MISSING: '未安装正式授权',
  INVALID: '授权文件无效',
  MACHINE_MISMATCH: '授权与本机不符',
  NOT_YET: '授权尚未生效',
  EXPIRED: '服务器授权已到期'
}

/** 锁屏标题；试用期结束也落成 MISSING + trial=true，单独给「试用期已结束」。 */
export function lockScreenTitle(state) {
  if (!state) return '服务器授权不可用'
  if (state.status === 'MISSING' && state.trial) return '试用期已结束'
  return LOCK_TITLES[state.status] || '服务器授权不可用'
}
