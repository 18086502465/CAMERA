# CODEBUDDY.md

This file provides guidance to CodeBuddy Code when working with code in this repository.

## 这个仓库是什么

产线缺陷在线 AI 检测系统：工业相机上报心跳 / 检测计数 / 缺陷图片，后端聚合成产线统计看板，并提供主数据配置、设备令牌、异常告警、运维巡检与服务器资源监控。

单仓双工程 + 部署脚本，**没有多模块 Maven 聚合**：

| 目录 | 内容 |
|---|---|
| `fact-product/` | Spring Boot 2.7.18 / Java 8 单体后端，artifact `time-bucket-demo`，端口 8091 |
| `frontend/` | Vue 3.5 + Vite 5 SPA，dev 端口 3000，代理 `/api` → 8091 |
| `installer/linux/` | 唯一在维护的部署通道（bash + systemd + `verify.sh`） |
| `dist-release/` | 构建产物输出，不入库 |
| `docs/` | 架构 / 模块 / 接口 / 运维 / 使用 / 配置项 / **踩坑速查** / **四份强制规范 N1–N4**；`docs/scripts/` 为运维与验证脚本 |

Windows 版安装链（`installer/**/*.ps1`、`.iss`）已于 **2026-11-13 从工作树移除**（15 个文件）——
保留两套实现却只维护一套，会让新协作者误以为 Windows 链仍可用。需要历史版本时从 git 取出：
`git log --oneline --all -- installer/scripts` → `git show <commit>:installer/scripts/install-service.ps1`。

## 常用命令

### 后端（在 `fact-product/` 下执行）

```bash
mvn -B -DskipTests clean package     # → target/time-bucket-demo.jar（前端产物已打进 static）
mvn -B test                          # 全量测试，必须全绿；含 ArchUnit 架构守护
mvn -B test -Dtest=ArchitectureTest                    # 单个测试类
mvn -B test -Dtest=DefectImageControllerTest#upload    # 单个方法
```

本地起服务需要两个环境变量（`application.yml` 里是**无默认值**的占位符，缺了会启动失败）：

```bash
MYSQL_PASSWORD=xxx JWT_SECRET=xxx mvn spring-boot:run -Dspring-boot.run.arguments=--server.port=8091
```

本机若残留 `SERVER__PORT` 环境变量会覆盖 8091，调试时显式传 `--server.port=8091`。

### 前端（在 `frontend/` 下执行）

```bash
npm ci                 # CI 用 npm ci，本地也建议与 lock 严格一致
npm run dev            # 3000（--host 0.0.0.0），/api 代理到 localhost:8091
npm run build          # vite build + postbuild 自动把产物填进后端 static（仅当 static 为空）
npm run preview        # 预览 dist 产物
```

前端门禁由三件事构成，缺一不可：`npm test`（node --test）、`npm run lint`（eslint）、`npm run build`。
`frontend/tests/` 现有 **10** 个 `.mjs`：业务纯函数（`daily-report` / `http-error` / `camera-identity` /
`inflight-dedup` / `page-tabs` / `page-tab-admin` / `task-heartbeat-coverage` / `upload-cadence` /
`license-lock`）
+ **色值守护**（`no-hardcoded-color`，6 条断言）。数量只写区间趋势，别写死 —— 每轮重构都会动它。

lint 里有两条 error 级硬门禁，别当风格问题：
- `no-restricted-syntax`：`views/`、`components/` 的脚本块**禁止 hex 字面量**，一律用 `@/styles/chart-palette`；
- `no-undef` / `no-unused-vars`：只在 `src/composables/**`、`utils/daily-report.js`、`utils/http-error.js`、
  `styles/chart-palette.js` 开启。存量 `utils/`、`views/` 刻意不纳入 —— 历史问题会让门禁永久红灯，
  一红就会被绕过。**新增文件放这四个位置，自动受保护。**

构建通过只说明产物能出。**行为正确性**靠 `docs/scripts/verify_*_browser.cjs` 浏览器回归，
**视觉正确性**靠 `docs/scripts/snapshot_pages.cjs` + `diff_shots.py` 像素比对（阈值 0.05%）——
拆组件、改样式、收敛色值这类"功能测试全绿但看起来变了"的改动，必须跑一次像素比对。

> 只用 `npm ci`（与 CI 一致）。`npm install` 会在 lock 漂移时装出不同依赖树，
> 导致"本机能构建、CI 也能过、但产物不一致"。已退役的 `sync_static.py` 会删旧 chunk，别再用。
>
> `fact-product/src/main/resources/static/` 已于 2026-11-13 **出库**（见 `.gitignore`）：
> 它是 Vite 产物的副本，140 个文件每次构建全改名，入库只会淹没真实改动。CI 本来就不看它
> （`ci.yml` 第 229 行自己 `rm -rf` 后从 `frontend/dist` 复制）。`postbuild` 只在 static
> **为空**时填充，非空就跳过 —— 覆盖 `index.html` 会让 `build-release.sh` 把新版本误判成上一版，
> 打断历史 chunk 版本链。


### 发版链路

现场已迁到**统一布局**（2026-11-11）：唯一根 `/main/app`，`/main` 是数据盘挂载点。
部署目录 `/main/app/dist`，数据目录 `/main/app/data`，脚本 `/main/app/dist/scripts/`。

```bash
bash installer/linux/build-release.sh              # 全量包：前端构建 → 同步 static → 打 JAR → 组装 stage → tar.gz
bash installer/linux/build-release.sh --update-only # 轻量增量包（classes + static 增量，体积随历史 chunk 数量增长）
SUDO_PASSWORD='xxx' bash installer/linux/scripts/deploy_jar.sh /tmp/update-*.zip  # 服务器端：*.zip 增量 / *.jar 全量，失败自动回滚
sudo env VERIFY_PASSWORD='xxx' MYSQL_PASSWORD='xxx' bash /main/app/dist/scripts/verify.sh
sudo env VERIFY_PASSWORD='xxx' MYSQL_PASSWORD='xxx' bash /main/app/dist/scripts/verify.sh --delivery  # 交付验收：常规项 + 4 项授权断言
```

> `verify.sh` 的通过数随现场目录数浮动（`目录 ${d}` / `TCP ${PORT}` 是循环项），**一律以 `PASS`/`FAIL` 汇总行为准**。
> 2026-12-12 现场实测 **63 项全过**；`--delivery` 另追加 4 项授权断言。文档与脚本里出现过的 45 / 49 / 50 都是历史口径，别拿来对数。

`build-release.sh` 是唯一被认可的打包入口 —— 它做的三件事手工很容易漏：清空 `dist/assets`、把前端产物同步进 `static/`、保留历史 chunk 版本。

`deploy_jar.sh` 启动前与回滚 restart 前都会先 `systemctl reset-failed "$SERVICE"`（`f408766`）：
不重置的话，systemd 的 start-limit 会把"连续失败几次"直接判死，脚本进而触发回滚，
表现为"明明只启了几秒就自动回滚了"。见到 `start request repeated too quickly` 先想这条。

**无外网新机器的离线一键部署**（2026-11-23 交付体系新增）：联网 Ubuntu 22.04/amd64 母机上
`bash installer/linux/fetch-offline-deps.sh` 生成 `installer/linux/offline/debs/*.deb` + `manifest.sha256`
（**不入库**），`build-release.sh` 检测到后随包下发；现场 `deploy.sh` 用
`--offline --skip-apt --password-file <600 口令文件>` 从本地 deb + 离线口令装运行环境，全程不联网。
`installer/templates/offline.env.example` 是占位模板，真实 `offline.env` 被 `.gitignore` 排除且不进包。
在线/离线依赖清单必须对账（`installer/linux/scripts/check_offline_parity.py`，已接入 preflight 与 CI），
口令不进命令行（从 `/etc/default` 取或 600 临时文件给 `sudo -S`）。6 种部署场景与决策树见
`docs/产品交付与部署场景说明.md`。

> ⚠️ **离线包对现有现场机器不可用（2026-12-08 实测确认）**：`fetch-offline-deps.sh` 强制校验
> `VERSION_CODENAME=jammy`，deb 与发行版强绑定（libc/glibc）。而**现场 `10.2.77.72` 是
> Ubuntu 24.04.5 LTS（noble）** —— 22.04 的 deb 装不上。要给这台机器做离线部署，必须
> 在联网的 24.04 母机上重新生成（脚本当前会 `die`，需先放宽 codename 校验），
> 或直接走在线 `apt`（现场 `openjdk-8-jdk` 来自 **Ubuntu 24.04 官方源** `8u514-b01~us1-0ubuntu1~24.04.1`，
> 不是 `deploy.sh` 注释里说的 Adoptium —— 代码本身没问题：它先试 `apt-cache show openjdk-8-jdk`，
> 官方源有就直接装，只有真没有才退 Adoptium；**注释与文档的表述才是过时的**）。

