<template>
  <div v-loading="loading">
    <!-- 1. 口径基线 -->
    <div class="rc-card">
      <div class="rc-card-head">
        <div class="rc-card-title">
          口径基线
          <span class="sub">口径版本 v{{ cfg.caliberVersion ?? 2 }} · 所有页面共用这一份定义</span>
        </div>
        <span class="rc-tag ok"><i class="dot"></i>计数口径</span>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
              <th style="width: 108px">指标</th>
              <th style="width: 240px">算法</th>
              <th>说明</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in caliberRows" :key="row.k">
              <td><b>{{ row.k }}</b></td>
              <td><code class="inline">{{ row.f }}</code></td>
              <td class="muted" style="white-space: normal">{{ row.d }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="rc-note-foot">
        <b>为什么以前对不上</b>：旧口径的分母用了「缺陷图片数」，分子是「缺陷框数」——
        分子分母几乎是同一批数据，算出来的缺陷率常年在 1000‰。实库抽查
        <code>fact_daily_line_report.defect_rate_kilo</code> <b>全表恒为 1000.00</b>，
        这个指标从上线起就没有信息量。
      </div>
    </div>

    <!-- 2. 差异阈值：按产线配置 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          NG / 缺陷框数差异阈值
          <span class="sub">本次决策：按产线配置，不用全厂统一值</span>
        </div>
        <div class="head-right">
          <span v-if="!isAdmin" class="rc-tag plain">仅管理员可改</span>
          <span v-else class="rc-tag info">改完立即生效（下一个请求）</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
              <th>产线</th>
              <th class="ctr">REAL 相机</th>
              <th class="ctr" style="width: 130px">差异阈值(%)</th>
              <th class="ctr" style="width: 120px">最小样本</th>
              <th class="ctr" style="width: 96px">进报表</th>
              <th>备注</th>
              <th class="ctr" style="width: 76px"></th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="c in cfg.configs || []" :key="c.line_id">
              <td><b>{{ c.line_code || ('线#' + c.line_id) }}</b></td>
              <td class="ctr">{{ realCameras(c.line_id) }}</td>
              <td class="ctr">
                <el-input-number
                  v-model="c.ng_box_diff_pct"
                  :min="0"
                  :max="100"
                  :step="1"
                  :precision="2"
                  size="small"
                  controls-position="right"
                  style="width: 104px"
                  :disabled="!isAdmin"
                />
              </td>
              <td class="ctr">
                <el-input-number
                  v-model="c.min_sample"
                  :min="0"
                  :max="100000"
                  :step="50"
                  size="small"
                  controls-position="right"
                  style="width: 96px"
                  :disabled="!isAdmin"
                />
              </td>
              <td class="ctr">
                <el-switch v-model="c.is_enabled" :active-value="1" :inactive-value="0" :disabled="!isAdmin" />
              </td>
              <td class="muted" style="white-space: normal">{{ c.remark }}</td>
              <td class="ctr">
                <el-button v-if="isAdmin" size="small" text type="primary" @click="save(c)">保存</el-button>
              </td>
            </tr>
            <tr v-if="!(cfg.configs || []).length">
              <td colspan="7" class="rc-empty">无产线配置（请确认 dim_report_line_config 已初始化）</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="rc-note-foot">
        <b>阈值怎么定</b>：ZK65 九工位串联，NG 与框数日常波动 5% 内一致；
        ZK06 / ZK22 两工位、单机位判定更粗，实测差异可到 8~12%。默认 10% 能覆盖后者、
        又不会被前者持续触发 —— 这是折中值不是标准值，现场按线调。
        <br />
        <b>「进报表」关掉的线</b>不会出现在概览/日报/分析里，但历史数据仍保留（只是不展示）。
        纯测试线（全线相机为 TEST）自动关闭。
      </div>
    </div>

    <!-- 3. 锁版机制 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          日报锁版机制
          <span class="sub">自动保存 · 点开即看当日真实数据</span>
        </div>
      </div>
      <div class="rc-card-body">
        <div class="flow">
          <div v-for="(s, i) in flow" :key="i" class="flow-step">
            <div class="fs-idx">{{ i + 1 }}</div>
            <div class="fs-main">
              <div class="fs-title">{{ s.t }}</div>
              <div class="fs-desc">{{ s.d }}</div>
            </div>
          </div>
        </div>
      </div>
      <div class="rc-note-foot">
        <b>为什么自动而不是人工点锁</b>：现场没有专职报表管理员。要求人每天点一次「锁定」，
        结果一定是某天忘记点、那天永远停在草稿态，而草稿态下次重算会被覆盖 ——
        历史就这样无声地变了。自动锁的唯一代价是「当天想看变动要等到次日」，
        而当天数据本来就没走完。
        <br />
        <b>不可变是双保险</b>：应用层只删草稿行（<code>locked_at IS NULL</code>），
        数据层再加 <code>BEFORE UPDATE</code> 触发器兜底。单道被绕过也写不坏历史。
      </div>
    </div>

    <!-- 4. 入库表结构 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          入库表结构
          <span class="sub">4 张表 · 脚本 sql/deploy/20_report_center.sql</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
              <th style="width: 220px">表</th>
              <th style="width: 190px">唯一键</th>
              <th>存什么 / 为什么这么设计</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in tables" :key="t.n">
              <td><code class="inline">{{ t.n }}</code></td>
              <td><code class="inline">{{ t.uk }}</code></td>
              <td class="muted" style="white-space: normal">{{ t.d }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="rc-note-foot">
        <b>数量类进主表、展示型不落库</b>：报表最常做的是 SUM / 环比 / 排序，
        放进 JSON 就再也 SUM 不了（旧表 <code>top_defect_types</code> 只能当字符串展示就是这么来的）。
        缺陷类型构成走实时聚合（3 ms），不占快照。
      </div>
    </div>

    <!-- 5. 现有表的 3 个坑 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          现有表结构的 3 个问题
          <span class="sub">实库验证 · 不影响本模块，但下游查询会踩</span>
        </div>
        <span class="rc-tag err"><i class="dot"></i>需在数据层修</span>
      </div>
      <div class="rc-card-body flush rc-scroll-x">
        <table class="rc-table">
          <thead>
            <tr>
              <th style="width: 210px">表 / 字段</th>
              <th style="width: 260px">问题（实测）</th>
              <th style="width: 220px">影响</th>
              <th>修法</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="p in problems" :key="p.t">
              <td><code class="inline">{{ p.t }}</code></td>
              <td class="muted" style="white-space: normal">{{ p.p }}</td>
              <td class="muted" style="white-space: normal">{{ p.i }}</td>
              <td class="muted" style="white-space: normal">{{ p.f }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="rc-note-foot">
        <b>为什么这三条比「加缓存」重要</b>：库总量不到 1 GB、最大表 45 MB、全部查询 &lt; 30 ms
        —— 性能没有瓶颈。真正的风险是<b>口径在多张表里各算一次、算错了也不报错</b>。
        这三条就是「算错了也不报错」的典型。
      </div>
    </div>

    <!-- 6. 锁版审计 -->
    <div class="rc-card" style="margin-top: 10px">
      <div class="rc-card-head">
        <div class="rc-card-title">
          锁版 / 配置审计
          <span class="sub">最近 {{ (cfg.lockLogs || []).length }} 条</span>
        </div>
      </div>
      <div class="rc-card-body flush rc-scroll-x" style="max-height: 260px; overflow-y: auto">
        <table class="rc-table">
          <thead>
            <tr>
              <th>时间</th>
              <th>类型</th>
              <th>期间</th>
              <th>动作</th>
              <th>操作人</th>
              <th class="num">行数</th>
              <th>备注</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="l in cfg.lockLogs || []" :key="l.log_id">
              <td class="muted">{{ String(l.create_time || '').slice(0, 16) }}</td>
              <td>{{ l.report_type }}</td>
              <td>{{ l.period_key }}</td>
              <td>
                <span :class="l.action === 'LOCK' ? 'rc-tag ok' : l.action === 'RESNAPSHOT' ? 'rc-tag info' : 'rc-tag plain'">
                  {{ l.action }}
                </span>
              </td>
              <td class="muted">{{ l.operator }}</td>
              <td class="num">{{ l.affected_rows }}</td>
              <td class="muted">{{ l.remark }}</td>
            </tr>
            <tr v-if="!(cfg.lockLogs || []).length">
              <td colspan="7" class="rc-empty">暂无记录（首次自动锁版在次日 00:10）</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup>
/**
 * 口径与入库 Tab
 *
 * 这个 Tab 存在的理由：报表被质疑时，第一个问题永远是「这个数怎么算的」。
 * 把它做成可点开的一页，比写在需求文档里管用 —— 文档没人看，页面天天看。
 * 同时把「差异阈值按产线配置」做成可编辑表单，这是本次决策的直接落地点。
 */
import { computed, inject, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getReportConfig, updateReportConfig } from '@/api/report-center'

const options = inject('reportOptions')
const loading = ref(false)
const cfg = reactive({ configs: [], lockLogs: [], caliberVersion: 2 })

const isAdmin = computed(() => {
  try {
    const u = JSON.parse(localStorage.getItem('camera_user') || '{}')
    return u.role === 1 || u.role === 'ADMIN'
  } catch {
    return false
  }
})

const caliberRows = [
  { k: '检测量', f: 'Σ detect_count', d: 'REAL 相机、排除计数器伪影行。单位「张」= 工位×过件 的检测次数，不是产线过件数（ZK65 九个工位各测一遍同一片，Σ 必然是过件数的 9 倍）' },
  { k: 'NG 张数', f: 'Σ ng_count', d: '被判 NG 的图片张数' },
  { k: 'NG率', f: 'Σng ÷ Σdetect × 1000', d: '千分号。加权计算，绝不对各行 NG率取算术平均 —— 平均会让一条 10 万张的线和一条 100 张的线等权' },
  { k: '缺陷框数', f: 'Σ defect_count', d: '一张图可含多个缺陷框' },
  { k: '缺陷密度', f: 'Σdefect ÷ Σimage', d: '框/张。反映「一张缺陷图里平均有几个问题」' },
  { k: '差异', f: '|NG − 框数| ÷ 两者均值', d: '对称定义：10 与 12 的差异等于 12 与 10 的差异。若以其中一个为分母，换个方向就一个告警一个不告警' },
  { k: '无数据', f: 'detect = 0 → null', d: '比率返回 null 而不是 0。返回 0‰ 会被读成「质量极好」，比缺数更危险' }
]

const flow = [
  { t: '当日 · 实时算', d: '每次打开日报都重算并落草稿，页面标「实时」。当天数据还在涨，锁住等于把半截数据当结论。' },
  { t: '次日 00:10 · 自动锁', d: '定时任务把已完成的一天物化成快照并 locked_at=当天，页面标「已锁」。此后只读快照，不再重算。' },
  { t: '历史日 · 点开即保存', d: '若某天没有快照，打开时立即按当前口径落库（自动保存），下次直接读 —— 不需要人工操作。' },
  { t: '异常补救', d: '任务失败导致某天未锁时，管理员可在日报页手动补锁；也可等启动补算（回溯 7 天）。' }
]

const tables = [
  {
    n: 'fact_report_daily_snapshot',
    uk: '(report_date, scope, line_id, workstation_id)',
    d: '日报快照，scope 三档（FACTORY / LINE / STATION）同表存。数量类字段可 SUM；比率在写入时算好，避免下游各算一次。camera_online 的定义是「当日有数据的 REAL 相机数」，不是心跳在线数'
  },
  {
    n: 'fact_report_monthly_snapshot',
    uk: '(report_month, scope, line_id)',
    d: '月报快照。covered / expected / active 三个天数字段是核心：三者不等就必须在页面标出覆盖率，禁止把 7 天数据当月合计报出去'
  },
  {
    n: 'dim_report_line_config',
    uk: '(line_id)',
    d: '按产线的差异阈值 + 最小样本 + 是否进报表。line_code / line_name 是冗余快照，以 dim_production_line 为准，本表不负责改名'
  },
  {
    n: 'sys_report_lock_log',
    uk: '(log_id)',
    d: '锁版 / 重算 / 配置变更审计。operator=AUTO 表示定时任务，其余是登录名。写失败只记日志，不影响报表主流程'
  }
]

const problems = [
  {
    t: 'agg_stats_quality_day\nuk_qd(date_bucket, camera_id, shift_id)',
    p: '唯一键不含 workstation_id，但表里存了这一列。相机改绑工位后，重算会用新工位覆盖旧值。',
    i: '按 workstation_id 回溯历史会失真 —— 同一台相机前半年的数据被判给了新工位。',
    f: '短期：以 dim_camera 当前绑定为准，并标注「工位归属以查询时点为准」。长期：新建 agg_quality_station_day，uk 含 workstation_id。'
  },
  {
    t: 'fact_daily_line_report\nline_id = 0',
    p: '厂级汇总行（line_id=0）与产线行存在同一张表，两类行都可被聚合。',
    i: 'SUM(detect_count) 直接翻倍。已有视图 v_daily_line_report_factory，但常被绕过。',
    f: '报表侧一律走 scope 或 line_id>0；DAO 层加断言禁止无过滤全表 SUM。'
  },
  {
    t: 'dim_workstation.camera_id\n↔ dim_camera.workstation_id',
    p: '双向字段只满了一边：dim_camera.workstation_id 有值，dim_workstation.camera_id 全部为 NULL。',
    i: '按「工位 → 相机」反查拿不到任何相机，工位级报表只能靠 agg 表那一列。',
    f: '统一以 dim_camera.workstation_id 为唯一真源；dim_workstation.camera_id 废弃（一工位多相机时本就该废弃）。'
  }
]

function realCameras(lineId) {
  const l = (options.lines || []).find((x) => Number(x.line_id) === Number(lineId))
  return l ? l.real_cameras : '—'
}

async function load() {
  loading.value = true
  try {
    const { data: res } = await getReportConfig()
    Object.assign(cfg, res.data || {})
  } catch (e) {
    ElMessage.error('配置加载失败：' + (e?.message || '未知错误'))
  } finally {
    loading.value = false
  }
}

async function save(c) {
  try {
    await updateReportConfig(c.line_id, {
      diffPct: c.ng_box_diff_pct,
      minSample: c.min_sample,
      enabled: c.is_enabled,
      remark: c.remark
    })
    ElMessage.success(`${c.line_code} 阈值已保存`)
    load()
  } catch (e) {
    ElMessage.error('保存失败：' + (e?.message || '未知错误'))
  }
}

onMounted(load)
</script>

<style scoped>
code.inline {
  background: var(--color-bg-subtle);
  padding: 1px 5px;
  border-radius: 3px;
  font-size: 11px;
  font-family: "SF Mono", Consolas, monospace;
  color: var(--color-text);
}

.flow {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.flow-step {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}
.fs-idx {
  flex: 0 0 20px;
  height: 20px;
  border-radius: 50%;
  background: var(--color-primary-bg);
  color: var(--color-primary);
  font-size: 11px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-top: 1px;
}
.fs-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--color-text);
}
.fs-desc {
  font-size: 11.5px;
  color: var(--color-text-secondary);
  line-height: 1.65;
  margin-top: 1px;
}
.head-right {
  display: flex;
  align-items: center;
  gap: 8px;
}
</style>
