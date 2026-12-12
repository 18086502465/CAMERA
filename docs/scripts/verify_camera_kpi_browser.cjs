/**
 * 相机状态页 KPI 文案回归：确认「累计图片」口径已生效且与 camera-summaries 接口一致。
 * 用法：node verify_camera_kpi_browser.cjs      （SHOT=/tmp/kpi.png 可另存截图）
 * 环境变量：BASE_URL（默认 http://10.2.77.72:8091）、ADMIN_PWD（默认 admin123）
 *
 * ★ 2026-12-12 修正断言：原断言要求页面出现「累计高危缺陷」卡片，但该卡片已在
 *   2026-12-11 按需求下线（CameraStatusView.vue 内有注释说明：现场设备端上报的
 *   severity 恒为 HIGH，该指标等于缺陷总数、没有信息量）。断言不改 UI，只跟着需求走：
 *   现在反向校验「卡片确实不在」，并保留「高危数 ≈ 图片数」作为下线依据的证据。
 */
const puppeteer = require('puppeteer-core')
const { login, resolveChrome } = require('./browser-helper.cjs')
const { waitStable, gotoReady } = require('./wait-helper.cjs')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'
const PWD = process.env.ADMIN_PWD || 'admin123'
const CHROME = resolveChrome()

const results = []
const check = (name, ok, detail) => {
  results.push({ name, ok })
  console.log(`${ok ? '  ✓' : '  ✗'} ${name}${detail ? ' → ' + detail : ''}`)
}

;(async () => {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--window-size=1440,900']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 900 })
  const jsErrors = []
  page.on('pageerror', e => jsErrors.push(String(e.message || e)))

  try {
    await page.goto(BASE + '/login', { waitUntil: 'networkidle2', timeout: 30000 })
    await login(page, 'admin', PWD)
    // ★ 等「KPI 容器出现 + 累计图片稳定」两个条件，取代原 sleep(3500)
    await gotoReady(page, BASE + '/camera-status', { ready: '.kpi', timeout: 45000 })
    // ★ 2026-12-12：原来只 sleep(3500) 就读数，KPI 是异步取的，现场网络抖动时
    //   读到页面还是 0 → 断言假红（同一份代码两次运行结果不同即为此）。改为轮询等待。
    // ★ 2026-12-12 二改：原先用「.kpi span 列表」和「.kpi strong 列表」两次数组成员
    //   按 index 对齐取值，卡片里一旦多出第二个 span/strong（副标题之类）就会静默取错数。
    //   改为在同一个 evaluate 内按 .kpi 容器成对读，一次往返、无索引假设。
    // ★ 2026-12-12 三改：手写的 12 次 sleep 轮询换成 waitStable ——
    //   「读到 >0」只能说明第一批数据到了，后续总量还在涨（现场每秒上传），
    //   稳定读两次才能与接口对账；超时也返回最后值，由下面的 check 判定。
    const readKpiMap = (p) => p.evaluate(() => {
      const m = {}
      document.querySelectorAll('.kpi').forEach((c) => {
        const label = (c.querySelector('span')?.textContent || '').trim()
        const value = (c.querySelector('strong')?.textContent || '').trim()
        if (label) m[label] = value
      })
      return m
    })
    const kpiMap = (await waitStable(page, (p) => readKpiMap(p), {
      timeout: 25000, interval: 500, needSame: 2,
      accept: (m) => Number(m['累计图片']) > 0,
      label: '累计图片有值且稳定'
    })) || {}

    const labels = Object.keys(kpiMap)
    console.log('  KPI 标签：', labels.join(' | '))
    check('出现「累计图片」', labels.includes('累计图片'))
    check('「累计高危缺陷」卡片已按需求下线（2026-12-11）', !labels.includes('累计高危缺陷'))
    check('不再出现「近批次图片」', !labels.includes('近批次图片'))

    const note = await page.$eval('.kpi-note', e => (e.textContent || '').trim()).catch(() => '')
    check('口径说明可见', note.includes('全部历史'), note.slice(0, 40))

    const imgCount = Number(kpiMap['累计图片']) || 0
    check('累计图片有数值', imgCount > 0, String(imgCount))

    // 与接口对账：不传时间参数 → 应完全一致
    const lr = await fetch(BASE + '/api/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: 'admin', password: PWD })
    })
    const tok = ((await lr.json()).data || {}).token
    const sr = await fetch(BASE + '/api/v1/defect-images/camera-summaries?latestLimit=1', {
      headers: { Authorization: 'Bearer ' + tok }
    })
    const list = ((await sr.json()).data) || []
    const api = {
      images: list.reduce((s, x) => s + (Number(x.imageCount) || 0), 0),
      highs: list.reduce((s, x) => s + (Number(x.highCount) || 0), 0)
    }
    console.log('  接口按相机构成：')
    list.slice().sort((a, b) => (b.imageCount || 0) - (a.imageCount || 0)).forEach(x => {
      console.log(`    ${x.cameraCode || '-'} ${x.cameraName || ''} 图=${x.imageCount} 高危=${x.highCount}`)
    })
    // 现场每秒都有新图上传，页面与接口取值时刻不同 → 只比量级，允许漂移
    const drift = Math.abs(api.images - imgCount)
    check('接口与页面同口径（漂移 ≤ 30）', drift <= 30, `接口 ${api.images} / 页面 ${imgCount} / 差 ${drift}`)
    // 「高危数 = 图片数」正是卡片下线的原因（severity 恒为 HIGH），改为证据性断言。
    // ★ 2026-12-12 二改：这里原来写 `api.highs === api.images` 严格相等。但严格相等
    //   是把「当前设备行为」写死成断言——哪天有相机上报一次非 HIGH，断言就红了，
    //   而功能完全正常。和「硬编码产线名」是同一类坑。改为按比例给容差，
    //   并把是否严格相等放进 detail，既保留证据又不制造假红。
    const highGap = Math.abs(api.highs - api.images)
    const highTol = Math.max(5, Math.round(api.images * 0.01))
    check('接口高危数 ≈ 图片数（佐证该指标无信息量）', highGap <= highTol,
      `高危 ${api.highs} / 图片 ${api.images} / 差 ${highGap}（容差 ${highTol}）${highGap === 0 ? '，严格相等' : ''}`)

    check('无 JS 报错', jsErrors.length === 0, jsErrors.slice(0, 2).join(' / '))
    if (process.env.SHOT) {
      await page.screenshot({ path: process.env.SHOT, fullPage: false })
      console.log('  截图：' + process.env.SHOT)
    }
  } catch (e) {
    check('执行未抛异常', false, String(e.message || e))
  } finally {
    await browser.close()
    const fail = results.filter(r => !r.ok).length
    console.log(`\n  ${results.length - fail}/${results.length} 通过${fail ? `，${fail} 失败` : ''}`)
    process.exit(fail ? 1 : 0)
  }
})()
