<template>
  <div class="page-container exception-center">
    <!-- ========== 页面头：与服务器监控 / 相机状态页保持同一视觉语言 ========== -->
    <div class="page-head">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>统一汇聚服务器、相机、图片上报、业务数据与合规异常，支持从态势概览下钻到事件取证与处置闭环。</p>
      </div>
      <div class="head-actions">
        <el-switch
          v-model="autoRefresh"
          inline-prompt
          active-text="自动"
          inactive-text="自动"
          title="开启后每 60 秒自动刷新，页面不可见时暂停"
          @change="onAutoRefreshChange"
        />
        <span v-if="lastUpdated" class="last-updated">更新于 {{ lastUpdated }}</span>
        <el-button type="primary" :loading="loading" @click="loadAll()">刷新</el-button>
      </div>
    </div>

    <!-- ========== 态势层：五域异常全局概览 ========== -->
    <div class="kpi-grid">
      <el-card shadow="never" class="kpi">
        <span>未解决异常</span>
        <strong>{{ numOrDash(totals.open) }}</strong>
        <small>服务器 / 相机 / 图片 / 业务 / 合规合计</small>
      </el-card>
      <el-card shadow="never" class="kpi danger">
        <span>高危未解决</span>
        <strong>{{ numOrDash(totals.highOpen) }}</strong>
        <small>致命与高危事件，优先处置</small>
      </el-card>
      <el-card shadow="never" class="kpi warning">
        <span>今日新增</span>
        <strong>{{ numOrDash(summary.todayNewTotal) }}</strong>
        <small>自 00:00 起首次发生的事件</small>
      </el-card>
      <el-card shadow="never" class="kpi" :class="rateKpiClass">
        <span>图片上传失败率</span>
        <strong>{{ rateKpiText }}</strong>
        <small>最近 {{ rateWindow.windowMinutes || 60 }} 分钟 · 失败 / 尝试</small>
      </el-card>
    </div>
    <p class="kpi-note">
      失败率 = 最近 60 分钟失败数 ÷ 尝试数；无样本显示「未接入」，不代表采集正常。
    </p>

    <!-- ========== 分域层：五 tab + 类型分布下钻 ========== -->
    <el-card shadow="never" class="tab-card">
      <el-tabs v-model="activeCategory" class="category-tabs" @tab-change="handleTabChange">
        <el-tab-pane v-for="tab in tabs" :key="tab.name" :name="tab.name">
          <template #label>
            <span class="tab-label">
              {{ tab.label }}
              <em v-if="summary[tab.name]" class="tab-count" :class="{ 'has-high': Number(summary[tab.name].highOpen) > 0 }">
                {{ Number(summary[tab.name].open || 0) }}
              </em>
            </span>
          </template>
        </el-tab-pane>
      </el-tabs>

      <div class="type-strip">
        <span class="type-strip-label">近 7 天类型分布</span>
        <div class="type-chips">
          <button
            v-for="t in visibleTypes"
            :key="t.eventType"
            type="button"
            class="type-chip"
            :class="{ active: filters.eventType === t.eventType }"
            :title="`点击筛选：${t.eventType}`"
            @click="toggleType(t.eventType)"
          >
            {{ eventTypeLabel(t.eventType) }} <em>{{ t.cnt }}</em>
          </button>
          <span v-if="!eventTypeOptions.length" class="type-empty">暂无类型数据</span>
        </div>
        <el-button
          v-if="eventTypeOptions.length > 6"
          link
          type="primary"
          size="small"
          class="type-more"
          @click="showAllTypes = !showAllTypes"
        >
          {{ showAllTypes ? '收起' : `更多 ${eventTypeOptions.length - 6}` }}
        </el-button>
      </div>
    </el-card>

    <!-- ========== 图片上报专题：健康度指标 + 趋势 + 失败相机下钻 ========== -->
    <el-card v-if="activeCategory === 'IMAGE'" shadow="never" class="rate-card">
      <template #header>
        <div class="card-title">
          <div class="card-title-main">
            <span>图片上报健康度</span>
            <small>上传链路的实时成功率与失败集中点</small>
          </div>
          <el-radio-group v-model="trendHours" size="small" @change="loadTrend">
            <el-radio-button :value="6">6 小时</el-radio-button>
            <el-radio-button :value="24">24 小时</el-radio-button>
            <el-radio-button :value="168">7 天</el-radio-button>
          </el-radio-group>
        </div>
      </template>

      <div class="rate-layout">
        <div class="rate-metrics">
          <div class="metric">
            <span>尝试上传</span>
            <strong>{{ numOrDash(rateWindow.total) }}</strong>
          </div>
          <div class="metric">
            <span>失败</span>
            <strong class="is-error">{{ numOrDash(rateWindow.failed) }}</strong>
          </div>
          <div class="metric">
            <span>失败率</span>
            <strong :class="rateClass(rateWindow.failureRate)">{{ rateKpiText }}</strong>
          </div>
          <div class="metric">
            <span>失败最多相机</span>
            <strong class="is-text">{{ topCameraText }}</strong>
          </div>
        </div>

        <div class="rate-chart">
          <EChart v-if="trendSeries.length" :option="trendOption" height="220px" />
          <BaseEmptyState
            v-else
            title="暂无上传流水"
            text="有图片上传后，这里将展示失败率与失败数趋势。"
          />
        </div>
      </div>

      <div v-if="topCameras.length" class="camera-strip">
        <span class="camera-strip-label">失败集中相机（点击下钻）</span>
        <button
          v-for="c in topCameras"
          :key="c.cameraId"
          type="button"
          class="camera-chip"
          :title="`筛选相机 ${c.cameraId}`"
          @click="drillCamera(c.cameraId)"
        >
          {{ c.cameraId }} <em>失败 {{ c.failed }} 次</em>
        </button>
      </div>
    </el-card>

    <!-- ========== 处置层：筛选 + 事件列表 ========== -->
    <el-card shadow="never" class="table-card">
      <template #header>
        <div class="card-title">
          <div class="card-title-main">
            <span>异常事件</span>
            <small>共 {{ total }} 条 · 最近发生时间倒序 · 同一异常按对象去重累计次数</small>
          </div>
        </div>
      </template>

      <div class="table-toolbar">
        <el-radio-group v-model="quickStatus" size="small" @change="applyQuickStatus">
          <el-radio-button value="open">仅未解决</el-radio-button>
          <el-radio-button value="all">全部状态</el-radio-button>
        </el-radio-group>
        <el-input
          v-model="filters.keyword"
          clearable
          class="toolbar-search"
          placeholder="搜索标题 / 正文 / 对象"
          @keyup.enter="handleSearch"
        />
        <el-input
          v-model="filters.cameraCode"
          clearable
          class="toolbar-code"
          placeholder="相机编码"
          @keyup.enter="handleSearch"
        />
        <el-select v-model="filters.severity" clearable class="toolbar-select" placeholder="全部级别">
          <el-option label="致命" value="CRITICAL" />
          <el-option label="高危" value="HIGH" />
          <el-option label="警告" value="WARNING" />
          <el-option label="提示" value="INFO" />
        </el-select>
        <el-select
          v-model="filters.resolved"
          clearable
          class="toolbar-select"
          placeholder="全部状态"
          @change="syncQuickStatus"
        >
          <el-option label="未解决" :value="false" />
          <el-option label="已解决" :value="true" />
        </el-select>
        <el-date-picker
          v-model="dateRange"
          type="datetimerange"
          value-format="YYYY-MM-DD HH:mm:ss"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          class="toolbar-date"
        />
        <el-button type="primary" @click="handleSearch">查询</el-button>
        <el-button @click="handleReset">重置</el-button>
      </div>

      <div v-if="selectedRows.length" class="batch-bar">
        <span>已选 {{ selectedRows.length }} 条未解决事件</span>
        <el-button link type="primary" @click="clearSelection">清空</el-button>
        <el-button v-if="isAdmin" type="primary" size="small" @click="handleBatchResolve">
          批量标记已解决
        </el-button>
        <span v-else class="batch-tip">批量处理需管理员权限</span>
      </div>

      <BaseEmptyState
        v-if="!loading && !tableData.length"
        title="暂无异常事件"
        :text="emptyText"
      />
      <el-table
        v-else
        :data="tableData"
        v-loading="loading"
        stripe
        border
        style="width: 100%"
        @selection-change="handleSelectionChange"
      >
        <el-table-column v-if="isAdmin" type="selection" width="44" />
        <el-table-column label="级别" width="86" align="center">
          <template #default="{ row }">
            <el-tag :type="severityTagType(row.severity)" size="small" effect="dark">
              {{ severityText(row.severity) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="异常事件" min-width="260" show-overflow-tooltip>
          <template #default="{ row }">
            <div class="event-title">{{ row.title || eventTypeLabel(row.eventType) }}</div>
            <div class="event-type" :title="row.eventType">{{ eventTypeLabel(row.eventType) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="对象" width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ objectText(row) }}</template>
        </el-table-column>
        <el-table-column label="次数" width="80" align="right">
          <template #default="{ row }">
            <span :class="{ 'count-many': Number(row.occurrenceCount) > 1 }">{{ row.occurrenceCount }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="122" align="center">
          <template #default="{ row }">
            <div class="status-cell">
              <el-tag :type="statusTagType(row)" size="small">
                {{ statusText(row) }}
              </el-tag>
              <!-- 静默期照常入库，标记出来避免被误读成「监控没发现」 -->
              <el-tag v-if="row.silenced && !row.isResolved" type="info" size="small" effect="plain">
                静默中
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="最近 / 首次" width="164">
          <template #default="{ row }">
            <div class="time-main">{{ formatTime(row.lastSeenAt) }}</div>
            <div class="time-sub">首次 {{ formatTime(row.firstSeenAt) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="180" align="center" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="handleDetail(row)">详情</el-button>
            <el-button
              v-if="isAdmin && !row.isResolved && eventStatus(row) === 'OPEN'"
              link
              type="warning"
              size="small"
              @click="handleAcknowledge(row)"
            >
              认领
            </el-button>
            <el-button
              v-if="isAdmin && !row.isResolved"
              link
              type="primary"
              size="small"
              @click="handleResolve(row)"
            >
              解决
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span>暂无匹配事件</span>
        </template>
      </el-table>

      <div class="table-pager">
        <span class="pager-tip">
          每页 {{ pageSize }} 条
          <el-tag v-if="truncated" type="warning" size="small">已达 500 条上限，结果被截断</el-tag>
        </span>
        <el-pagination
          v-model:current-page="currentPage"
          v-model:page-size="pageSize"
          :page-sizes="[20, 50, 100, 200]"
          :total="total"
          layout="total, sizes, prev, pager, next, jumper"
          @size-change="handleSizeChange"
          @current-change="handlePageChange"
          background
        />
      </div>
    </el-card>

    <!-- ========== 规则层：阈值 / 启停 / 静默窗口（2026-12-08 规则入表） ========== -->
    <el-card shadow="never" class="rules-card">
      <template #header>
        <div class="card-title">
          <div class="card-title-main">
            <span>告警规则</span>
            <span class="card-title-sub">阈值与静默窗口存在规则表，改数据不改代码；静默期事件照常入库</span>
          </div>
          <div class="rules-summary">
            <el-tag size="small">共 {{ ruleStatus.total || 0 }} 条</el-tag>
            <el-tag size="small" type="success">启用 {{ ruleStatus.enabled || 0 }}</el-tag>
            <el-tag v-if="ruleStatus.silencedNow > 0" size="small" type="info">
              静默中 {{ ruleStatus.silencedNow }}
            </el-tag>
            <el-button link type="primary" size="small" @click="loadRules">刷新</el-button>
          </div>
        </div>
      </template>
      <el-table :data="rules" size="small" stripe border v-loading="rulesLoading" style="width: 100%">
        <el-table-column label="规则" min-width="210" show-overflow-tooltip>
          <template #default="{ row }">
            <strong>{{ ruleLabel(row.ruleKey) }}</strong>
            <div class="rule-key">{{ row.ruleKey }}</div>
          </template>
        </el-table-column>
        <el-table-column label="归属域" width="108">
          <template #default="{ row }">{{ categoryText(row.category) }}</template>
        </el-table-column>
        <el-table-column label="级别" width="88" align="center">
          <template #default="{ row }">
            <el-tag :type="severityTagType(row.severity)" size="small" effect="plain">
              {{ severityText(row.severity) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="窗口" width="82" align="right">
          <template #default="{ row }">{{ row.windowMinutes || '-' }} 分</template>
        </el-table-column>
        <el-table-column label="静默窗口" width="122" align="center">
          <template #default="{ row }">
            <span v-if="row.silenceEnabled">{{ row.silenceStart }} – {{ row.silenceEnd }}</span>
            <span v-else class="muted-text">未设置</span>
            <el-tag v-if="row.silencedNow" type="info" size="small" effect="plain">生效中</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="80" align="center">
          <template #default="{ row }">
            <el-switch
              v-model="row.enabled"
              :disabled="!isAdmin"
              size="small"
              @change="(val) => handleRuleToggle(row, val)"
            />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="76" align="center">
          <template #default="{ row }">
            <el-button link type="primary" size="small" :disabled="!isAdmin" @click="handleRuleEdit(row)">
              编辑
            </el-button>
          </template>
        </el-table-column>
        <template #empty><span>暂无规则（请先执行 09_alert_rules.sql）</span></template>
      </el-table>
    </el-card>

    <!-- ========== 详情抽屉：取证与处置 ========== -->
    <el-drawer v-model="detailVisible" title="异常详情" size="560px" destroy-on-close>
      <div v-if="detailData" class="detail-body">
        <div class="detail-summary" :class="`severity-${String(detailData.severity).toLowerCase()}`">
          <el-tag :type="severityTagType(detailData.severity)" size="small" effect="dark">
            {{ severityText(detailData.severity) }}
          </el-tag>
          <strong>{{ detailData.title || eventTypeLabel(detailData.eventType) }}</strong>
          <el-tag :type="statusTagType(detailData)" size="small">
            {{ statusText(detailData) }}
          </el-tag>
        </div>

        <el-descriptions :column="1" border size="small" class="detail-desc">
          <el-descriptions-item label="事件类型">{{ detailData.eventType }}</el-descriptions-item>
          <el-descriptions-item label="对象">{{ objectText(detailData) }}</el-descriptions-item>
          <el-descriptions-item label="累计次数">{{ detailData.occurrenceCount }}</el-descriptions-item>
          <el-descriptions-item label="首次发生">{{ formatTime(detailData.firstSeenAt) }}</el-descriptions-item>
          <el-descriptions-item label="最近发生">{{ formatTime(detailData.lastSeenAt) }}</el-descriptions-item>
          <el-descriptions-item v-if="detailData.acknowledgedBy" label="认领人">
            {{ detailData.acknowledgedBy }}<span v-if="detailData.acknowledgedAt" class="time-sub">（{{ formatTime(detailData.acknowledgedAt) }}）</span>
          </el-descriptions-item>
          <el-descriptions-item v-if="detailData.isResolved" label="处理人">
            {{ detailData.resolvedBy || '-' }}
          </el-descriptions-item>
          <el-descriptions-item v-if="detailData.isResolved" label="处理说明">
            {{ detailData.resolveComment || '-' }}
          </el-descriptions-item>
        </el-descriptions>

        <div class="detail-section">
          <h4>事件正文</h4>
          <div class="detail-text">{{ detailData.message }}</div>
        </div>

        <div v-if="detailData.suggestedAction" class="detail-section">
          <h4>建议处理措施</h4>
          <div class="detail-advice">{{ detailData.suggestedAction }}</div>
        </div>

        <div v-if="detailData.refPath" class="detail-section">
          <h4>关联样本</h4>
          <div class="sample-box">
            <div class="sample-path">{{ detailData.refPath }}</div>
            <el-image
              v-if="canPreviewSample"
              :src="samplePreviewUrl"
              fit="contain"
              class="sample-preview"
              :preview-src-list="[samplePreviewUrl]"
            />
            <div v-else class="sample-hint">
              该格式浏览器无法直接渲染（见下方魔数探测结论），请下载后用专用工具复核。
            </div>
            <el-button size="small" type="primary" plain @click="handleDownloadSample">
              下载原始样本
            </el-button>
          </div>
        </div>

        <div v-if="detailPairs.length" class="detail-section">
          <h4>结构化上下文</h4>
          <el-descriptions :column="1" border size="small">
            <el-descriptions-item v-for="p in detailPairs" :key="p.key" :label="p.key">
              <span :class="{ 'mono-value': p.isHex }">{{ p.value }}</span>
            </el-descriptions-item>
          </el-descriptions>
        </div>
      </div>

      <template #footer>
        <div class="drawer-footer">
          <span v-if="!isAdmin" class="batch-tip">标记已解决需管理员权限</span>
          <template v-else>
            <el-button @click="detailVisible = false">关闭</el-button>
            <el-button
              v-if="detailData && !detailData.isResolved && eventStatus(detailData) === 'OPEN'"
              type="warning"
              @click="handleAcknowledge(detailData)"
            >
              认领
            </el-button>
            <el-button
              v-if="detailData && !detailData.isResolved"
              type="primary"
              @click="handleResolve(detailData)"
            >
              标记已解决
            </el-button>
          </template>
        </div>
      </template>
    </el-drawer>

    <!-- ========== 解决对话框 ========== -->
    <el-dialog
      v-model="resolveVisible"
      :title="`标记已解决 · ${resolveRow ? objectText(resolveRow) : ''}`"
      width="480px"
      destroy-on-close
    >
      <div v-if="resolveRow" class="resolve-context">
        <strong>{{ resolveRow.title || eventTypeLabel(resolveRow.eventType) }}</strong>
        <span>{{ resolveRow.message || resolveRow.eventType }}</span>
      </div>
      <el-form label-position="top">
        <el-form-item label="处理说明">
          <el-input
            v-model="resolveComment"
            type="textarea"
            :rows="3"
            placeholder="记录处理措施，便于后续追溯（可留空）"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resolveVisible = false">取消</el-button>
        <el-button type="primary" :loading="resolveLoading" @click="submitResolve">确认</el-button>
      </template>
    </el-dialog>

    <!-- ========== 规则编辑对话框（ADMIN） ========== -->
    <el-dialog v-model="ruleEditVisible" title="编辑告警规则" width="520px" destroy-on-close>
      <div v-if="editingRule" class="rule-edit-context">
        <strong>{{ ruleLabel(editingRule.ruleKey) }}</strong>
        <span>{{ editingRule.description || editingRule.ruleKey }}</span>
      </div>
      <el-form label-position="top">
        <el-form-item label="阈值 JSON（必须为合法 JSON 对象）">
          <el-input
            v-model="ruleDraft.thresholdJson"
            type="textarea"
            :rows="4"
            spellcheck="false"
            placeholder='{"timeoutMinutes":5}'
          />
        </el-form-item>
        <el-form-item label="静默窗口">
          <div class="rule-silence-row">
            <el-switch v-model="ruleDraft.silenceEnabled" inline-prompt active-text="开" inactive-text="关" />
            <el-input v-model="ruleDraft.silenceStart" placeholder="开始 HH:mm" :disabled="!ruleDraft.silenceEnabled" />
            <span class="rule-silence-sep">–</span>
            <el-input v-model="ruleDraft.silenceEnd" placeholder="结束 HH:mm" :disabled="!ruleDraft.silenceEnabled" />
          </div>
          <p class="rule-hint">静默期事件照常入库并标记「静默中」；结束时间早于开始时间表示跨午夜。</p>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ruleEditVisible = false">取消</el-button>
        <el-button type="primary" :loading="ruleSaving" @click="submitRuleEdit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount, watch } from 'vue'
import { useUserStore } from '@/stores/user'
import EChart from '@/components/common/EChart.vue'
import { usePageTitle } from '@/composables/usePageTitle'
// 页面标题 = 顶部页签名称（2026-12-12 统一，避免页签与页面各叫一套）
const { title: pageTitle } = usePageTitle('异常告警')
import BaseEmptyState from '@/components/common/BaseEmptyState.vue'
import {
  getExceptionList,
  getExceptionSummary,
  getExceptionTypeDistribution,
  getExceptionDetail,
  acknowledgeException,
  resolveException,
  resolveExceptionBatch,
  getUploadRateWindow,
  getUploadRateTrend,
  downloadQuarantineSample
} from '@/api/exception'
import {
  getAlertRules,
  getAlertRuleStatus,
  updateAlertRule,
  toggleAlertRule
} from '@/api/alertRule'
import { NEUTRAL, STATUS } from '@/styles/chart-palette'
import { ElMessage, ElMessageBox } from '@/utils/message.js'

const userStore = useUserStore()
const isAdmin = computed(() => userStore.isAdmin)

// 五域分类：SERVER/CAMERA/IMAGE 已接入；BUSINESS/SECURITY 为规划域，
// 暂未接入时 type-strip 会显示「暂无类型数据」，列表走统一空态（不显示假数据）。
const tabs = [
  { name: 'SERVER', label: '服务器异常' },
  { name: 'CAMERA', label: '相机异常' },
  { name: 'IMAGE', label: '图片上报异常' },
  { name: 'BUSINESS', label: '业务与数据异常' },
  { name: 'SECURITY', label: '安全与合规异常' }
]

// ECharts 用 canvas 渲染，不认 CSS 变量；下列值对应 tokens.css 的同名令牌
const CHART_COLORS = {
  error: STATUS.errorDeep,
  warning: STATUS.warning,
  axis: NEUTRAL.axis,
  split: NEUTRAL.border
}

const EVENT_TYPE_LABELS = {
  IMAGE_CONTENT_INVALID: '图片内容无效',
  FILE_NAME_MISMATCH: '文件名不匹配',
  UNSUPPORTED_IMAGE_FORMAT: '格式不支持',
  IMAGE_SIZE_INVALID: '图片尺寸异常',
  UPLOAD_FAILED: '上传失败',
  UPLOAD_FAILURE_RATE: '上传失败率超标',
  DISK_USAGE_HIGH: '磁盘占用过高',
  TEMPERATURE_HIGH: '温度过高',
  CPU_HIGH: 'CPU 占用过高',
  BACKUP_FAILED: '备份失败',
  CLEANUP_FAILED: '清理任务失败',
  HEARTBEAT_TIMEOUT: '心跳超时',
  HEARTBEAT_RECOVERED: '心跳恢复',
  DEVICE_NOT_CONFIGURED: '设备未建档',
  TOKEN_INVALID: '设备令牌失效',
  COUNTER_RESET: '计数器重置',
  DISK_CAPACITY_LOW: '存储容量不足',
  ARCHIVE_FAILED: '归档任务失败',
  DAILY_REPORT_FAILED: '日报生成失败',
  SCHEMA_INDEX_MISSING: '索引缺失',
  LICENSE_EXPIRED: '授权到期',
  SERVICE_RESTART: '服务异常重启',
  MYSQL_SLOW_QUERY: '数据库慢查询',
  // 2026-12-10 告警二期 P1 新增（此前漏登记 → 列表里显示英文原始码）
  SLOW_QUERY: '数据库慢查询',
  TASK_STALE: '定时任务失联',
  // BUSINESS：业务与数据质量（规划接入）
  DATA_STALL: '数据断流',
  OUTPUT_DROP: '产量骤降',
  TEST_CAMERA_IN_PROD: '测试相机混入产线',
  TEST_CAMERA_IN_PRODUCTION: '测试相机混入产线',
  QUALITY_RATE_ABNORMAL: '良品率异常',
  // SECURITY：安全与合规（规划接入）
  TOKEN_MISSING: '设备令牌缺失',
  ANONYMOUS_PROBE: '匿名探测',
  UNAUTHORIZED_ACCESS: '越权访问',
  SENSITIVE_CONFIG_CHANGE: '敏感配置变更'
}

const activeCategory = ref('IMAGE')
const summary = ref({})
const tableData = ref([])
const total = ref(0)
const truncated = ref(false)
const loading = ref(false)
const currentPage = ref(1)
const pageSize = ref(20)
const selectedRows = ref([])
const eventTypeOptions = ref([])
const showAllTypes = ref(false)
const quickStatus = ref('open')
const lastUpdated = ref('')
const autoRefresh = ref(false)

const filters = ref({
  severity: null,
  resolved: false,
  eventType: null,
  cameraCode: '',
  keyword: ''
})
const dateRange = ref(null)

// 图片 tab：失败率
const rateWindow = ref({ windowMinutes: 60, total: 0, failed: 0, failureRate: null, dataAvailable: false, cameras: [] })
const trendHours = ref(24)
const trendSeries = ref([])

// 详情
const detailVisible = ref(false)
const detailData = ref(null)

// 解决
const resolveVisible = ref(false)
const resolveRow = ref(null)
const resolveComment = ref('')
const resolveLoading = ref(false)

// 规则治理（2026-12-08 规则入表 + 静默窗口）
const rules = ref([])
const ruleStatus = ref({})
const rulesLoading = ref(false)
const ruleEditVisible = ref(false)
const editingRule = ref(null)
const ruleSaving = ref(false)
const ruleDraft = ref({ thresholdJson: '', silenceEnabled: false, silenceStart: '', silenceEnd: '' })

let refreshTimer = null
let inFlight = false

// ---------- 派生数据 ----------
const totals = computed(() => {
  const s = summary.value || {}
  return tabs.reduce(
    (acc, t) => {
      const one = s[t.name] || {}
      acc.open += Number(one.open || 0)
      acc.highOpen += Number(one.highOpen || 0)
      return acc
    },
    { open: 0, highOpen: 0 }
  )
})

const visibleTypes = computed(() =>
  showAllTypes.value ? eventTypeOptions.value : eventTypeOptions.value.slice(0, 6)
)

const hasFilter = computed(() =>
  Boolean(
    filters.value.severity || filters.value.eventType ||
    filters.value.cameraCode || filters.value.keyword ||
    (dateRange.value && dateRange.value.length === 2)
  )
)

// 尚未接入的两个规划域要给明确说明，不能让「空白」被误读成「监控正常」
const emptyText = computed(() => {
  if (hasFilter.value) {
    return '当前筛选条件下没有事件，可尝试清空类型或相机筛选。'
  }
  if (activeCategory.value === 'BUSINESS' || activeCategory.value === 'SECURITY') {
    return '该域告警尚未接入（规划中）。已接入的服务器 / 相机 / 图片 / 失败率异常不受影响。'
  }
  return '当前分类下没有异常事件，说明该链路暂时正常。'
})

const rateKpiText = computed(() => {
  if (rateWindow.value.dataAvailable === false) return '未接入'
  return formatRate(rateWindow.value.failureRate)
})

const rateKpiClass = computed(() => ({ danger: rateClass(rateWindow.value.failureRate) === 'is-error' }))

// 只展示真正有失败的相机：失败数全为 0 时「失败集中相机」这一栏没有意义
const topCameras = computed(() =>
  (rateWindow.value.cameras || [])
    .filter((c) => Number(c.failed) > 0)
    .sort((a, b) => Number(b.failed) - Number(a.failed))
    .slice(0, 3)
)

const topCameraText = computed(() => {
  const list = topCameras.value
  if (!list.length) return '-'
  const first = list[0]
  return `${first.cameraId} (失败 ${first.failed} 次)`
})

const trendOption = computed(() => ({
  tooltip: {
    trigger: 'axis',
    formatter: (params) => {
      const p = params[0]
      const d = p.data
      return `${p.axisValue}<br/>尝试 ${d.total} 张<br/>失败 ${d.failed} 张<br/>失败率 ${d.rate === null ? '无样本' : d.rate + '%'}`
    }
  },
  legend: { data: ['失败率', '失败数'], top: 0, textStyle: { fontSize: 11, color: CHART_COLORS.axis } },
  grid: { left: 50, right: 50, top: 32, bottom: 30 },
  xAxis: {
    type: 'category',
    data: trendSeries.value.map((s) => s.label || s.time),
    axisLabel: { fontSize: 11, color: CHART_COLORS.axis }
  },
  yAxis: [
    {
      type: 'value',
      name: '失败率(%)',
      min: 0,
      axisLabel: { formatter: '{value}%', fontSize: 11, color: CHART_COLORS.axis },
      splitLine: { lineStyle: { color: CHART_COLORS.split } }
    },
    { type: 'value', name: '失败数', min: 0, splitLine: { show: false } }
  ],
  series: [
    {
      name: '失败率',
      type: 'line',
      smooth: true,
      showSymbol: false,
      yAxisIndex: 0,
      // ★ 无样本保持 null，ECharts 断线表达「未接入」，不能补 0
      data: trendSeries.value.map((s) => ({
        value: s.failureRate === null ? null : s.failureRate,
        total: s.total,
        failed: s.failed,
        rate: s.failureRate
      })),
      connectNulls: false,
      lineStyle: { width: 2, color: CHART_COLORS.error }
    },
    {
      name: '失败数',
      type: 'bar',
      yAxisIndex: 1,
      data: trendSeries.value.map((s) => s.failed),
      itemStyle: { color: CHART_COLORS.warning }
    }
  ]
}))

// detail_json 解析成键值表
const detailPairs = computed(() => {
  const raw = detailData.value && detailData.value.detailJson
  if (!raw) return []
  let obj
  try {
    obj = typeof raw === 'string' ? JSON.parse(raw) : raw
  } catch (e) {
    return [{ key: 'detail_json', value: String(raw), isHex: false }]
  }
  const out = []
  Object.keys(obj).forEach((k) => {
    let v = obj[k]
    if (v === null || v === undefined) return
    if (typeof v === 'object') {
      v = JSON.stringify(v)
    }
    out.push({ key: k, value: String(v), isHex: /hex/i.test(k) })
  })
  return out
})

// 只认浏览器确定能渲染的格式，且要求后端判定 browserRenderable=YES
const canPreviewSample = computed(() => {
  const flag = detailPairs.value.find((p) => p.key === 'browserRenderable')
  return flag && String(flag.value).toLowerCase() === 'true'
})

const samplePreviewUrl = computed(() => {
  const p = detailData.value && detailData.value.refPath
  if (!p) return ''
  return `/api/v1/defect-images/quarantine/file?path=${encodeURIComponent(p)}`
})

// ---------- 格式化 ----------
// ★ 2026-12-10 部署后浏览器冒烟发现：「告警规则」表的「归属域」列一直在抛
//   `categoryText is not a function` —— 模板里调了，脚本里从来没定义过，
//   于是该列整列为空、控制台每渲染一行报一次错，而页面本身不白屏，谁都没发现。
//   五域短标签与上方 tabs 保持一致（tabs 里带「异常」后缀，表格列窄，用短名）。
const CATEGORY_LABELS = {
  SERVER: '服务器',
  CAMERA: '相机',
  IMAGE: '图片上报',
  BUSINESS: '业务与数据',
  SECURITY: '安全与合规'
}
const categoryText = (c) => CATEGORY_LABELS[c] || c || '-'

const severityText = (s) => {
  const m = { CRITICAL: '致命', HIGH: '高危', WARNING: '警告', INFO: '提示' }
  return m[s] || s || '-'
}

const severityTagType = (s) => {
  if (s === 'CRITICAL' || s === 'HIGH') return 'danger'
  if (s === 'WARNING') return 'warning'
  return 'info'
}

// P1-8 三态：未解决 / 处理中 / 已解决（后端 toMap().status 已算好，兼容旧数据按 isResolved/acknowledgedAt 兜底）
const eventStatus = (row) => {
  if (!row) return 'OPEN'
  if (row.status) return row.status
  if (row.isResolved) return 'RESOLVED'
  return row.acknowledgedAt ? 'ACKNOWLEDGED' : 'OPEN'
}
const statusText = (row) => ({ OPEN: '未解决', ACKNOWLEDGED: '处理中', RESOLVED: '已解决' })[eventStatus(row)] || '未解决'
const statusTagType = (row) => ({ OPEN: 'danger', ACKNOWLEDGED: 'warning', RESOLVED: 'success' })[eventStatus(row)] || 'info'

const eventTypeLabel = (t) => EVENT_TYPE_LABELS[t] || t || '-'

const formatTime = (t) => {
  if (!t) return '-'
  return String(t).replace('T', ' ').slice(0, 19)
}

// sourceKey 形如 camera:DA9200624，展示时去掉前缀，避免把内部键名暴露给现场人员
const objectText = (row) => {
  if (!row) return '-'
  if (row.cameraCode) return row.cameraCode
  if (row.sourceKey) return String(row.sourceKey).replace(/^camera:/, '')
  return '-'
}

const numOrDash = (v) => (v === null || v === undefined ? '-' : String(v))

const formatRate = (r) => {
  if (r === null || r === undefined) return '未接入'
  return `${Number(r).toFixed(2)}%`
}

const rateClass = (r) => {
  if (r === null || r === undefined) return ''
  if (r >= 15) return 'is-error'
  if (r >= 5) return 'is-warn'
  return 'is-ok'
}

// ---------- 数据加载 ----------
const loadSummary = async () => {
  try {
    const res = await getExceptionSummary()
    summary.value = (res && res.data && res.data.data) || {}
  } catch (e) {
    summary.value = {}
  }
}

const loadTypeDistribution = async () => {
  try {
    const res = await getExceptionTypeDistribution({ category: activeCategory.value, hours: 168 })
    const rows = (res && res.data && res.data.data) || []
    // ★ 后端实际返回 event_type（下划线）；兼容驼峰，避免类型筛选显示 undefined
    eventTypeOptions.value = rows
      .map((r) => ({ eventType: r.eventType || r.event_type, cnt: r.cnt, openCnt: r.openCnt }))
      .filter((r) => r.eventType)
  } catch (e) {
    eventTypeOptions.value = []
  }
}

const loadList = async () => {
  loading.value = true
  try {
    const params = {
      category: activeCategory.value,
      page: currentPage.value,
      size: pageSize.value
    }
    if (filters.value.severity) params.severity = filters.value.severity
    if (filters.value.resolved !== null && filters.value.resolved !== undefined) {
      params.resolved = filters.value.resolved
    }
    if (filters.value.eventType) params.eventType = filters.value.eventType
    if (filters.value.cameraCode) params.cameraCode = filters.value.cameraCode
    if (filters.value.keyword) params.keyword = filters.value.keyword
    if (dateRange.value && dateRange.value.length === 2) {
      params.startTime = dateRange.value[0]
      params.endTime = dateRange.value[1]
    }

    const res = await getExceptionList(params)
    const payload = (res && res.data && res.data.data) || {}
    tableData.value = payload.records || []
    total.value = payload.total || 0
    truncated.value = payload.truncated === true
  } catch (e) {
    ElMessage.error(e.friendlyMessage || '加载异常列表失败')
    tableData.value = []
    total.value = 0
  } finally {
    loading.value = false
  }
}

const loadRateWindow = async () => {
  try {
    const res = await getUploadRateWindow({ windowMinutes: 60 })
    rateWindow.value = (res && res.data && res.data.data) || rateWindow.value
  } catch (e) {
    // 失败率监控是增强信息，取不到不影响主列表（保持「未接入」）
  }
}

const loadTrend = async () => {
  try {
    const bucket = trendHours.value <= 6 ? 10 : trendHours.value <= 24 ? 60 : 360
    const res = await getUploadRateTrend({ hours: trendHours.value, bucketMinutes: bucket })
    const payload = (res && res.data && res.data.data) || {}
    trendSeries.value = payload.series || []
  } catch (e) {
    trendSeries.value = []
  }
}

// ---------- 规则治理 ----------
const RULE_LABELS = {
  'camera.heartbeat-timeout': '心跳离线',
  'business.data-stall': '数据断流',
  'business.output-drop': '产量骤降',
  'camera.unconfigured-device': '未建档设备',
  'security.token-missing': '令牌缺失',
  'image.upload-failure-rate': '上传失败率'
}

const ruleLabel = (key) => RULE_LABELS[key] || key

const loadRules = async () => {
  rulesLoading.value = true
  try {
    const [listRes, statusRes] = await Promise.all([getAlertRules(), getAlertRuleStatus()])
    rules.value = (listRes && listRes.data && listRes.data.data) || []
    ruleStatus.value = (statusRes && statusRes.data && statusRes.data.data) || {}
  } catch (e) {
    // 规则表未建（09_alert_rules.sql 未执行）时保持空列表，不影响事件列表
    rules.value = []
    ruleStatus.value = {}
  } finally {
    rulesLoading.value = false
  }
}

const handleRuleToggle = async (row, val) => {
  try {
    await ElMessageBox.confirm(
      `${val ? '启用' : '停用'}规则「${ruleLabel(row.ruleKey)}」？停用后该告警不再产生。`,
      '确认操作',
      { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' }
    )
    await toggleAlertRule(row.ruleKey, val)
    ElMessage.success(val ? '规则已启用' : '规则已停用')
    await loadRules()
  } catch (e) {
    row.enabled = !val
  }
}

const handleRuleEdit = (row) => {
  editingRule.value = row
  ruleDraft.value = {
    thresholdJson: row.thresholdJson || '{}',
    silenceEnabled: Boolean(row.silenceEnabled),
    silenceStart: row.silenceStart || '',
    silenceEnd: row.silenceEnd || ''
  }
  ruleEditVisible.value = true
}

const submitRuleEdit = async () => {
  if (!editingRule.value) return
  try {
    JSON.parse(ruleDraft.value.thresholdJson)
  } catch (e) {
    ElMessage.error('阈值 JSON 格式不合法')
    return
  }
  if (ruleDraft.value.silenceEnabled
      && (!ruleDraft.value.silenceStart || !ruleDraft.value.silenceEnd)) {
    ElMessage.error('启用静默时必须填写开始与结束时间')
    return
  }
  ruleSaving.value = true
  try {
    await updateAlertRule(editingRule.value.ruleKey, {
      thresholdJson: ruleDraft.value.thresholdJson,
      silenceEnabled: ruleDraft.value.silenceEnabled,
      silenceStart: ruleDraft.value.silenceStart || null,
      silenceEnd: ruleDraft.value.silenceEnd || null
    })
    ElMessage.success('规则已保存')
    ruleEditVisible.value = false
    await loadRules()
  } finally {
    ruleSaving.value = false
  }
}

const loadAll = async (silent = false) => {
  if (inFlight) return
  inFlight = true
  if (!silent) loading.value = true
  try {
    await Promise.all([loadSummary(), loadList(), loadTypeDistribution(), loadRules()])
    if (activeCategory.value === 'IMAGE') {
      await Promise.all([loadRateWindow(), loadTrend()])
    }
    lastUpdated.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
  } finally {
    loading.value = false
    inFlight = false
  }
}

// ---------- 自动刷新 ----------
const startTimer = () => {
  stopTimer()
  if (autoRefresh.value) refreshTimer = setInterval(() => loadAll(true), 60000)
}

const stopTimer = () => {
  if (refreshTimer) {
    clearInterval(refreshTimer)
    refreshTimer = null
  }
}

const onAutoRefreshChange = (val) => {
  if (val) startTimer()
  else stopTimer()
}

const onVisibilityChange = () => {
  if (document.hidden) stopTimer()
  else if (autoRefresh.value) {
    startTimer()
    loadAll(true)
  }
}

// ---------- 交互 ----------
const handleTabChange = () => {
  currentPage.value = 1
  selectedRows.value = []
  filters.value.eventType = null
  showAllTypes.value = false
  loadSummary()
  loadList()
  loadTypeDistribution()
  if (activeCategory.value === 'IMAGE') {
    loadRateWindow()
    loadTrend()
  }
}

const applyQuickStatus = (val) => {
  filters.value.resolved = val === 'open' ? false : null
  currentPage.value = 1
  loadList()
}

const syncQuickStatus = (val) => {
  quickStatus.value = val === false ? 'open' : 'all'
}

const toggleType = (eventType) => {
  filters.value.eventType = filters.value.eventType === eventType ? null : eventType
  currentPage.value = 1
  loadList()
}

const drillCamera = (cameraId) => {
  activeCategory.value = 'IMAGE'
  filters.value.cameraCode = cameraId
  currentPage.value = 1
  loadList()
}

const handleSearch = () => {
  currentPage.value = 1
  loadList()
}

const handleReset = () => {
  filters.value = { severity: null, resolved: quickStatus.value === 'open' ? false : null, eventType: null, cameraCode: '', keyword: '' }
  dateRange.value = null
  currentPage.value = 1
  loadList()
}

const handlePageChange = () => loadList()
const handleSizeChange = () => {
  currentPage.value = 1
  loadList()
}

const handleSelectionChange = (rows) => {
  const open = rows.filter((r) => !r.isResolved)
  if (open.length > 200) {
    ElMessage.warning('批量处理单次最多 200 条，已保留前 200 条')
    selectedRows.value = open.slice(0, 200)
    return
  }
  selectedRows.value = open
}

const clearSelection = () => {
  selectedRows.value = []
}

const handleDetail = async (row) => {
  try {
    const res = await getExceptionDetail(row.eventId)
    detailData.value = (res && res.data && res.data.data) || null
    detailVisible.value = true
  } catch (e) {
    ElMessage.error(e.friendlyMessage || '加载详情失败')
  }
}

// P1-8 认领：未解决 → 处理中，认领人取当前登录用户（后端 currentUser）
const handleAcknowledge = async (row) => {
  if (!row || row.isResolved) return
  try {
    await acknowledgeException(row.eventId)
    ElMessage.success('已认领，状态更新为处理中')
    loadAll(true)
  } catch (e) {
    ElMessage.error(e.friendlyMessage || '认领失败（需要管理员权限）')
  }
}

const handleResolve = (row) => {
  resolveRow.value = row
  resolveComment.value = ''
  resolveVisible.value = true
}

const submitResolve = async () => {
  resolveLoading.value = true
  try {
    await resolveException(resolveRow.value.eventId, { comment: resolveComment.value })
    ElMessage.success('已标记解决')
    resolveVisible.value = false
    detailVisible.value = false
    loadAll(true)
  } catch (e) {
    ElMessage.error(e.friendlyMessage || '操作失败（需要管理员权限）')
  } finally {
    resolveLoading.value = false
  }
}

const handleBatchResolve = async () => {
  const ids = selectedRows.value.map((r) => r.eventId)
  if (!ids.length) return
  try {
    await ElMessageBox.confirm(`确认把选中的 ${ids.length} 条异常标记为已解决？`, '批量处理', {
      type: 'warning'
    })
  } catch (e) {
    return
  }
  try {
    const res = await resolveExceptionBatch({ ids, comment: '批量标记已解决' })
    const payload = (res && res.data && res.data.data) || {}
    ElMessage.success(`已处理 ${payload.updated || 0} 条`)
    selectedRows.value = []
    loadAll(true)
  } catch (e) {
    ElMessage.error(e.friendlyMessage || '批量处理失败（需要管理员权限）')
  }
}

const handleDownloadSample = async () => {
  const p = detailData.value && detailData.value.refPath
  if (!p) return
  try {
    const res = await downloadQuarantineSample(p)
    const blob = new Blob([res.data])
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = p.split('/').pop() || 'sample'
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
  } catch (e) {
    ElMessage.error(e.friendlyMessage || '下载样本失败（需要管理员权限）')
  }
}

watch(activeCategory, () => {
  showAllTypes.value = false
})

onMounted(() => {
  loadAll()
  if (autoRefresh.value) startTimer()
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onBeforeUnmount(() => {
  stopTimer()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<style scoped>
.exception-center {
  padding: 0;
}

/* 页面头 */
.page-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
  margin-bottom: 16px;
}

.page-head h2 {
  margin: 0 0 4px;
  font-size: 20px;
  font-weight: 700;
  color: var(--color-text);
}

.page-head p {
  margin: 0;
  font-size: 12px;
  color: var(--color-text-secondary);
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.last-updated {
  font-size: 12px;
  color: var(--color-text-secondary);
  white-space: nowrap;
}

/* KPI 态势 */
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 12px;
  margin-bottom: 10px;
}

/* 卡片圆角与相机状态页一致 */
.kpi, .tab-card, .rate-card, .table-card, .rules-card { border-radius: 14px; border: 1px solid var(--color-border); }

.kpi :deep(.el-card__body) {
  padding: 16px;
}

.kpi span {
  display: block;
  font-size: 13px;
  color: var(--color-text-secondary);
  margin-bottom: 6px;
}

.kpi strong {
  display: block;
  font-size: 28px;
  font-weight: 700;
  color: var(--color-text);
  line-height: 1;
}

.kpi small {
  display: block;
  margin-top: 6px;
  font-size: 12px;
  color: var(--color-text-placeholder);
  line-height: 1.4;
}

.kpi.danger strong {
  color: var(--color-error);
}

.kpi.warning strong {
  color: var(--color-warning-dark);
}

.kpi-note {
  margin: 0 0 14px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--color-text-secondary);
}

/* 通用卡片标题 */
.card-title {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
}

.card-title-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.card-title span {
  font-size: 14px;
  font-weight: 700;
  color: var(--color-text);
}

.card-title small {
  font-size: 12px;
  color: var(--color-text-secondary);
}

/* 分域 tab */
.tab-card {
  margin-bottom: 14px;
}

.tab-card :deep(.el-card__body) {
  padding: 4px 16px 14px;
}

.tab-card :deep(.el-tabs__header) {
  margin-bottom: 10px;
}

/* 分类页签（2026-12-12 统一度量）：此前完全走 Element 默认（14px / 左右 20px），
   与顶栏 15px、报表中心 13px、日报胶囊 13px 并存。现统一到 --tab-* 令牌。 */
.tab-card :deep(.el-tabs__item) {
  height: var(--tab-height);
  line-height: var(--tab-line-height);
  padding: 0 var(--tab-pad-x);
  font-size: var(--tab-font-size);
  font-weight: var(--tab-font-weight);
  color: var(--tab-color);
  transition: color .15s;
}
.tab-card :deep(.el-tabs__item.is-active) {
  color: var(--tab-color-active);
  font-weight: var(--tab-font-weight-active);
}
.tab-card :deep(.el-tabs__item:hover) {
  color: var(--tab-color-active);
}
.tab-card :deep(.el-tabs__active-bar) {
  height: var(--tab-indicator-height);
  border-radius: 2px;
  background-color: var(--tab-color-active);
}

.tab-label {
  display: inline-flex;
  align-items: center;
  gap: var(--tab-gap);
}

.tab-count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 20px;
  height: 18px;
  padding: 0 5px;
  border-radius: 9px;
  background: var(--color-bg-subtle);
  color: var(--color-text-secondary);
  font-size: 11px;
  font-style: normal;
  line-height: 1;
}

.tab-count.has-high {
  background: var(--color-error-bg);
  color: var(--color-error);
}

.type-strip {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
}

.type-strip-label,
.camera-strip-label {
  flex-shrink: 0;
  padding-top: 4px;
  font-size: 12px;
  color: var(--color-text-secondary);
}

.type-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  flex: 1;
}

.type-chip,
.camera-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border: 1px solid var(--color-border-strong);
  border-radius: 14px;
  background: var(--color-bg-card);
  color: var(--color-text-regular);
  font-size: 12px;
  line-height: 1.4;
  cursor: pointer;
  transition: border-color 0.15s, color 0.15s, background 0.15s;
}

.type-chip:hover,
.camera-chip:hover {
  border-color: var(--color-primary-hover);
  color: var(--color-primary);
}

.type-chip.active {
  border-color: var(--color-primary);
  background: var(--color-primary-bg);
  color: var(--color-primary);
  font-weight: 600;
}

.type-chip em,
.camera-chip em {
  font-style: normal;
  color: var(--color-text-secondary);
}

.type-empty {
  font-size: 12px;
  color: var(--color-text-placeholder);
}

.type-more {
  flex-shrink: 0;
  padding-top: 1px;
}

/* 图片上报专题 */
.rate-card {
  margin-bottom: 14px;
}

.rate-card :deep(.el-card__header) {
  padding: 12px 16px;
  border-bottom: 1px solid var(--color-border);
}

.rate-card :deep(.el-card__body) {
  padding: 14px 16px 16px;
}

.rate-layout {
  display: grid;
  grid-template-columns: 240px minmax(0, 1fr);
  gap: 18px;
  align-items: stretch;
}

.rate-metrics {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 10px;
  align-content: start;
}

.metric {
  padding: 10px 12px;
  background: var(--color-bg-subtle);
  border-radius: 6px;
}

.metric span {
  display: block;
  font-size: 12px;
  color: var(--color-text-secondary);
  margin-bottom: 4px;
}

.metric strong {
  display: block;
  font-size: 20px;
  font-weight: 600;
  line-height: 1.3;
  color: var(--color-text);
  word-break: break-all;
}

.metric strong.is-text {
  font-size: 13px;
  line-height: 1.8;
  color: var(--color-text-regular);
}

.metric strong.is-error { color: var(--color-error); }
.metric strong.is-warn { color: var(--color-warning-dark); }
.metric strong.is-ok { color: var(--color-success); }

.rate-chart {
  min-width: 0;
}

.camera-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
}

/* 事件列表 */
.table-card :deep(.el-card__header) {
  padding: 12px 16px;
  border-bottom: 1px solid var(--color-border);
}

.table-card :deep(.el-card__body) {
  padding: 14px 16px 16px;
}

.table-toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}

.toolbar-search { width: 200px; }
.toolbar-code { width: 140px; }
.toolbar-select { width: 122px; }
.toolbar-date { width: 320px; }

.batch-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
  padding: 8px 12px;
  background: var(--color-primary-bg);
  border-radius: 6px;
  font-size: 13px;
  color: var(--color-text-regular);
}

.batch-tip {
  font-size: 12px;
  color: var(--color-text-secondary);
}

.event-title {
  font-size: 13px;
  color: var(--color-text);
  line-height: 1.5;
}

.event-type {
  font-size: 11px;
  color: var(--color-text-secondary);
  line-height: 1.5;
}

.count-many {
  color: var(--color-error);
  font-weight: 600;
}

.time-main {
  font-size: 12px;
  color: var(--color-text-regular);
  line-height: 1.5;
}

.time-sub {
  font-size: 11px;
  color: var(--color-text-secondary);
  line-height: 1.5;
}

.table-pager {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  margin-top: 14px;
}

.pager-tip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--color-text-secondary);
}

/* 详情抽屉 */
.detail-summary {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 14px;
  margin-bottom: 14px;
  border-radius: 6px;
  background: var(--color-bg-subtle);
}

.detail-summary strong {
  flex: 1;
  font-size: 14px;
  color: var(--color-text);
  line-height: 1.5;
}

.detail-summary.severity-critical,
.detail-summary.severity-high {
  background: var(--color-error-bg);
}

.detail-desc {
  margin-bottom: 4px;
}

.detail-section {
  margin-top: 16px;
}

.detail-section h4 {
  margin: 0 0 8px;
  font-size: 14px;
  color: var(--color-text);
}

.detail-text,
.detail-advice {
  padding: 10px 12px;
  background: var(--color-bg-subtle);
  border-radius: 6px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--color-text-regular);
  white-space: pre-wrap;
  word-break: break-word;
}

.detail-advice {
  background: var(--color-warning-bg);
  color: var(--color-warning-dark);
}

.sample-box {
  padding: 10px 12px;
  background: var(--color-bg-subtle);
  border-radius: 6px;
}

.sample-path {
  font-size: 12px;
  color: var(--color-text-secondary);
  margin-bottom: 8px;
  word-break: break-all;
}

.sample-preview {
  max-width: 100%;
  max-height: 240px;
  display: block;
  margin-bottom: 8px;
}

.sample-hint {
  font-size: 12px;
  color: var(--color-text-secondary);
  margin-bottom: 8px;
}

.mono-value {
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  word-break: break-all;
}

.drawer-footer {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 8px;
}

.resolve-context {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-bottom: 14px;
  padding: 10px 12px;
  background: var(--color-bg-subtle);
  border-radius: 6px;
}

.resolve-context strong {
  font-size: 13px;
  color: var(--color-text);
}

.resolve-context span {
  font-size: 12px;
  color: var(--color-text-secondary);
  line-height: 1.5;
  word-break: break-word;
}

/* 规则治理（2026-12-08）：沿用现有卡片/表格语言，不引入新配色 */
.status-cell { display: flex; align-items: center; justify-content: center; gap: 4px; flex-wrap: wrap; }
.rules-card { margin-top: 16px; }
.rules-card :deep(.el-card__header) { padding: 12px 16px; border-bottom: 1px solid var(--color-border); }
.rules-card .card-title { display: flex; align-items: center; justify-content: space-between; gap: 12px; width: 100%; }
.rules-summary { display: flex; align-items: center; gap: 8px; }
.rule-key { font-size: 11px; color: var(--color-text-secondary); }
.muted-text { color: var(--color-text-secondary); }
.rule-edit-context {
  display: flex; flex-direction: column; gap: 4px; margin-bottom: 16px;
  padding: 10px 12px; background: var(--color-bg-subtle); border-radius: 6px;
}
.rule-edit-context span { font-size: 12px; color: var(--color-text-secondary); }
.rule-silence-row { display: flex; align-items: center; gap: 8px; width: 100%; }
.rule-silence-sep { color: var(--color-text-secondary); }
.rule-hint { margin: 6px 0 0; font-size: 12px; color: var(--color-text-secondary); line-height: 1.5; }

@media (max-width: 1200px) {
  .rate-layout { grid-template-columns: 1fr; }
  .toolbar-date { width: 260px; }
}

@media (max-width: 900px) {
  .page-head { flex-direction: column; }
  .kpi-grid { grid-template-columns: repeat(2, 1fr); }
  .table-pager { flex-direction: column; align-items: flex-end; }
}
</style>
