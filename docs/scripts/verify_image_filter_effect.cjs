/**
 * 图片记录页「缺陷类型 / 分辨率 / 严重度」筛选有效性回归（2026-12-12）
 *
 * 背景：现场反馈「缺陷类型和分辨率筛选是否是无效的」。
 * 实测结论：后端筛选**是生效的**（缺陷类型走 EXISTS defect_image_box，
 * 分辨率走 f.width/f.height），但页面把结果摊成 35 张卡片，
 * 命中那 2 台被埋在下面几屏，用户只看到满屏「共 0 张」。
 *
 * 断言：
 *  1. 选缺陷类型后：相机台数收敛到命中台数（远小于 35）、卡片数一致、出现收窄提示；
 *  2. 提示里的隐藏台数 = 35 - 命中台数；
 *  3. 点「显示全部相机」可切回 35 台，再切回只看命中；
 *  4. 清空条件后恢复 35 台且提示消失；
 *  5. 分辨率筛选同样收敛；
 *  6. 严重度下拉里 中/低 因数据为 0 而置灰（避免选了必然空白）。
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

const snap = page => page.evaluate(() => {
  const txt = sel => document.querySelector(sel)?.textContent.trim() || ''
  const summary = Array.from(document.querySelectorAll('.toolbar-summary span')).map(e => e.textContent.trim())
  return {
    cameraCount: Number((summary[0] || '').replace(/\D/g, '')),
    imageCount: Number((summary[1] || '').replace(/\D/g, '')),
    cards: document.querySelectorAll('.cam-card').length,
    hint: txt('.match-hint'),
    hintSub: txt('.match-hint-sub'),
    hintToggle: txt('.match-hint-toggle'),
    chips: Array.from(document.querySelectorAll('.filter-chip')).map(e => e.textContent.trim())
  }
})

/** 打开某个 el-select 并点中指定文本的选项 */
const pickOption = async (page, selectSelector, labelText) => {
  await page.evaluate(sel => {
    const root = document.querySelector(sel)
    const trigger = root?.querySelector('.el-select__wrapper') || root
    trigger?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    trigger?.click()
  }, selectSelector)
  await t(600)
  const ok = await page.evaluate(text => {
    const items = Array.from(document.querySelectorAll('.el-select-dropdown__item'))
      .filter(el => el.offsetParent !== null)
    const target = items.find(el => el.textContent.trim().startsWith(text))
    if (!target) return items.map(el => el.textContent.trim()).slice(0, 8)
    if (target.classList.contains('is-disabled')) return 'disabled'
    target.click()
    return 'ok'
  }, labelText)
  await t(3800)
  return ok
}

;(async () => {
  const browser = await puppeteer.launch({ executablePath: resolveChrome(), headless: 'new', args: ['--no-sandbox'] })
  const page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 1000 })
  await page.goto(`${BASE}/login`, { waitUntil: 'domcontentloaded', timeout: 60000 })
  await login(page, 'admin', 'admin123')

  console.log('\n[0] 基线（无筛选）')
  await page.goto(`${BASE}/stats/images`, { waitUntil: 'domcontentloaded' })
  await t(4500)
  let s = await snap(page)
  const baseCards = s.cards
  check('无筛选时列出全部相机', baseCards === 35 && s.cameraCount === 35, `${s.cameraCount} 台 / ${s.cards} 卡`)
  check('无筛选时不出收窄提示', !s.hint)

  console.log('\n[1] 缺陷类型 = 左右贴反包')
  const picked = await pickOption(page, '.filter-type', '左右贴反包')
  check('成功选中缺陷类型', picked === 'ok', String(picked))
  s = await snap(page)
  check('相机台数收敛到命中数', s.cameraCount > 0 && s.cameraCount < baseCards, `${s.cameraCount} 台（基线 ${baseCards}）`)
  check('卡片数与台数一致', s.cards === s.cameraCount, `${s.cards} 卡 / ${s.cameraCount} 台`)
  check('出现收窄提示', /已收窄/.test(s.hint), s.hint)
  const hidden = Number((s.hintSub || '').replace(/\D/g, ''))
  check('隐藏台数 = 35 - 命中台数', hidden === baseCards - s.cameraCount, `隐藏 ${hidden} 台`)
  check('图片数非 0（筛选真的命中数据）', s.imageCount > 0, `${s.imageCount} 张`)
  check('条件 chip 标出缺陷类型', s.chips.some(c => /缺陷类型/.test(c)), s.chips.join(' | '))
  await page.screenshot({ path: 'D:/050_camera项目/031_45344camera_代码/shots-images-20261212/10-type-filtered.png', clip: { x: 0, y: 0, width: 1440, height: 700 } })

  console.log('\n[2] 切换「显示全部相机」')
  await page.evaluate(() => document.querySelector('.match-hint-toggle')?.click())
  await t(1200)
  s = await snap(page)
  check('展开后回到全部 35 台', s.cards === baseCards, `${s.cards} 卡`)
  check('按钮文案变为「只看有记录的」', /只看有记录的/.test(s.hintToggle), s.hintToggle)
  await page.evaluate(() => document.querySelector('.match-hint-toggle')?.click())
  await t(1200)
  s = await snap(page)
  check('再切回收敛状态', s.cards === s.cameraCount && s.cards < baseCards, `${s.cards} 卡`)

  console.log('\n[3] 清空条件')
  await page.evaluate(() => document.querySelector('.chip-clear')?.click())
  await t(4000)
  s = await snap(page)
  check('恢复全部相机', s.cards === baseCards, `${s.cards} 卡`)
  check('收窄提示消失', !s.hint)

  console.log('\n[4] 分辨率筛选')
  const resPick = await pickOption(page, '.filter-res', '1000x800')
  check('成功选中分辨率', resPick === 'ok', String(resPick))
  s = await snap(page)
  check('分辨率同样收敛', s.cards > 0 && s.cards < baseCards, `${s.cards} 卡（基线 ${baseCards}）`)
  check('分辨率有命中数据', s.imageCount > 0, `${s.imageCount} 张`)
  await page.screenshot({ path: 'D:/050_camera项目/031_45344camera_代码/shots-images-20261212/11-res-filtered.png', clip: { x: 0, y: 0, width: 1440, height: 700 } })

  console.log('\n[5] 严重度下拉的置灰项')
  const sevState = await page.evaluate(async () => {
    const root = document.querySelector('.filter-sev')
    const trigger = root?.querySelector('.el-select__wrapper') || root
    trigger?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    trigger?.click()
    await new Promise(r => setTimeout(r, 700))
    const items = Array.from(document.querySelectorAll('.el-select-dropdown__item'))
      .filter(el => el.offsetParent !== null)
      .map(el => ({ text: el.textContent.trim(), disabled: el.classList.contains('is-disabled') }))
    document.body.click()
    return items
  })
  check('严重度选项带计数', sevState.every(i => /（/.test(i.text)), sevState.map(i => i.text).join(' / '))
  const zeroDisabled = sevState.filter(i => /当前无/.test(i.text)).every(i => i.disabled)
  check('无数据的严重度项被置灰', zeroDisabled, sevState.map(i => `${i.text}${i.disabled ? '[禁用]' : ''}`).join(' / '))

  await browser.close()
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  process.exit(fail ? 1 : 0)
})().catch(e => { console.error(e); process.exit(1) })