> ⚠️ **改脚本模板 ≠ 改现场**：已经在跑的那台机器上 `/etc/cron.d/*` 不会跟着模板更新。
> 涉及 cron / systemd 单元的改动，必须**同时重写现场文件**再重启，否则跑的还是旧副本
> （现场踩过：磁盘巡检一直监控的是系统盘；见速查 §十八）。
>
> ⚠️ 增量模式依赖**同目录**的 `jar_manifest.py` —— 发布包只复制 `*.sh` 时它从未进包，
> 增量部署会静默失败（速查 §15.1）。

### 现场机器实测基线（2026-12-08，只读排查采集）

**文档里凡是写死版本号的地方，以这一节为准。** 这台机器是当前唯一在跑的生产现场，
脚本模板、CI 与文档中的假设都曾按 22.04 写，与它并不一致。

| 项 | 现场实际 | 备注 |
|---|---|---|
| 主机 | `Hik-Vision`，**Ubuntu 24.04.5 LTS（noble）**，内核 6.8.0-149，amd64 | 脚本/文档多处写 22.04 |
| JDK | **8u514**（`openjdk-8-jdk 8u514-b01~us1-0ubuntu1~24.04.1`，Ubuntu 24.04 **官方源**） | `deploy.sh` 注释说 24.04 走 Adoptium，实际官方源就有，代码先试官方 |
| MySQL | **8.0.46**-0ubuntu0.24.04.5 | — |
| 服务 | `camera-detection`，`User=cdsys`，`RequiresMountsFor=/main`，`ReadWritePaths=/main/app` | — |
| JVM | `-Xms1024m -Xmx3986m`，G1，`-XX:MaxMetaspaceSize=256m` | 内存 15.9G |
| 磁盘 | `/main` 8%（36G/500G）、`/var` 37%、`/` 10% | `/main` 是数据盘挂载点 |
| 图片落盘 | **`/main/app/data/images/defect-images/`** | 由**外部配置** `/main/app/dist/config/application.yml` 覆盖；jar 内默认是 `${app.home}/data/uploads/defect-images/`，现场该目录**不存在** |
| 授权 | `LIC-20261123-001`，VALID，到期 **2029-11-12** | — |
| 相机 | `dim_camera` 39 台（35 有效 + 4 已逻辑删除），`camera_status` 39 行 | — |
| 定时任务 | `/etc/cron.d/`：`check-disk-usage`（每 30 分，`MOUNTS="/ /main"`）、`cleanup-defect-images`（03:30，730 天）、`cleanup-test-camera-images`（每小时 :15） | 均已正确监控 `/main` |

> 2026-12-15 起另一台测试/新机 `192.168.90.188`（`uplay-Standard-PC-i440FX-PIIX-1996`，Ubuntu 24.04.1）也在跑同一 JAR：
> 无正式授权走 60 天试用、8 台 **TEST** 相机（无 REAL）、8091 仅监听 `127.0.0.1`（对外不可达）、库口令仍是旧默认值。
> 两台同步升级到 1.0.5 / `360d69b`（12-15 21:24）。

> ★ **`upload.dir` 现场值与 jar 内默认值不同** —— 排查图片问题时先看
> `/main/app/dist/config/application.yml`，不要按 jar 内的 `${app.home}/data/uploads/...` 去现场找目录（那里只有一个空的 `images/`）。

### 建库

严格按序执行 `fact-product/src/main/resources/sql/deploy/`（**不是** `dist-release` 里的 `wms-new.sql`，那份缺 15 张 P0 表）：

```
01_init_schema_nodb → 02_final_schema_p0 → 03_system_settings → 04_align_entity_columns → 05_camera_type_migration
```

`05_camera_type_migration.sql`（相机类型字段）**是全新库流程的第 5 步，不是可选补丁** ——
缺了它，清理脚本查不到"哪些相机不能删"，保护集恒为空 → 每小时清理直接中止并告警。
`installer/linux/scripts/init-database.sh` 按 **01→21 全量**顺序执行，第 5 步做
「camera_type 列缺失 → die」校验。06→21 均为幂等补丁（CREATE IF NOT EXISTS / 动态 ALTER /
INSERT WHERE NOT EXISTS），在空库上按序执行可一步建出与现场一致的完整 schema
（异常中心、告警规则、任务心跳、统计预聚合、报表中心、页签全含），不再依赖应用启动补建。

`07_daily_report.sql`（日报快照表 `fact_daily_line_report`）已纳入 01→21 序列；
`SchemaInitializer`（`DailyReportRepository.ensureTable()` 等）仍作存量库运行期兜底。

`02_final_schema_p0.sql` 会 **DROP 重建 21 张表**。生产升级绝不能跑全量流程。

### CI（`.github/workflows/ci.yml`）

4 个 job：后端构建+测试（**JDK 8**）、前端 `npm ci` + build、静态检查、产物一致性校验。静态检查拦五类问题，本地改完先自查：**明文口令（数据库/SSH 口令两个固定串，正则见 `ci.yml`）**、**shell 脚本 CRLF 行尾**、**前端残留 `TODO: 替换为真实 API` 假数据**、**Java 9+ API**、**在线/离线依赖清单对账（`check_offline_parity.py`，2026-11-23 新增）**。产物一致性 job 会解包 JAR 校验 `index.html` 引用的入口 chunk 确实在 `BOOT-INF/classes/static/assets/` 里。

> 后端 job 用 JDK 8 编译，而本机常用 JDK 17。`-source 1.8` **不做 API 白名单检查**，所以 `List.of()` 这类 Java 9+ API 在本机全绿、在 CI 直接 `testCompile` 失败。写测试一律用 Java 8 等价写法（`Collections.emptyList()` / `Collections.singletonList()`）。

## 后端架构

### 七业务域 + 共享内核

```
com.wms
├── TimeBucketApplication      装配根（@MapperScan 七包）
├── init/SchemaInitializer     启动期统一建表（system → defect → analytics），失败记 ERROR 不阻断启动
├── shared/                    common(ResultVO) / util(Excel, ShiftCalculator) / config / web(SpaFallbackController) / license(授权签发与校验)
├── iam/          登录 JWT、用户、操作日志            (AuthController, SecurityConfig, JwtRequestFilter)
├── masterdata/   工厂/产线/工位/品牌/公司/班次/节假日 + 级联树下发
├── device/       相机档案、心跳、状态快照、服务器指标
├── defect/       缺陷图片上传/检索 ——  现场主通道
├── inspection/   批量上报冻结契约（fact_inspection_* + agg_*）
├── analytics/    产线统计、看板、统计对比（多维度/时间桶/合并-单独）、聚合、告警查询（最重）
└── system/       系统设置、数据清理、Excel 导入导出、映射维护、授权管理
```

每域分层：`api/`（Controller + DTO/VO）→ `app/`（应用服务、事件、跨域端口）→ `domain/model/`（被动实体）→ `infra/`（`mapper/` MyBatis-Plus + `repository/` JdbcTemplate + `task/`）。层不齐是既有状态：`defect` 没有 `domain/` —— 别为了"整齐"新建空层（2026-12-17 核对：其余六域 `api/app/domain/infra` 齐全，`analytics` 另有 `report/`）。

规模参考（**2026-12-17 实测**）：约 **250** 个 Java 文件（247）、**39** 个 `@RestController`
（另有 `SpaFallbackController`，接口前缀类共 40）、**80** 个测试类 / **570+** 个
`@Test` 注解（576；以 `mvn -B test` 实跑汇总为准，注解计数会因 `@Nested`/继承略有出入）；端点以
`docs/接口文档.md` 的生成结果为准，不在文档里硬编码。

> 文档里若见 243 文件 / 76 测试类 / 556 用例（2026-12-15）、236 文件 / 37 Controller / 73 测试类 / 525 用例（2026-12-12）、190 文件 / 30 Controller /
> 47 测试类 / 352 用例（2026-12-02）、178 文件 / 256 用例（2026-11-18）、151 文件 / 134 端点 / 79 用例
> （DDD 定稿时），都是旧值。**规模类数字只写区间趋势，别写死到个位** —— 每轮重构都会动它。

### ArchUnit 四条铁律（`com.wms.arch.ArchitectureTest`）

