import request from '../utils/request'

/**
 * 工厂/产线/工位/相机整体导入 API（2026-12-12 新增）。
 *
 * <p>原来这两个端点直接写在 {@code ConfigView.vue} 里（{@code import request}），
 * 违反规范 N3 §5。</p>
 */

/**
 * 下载导入模板（xlsx 二进制）。
 *
 * <p>返回 axios response，调用方需要 {@code res.data}（Blob）——
 * 保持这一形状是为了不改视图里已有的「Blob → a[download]」逻辑。</p>
 */
export function downloadImportTemplate() {
  return request({
    url: '/config-import/template',
    method: 'get',
    responseType: 'blob'
  })
}

/**
 * 上传 Excel 执行导入。
 *
 * @param {File} file 用户选中的 xlsx
 * @param {'INCREMENTAL'|'FULL'} mode 增量 / 全量
 */
export function importConfigFile(file, mode) {
  const form = new FormData()
  form.append('file', file)
  return request({
    url: '/config-import/import',
    method: 'post',
    data: form,
    params: { mode },
    headers: { 'Content-Type': 'multipart/form-data' }
  })
}
