<template>
  <div class="brand-list">
    <!-- 页面标题栏 -->
    <div class="page-header">
      <h2 class="page-title">产品品牌管理</h2>
      <el-button type="primary" @click="handleCreate">
        <el-icon><Plus /></el-icon>
        新增品牌
      </el-button>
    </div>

    <!-- 搜索栏 -->
    <div class="filter-bar">
      <el-input
        v-model="searchKeyword"
        placeholder="搜索品牌名称..."
        clearable
        @input="handleSearch"
        style="width: 300px"
      >
        <template #prefix>
          <el-icon><Search /></el-icon>
        </template>
      </el-input>
    </div>

    <!-- 表格 -->
    <el-table
      :data="tableData"
      v-loading="loading"
      border
      stripe
      highlight-current-row
      empty-text="暂无数据"
      style="width: 100%"
    >
      <el-table-column prop="brandId" label="ID" width="80" align="center" />
      <el-table-column prop="brandName" label="品牌名称" min-width="150" />
      <el-table-column prop="brandCode" label="品牌编码" width="120" align="center" />
      <el-table-column label="操作" width="160" align="center" fixed="right">
        <template #default="{ row }">
          <el-button type="primary" link size="small" @click="handleEdit(row)">
            编辑
          </el-button>
          <el-button 
            type="danger" 
            link 
            size="small" 
            @click="handleDelete(row)"
          >
            删除
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 新增/编辑对话框 -->
    <el-dialog
      v-model="dialogVisible"
      :title="dialogTitle"
      width="500px"
      :close-on-click-modal="false"
      @close="resetForm"
    >
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-width="100px"
      >
        <el-form-item label="品牌名称" prop="brandName">
          <el-input v-model="form.brandName" placeholder="请输入品牌名称" />
        </el-form-item>
        <el-form-item label="品牌编码" prop="brandCode">
          <el-input v-model="form.brandCode" placeholder="请输入品牌编码" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitLoading" @click="handleSubmit">
          确定
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from '@/utils/message.js'
import { getBrandList, createBrand, updateBrand, deleteBrand } from '@/api/brand'
import { Search, Plus } from '@element-plus/icons-vue'

const loading = ref(false)
const submitLoading = ref(false)
const tableData = ref([])
const searchKeyword = ref('')
const dialogVisible = ref(false)
const dialogTitle = ref('新增品牌')
const isEdit = ref(false)
const currentId = ref(null)
const formRef = ref(null)

// 品牌后端只有 brand_id/code/name 三字段且一次返回全量；
// 搜索为前端本地过滤，不做假分页（原 sortOrder/isSystem/createTime 列均无对应字段，已移除）。
const allBrands = ref([])

const form = reactive({
  brandName: '',
  brandCode: ''
})

const rules = {
  brandName: [{ required: true, message: '请输入品牌名称', trigger: 'blur' }],
  brandCode: [{ required: true, message: '请输入品牌编码', trigger: 'blur' }]
}

const applyFilter = () => {
  const kw = searchKeyword.value.trim().toLowerCase()
  tableData.value = !kw ? allBrands.value
    : allBrands.value.filter(b =>
        (b.brandName || '').toLowerCase().includes(kw) ||
        (b.brandCode || '').toLowerCase().includes(kw))
}

const loadData = async () => {
  loading.value = true
  try {
    const res = await getBrandList()
    const list = res.data?.data || res.data || []
    allBrands.value = Array.isArray(list) ? list : (list.records || [])
    applyFilter()
  } catch (e) {
    ElMessage.error('加载数据失败')
  } finally {
    loading.value = false
  }
}

const handleSearch = () => {
  applyFilter()
}

const handleCreate = () => {
  isEdit.value = false
  dialogTitle.value = '新增品牌'
  dialogVisible.value = true
}

const handleEdit = (row) => {
  isEdit.value = true
  dialogTitle.value = '编辑品牌'
  currentId.value = row.brandId
  Object.assign(form, {
    brandName: row.brandName,
    brandCode: row.brandCode
  })
  dialogVisible.value = true
}

const handleDelete = async (row) => {
  try {
    await ElMessageBox.confirm(`确定删除品牌"${row.brandName}"吗？`, '提示', {
      confirmButtonText: '确定',
      cancelButtonText: '取消',
      type: 'warning'
    })
    await deleteBrand(row.brandId)
    ElMessage.success('删除成功')
    loadData()
  } catch (e) {
    if (e !== 'cancel') {
      ElMessage.error('删除失败')
    }
  }
}

const handleSubmit = async () => {
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return
  
  submitLoading.value = true
  try {
    if (isEdit.value) {
      await updateBrand(currentId.value, { ...form })
      ElMessage.success('更新成功')
    } else {
      await createBrand({ ...form })
      ElMessage.success('创建成功')
    }
    dialogVisible.value = false
    loadData()
  } catch (e) {
    ElMessage.error('操作失败')
  } finally {
    submitLoading.value = false
  }
}

const resetForm = () => {
  Object.assign(form, {
    brandName: '',
    brandCode: ''
  })
  formRef.value?.resetFields()
}

onMounted(() => {
  loadData()
})
</script>

<style scoped>
.brand-list {
  padding: 20px;
  background: var(--color-bg-card);
  border-radius: 8px;
}

.page-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 20px;
}

.page-title {
  font-size: 20px;
  font-weight: 600;
  color: #1f1f1f;
  margin: 0;
}

.filter-bar {
  margin-bottom: 16px;
}
</style>