1. 跨域只走 `app` 层，业务域不得依赖**其他域**的 `infra`（Repository/Mapper 各域私有）。现存 **13 处**冻结在 `FROZEN_CROSS_DOMAIN`，**只许清零，不许新增**。`ArchitectureTest` 类注释已同步为"存量 13 处"（2026-12-08 核对）；改动冻结集后**以集合里实际行数为准**，并顺手改注释。
2. `shared` 不得反向依赖业务域。
3. `domain/model` 不得依赖 `api`/`app`/`infra`。
4. **Controller 不得碰调度 / 并发 / 事务基础设施**（`@Scheduled`、`TransactionTemplate`、`java.util.concurrent`）。
   `FROZEN_CONTROLLER_INFRA` 已于 2026-12-12 **清零为空集合**，此后新增一处即 fail。
   这条不是为了洁癖：Controller 里挂 `@Scheduled` 会让「一次 HTTP 请求」和「一次定时任务」共用同一个事务语义，
   在压测和现场高并发下才会炸，届时极难归因。

例外只有两个：`init.SchemaInitializer`（统一建表要跨域调度）和装配根 `TimeBucketApplication`。
`ConfigImportController` 的 `TransactionTemplate` 是**有注释的例外**（导入需"每批独立提交、失败保留已提交批次"），
声明式事务表达不了这个语义，改动它之前先读 N1 §6。

### 跨域协作只有两种模式

- **进程内事件**（Spring `ApplicationEvent`，同步）：`device` 发 `CameraAlertEvent`（5 类心跳告警）→ `analytics.CameraAlertEventListener` 落 `fact_anomaly_alert`。监听器吞 `DataAccessException`，不影响心跳主流程。
- **端口-适配器**：接口定义在**消费方**。`device.app.CameraDirectory`（15 方法，供 analytics）← `CameraDirectoryAdapter`；`device.app.SystemSettingReader`（读告警阈值）← `system.infra.SystemSettingReaderAdapter`。

新增跨域调用优先走这两种，不要直接注别的域的 Repository —— 会撞 ArchUnit。

### 授权（License）

`shared/license/`（签发与校验）+ `system/api/LicenseController.java` + 前端 `views/system/LicenseView.vue`。
授权文件落在 `${app.home}/data/license/license.lic`（现场 `/main/app/data/license/`），
**必须落在应用用户 `cdsys` 可写且已在 systemd `ReadWritePaths` 内的目录** —— 放 `/etc` 会让
「上传新授权」永远 `Permission denied`，而旧授权还在、系统照常跑，只在真换授权那天才暴露。

**状态机**（`LicenseStatus`）：`DISABLED`（开关关）/ `TRIAL` / `VALID` / `EXPIRING`（剩余 ≤ `warn-days`，默认 30 天），
不可用 `MISSING` / `INVALID` / `MACHINE_MISMATCH` / `NOT_YET` / `EXPIRED`。
`usable = DISABLED | TRIAL | VALID | EXPIRING`；**试用期结束落成 `MISSING + trial=true`（`usable=false`），与到期同口径**。
`isProblem()` 只含不可用态；`needsAttention() = isProblem() || EXPIRING`（告警用，EXPIRING 不锁页）。

**不可用（`usable=false`）时的行为（2026-12-15 需求变更，旧「浮层提示不拦操作」口径已废止）**：
- **管理端整站锁定**：路由守卫把除 `/system/license`（仅管理员）外的访问拦回授权页；
  `App.vue` 用 `components/LicenseLock.vue` 直接替换 `<router-view>`（无 Layout / 导航 / 业务按钮，**不能切页、不能操作**）。
  管理员在授权页导入有效授权后立即解锁，无需重启；登录等公共页不锁。
- 前端状态统一走 `stores/license.js`（30s 缓存 + 并发去重；接口失败 **fail-open** 沿用旧状态，不因抖动锁死用户；
  `logout` 时 `reset()` 防串号）；判定纯函数在 `utils/license-lock.js`，由 `tests/license-lock.test.mjs` 保护。
- `expiredMode` 只决定**设备上报**侧（`LicenseGuardInterceptor`）：`warn`（默认）只锁管理页面、设备上传/心跳照常；
  `readonly` 宽限期（`license.grace-days` 默认 7 天）后拒绝设备写；`block` 宽限期后除登录/授权/告警外全拒。
  **产线不能因授权到期停线，所以默认 `warn`**；合同要求"到期停设备"时再显式切 `readonly`/`block`。
  授权单载荷 v2 可带 `expiredMode`：**授权单优先，未写明回退服务器配置**（`LicenseState.expiredModeSource`）；
  宽限期天数由 `LicenseState.graceDays` 下发，前端不写死。
- `LicenseCheckTask` 每小时 :05 巡检，状态变化且 `needsAttention` 时发 `LicenseAlertEvent` →
  `LicenseAlertListener`：问题态落 HIGH「服务器授权异常」，`EXPIRING` 落 WARNING「服务器授权即将到期」
  （旧表 `fact_anomaly_alert` + 新表 `sys_exception_event` 双写，类型均 `LICENSE_EXPIRED`），续期恢复后自动关闭。

**相机配额只统计 REAL**（2026-12-15）：`CameraDirectory.countDimRealCameras()`（`dim_camera` 未删且 `camera_type='REAL'`），
机器码包 / 授权包预览 / 导入同口径（`CameraCountProviderImpl` 报 REAL）。新增仅 REAL 时校验；编辑仅在
`TEST→REAL` 与复活已删 REAL 时校验；配置导入新建默认 TEST 不拦配额，只在 `warnings` 提示当前 REAL/上限。
「查配额 + 写库」由 `device/app/CameraQuotaGuard`（JVM 级 `ReentrantLock`）串行化 —— 有事务时锁持有到提交/回滚后释放
（否则 READ COMMITTED 下仍会并发超配）；放 app 层是为满足 ArchUnit 铁律④。

对称密钥在 jar 里，反编译可提取，**只挡"改到期日/换机器拷/过期继续用"，挡不住逆向**，
不要对客户承诺"无法破解"。Java 与签发工具 `installer/linux/scripts/gen_license.py` 的密钥与
base64 变体必须逐字节一致（`LicenseSignerTest.GOLDEN` 固化了真实签发文件）。
改签名的测试一律改**中间位**（改末位可能因 base64 末位只有 4 位有效信息而假绿）。

### 两条上报通道（最容易理解错的一点）

| | `POST /api/v1/defect-images/upload` | `POST /api/v1/camera/inspection/batch-upload` |
|---|---|---|
| 地位 | **现场真正在用**，约 1.7 万条（含 TEST 相机压测，每小时清理） | 冻结契约，基本不用 |
| 表 | `defect_image_file/_box/_batch` + `camera_images` | `fact_inspection_*` + `agg_*` |
| 统计后果 | 统计接口应以它为准 | 只读 `agg_*` 的接口现场永远为 0 |

所以统计接口必须做 `defect_image_*` 兜底，响应带 `dataSource` 字段。**判定顺序是"图片事实表优先、聚合表兜底"，不是反过来** —— 反过来会被 `agg_*` 里的孤儿行（已删产线的残留）骗过，出现"筛选后比不筛选还多"。孤儿行由 `purgeOrphanAggregationRows()` 在日聚合重建后清理。

`product_detection_history` 实测 0 行，检测记录页必须走 `defect-images/history`。

### 统计口径必须"诚实降级"，不能静默吞筛选（2026-11-15 收口）

图片通道的 `defect_image_file/_box/_batch` **三张表都没有产品列**，物理上无法按产品过滤。
`camera_status.product_name` 看着能用，实际是**心跳当前快照、无历史** —— 拿它 join 历史图片行
等于用今天的在制品解释上周的缺陷，数字对不上且无法自证。

所以产品维**只能忽略，但必须显式上报**：`line-summary` 回传 `ignoredFilters:["productId"]`
+ `ignoredFilterMessage`，前端在下拉旁挂「不生效」角标。
**静默吞掉筛选是这一层最伤信任的失败模式。**

日聚合同理：源表 `agg_quality_30m` 恒空（现场不写）时，
`submitDailyAggregation` 记 **`SKIPPED`**（附原因）而不是 SUCCESS —— 源表空却记 SUCCESS
会让人以为"聚合跑过了、没加速是别的原因"。

### 产线统计日报（`/daily-report`，2026-11-17 新增）

