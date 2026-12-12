<template>
  <div class="page-tab-config">
    <div class="panel-head">
      <div class="panel-copy">
        <h3>页面页签配置</h3>
        <p>控制顶部导航里「哪些页签展示、名称、顺序、可见角色」。数据保存在 sys_page_tab，修改后需重新登录生效。</p>
      </div>
      <el-button :loading="loading" @click="loadTabs">刷新</el-button>
    </div>

    <el-alert
      v-if="!configured && !loading"
      class="config-alert"
      type="warning"
      :closable="false"
      show-icon
      title="页签表尚未初始化，当前前端展示的是内置默认页签"
      description="服务启动时应自动建表并写入 7 条种子；若持续出现此提示，请检查后端启动日志或执行 14_page_tab.sql。"
    />
    <el-alert
      class="config-alert"
      type="info"
      :closable="false"
      show-icon
      title="生效说明"
      description="只在登录时拉取并缓存页签：改完退出登录再登录即可生效，直接刷新浏览器不会变化。隐藏不会删除配置，服务重启也不会被种子覆盖。"
    />

    <el-table
      :data="tabs"
      stripe
      border
      v-loading="loading"
      class="tab-table"
      :header-cell-style="{ background: 'var(--color-bg-page)', color: 'var(--color-text-muted)', fontWeight: 700 }"
    >
      <el-table-column type="index" label="#" width="52" />
      <el-table-column label="页签" min-width="190">
        <template #default="{ row }">
          <div class="tab-name">{{ row.tabName || '(未命名)' }}</div>
          <code class="tab-key">{{ row.tabKey }}</code>
          <div v-if="!row.valid" class="tab-issue" :title="row.issues.join('；')">
            {{ row.issues.join('；') }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="路由" min-width="150">
        <template #default="{ row }"><code class="tab-route">{{ row.routePath || '(未配置)' }}</code></template>
      </el-table-column>
      <el-table-column label="图标" width="80" align="center">
        <template #default="{ row }">
          <span class="tab-icon" :title="row.iconKey" v-html="iconSvg(row.iconKey)"></span>
        </template>
      </el-table-column>
      <el-table-column prop="sortOrder" label="排序" width="72" align="center" />
      <el-table-column label="最低角色" width="110" align="center">
        <template #default="{ row }">
          <el-tag :type="row.minRole === 1 ? 'warning' : 'info'" size="small">
            {{ row.minRole === 1 ? '仅管理员' : '所有用户' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="显示" width="100" align="center">
        <template #default="{ row }">
          <el-switch
            v-model="row.isVisible"
            :active-value="1"
            :inactive-value="0"
            :disabled="row.saving || !row.valid"
            :loading="row.saving"
            @change="(value) => toggleVisible(row, value)"
          />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="86" align="center" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click="openEdit(row)">编辑</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div v-if="!loading && tabs.length === 0" class="empty-tip">
      当前没有可显示的页签配置。拥有 ADMIN 角色的账号可通过 PUT 接口恢复，或检查 sys_page_tab 是否被清空。
    </div>

    <div class="foot-note">
      仅控制导航入口，不限制直接访问页面地址。若需彻底关闭某个功能，请同时调整前端路由与后端权限。
    </div>

    <el-dialog v-model="editVisible" title="编辑页面页签" width="540px" :close-on-click-modal="false">
      <el-form :model="draft" label-width="100px" label-position="left">
        <el-form-item label="页签名称">
          <el-input v-model="draft.tabName" placeholder="导航上显示的文字" />
        </el-form-item>
        <el-form-item label="唯一标识">
          <el-input v-model="draft.tabKey" disabled />
          <div class="form-tip">标识由后端定位，不在此处修改。</div>
        </el-form-item>
        <el-form-item label="路由路径">
          <el-input v-model="draft.routePath" placeholder="/camera-status" />
          <div class="form-tip">必须是前端已存在的路由；写错不会报错，点击页签会跳到 404。</div>
        </el-form-item>
        <el-form-item label="图标">
          <el-select v-model="draft.iconKey" style="width: 100%">
            <el-option v-for="item in iconOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <div class="form-tip">只接受白名单图标；未知值会被前端降级为默认图标。</div>
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="draft.sortOrder" :min="0" :max="9999" />
          <div class="form-tip">数字越小越靠左，建议保留 10 的间隔便于插入。</div>
        </el-form-item>
        <el-form-item label="最低角色">
          <el-select v-model="draft.minRole" style="width: 100%">
            <el-option label="所有登录用户" :value="0" />
            <el-option label="仅管理员" :value="1" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="draftIssues.length" label="检查">
          <el-alert
            type="error"
            :closable="false"
            show-icon
            :title="`有 ${draftIssues.length} 项需要修正`"
            :description="draftIssues.join('；')"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="draftIssues.length > 0" @click="saveEdit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { getPageTabs, updatePageTab } from '@/api/page-tab'
import { ElMessage } from '@/utils/message'
import { iconSvg } from '@/utils/page-tabs'
import {
  buildTabUpdate,
  iconOptionsFor,
  normalizeAdminTabs,
  validateTabDraft
} from '@/utils/page-tab-admin'

const loading = ref(false)
const saving = ref(false)
const configured = ref(false)
const tabs = ref([])
const editVisible = ref(false)
const draft = ref({})

const draftIssues = computed(() => validateTabDraft(draft.value))
const iconOptions = computed(() => iconOptionsFor(draft.value.iconKey))

const assertOk = (res) => {
  const payload = res?.data
  if (payload && payload.code && payload.code !== 200) {
    const err = new Error(payload.message || '操作失败')
    err.response = { data: payload }
    throw err
  }
}

const errorMessage = (error) =>
  (error && (error.friendlyMessage || error.response?.data?.message || error.message)) || '操作失败'

const loadTabs = async () => {
  loading.value = true
  try {
    const res = await getPageTabs({ all: 1 })
    assertOk(res)
    const payload = res.data?.data || res.data || {}
    const normalized = normalizeAdminTabs(payload)
    configured.value = normalized.configured
    tabs.value = normalized.tabs
  } catch (error) {
    ElMessage.error(errorMessage(error))
  } finally {
    loading.value = false
  }
}

/** 开关显示/隐藏：失败时把开关弹回原值，避免界面与数据库不一致。 */
const toggleVisible = async (row, value) => {
  const next = Number(value)
  const old = Number(row.isVisible)
  if (next === old || row.saving) return

  row.saving = true
  try {
    const res = await updatePageTab(row.tabKey, { isVisible: next })
    assertOk(res)
    row.isVisible = next
    ElMessage.success(`已${next === 1 ? '显示' : '隐藏'}「${row.tabName}」，重新登录后生效`)
  } catch (error) {
    row.isVisible = old
    ElMessage.error(errorMessage(error))
  } finally {
    row.saving = false
  }
}

const openEdit = (row) => {
  draft.value = {
    tabKey: row.tabKey,
    tabName: row.tabName,
    routePath: row.routePath,
    iconKey: row.iconKey,
    sortOrder: row.sortOrder,
    minRole: row.minRole
  }
  editVisible.value = true
}

const saveEdit = async () => {
  if (draftIssues.value.length) {
    ElMessage.warning('请先修正：' + draftIssues.value.join('；'))
    return
  }
  saving.value = true
  try {
    const res = await updatePageTab(draft.value.tabKey, buildTabUpdate(draft.value))
    assertOk(res)
    editVisible.value = false
    ElMessage.success('已保存，重新登录后生效')
    await loadTabs()
  } catch (error) {
    ElMessage.error(errorMessage(error))
  } finally {
    saving.value = false
  }
}

onMounted(loadTabs)
</script>

<style scoped>
.page-tab-config { padding-right: 4px; }
.panel-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; margin-bottom: 16px; }
.panel-copy h3 { margin: 0 0 6px; font-size: 17px; font-weight: 800; color: var(--color-text); }
.panel-copy p { margin: 0; font-size: 12px; line-height: 1.6; color: var(--color-text-secondary); max-width: 760px; }
.config-alert { margin-bottom: 12px; border-radius: 10px; }
.tab-table { font-size: 13px; border-radius: 12px; overflow: hidden; }
.tab-table :deep(td) { padding: 9px 10px; }
.tab-name { font-size: 13px; font-weight: 700; color: var(--color-text); line-height: 1.4; }
.tab-key, .tab-route { font-size: 11px; color: var(--color-primary); background: var(--color-bg-subtle); padding: 1px 6px; border-radius: 5px; }
.tab-key { display: inline-block; margin-top: 3px; }
.tab-route { word-break: break-all; }
.tab-issue { margin-top: 4px; font-size: 11px; line-height: 1.4; color: var(--color-error); }
.tab-icon { display: inline-flex; align-items: center; justify-content: center; color: var(--color-primary); }
.empty-tip { padding: 22px 12px; font-size: 13px; color: var(--color-text-secondary); text-align: center; }
.foot-note { margin-top: 12px; padding: 9px 12px; border-radius: 10px; background: var(--color-bg-subtle); color: var(--color-text-secondary); font-size: 12px; line-height: 1.6; }
.form-tip { margin-top: 4px; font-size: 12px; line-height: 1.5; color: var(--color-text-secondary); }
</style>
