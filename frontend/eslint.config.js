import pluginVue from 'eslint-plugin-vue'

/**
 * 前端静态检查（渐进式）。
 *
 * 只启用 Vue 3 的 essential 规则集 —— 目标是「抓错误级问题，不管代码风格」：
 *   - 模板里引用未定义的变量/组件
 *   - v-for 缺 key、v-if 与 v-for 同元素
 *   - 未使用的组件注册、重复属性
 *
 * 刻意**不**启用：
 *   - `js.configs.recommended`（存量代码量大，no-unused-vars 之类会瞬间爆红，
 *     且这类问题不影响运行）
 *   - 任何格式规则（Prettier 的职责，本项目未引入）
 *
 * 因此本配置零警告起步，一旦报警就是真问题。后续要收紧时，先本地全量跑一遍，
 * 确认存量错误数可接受再上 CI —— 本仓库吃过「CI 规则写错导致长期假红」的亏。
 */
export default [
  {
    ignores: ['dist/**', 'node_modules/**', 'public/**', 'scripts/**'],
  },
  ...pluginVue.configs['flat/essential'],
  {
    rules: {
      // 纯命名风格（Layout.vue / Login.vue 这类单词组件名在本项目是既定约定），
      // 不影响运行，关掉以免掩盖真正的错误级告警。
      'vue/multi-word-component-names': 'off',
    },
  },
  {
    /**
     * 前端分层守护（规范 N3，见 docs/规范-前端分层职责.md §5）。
     *
     * views/ 只能经 api/ 层发请求，不得直接 import utils/request。
     * 绕过 api/ 层意味着端点定义散落在页面里，改后端路径时查不全调用方。
     *
     * 2026-12-12：存量 2 处（Dashboard.vue / ConfigView.vue）已完成归位 ——
     * 新建 api/alerts.js、api/config.js、api/config-import.js，
     * useConfigRiskConfirm 改为注入 getDependencies 而非原始 request。
     * 因此规则由 warn 提升为 error：新增绕过直接失败。
     */
    files: ['src/views/**/*.vue'],
    rules: {
      'no-restricted-imports': ['error', {
        // 只写 patterns 不写 paths：group 里的 `**/utils/request` 同时覆盖
        // `@/utils/request`（别名）与 `../utils/request`（相对路径）两种写法。
        // 两者都写会对同一个 import 重复报两条，噪音无意义。
        patterns: [{
          group: ['**/utils/request'],
          message: '视图不得直接引用 request，请经 api/ 层（规范 N3 §5）',
        }],
      }],
    },
  },
  {
    /**
     * 新建层的作用域守护（2026-12-12 评审新增）。
     *
     * 起因是本次评审发现的一处真实缺陷：日报页拆分时，`errorMessage` 只被搬进
     * `useDailyReportActions` 的内部作用域，`useDailyReport` 却直接调用它 ——
     * 编译、单测、像素比对、18 项浏览器回归**全部通过**，因为只有接口失败才会走到
     * 那个 catch 分支。根因是上面刻意不启用 `js.configs.recommended`，
     * `no-undef` 与 `no-unused-vars` 都不在门禁里，这类「引用跑丢」无声无息。
     *
     * 取舍：只对**新增的干净层**（composables / 抽出的 utils / 调色板）开启，
     * 不动存量 utils 与 views —— 那些地方会立刻爆出几十条历史问题，
     * 门禁一红就会被绕过，等于没开。存量等逐文件清理时再纳入。
     */
    files: [
      'src/composables/**/*.js',
      'src/utils/daily-report.js',
      'src/utils/http-error.js',
      'src/styles/chart-palette.js'
    ],
    languageOptions: {
      ecmaVersion: 2022,
      sourceType: 'module',
      globals: {
        window: 'readonly', document: 'readonly', localStorage: 'readonly',
        sessionStorage: 'readonly', console: 'readonly', URL: 'readonly',
        Blob: 'readonly', FormData: 'readonly', setTimeout: 'readonly',
        clearTimeout: 'readonly', setInterval: 'readonly', clearInterval: 'readonly',
        fetch: 'readonly', ResizeObserver: 'readonly', globalThis: 'readonly'
      }
    },
    rules: {
      'no-undef': 'error',
      // args: none —— 回调签名为了对齐接口常留占位参数，不算问题；
      // caughtErrors: none —— `catch (e) {}` 的 e 是刻意不用的。
      'no-unused-vars': ['error', { args: 'none', caughtErrors: 'none' }],
    },
  },
  {
    /**
     * 图表色值守护（规范 N3 §6）。
     *
     * ECharts 在 canvas 里绘制，读不到 CSS 自定义属性：把 `var(--color-x)` 写进
     * series.color 会被当成无效颜色静默丢弃，图表直接变黑且不报错。所以 script
     * 里的色值必须走 `@/styles/chart-palette` 常量，这条规则就是拦这个坑。
     *
     * 2026-12-12：9 个文件 120 处 hex 已全部换名（同值，零视觉变更）。当前零残留，
     * 因此直接是 error。样式块 `<style>` 不受影响（ESLint 不解析 CSS）。
     */
    files: ['src/views/**/*.vue', 'src/components/**/*.vue'],
    rules: {
      'no-restricted-syntax': ['error', {
        selector: 'Literal[value=/^#[0-9a-fA-F]{3,8}$/]',
        message: '图表色值请从 @/styles/chart-palette 取常量（规范 N3 §6）',
      }],
    },
  },
]