快照表 `fact_daily_line_report`（`sql/deploy/07_daily_report.sql` +
`SchemaInitializer` 启动期幂等建表），每天 00:05（`app.daily-report.cron`）物化前一天；
**当天不入库**，查询时实时算并回传 `dataSource=REALTIME`。
端点 `/api/v1/analytics/daily-reports`：list / detail / calendar / breakdown /
regenerate(ADMIN) / export。失败落 `DAILY_REPORT_FAILED` 告警，成功自动恢复。

**缺陷率双口径**（现场实测后确立，别改反）：

- **主口径（计数）**：缺陷率(‰) = NG 计数**日增差分** ÷ 检测总数**日增差分** × 1000，
  数据源是 `camera_status.total_count / ok_count / ng_count` 的**日终快照差分**。
  首日无前日快照 → NULL；计数器被重置（差分为负）→ 也按 NULL（显示「率待积累」）。
- **辅口径（图片）**：缺陷图片数列。⚠️ 图片通道**只上报缺陷图**（每张必带缺陷框）→
  图片口径缺陷率**恒 1000‰**（分母=分子），**无区分度**，只作辅助展示。

**补算历史日不能拍计数快照**（`generateFor(date, stampCounters=false)`）：白天补算时
当前计数已含之后上传，差分必错 → 计数列留 NULL 是诚实降级，不是故障。
表上有 `snapshot_version`，改口径只影响此版本之后的日期，历史快照数字不变。

### 看板形态（`/stats/line`）

`LineAnalyticsView` 的 widget 类型共 16 种，改这个页面前先认全：
`plantOverview`（厂长总览）/ `quality` / `trend` / `defectTrend` / `defectRanking` /
`defectPareto` / `severityDistribution` / `stationRanking` / `cameraRanking` /
`stackDefectBySeverity` / `heatmap` / `shiftCompare` / `pie` / `calendar` /
`defectPivot` / `mappingExceptions`。
看板 A（缺陷分析：热力图/班次对比/环比）与看板 D（厂长日报）为 2026-11-14~15 新增。

### 内置「工厂质量看板」与产线多选（2026-11-17）

**内置看板**：产线统计首屏默认渲染代码常量 `BUILTIN_DASHBOARD`（id `builtin-quality-board`），
7 个 widget 结论优先排序（工厂总览 → 缺陷趋势按产线 → 产线排行+责任相机 → 帕累托+时段热力 →
缺陷日历）。`loadDashboards` 把它插列表首位；`loadDashboard` 命中该 id 时**不发请求**直接用常量。
内置态**只读**（禁用拖动/编辑/删除、隐藏组件库与配置面板），用户自己的模板不受影响。
「记住上次看板」开关**默认关**（`line-analytics:remember-board`）—— 每次进页先看默认看板，
保证可预期。

**产线/工位多选**：前端总是**同时**带 `lineId=lineIds[0]` 与 `lineIds`（逗号串）→
后端 `buildImageWhere` 必须取**单值 ∪ 集合**再 `IN`，只判「lineId 非空就走 =」会退化成第一条
（第一版就栽在这，靠浏览器回归抓回）。工位同理走 `workstationIds`（`appendIdFilter()` 统一处理）。
页面内相机筛选必须按**全部**所选产线过滤，并在筛选变化时清掉不属于新范围的相机
（否则 `line=B & camera=A的相机` 恒 0 条，而筛选藏在抽屉里看不出原因）。

### 相机「删除后可重加」（2026-11-16）

删除是**逻辑删除**（`camera_status.is_active=0`，行还在库里），而 `camera_status` 有物理唯一键
`uk_camera_code` → 软删行不处理的话，同编号重新新增要么被查重挡住（旧行为报「设备编号已存在」，
现场实测 DA6090850），要么撞唯一键。

正确做法是**原位复活**：同 id、`is_active=1`、保留 createTime、类型取**原值**
（★ REAL 相机删了重加**绝不能**被静默降级成 TEST，否则数据被每小时清理删掉），
`dim_camera` 由 `upsertDimCamera` 的 ON DUPLICATE KEY 自动复活（`is_deleted=0`）。
配额检查**不能跳过**（复活同样占名额）；活跃行重号仍拒绝。

### 相机身份：code-first

`camera_code` 是唯一身份（`uk_camera_code`）；`camera_name` 在**现场跨产线重名**（ZK54 与 ZK23 都有 `CV1_Cam1`）。所有层一律按 code 匹配，名称只能作为兜底且**双侧都必须唯一**，多行时拒写 + WARN。前端统一用 `frontend/src/utils/camera-identity.js`，不要在业务组件里自己拿 name 当匹配键。

连带事实：`defect_image_file.camera_id` 里存的其实是 **camera_code**，JOIN 要写 `dim_camera c ON c.camera_code = f.camera_id`。相机↔工位绑定的权威表是 `dim_camera`，`camera_status` 只是运行状态快照。

`camera_type`（`REAL` / `TEST`，默认 `TEST`）决定是否参与定时清理，两张表都有，`dim_camera` 为权威源，保护集合取两表 REAL 的并集。

**相机写端点有字段白名单**（2026-12-13 `144fbb4`）：`CameraDashboardController` 的 create/update 都会调
`stripRuntimeFields()`，把 17 个运行态/统计字段（cpu/memory/status/latestImagePath/totalCount/okCount/ngCount…）
置 null（`updateById` 默认 `NOT_NULL` 策略，null 不进 UPDATE）；`update` 额外清 `status` ——
否则编辑表单带一个 `status=RUNNING` 就能把离线相机"改"成在线，心跳停摆时永久假在线。
契约测试 `CameraWriteWhitelistTest` 钉住这两点，新增运行态列时要同步补进清理清单。

### 数据保留是两层生命周期

主表 31 天 → 按月 `INSERT…SELECT` 移到 `defect_image_*_hist_YYYYMM`（`DefectImageArchiveTask`，5000 行/批、独立事务）→ 月表 730 天整表 DROP；磁盘文件按 `{yyyyMMdd}` 目录由 cron 删 730 天。查询路由在 `DefectImageRepository.listHistoryPage`：范围全在 31 天内只查主表，否则主表 + 相关月表 `UNION ALL`。

**磁盘文件的生命周期只有一个 owner**：`cleanup-defect-images.sh`（730 天日期目录）。
`DataCleanupTask` 清 `camera_images` 时**只删库记录、不删磁盘文件** —— 该表与 `defect_image_file` 的
`image_path` 100% 重叠（同一批 jpg），Java 侧一旦顺手 `file.delete()`，记录留 730 天而文件 30 天就没了，
必然批量裂图。2026-11-07 已移除该删除循环并加回归测试（`DataCleanupTaskImageTest`），别加回来。

**缩略图/看板读的是 `camera_status.latest_image_path`，不是 `defect_image_file`**（两张表的列）。
所以任何"删测试相机图片"的清理必须在删库删盘后**同步失效指针**（`latest_image_path=NULL, last_upload_at=NULL`，
只清非保护集合）—— 2026-12-13 `cleanup-test-cameras.sh` 第 5 步补的就是这条，缺它就会让 TEST 相机
缩略图成片裂图（当时 16 台 TEST 全裂、19 台 REAL 零裂；`defect_image_upload_log` 里上万条 SUCCESS 与
`defect_image_file` 0 行脱钩）。脚本第 6 步另带 REAL 自检：行数没被误删 + 指针指向的文件真实存在，
异常记 HIGH 告警。

`sys_data_retention_policy` 表**不是孤儿表**：`SystemSettingsRepository` 有 4 处方法读写它
（查询列表 / UPDATE / `ensureTable` 建表 / 默认策略初始化）。但它**只做展示与配置记录，不驱动真实保留期** ——
真实保留期硬编码在 `DataCleanupTask`（02:00）和 `cleanup-defect-images.sh`（03:30），
所以改这张表**不会改变任何清理行为**，别以为调它就能改保留天数。
（原前端入口 `views/system/SystemSettings.vue` 已按规范 N4 删除，现无 UI 入口。）

**图片上传流水是按「条数」保留，不是按天数**（2026-12-12 改）：`defect_image_upload_log` 保留最近
**50 万条**（`app.cleanup.upload-log-keep-rows: 500000`），02:40 由 `UploadLogCleanupTask` 调
`UploadLogRepository.trimToKeepRows` 执行 —— 取第 50 万条的 `log_id` 作水位，分批 5000 行 DELETE，
单轮封顶 20 万行，直接删、不备份。
按天数留存会让库容随写入速率漂移（日均 7.4 万行，速率翻倍库就翻倍）；按条数则容量恒定。
代价：写入变快时「50 万条」覆盖的时间跨度会缩短（现在约 6~7 天），**别拿它当长期失败审计源**。
单轮封顶 20 万行不是保守 —— 一次删几十万行是长事务，会占住 undo 与行锁，把正在上传的相机一起拖慢。

