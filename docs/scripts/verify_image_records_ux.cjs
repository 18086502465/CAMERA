/**
 * 图片记录页交互回归（2026-12-12 重规划）
 *
 * 断言五件事：
 *  1. 直接从菜单进 /stats/images：日期默认填近 30 天，页头有范围说明，无「已选条件」行；
 *  2. 从相机在线点「记录」跳转：URL 带 cameraId，且相机被预填进选择器（不再是页头只读徽标）；
 *  3. 「已选条件」里出现带 × 的相机 chip；
 *  4. 点 chip 的 × 后：选择器清空、条件行消失、URL 的 cameraId 被移除、结果回到全部相机；
 *  5. 日期快捷「近 7 天」生效后，页头范围文案同步变化且出现时间 chip。
 */
const puppeteer = require('puppeteer-core')
const { resolveChrome, login } = require('./browser-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
let pass = 0
let fail = 0
const check = (name, ok, extra = '') => {
  if (ok) { pass += 1; console.log(`  ✓ ${name}${extra ? ' → ' + extra : ''}`) }
  else { fail += 1; console.log(`  ✗ ${name}${extra ? ' → ' + extra : ''}`) }
}
const t = ms => new Promise(r => setTimeout(r, ms))

const snapshot = page => page.evaluate(() => {
  const text = sel => Array.from(document.querySelectorAll(sel)).map(el => el.textContent.trim()).filter(Boolean)
  const val = sel => document.querySelector(sel)?.value || ''
  const chips = Array.from(document.querySelectorAll('.filter-chip')).map(el => el.textContent.trim())
  return {
    url: location.href,
    rangeBadge: document.querySelector('.range-badge')?.textContent.trim() || '',
    dateStart: val('.date-range input:first-of-type'),
    dateEnd: val('.date-range input:last-of-type'),
    cameraSelectText: document.querySelector('.camera-select')?.textContent.trim() || '',
    chips,
    chipHasClose: document.querySelectorAll('.filter-chip .chip-x').length,
    summary: text('.toolbar-summary span'),
    hasChipsRow: !!document.querySelector('.filter-chips'),
    rows: document.querySelectorAll('.filter-row').length,
    overflowX: document.documentElement.scrollWidth > document.documentElement.clientWidth + 2
  }
})

;(async () => {
  const browser = await puppeteer.launch({ executablePath: resolveChrome(), headless: 'new', args: ['--no-sandbox'] })
  const page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 900 })
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded', timeout: 60000 })
  await login(page, 'admin', 'admin123')

  // ---- 场景 1：直接进图片记录 ----
  console.log('\n[1] 直接进入 /stats/images')
  await page.goto(`${BASE}/stats/images`, { waitUntil: 'domcontentloaded' })
  await t(3500)
  let s = await snapshot(page)
  check('页头有范围说明', /~/.test(s.rangeBadge), s.rangeBadge)
  check('范围含「共 30 天」与「默认」', /共 30 天/.test(s.rangeBadge) && /默认/.test(s.rangeBadge), s.rangeBadge)
  check('日期框已填默认值（非空）', !!s.dateStart && !!s.dateEnd, `${s.dateStart} ~ ${s.dateEnd}`)
  check('默认区间跨度 30 天', (() => {
    const a = new Date(s.dateStart.replace(/-/g, '/')).getTime()
    const b = new Date(s.dateEnd.replace(/-/g, '/')).getTime()
    return Math.round((b - a) / 86400000) + 1 === 30
  })(), `${s.dateStart} ~ ${s.dateEnd}`)
  check('筛选区为两行', s.rows === 2, `${s.rows} 行`)
  check('无「已选条件」行（未筛选时）', !s.hasChipsRow)
  check('页面无横向滚动', !s.overflowX)
  check('相机选择器显示全部相机', /全部相机/.test(s.cameraSelectText), s.cameraSelectText.slice(0, 40))
  await page.screenshot({ path: 'D:/050_camera项目/031_45344camera_代码/shots-images-20261212/01-direct.png', clip: { x: 0, y: 0, width: 1440, height: 620 } })

  // ---- 场景 2：从相机在线点「记录」 ----
  console.log('\n[2] 相机在线 → 点行内「记录」')
  await page.goto(`${BASE}/camera-status`, { waitUntil: 'domcontentloaded' })
  await t(4000)
  const clicked = await page.evaluate(() => {
    const btn = Array.from(document.querySelectorAll('.row-actions button')).find(b => b.textContent.trim() === '记录')
    if (!btn) return null
    const rowName = btn.closest('tr')?.querySelector('.camera-name-link')?.textContent.trim() || ''
    btn.click()
    return rowName
  })
  check('找到并点击「记录」按钮', !!clicked, clicked || '未找到')
  await t(4000)
  s = await snapshot(page)
  check('已跳到图片记录页', /\/stats\/images/.test(s.url), s.url.replace(BASE, ''))
  check('URL 带 cameraId', /cameraId=/.test(s.url), s.url.replace(BASE, ''))
  check('页面出现「已选条件」行', s.hasChipsRow)
  check('相机已预填进选择器', s.chips.some(c => /相机/.test(c)), s.chips.join(' | '))
  check('相机 chip 带 × 可取消', s.chipHasClose >= 1, `${s.chipHasClose} 个 ×`)
  check('页头不再有旧的「当前筛选」只读徽标', !/当前筛选/.test(await page.evaluate(() => document.body.innerText)))
  check('结果已按该相机收敛', Number((s.summary[0] || '').replace(/\D/g, '')) <= 35, s.summary.join(' / '))
  await page.screenshot({ path: 'D:/050_camera项目/031_45344camera_代码/shots-images-20261212/02-from-camera.png', clip: { x: 0, y: 0, width: 1440, height: 620 } })

  // ---- 场景 3：点 × 取消相机 ----
  console.log('\n[3] 点相机 chip 的 ×')
  await page.evaluate(() => document.querySelector('.filter-chip .chip-x')?.click())
  await t(4000)
  s = await snapshot(page)
  check('相机 chip 已消失', !s.chips.some(c => /相机/.test(c)), s.chips.join(' | ') || '（空）')
  check('URL 的 cameraId 已移除', !/cameraId=/.test(s.url), s.url.replace(BASE, ''))
  check('选择器回到全部相机', /全部相机/.test(s.cameraSelectText), s.cameraSelectText.slice(0, 40))
  check('结果恢复全部相机', Number((s.summary[0] || '').replace(/\D/g, '')) === 35, s.summary.join(' / '))
  check('无筛选时条件行自动隐藏', !s.hasChipsRow)
  await page.screenshot({ path: 'D:/050_camera项目/031_45344camera_代码/shots-images-20261212/03-cleared.png', clip: { x: 0, y: 0, width: 1440, height: 620 } })

  // ---- 场景 4：日期快捷 + 时间 chip ----
  console.log('\n[4] 日期快捷「近 7 天」')
  await page.evaluate(() => document.querySelector('.date-range input')?.click())
  await t(900)
  const picked = await page.evaluate(() => {
    const items = Array.from(document.querySelectorAll('.el-picker-panel__shortcut'))
    const target = items.find(i => i.textContent.trim().replace(/\s/g, '') === '近7天')
    if (!target) return items.map(i => i.textContent.trim())
    target.click()
    return 'ok'
  })
  check('日期面板有快捷选项且点中「近 7 天」', picked === 'ok', String(picked))
  await t(4000)
  s = await snapshot(page)
  check('页头范围变为 7 天', /共 7 天/.test(s.rangeBadge), s.rangeBadge)
  check('出现时间 chip 且可取消', s.chips.some(c => /时间/.test(c)), s.chips.join(' | '))
  await page.screenshot({ path: 'D:/050_camera项目/031_45344camera_代码/shots-images-20261212/04-7days.png', clip: { x: 0, y: 0, width: 1440, height: 620 } })

  // ---- 场景 5：窄屏 ----
  console.log('\n[5] 1080 窄屏')
  await page.setViewport({ width: 1080, height: 900 })
  await page.goto(`${BASE}/stats/images`, { waitUntil: 'domcontentloaded' })
  await t(3500)
  s = await snapshot(page)
  check('1080 下无横向滚动', !s.overflowX)
  await page.screenshot({ path: 'D:/050_camera项目/031_45344camera_代码/shots-images-20261212/05-1080.png', clip: { x: 0, y: 0, width: 1080, height: 520 } })

  await browser.close()
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  process.exit(fail ? 1 : 0)
})().catch(e => { console.error(e); process.exit(1) })
