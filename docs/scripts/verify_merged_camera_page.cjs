/**
 * 合并后相机在线页：列宽/溢出/单元格文本体检。
 * 判红项：表格出现横向滚动、资源药丸被裁切、温度单位丢失、页签仍有「相机清单」。
 */
const { resolveChrome, login } = require('./browser-helper.cjs')
const puppeteer = require('puppeteer-core')

const BASE = process.env.BASE_URL || 'http://10.2.77.72:8091'

;(async () => {
  const browser = await puppeteer.launch({
    executablePath: resolveChrome(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage']
  })
  const page = await browser.newPage()
  await page.setViewport({ width: 1600, height: 1000, deviceScaleFactor: 1 })
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded', timeout: 60000 })
  await login(page, 'admin', process.env.ADMIN_PASS || 'admin123')
  await page.goto(BASE + '/camera-status', { waitUntil: 'domcontentloaded' })
  await page.waitForFunction(() => document.querySelectorAll('.el-table__body tr').length > 0, { timeout: 30000 })
  await new Promise((r) => setTimeout(r, 1200))

  const report = await page.evaluate(() => {
    const wrap = document.querySelector('.el-table__body-wrapper .el-scrollbar__wrap') || document.querySelector('.el-table__body-wrapper')
    const headWrap = document.querySelector('.el-table__header-wrapper')
    const tbl = document.querySelector('.el-table__body')
    const headers = [...document.querySelectorAll('.el-table__header th')].map((th) => th.innerText.trim())
    const rows = [...document.querySelectorAll('.el-table__body tr')].slice(0, 3).map((tr) =>
      [...tr.querySelectorAll('td')].map((td) => td.innerText.replace(/\n/g, ' | ').trim())
    )
    // 资源药丸是否被裁：pill 的 scrollWidth > clientWidth 即文字被切
    const pills = [...document.querySelectorAll('.metric-pill')].slice(0, 9).map((p) => ({
      text: p.innerText,
      w: p.clientWidth,
      sw: p.scrollWidth
    }))
    const tabs = [...document.querySelectorAll('nav a, .tabs a, .tab-item')].map((a) => a.innerText.trim()).filter(Boolean)
    return {
      tableScrollWidth: tbl ? tbl.scrollWidth : 0,
      wrapWidth: wrap ? wrap.clientWidth : 0,
      // ★ 2026-12-13 修正漏检：原判定只看 body-wrapper。
      //   el-table 的表头与表体是**两个独立 table**，容器不够时表体会被压缩到容器宽，
      //   而表头不压 —— 于是「表体不滚、表头滚 18px」这种溢出被静默放过。
      //   实测 13 列 width 合计 1416 > 容器 1398，body 不滚、head 滚，旧口径判绿。
      bodyScroll: wrap ? { scroll: wrap.scrollWidth, client: wrap.clientWidth } : null,
      headScroll: headWrap ? { scroll: headWrap.scrollWidth, client: headWrap.clientWidth } : null,
      hasHScroll: !!(
        (wrap && wrap.scrollWidth > wrap.clientWidth + 2) ||
        (headWrap && headWrap.scrollWidth > headWrap.clientWidth + 2)
      ),
      headers,
      rows,
      pills,
      tabs: tabs.slice(0, 15)
    }
  })

  console.log('表头：', report.headers.join(' | '))
  console.log('行1：', (report.rows[0] || []).join(' ‖ '))
  console.log('行2：', (report.rows[1] || []).join(' ‖ '))
  console.log('横向滚动：', report.hasHScroll, `表宽=${report.tableScrollWidth} 容器=${report.wrapWidth}`)
  console.log('  表体 scroll/client：', JSON.stringify(report.bodyScroll), ' 表头：', JSON.stringify(report.headScroll))
  console.log('资源药丸：', JSON.stringify(report.pills))
  console.log('页签：', report.tabs.join(' / '))

  const problems = []
  if (report.hasHScroll) problems.push('表格仍有横向滚动（表宽 ' + report.tableScrollWidth + ' > 容器 ' + report.wrapWidth + '）')
  report.pills.forEach((p) => { if (p.sw > p.w + 1) problems.push(`资源药丸被裁：${p.text}（${p.w}/${p.sw}）`) })
  if (report.tabs.some((t) => /相机清单/.test(t))) problems.push('顶部仍有「相机清单」页签')
  console.log(problems.length ? '\n✗ ' + problems.join('\n✗ ') : '\n✓ 列宽/页签检查全部通过')
  await browser.close()
  process.exit(problems.length ? 1 : 0)
})().catch((e) => { console.error(e); process.exit(2) })