### 认证与权限

| 场景 | 状态码 | reason |
|---|---|---|
| 无 token / 无效 / 过期 | 401 | `AUTHENTICATION_REQUIRED` |
| 已登录但角色不足 | 403 | `ACCESS_DENIED` |

`JwtRequestFilter` 只解析 token、不写 SecurityContext；401/403 由 `SecurityConfig` 显式配置的 entry point / denied handler 分派。白名单必须**精确到方法与路径**，禁止 `/**` 兜底（历史上匿名就能 `PUT /api/v1/system/settings` 改生产库）。只能匿名放行：3 个设备端点（心跳 / 批量上报 / 图片上传）+ 图片静态读取（`<img src>` 不带 Authorization）。

**设备端点鉴权口径不统一，勿假设一致**（2026-11-13 评审实测）：

| 端点 | 实际鉴权 |
|---|---|
| `POST /api/v1/camera/status/heartbeat` | 调 `CameraTokenVerifier`，按 `cfg_camera_token` 比对 |
| `POST /api/v1/inspection/batch-upload` | 同上 |
| `POST /api/v1/defect-images/upload` | **已修复**（2026-12-12 核实）：现调 `CameraTokenVerifier.verify(token, deviceId)`，与心跳同一口径 |

第三行**曾是已知安全缺口**（只校验 `Bearer ` 前缀、从不比对令牌，现场 4.4 万张图走这条通道），
**代码已修复**：`DefectImageController` 现走 `CameraTokenVerifier`，缺 `Authorization`/`X-Device-Id` 返回
422 `AUTH_DEVICE_UNAUTHORIZED`，令牌不匹配返回 403。修复说明见该类 46–83 行注释。

> ⚠️ **修复不等于风险消失**：默认 `camera.token.strict=false`，未在 `cfg_camera_token` 配令牌的相机
> 仍会被放行并只记 WARN。★ **令牌严格模式已于 2026-12-11 用户拍板「当前忽略、不再提示」** ——
> 现场 `cfg_camera_token` 为 0 行、39 台相机按兼容模式放行、心跳令牌 WARN 每相机 10 分钟一条，
> **均属预期状态，勿再列为待办或优化项**。代码层鉴权已修复，不要再按旧记忆推动"逐台配令牌"。
> 新增管理端点必须同改三处：`SecurityConfig` 路径规则、Controller `@PreAuthorize`、`verify.sh` 回归项。

### 告警体系（2026-12-08 起）

统一事件表 `sys_exception_event`，**五域** `SERVER / CAMERA / IMAGE / BUSINESS / SECURITY`（枚举 / DDL 注释 / 前端 tab / 测试断言四处必须同步）。改动前先读 `docs/平台告警体系规划与设计.md` 与 `docs/踩坑速查.md` §二十九。

- **铁律**：新增告警先问「被监控对象不说话时谁来报」。判定依赖对象自身上报的（心跳、上传），必须配服务端独立巡检；告警写库吞 `DataAccessException` 只记 WARN，必须另落本地文件/journal。
- **阈值真源**：`sys_alert_rule`（`09_alert_rules.sql` 初始化），yml 里的旧值仅兜底。现场改阈值走异常中心规则面板，不改代码。静默期事件照常入库，`is_silenced=1`，列表显示「静默中」。
- **已接 P0**：心跳离线（5 分钟，扫 `camera_status`）、数据断流（同时段基线 10%，样本 < 30 不判）、未建档设备（1 小时被拒 3 次）、令牌缺失（每日汇总）。失败率巡检阈值也已改为读规则表。
- **授权告警**：`LicenseCheckTask`（每小时 :05）状态变化时发 `LicenseAlertEvent` → `LicenseAlertListener` 双写旧表 `fact_anomaly_alert` + 新表 `sys_exception_event`（类型 `LICENSE_EXPIRED`，SOURCE_KEY `license`）；问题态 HIGH、`EXPIRING`（≤30 天）WARNING，恢复/续期自动关闭，同状态不重复发（见「授权（License）」段）。
- 新增 SQL 补丁必须同步 `build-release.sh` 的 `REQUIRED_SQL`（**2026-12-14 实测：01→21 共 21 份**，`sql/deploy/` 下实际文件数也是 21；此前文档写的"01→12 共 12 份""01→19 共 19 份"均已过时）；新增配置键必须同步 `installer/templates/application.yml`。

## 前端架构

### 五层分工（规范 N3）

| 层 | 位置 | 职责 | 硬上限 |
|---|---|---|---|
| 视图 | `src/views/` | 模板结构、交互绑定、调 composable / store | **600 行 / 30 个函数** |
| 组合式 | `src/composables/` | 取数编排、状态定义、派生计算、格式化 | 单文件 **300 行** |
| 纯函数 | `src/utils/` | 不依赖 Vue 的可测函数（`daily-report` / `http-error` / `page-tabs`） | — |
| 样式真源 | `styles/tokens.css` + `styles/chart-palette.js` | CSS 变量 / ECharts 常量的唯一来源 | — |
| HTTP | `src/api/*.js` | 只拼路径与参数，不写业务判断 | — |

`composables/` 现有 5 个：4 个来自日报页拆分（`DailyReportView.vue` 1074 → 567 行，模板与逻辑一行未改）——
`useDailyReport`（285，范围/月历/当日维度/取数）、`useDailyReportCells`（95，KPI/分档/环比派生）、
`useDailyReportActions`（89，补算 + 导出，写操作单独放）、`useDailyReportFilters`（88，筛选候选 + 心跳趋势）；
另 1 个 `usePageTitle.js`（统一页标题）。数量只写区间趋势，别写死。

**拆不拆 composable 的判定标准：能不能脱离组件单独写单测。** 里面一旦出现 `ref<HTMLElement>` 或
`el.value.xxx`，说明它依赖 DOM，该留在视图里。拆分时最容易犯的错是把某个函数只搬进 composable 内部作用域、
却没搬出所有调用点 —— 日报页就踩过：`errorMessage` 引用跑丢，导致**所有接口失败都不弹提示**，
而构建、单测、像素比对、浏览器回归全绿（错误分支从未被执行）。纯函数放 `utils/`，两边 import 同一实现。

### 色值三层防护（2026-12-12 收敛，别再写死颜色）

| 层 | 手段 | 拦什么 |
|---|---|---|
| 1 | `styles/tokens.css` 的 `var(--color-*)` | CSS 样式块、模板内联 |
| 2 | `styles/chart-palette.js`（tokens 的 **JS 镜像**） | ECharts / canvas 等用不了 CSS 变量的地方 |
| 3 | ESLint `no-restricted-syntax` + `tests/no-hardcoded-color.test.mjs` | 脚本块 hex、模板内联 hex、业务 js、独立 css，以及「引用了从未定义的 `--color-*`」（后者曾靠兜底值静默渲染） |

`chart-palette.js` 与 `tokens.css` **必须同值同改** —— 它是镜像不是第二份真源。改色只动这两处。
现存业务硬编码约 57 处（style 51 / template 0 / js 6），守护测试以 51 为天花板**只许降不许升**。
`main.js` 里 element-plus CSS 的引入顺序不能动，`global.css` 未被任何文件 import（死文件）。

`axios` 实例在 `utils/request.js`，`baseURL = '/api'`，所以 `api/*.js` 里写的是 `/cameras` 这种相对路径。拦截器只做认证分流，权限判定集中在 `utils/auth-redirect.js`（401 → 清 token 跳登录；403 → 仅未登录才跳，权限不足只透传提示），登录上下文存 sessionStorage `camera_login_redirect`，用后即焚。

路由里保留一批**重定向兼容桩**（`/factories`、`/lines`、`/workstations`、`/companies`、`/brands`、`/users`、`/defect-types`、`/holidays`、`/operation-logs`、`/stats/overview`、`/stats/line-dashboard`、`/system/config` 全部 redirect 到 `/system/config`；`/cameras` 则 redirect 到 `/camera-status`），
是给老链接兜底的，**不代表对应页面可用**：它们指向的历史页面 `.vue`（`FactoryList`/`LineList`/`WorkstationList`/
`CompanyList`/`BrandList`/`UserList`/`DefectTypeList`/`HolidayConfig`）**已全部删除**，别照桩去找文件、更别恢复。

2026-12-15 实测：`views/` 下约 **31** 个 `.vue`，路由引用约 **20** 个；非路由引用的主要是
报表中心的 8 个 tab 子组件（`views/report/tabs/*.vue`，由 `views/report/ReportCenterView.vue` 内嵌）、
`ConfigView` 的 2 个子组件（`system/config/ConfigImportDialog.vue`、`system/config/PageTabConfig.vue`），
以及**唯一真孤立页面 `system/OperationLog.vue`**。上一版文档记的 6 个孤立页面（`DefectTrend`/
`LineDashboard`/`ProductShiftYield`/`StatsOverview`/`SystemSettings`/`OperationLog`）已按规范 N4 清掉 5 个。
数量只写区间趋势，别写死 —— 每轮重构都会动它。

`/cameras` 是另一类桩：**2026-12-12 起「相机清单」整表并入「相机在线」**（`/camera-status`，
`views/camera/CameraStatusView.vue` + `useCameraStatusTable.js`），`/cameras` 带着原 query 重定向到
`/camera-status`，`/cameras/:id` 仍是可编辑的相机详情。`views/camera/` 现只有这三件，`CameraList.vue` 已删。
页面列口径：TEST 相机不混入产能/容量、无图时显示「不存图」而非「暂无」（真实无图才是「暂无」）。

`vite.config.js` 里 element-plus 的 alias **必须精确匹配到 `node_modules/element-plus/lib/index.js`**（CJS 完整入口），配合 `optimizeDeps.include`；配错则 `ElMessage` / `ElMessageBox` 解析成 `undefined`，构建不报错、运行全站弹窗静默失效（表现为"点删除没反应"）。`elementPlusGuard()` 插件就是把这个坑提前到构建期。

`utils/resource-version.js` 负责部署后旧标签页自愈：Vite chunk 名带内容哈希，每次构建全改名，旧标签页懒加载 404 会让 vue-router 导航**静默中断**（URL 不变、无请求）。它轮询版本并自动刷新一次；`build-release.sh` 另外保留最近 3 个版本 chunk（`KEEP_STATIC_VERSIONS`）。

## 改动落点速查

| 要改什么 | 往哪写 |
|---|---|
| 新增/修改 HTTP 端点 | `com.wms.<域>/api/*Controller.java` + `@PreAuthorize`；同时在 `SecurityConfig` 与 `installer/linux/scripts/verify.sh` 补回归项 |
| 新增配置项 | **两份 `application.yml` 同时改**（`fact-product/src/main/resources/` + `installer/templates/`），改完跑 `python3 installer/linux/scripts/check_config_parity.py`。Spring 外部配置按 key 合并，漏改一边 = 现场改了不生效且两边都不报错 |
| 新增/改计划任务 | `infra/task/`，cron 用 `${app.xxx.cron:默认值}` 形式，别硬编码；**必须在所有 `return` 之前调 `TaskHeartbeatPort.touch(key)`**（`@Autowired(required=false)` 注入，归档任务放 try 外），新 key 同步登记 `TaskStaleWatchTask.EXPECTED_MINUTES` —— `frontend/tests/task-heartbeat-coverage.test.mjs` 会对"每个 `@Scheduled` 类是否上报"和"每个登记键是否真有上报"各断言一次（豁免仅 `TaskStaleWatch` 自监视与 `ServerMetricsServiceImpl` 5s 高频）。漏报 = `npm test` 红。另外改 `install.sh` 的**生成模板**还不够 —— 已经在跑的那台机器上 `/etc/cron.d/*` 不会自动更新，必须同时重写现场文件，否则跑的还是旧副本（现场踩着过：磁盘巡检一直监控的是系统盘） |
| 新增查询/写入 SQL | `com.wms.<域>/infra/repository/`（表属哪个域就放哪个域，跟调用方无关） |
| 新增 MyBatis 查询 | `com.wms.<域>/infra/mapper/` + `resources/mapper/*.xml`（XML 优先于 `@Select`，id 不得与 BaseMapper 方法重名） |
| 跨域取数 | 消费方定义端口接口 → 提供方 `app/` 下写 Adapter；或走 `ApplicationEvent` |
| 前端新页面 | `views/` + `router/index.js` + `api/*.js`；视图超 **600 行 / 30 个函数**就把取数编排与派生计算拆进 `composables/`（规范 N3）。日期与相机身份一律用 `utils/` 公共函数，别在视图里手写 `new Date(...)` 或拼设备码 |
| 前端配色 | CSS/模板用 `styles/tokens.css` 的 `var(--color-*)`；ECharts/canvas 用 `styles/chart-palette.js` 常量；**两处同值改**。禁止 hex 字面量（ESLint `no-restricted-syntax` 已设 error，`tests/no-hardcoded-color.test.mjs` 兜模板/样式块/未定义变量）。改完跑像素比对 |
| 表结构变更 | `sql/deploy/` 新增 `0X_*.sql`（不改已发布的 01~05），并在对应域 Repository 的 `ensureXxx`（`ensureColumn` / `ensureSchemaFull`）里做幂等补列/补索引 —— `init/SchemaInitializer` 启动期统一调度，失败只记 ERROR 不阻断启动 |
| 授权相关 | 后端 `shared/license/`（签发与校验）+ `system/api/LicenseController` + `LicenseGuardInterceptor` + `system/infra/task/LicenseCheckTask` + `analytics/app/listener/LicenseAlertListener`；前端 `stores/license.js` + `utils/license-lock.js` + `components/LicenseLock.vue` + `views/system/LicenseView.vue`。授权**文件**路径必须落在 `${app.home}/data/` 下且应用用户可写；改锁定口径时路由守卫与 `App.vue` 共用 `utils/license-lock.js` 的同一纯函数，别各判各的 |
| 统计页 / 看板 | `analytics/api/LineAnalyticsController` + `analytics/infra/repository/LineAnalyticsQueryRepository` + 前端 `views/stats/LineAnalyticsView.vue`；**9 个数据块**（KPI/趋势/排行/工位/相机/透视/严重度/热力图/班次）同源，改一处要确认其余没串源。查询编排已下沉 `analytics/app/LineAnalyticsQueryService`（Controller 2354 → 1027 行），改 SQL 先看 Service |
| 统计对比 Tab | `analytics/api/StatsCompareController`（参数校验 + 多指标投影）+ `analytics/infra/repository/StatsCompareRepository`（时间桶生成、`maxBuckets` 粒度上限、聚合表快照）+ 前端 `views/stats/StatsCompareView.vue`。三条口径别搞反：**合并 = 按对象叠加求和**、**单独 = 同轴并排不叠加**、**比率类永不叠加**（合并比率的正确算法是 Σ分子÷Σ分母，归汇总卡，图上叠不出来）。时间维度的六个按钮永不置灰，点哪个就把区间重置成它的默认跨度（见 `DEFAULT_SPAN`），跨度过 400 天由 `normalizeRange()` 自愈 |
| 报表中心（2026-12-12） | 后端 `analytics/report/`（`ReportCenterController` + `ReportCenterRepository` + `ReportSnapshotRepository` + `ReportSnapshotTask`），DDL 见 `20_report_center.sql`（4 张表 + 「已锁快照不可变」BEFORE UPDATE 触发器）；前端 `views/report/ReportCenterView.vue` + `views/report/tabs/` 下 8 个 tab（`overview/daily/monthly/line/station/defect/compare/gov`）。**锁版快照不可改**，改报表口径只影响新生成的快照；页签显隐走 `21_report_center_tab.sql`（`is_visible=0`，不删行） |
| 页面页签显隐（2026-12-11） | 表 `sys_page_tab`（`14_page_tab.sql`，另 `18_stats_compare_tab.sql` / `21_report_center_tab.sql` 插入新页签），后端 `system/api/PageTabController`（`GET /api/v1/system/page-tabs`、`PUT /{tabKey}` 仅 ADMIN）+ `system/infra/repository/PageTabRepository`（启动期挂 `SchemaInitializer`）；前端 `utils/page-tabs.js`（图标白名单）/ `api/page-tab.js` / `utils/page-tab-admin.js` / `views/system/config/PageTabConfig.vue` + `stores/user.js`。**改库后须重新登录才生效**（登录时拉一次并缓存到 `localStorage`）；隐藏用 `is_visible=0` 别 DELETE（重启按种子补回）；`icon_key` 只认白名单，绝不拼进 HTML（存储型 XSS）。表空回退前端 `DEFAULT_PAGE_TABS`（现 7 个：产线总览/相机在线/图片记录/报表中心/异常告警/系统运行/授权管理），全隐藏才是真空；后端 `seed()` 种子也是 7 个但构成不同，两侧刻意解耦。详见速查 §32 / 运维手册 §11 |

## 改代码前必须知道的纪律

- **SQL 逐字搬运**：重构 / 搬包时 SQL 文本与参数拼接方式原样保留。但"文本一致"不等于"SQL 正确" —— 搬迁曾忠实保留 `w.station_id`（实为 `w.workstation_id`）的既有 bug，文本比对抓不到，要用 `docs/scripts/check_sql_columns.py`（information_schema 反查）静态校验列名。
- **异常语义不要顺手优化**：`countOrZero` 吞异常返回 0、`ensureColumn` 只记 WARN、`insertAnomalyAlert` 只 catch `DataAccessException`、`line_id` 空写 0 而非 NULL —— 都是有意的。
- **写操作超过 5 个参数用 DTO**（如 19 列的 `CameraDefectMappingRow`），否则位置参数错位。
- **Controller 出口尽量不用裸 `Map<String,Object>`**：**2026-12-14 实测 99 处**
  （25 个 Controller 共 98 处 + `ServerMetricsVO` 1 处；`LineAnalyticsController` 16 / `DailyReportController` 13 /
  `ReportCenterController` 11 居前）。⚠️ **没有自动门禁**：`ArchitectureTest` 只冻结「跨域 infra 依赖」与
  「Controller 持有基础设施」，**没有裸 Map 冻结集**，CI 也无此项（规范 N2 §5 已于 2026-12-14 更正；
  此前"87 处冻结在 ArchitectureTest、新增即 fail"的说法与代码不符）。当前新增裸 Map 全靠评审自律。
  ①新增接口一律返回具名 DTO/VO；②改到旧接口时顺手 DTO 化（改哪个动哪个）；
  ③**未被触碰的接口保持原样**，不要顺手"全量 DTO 化"。
  理由：裸 Map 的字段名没有编译期约束，前端 `res.data.xxx` 拼错时后端毫无感知，只表现为"某个数字不显示"。
  DTO 化时字段名必须与前端现有取值**逐字一致**（含拼写错误，如既有 `totalCount` 就不要改成 `count`）。
  每处改造要录前后接口快照比对结构（`api_snapshot.py` + `compare_structure.py`，比键路径不比值）。完整规则见规范 N2。
- **SQL 按表所属域下沉**，不是按调用方分置：device 的 Service 查 `sys_system_setting`，SQL 仍放 system 域 Repository。
- **前端产物不双份入库**：`static/` 已出库，`frontend/dist` 才是唯一产物源。需要手工同步时用 `sync_static_keep_legacy.py`（**只补不删**）；`sync_static.py` 会删旧 chunk，正是"部署后旧页面点不动"的根因。别整目录 `rm -rf static`。打包走 `build-release.sh`，它独占版本链逻辑。
- **构建前清空 `dist/assets`**：`vite build` 默认不清理输出目录，会混入上次的旧 chunk。
- **shell / sql / py / yml 一律 LF**（`.gitattributes` 强制；`*.sh/*.py/*.sql/*.service/*.timer/*.yml` 均 `eol=lf`）。CRLF 传到 Linux 会报 `set: pipefail: invalid option name`，整条部署链直接失败。
  ★ **CRLF 是"隐形"的**：index 存 LF、工作区被编辑器改成 CRLF 时，git 归一化后认为"无改动"，`git status` 不报。所以不能靠 git 状态判断，要显式查：`python -c "print(b'\r\n' in open('x.sh','rb').read())"`，或直接跑 `build-release.sh`——它打包前会扫 `scripts/*.sh|*.py`、`config/*.yml`、`systemd/*`，命中即 `die`。2026-12-14 实测 `cleanup-test-cameras.sh` / `build-release.sh` / `templates/application.yml` 三个全是 CRLF。
- **`dist/app/VERSION` 是版本真源**：`build-release.sh` 打包时写入（版本号/构建时间/分支/commit/jar sha256），`install.sh` 装 jar 时一并装到 `/main/app/dist/app/VERSION`，`service.sh version` 直接读取。**没有它现场回答不了"装的是哪个 commit"**——`verify.sh` 3b-4 会报"缺 app/VERSION"。
- **配置与密钥分离**：唯一密钥源 `/etc/default/camera-detection`（640 root），systemd `EnvironmentFile` 注入。占位符写成 `${MYSQL_PASSWORD}`，**绝不能带空默认值** —— 带空默认值是"服务 active 但业务全错"，无默认值才会启动即报 `Could not resolve placeholder`。生产还须显式覆盖 `mybatis-plus.configuration.log-impl=Slf4jImpl` 与 `logging.level.com.wms.mapper=INFO`。
- **统一布局的唯一根是 `/main/app`**（2026-11-11 现场迁移）：`dist`（程序）/`data`（mysql、images、uploads、backup）/`logs`/`run`/`tmp`/`backup` 分列其下。
  `/main` 是**数据盘挂载点**（500G xfs），fstab 用 UUID 且**绝不加 nofail**，两个 systemd unit 带 `RequiresMountsFor=/main`。
  三个旧路径是 symlink **不能拆**（库内历史 `image_path` 靠它兜底）：`/opt/camera-detection-system`→`dist`、
  `/var/lib/camera-detection-system`→`/main/app`、`/data/camera-detection`→`/main/app/data`。
  改动图片路径必须同步 systemd `ReadWritePaths`。迁移坑见速查 §十四。
- **改脚本模板 ≠ 改现场**：已经在跑的那台机器上 `/etc/cron.d/*` 不会跟着模板更新。
  涉及 cron / systemd 单元的改动，必须**同时重写现场文件**再重启（速查 §十八）。
- **测试数据只用 `ZZTEST*` 前缀**，验证后清理；现场（杭州临平二期）数据一律不得动。
- **磁盘图片文件只有一个删除者**：`cleanup-defect-images.sh`（730 天日期目录）。`DataCleanupTask` 清 `camera_images` **只删行、不删文件** —— 两表 `image_path` 完全重叠，Java 侧删文件会让「记录留 730 天、文件 30 天消失」直接裂图。测试相机清理脚本另有三道防误删防线（双表 OR 保护集 / 保护集为空即中止 / 单轮超阈值即中止），改脚本时必须保留。
- **脚本的「先删库后删盘」只适用于 shell 侧同类清理**：`cleanup-defect-images.sh` 删库记录 → 删磁盘文件；反过来会留「库有行、盘无文件」的裂图。Java 侧不再有这个顺序问题（不碰文件）。
- **同名脚本只有一份**：`installer/linux/scripts/` 是唯一真源，`docs/scripts/` **不留任何副本**。
  2026-11-12 删除了 `jar_manifest.py`、`prune_legacy_chunks.py`、`recover_legacy_chunks.py` 三份
  与 installer 逐字节一致的副本 —— 本仓库栽过「副本漂移、测的是旧版」，而增量部署正确性
  直接依赖 `jar_manifest.py`。**不要再往 `docs/scripts/` 拷第二份。**
  脚本改名同理以 installer 为准：测试相机清理脚本现名 `cleanup-test-cameras.sh`。
- **H1–H4 高危修复的三份契约测试别删、别绕过**（2026-11-24 深度评审，已随 `8f2eca3` 提交，根因见速查 §27）：
  `CameraImagePathTraversalTest`（设备图片上传路径遍历：`sanitizePathSegment` 白名单 + `normalize()` 后 `startsWith(root)` 边界校验 + 扩展名白名单；
  permitAll 端点尤其不能省）、`LastInsertIdTransactionContractTest`（反射冻结所有「INSERT 后取 `LAST_INSERT_ID()`」方法清单，
  新增同类方法必须同步加 `@Transactional` 并更新清单 —— 连接级状态，无事务会并发串号）、
  `SoftDeletedCameraDimensionTest`（统计 SQL 的 `JOIN dim_camera` 放 `IFNULL(c.is_deleted,0)=0` 在 **ON** 保持 LEFT JOIN 语义，
  SQL 路径与 fast 路径必须一起改，否则口径分裂）。改这几处前先读速查 §27，别只见木不见林。
- **清理脚本「先库后盘」**：`cleanup-defect-images.sh` 的 DB 步骤（camera_images 清理 / `--purge-db`）成功后才删磁盘日目录；
  DB 失败保留磁盘文件并 exit 2（cron 可见、下一轮重试）—— 反过来会留「有记录无文件」裂图。H4 已修，勿回退（速查 §27.4）。

## 验证顺序（每轮改动照此走）

`mvn test` → 打包 → 部署 → `verify.sh` 全绿（2026-12-12 现场实测 63 项）→ **交付验收再跑 `verify.sh --delivery`（追加 4 项授权断言：状态 VALID / 载荷字段齐全 / 绑定机器码与本机一致 / 机器码非通配符）** → 接口快照键结构 diff（`api_snapshot.py` + `compare_structure.py`，比键路径不比值）→ 写接口业务回归 → 浏览器回归（`docs/scripts/verify_*_browser.cjs`，登录必须用 `browser-helper.cjs`）→ **动了样式/拆了组件则加跑像素比对（`snapshot_pages.cjs` + `diff_shots.py`，阈值 0.05%）** → 清理测试数据。

> 项数以脚本实际输出为准，别在文档里写死（历史上 45/49 都随版本变过）。`--delivery` 是 LIC-10 授权交付自检，
> 只在真交付验收时跑 —— 测试机授权是 TRIAL/MISSING 会被判失败，属预期。

碰到对应区域时额外跑回归脚本，别靠肉眼：

| 改动区域 | 回归脚本 |
|---|---|
| 清理脚本 / `camera_type` 判定 | `docs/scripts/test_cleanup_protect_set.sh`、`docs/scripts/verify_camera_type_guards.sh` |
| 测试相机清理脚本本身 | `installer/linux/scripts/cleanup-test-cameras.sh`（**唯一真源**在 installer，`docs/scripts/` 不留副本；现为 1→6 步：保护集 → 统计 → 删库 → 删盘 → **4b 清 TEST 上报数据** → **5 失效 `camera_status` 指针** → **6 REAL 自检**，汇总行含 `pointer= heartbeat= uploadLog= event=`） |
| 前端 API 路径 | `docs/scripts/probe_api_paths.sh`（防 `/users` vs `/api/user` 这类断裂） |
| SQL 列名 | `docs/scripts/check_sql_columns.py`（information_schema 反查） |
| 实体类 ↔ DDL 一致性 | `docs/scripts/check_entity_vs_ddl.py` |
| 旧路径残留（统一布局迁移后） | `docs/scripts/check_legacy_paths.py` |
| 文档链接有效性 | `docs/scripts/check_doc_links.py` |
| 在线/离线依赖清单对账 | `installer/linux/scripts/check_offline_parity.py`（改 `deploy.sh`/deb 清单后必跑，已接入 CI） |
| 配置双文件对账 | `installer/linux/scripts/check_config_parity.py`（改 `application.yml` 后必跑） |
| 老 chunk / 旧标签页 | `installer/linux/scripts/recover_legacy_chunks.py`、`prune_legacy_chunks.py` |
| 相机状态页 / 相机类型 | `docs/scripts/verify_camera_status_browser.cjs`、`verify_camera_type_browser.cjs`、`verify_camera_kpi_browser.cjs` |
| 相机在线两页合并后 / 口径 | `docs/scripts/verify_merged_camera_page.cjs`（含表头↔表体溢出判定，body 与 header 都要查）、`verify_camera_caliber.cjs` |
| 产线统计页 / 看板 A·D | `docs/scripts/verify_line_analytics_browser.cjs`、`verify_board_ad_browser.cjs` |
| 授权 / 登录 | `docs/scripts/verify_license_browser.cjs`、`verify_login_flow_browser.cjs` |
| 产线统计日报 | `docs/scripts/verify_daily_report_browser.cjs` |
| 产线多选（并集/竞态） | `docs/scripts/verify_line_multi_browser.cjs` |
| 统计对比页（多维度/多图表/合并-单独/时间维度自愈） | `docs/scripts/verify_stats_compare_browser.cjs`（40 项） |
| **视觉回归**（拆组件、改样式、收敛色值后必跑） | `docs/scripts/snapshot_pages.cjs` 出图 + `docs/scripts/diff_shots.py` 比对，阈值 **0.05%**；功能回归全绿也替代不了它 |
| 产线统计复核 | `docs/scripts/review_line_analytics.cjs` |

浏览器回归脚本统一用 `docs/scripts/browser-helper.cjs` 的 `login()` 登录（自己拼输入框会因
Element Plus 的 value 绑定与 password 类型输入静默失效）。

`verify.sh` 必须 **root + 正确 `VERIFY_PASSWORD`**，否则会有一批项误报失败；
统一布局与老布局的项数不同，**以脚本实际输出为准**（不要在文档里写死数字）。

## 文档地图

完整索引与「什么问题查哪份」见 `docs/README.md`。这里只列改代码时**必看**的几份：

| 文档 | 什么时候看 |
|---|---|
| `docs/产品交付与部署场景说明.md` | **单份交付总览**（2026-11-24）：交付物清单、6 种部署场景矩阵与决策树、各场景命令、部署前硬性前置、验收 DoD、授权与回滚。给客户讲交付方案、判断该用哪种部署时先看这份 |
| `docs/交付件体系与端到端交付流程.md` | 立项、发版、验收时：阶段门禁 S0～S8、RACI、命令序列、DoD、10 个模板 |
| `docs/待拍板事项澄清与推荐方案.md` | **决策单**（12 项待拍板）：证据 / 选项 / 推荐 / 执行批次。要拍板或理解"为什么这样设计"时看它 |
| `docs/需求PRD.md` | **全项目需求总纲**：功能需求 10 域 130 条、数据口径与指标公式、非功能指标、**需求→实现→验证追溯矩阵**、明确不做与遗留待办。想知道"这系统要什么、做到哪一步"看它 |
| `docs/踩坑速查.md` | **改任何东西之前**；**42 节**真实事故与根因（逐节累加，编号只增不改；§27 = H1–H4 高危修复四坑，§28 = 逻辑删产线撞唯一键复活；§29–§39 覆盖告警自检自报、加载慢排查、页签配置化、告警解除唯一键、统计对比、心跳裁剪、字段双语义等近期事故；§40 = 交付包三类"检查器看不见"的缺陷；§41 = 覆盖安装断在写配置之前） |
| `docs/架构说明.md` | 分层规则、依赖铁律、关键机制（本文件 §后端架构 的精简版来源） |
| `docs/部署与运维手册.md` | 安装、增量/全量升级、备份恢复、故障排查 |
| `docs/相机设备接口协议.md` | 改设备端接口 / 鉴权；§8.3 记着三个缺口，**其中缺口 1（图片上传鉴权）已于 2026-12-12 核实为已修复**，缺口 2/3 仍在 |

**四份强制规范（N1–N4）—— 动手前先认领自己碰到的那一条**：

| 规范 | 管什么 | 违反的典型后果 |
|---|---|---|
| `docs/规范-后端分层职责.md`（N1） | 四层职责矩阵、规模上限、**铁律④**（Controller 不碰调度/并发/事务）、事务只开在 `app` 层 | Controller 挂 `@Scheduled`；`@Transactional` 标在 Controller 上，把本该独立的多次写绑成一个原子操作 |
| `docs/规范-响应契约.md`（N2） | 禁裸 Map、DTO/VO 命名与落点、字段名与前端逐字一致、**99 处存量清单（2026-12-14 实测，无自动门禁）** | 前端 `res.data.xxx` 拼错后端毫无感知，页面只表现为"某个数字不显示" |
| `docs/规范-前端分层职责.md`（N3） | 五层矩阵、composables 拆分标准、600/300 行上限、`no-undef` 门禁范围、色值三层防护 | 视图涨到千行；纯函数藏在 composable 内部作用域（日报页 `errorMessage` 就是这样跑丢、错误提示全失效） |
| `docs/规范-死代码治理.md`（N4） | 四步判定、路由桩规则、SQL 唯一真源、**删前先证零引用** | 恢复已删的孤立页面；`docs/scripts/` 留第二份脚本副本，测的却是旧版 |

其余：`docs/模块设计.md`（每域类清单）、`docs/接口文档.md`（端点清单，`gen_api_doc.py` 生成勿手改）、
`docs/配置项清单.md`、`docs/使用说明.md`、`docs/服务器授权设计.md`、`docs/服务器文件布局.md`、
`docs/scripts/README.md`（脚本索引）。

**写新需求/改需求时的规矩**：新需求的编号域前缀已在 `docs/需求PRD.md` §0.1 约定
（`DEV`/`CFG`/`STAT`/`RPT`/`IMG`/`ALM`/`GOV`/`MON`/`LIC`/`IAM`/`TODO`），
**编号只增不改**（历史条目不回收），便于跨文档引用。

**`docs/archive/` 下的任何文档都不要拿来做依据** —— 那是历史评审过程记录，结论多已被推翻，其中的数字不可信。
