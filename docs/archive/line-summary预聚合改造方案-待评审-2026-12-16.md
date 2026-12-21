# line-summary 全量 JOIN 慢查询改造方案（待评审）

> 状态：**方案评审稿，未实施**。依据：2026-12-16 双机只读排查（见 `docs/archive/双机运行现状与性能排查-2026-12-16.md`）与代码现状核对。
> 评审要点：是否认可 §3 的分层路线（尤其第 2 层「长窗走预聚合」的口径边界），以及第 0 层缓存新鲜度从 60s→5min 是否可接受。

## 1. 结论先行

| 项 | 内容 |
|---|---|
| 问题 | 72 生产机 line-summary 冷查询单次扫 **106.9 万行 / 返 53.4 万行**，avg 3.2 s、峰值 24 s，且随图片总量线性恶化（12-14 为 2466 ms/77 万行） |
| **真正放大器** | 不是用户查的窗口大，而是**日历块固定拉近 30 天窗** → 查"今天"也把取数起点拉到 30 天前 → 一次全量 JOIN 拉回几乎整库。冷查成本与窗口无关、只与总行数有关 |
| 次要放大器 | 60 s 缓存 + 55 s 预热 → 约每 30 s 一次冷查；box 表行乘法（每图约 1 框） |
| 数据基础 | `agg_stats_*` 预聚合表健康：水位到 2026-12-15（T-1）、覆盖 11-10~12-15 共 34 天 / 27 台相机，`agg_stats_defect_day` 累计 defect_count 58 万 ≈ 明细 59.5 万，**长窗走预聚合具备数据条件** |
| 建议路线 | 分 4 层：第 0 层配置兜底（最快）→ 第 1 层拆查询（精准、主推）→ 第 2 层长窗走预聚合（架构级、需口径评审）→ 配套设备治理 |
| 源头 | 12-15 单日 16.8 万张中 `DB0161700` 单台 14.4 万张（凌晨 0–6 点集中、每图恰好 1 框且全 HIGH），问题在设备侧，须并行核查 |

## 2. 现状与证据

### 2.1 慢查询画像（performance_schema，72，服务已运行约 18 h）

| # | 次数 | 平均 | 最大 | 扫描行/次 | 返回行/次 | SQL |
|---|---|---|---|---|---|---|
| 1 | 5,524 | **3205 ms** | **24148 ms** | 1,068,625 | 534,313 | `defect_image_file f LEFT JOIN defect_image_box b ON b.image_id=f.image_id WHERE f.capture_time BETWEEN ? AND ?` |
| 2 | 15,779 | 474 ms | 2621 ms | 430,019 | 4 | 缺陷类型分布（长窗） |
| 3 | 63,127 | 81 ms | 1899 ms | 74,074 | 1 | 缺陷类型分布（带 line 过滤） |

头号 SQL 即 `fetchImageBoxRows`（`LineAnalyticsQueryRepository` L489-509）。命中缓存 7–10 ms，过期首跳约 4 s。

### 2.2 代码链路

| 位置 | 现状 |
|---|---|
| `DefectImageSummaryFastAggregator.build()` L105-118 | 取数窗口 = 主窗 ∪ **日历窗（近 30 天）** ∪ 环比窗；`loadStart` 取三者最早 → 拉全库 |
| `fetchImageBoxRows()` L489-509 | 一条 SQL `SELECT f.*,b.* LEFT JOIN ... BETWEEN start AND end`，一次拉回全部展平行进 JVM |
| 12 个数据块 | KPI / 趋势 / 日历 / 缺陷排行 / 工位排行 / 相机排行 / 透视 / 严重度分布 / 热力图 / 班次对比 + 环比 + ignoredFilters，全在内存聚合 |
| 缓存与预热 | `SUMMARY_CACHE_TTL_MS=60s`、`SUMMARY_WARMUP_INTERVAL_MS=55s`、`...AFTER_SECOND=45`，在 `LineAnalyticsController` 与 `LineAnalyticsQueryService` **各有一份常量，须同步** |
| 开关与回退 | `analytics.image-summary-fast` 开关；主窗无图返回 null → 回退 SQL 路径（含聚合表兜底）；异常 → 回退 SQL 路径 |

### 2.3 预聚合数据基础（现场实测）

| 表 | 水位 | 行数 | 说明 |
|---|---|---|---|
| `agg_stats_quality_30m` | 2026-12-15 23:30 | 18,191 | 30 分钟粒度，含 hour 信息 |
| `agg_stats_defect_30m` | 2026-12-15 23:30 | 22,610 | 含 defect_type/severity |
| `agg_stats_quality_day` | 2026-12-15 | 1,068 | 日粒度 |
| `agg_stats_defect_day` | 2026-12-15 | 2,836 | 累计 defect_count 58 万；覆盖 27 相机 / 34 天 |

`StatsRollupTask` 每天 02:45（错开备份/清理/归档/上传流水），T-1 全天 + 近 3 天滚动重算，按单日分块。周/月表由日表上卷。`stats_rollup_job` 近期全部 SUCCESS。

> 注意：代码里存在**两套**聚合表体系——`buildSummary` 兜底分支用的是**旧** `agg_quality_*`/`agg_defect_type_*`（现场仅剩 5 条孤儿行），健康的是 `StatsRollupTask` 维护的**新** `agg_stats_*`。本方案的长窗改造应走新体系，不能复用旧分支。

## 3. 改造路线（4 层，按投入产出排序）

### 第 0 层｜配置兜底：缓存 TTL 60s → 5min　风险：low

- **做法**：`SUMMARY_CACHE_TTL_MS` 由 60s 提到 300s，预热间隔同步放宽（如 285s，保持 TTL 内预热节奏）。两处常量（`LineAnalyticsController` L123、`LineAnalyticsQueryService` L52）必须同步。
- **效果**：冷查频率从约每 30 s 一次降到约每 2.5–5 min 一次，**24 s 尖峰出现频次降低 5–10 倍**，单次耗时不变。
- **代价**：看板数据新鲜度 1 min → 5 min。需产品/现场确认可接受。
- **落地**：配置级改动，走增量包即可，无口径风险；可本周先上，立即缓解尖峰。

### 第 1 层｜拆查询：日历块独立轻量取数（主推）　风险：medium

- **根因直击**：日历块固定近 30 天窗，污染了主查询的 `loadStart`。把日历数据从同一个大 JOIN 中拆出来。
- **做法**：
  1. 主查询 `fetchImageBoxRows` 的窗口改为 **主窗 ∪ 环比窗**，去掉日历窗 → 查"今天"只拉今天（1–3 万行）；
  2. 新增一条轻量日历 SQL，只扫 `defect_image_file`（**不 JOIN box**），按天聚合返回约 30 行：
     `SELECT DATE(capture_time) day, COUNT(*) imageCount, SUM(defect_count) defectCount, COUNT(DISTINCT camera_id) cameraCount FROM defect_image_file WHERE capture_time BETWEEN calStart AND end [+ cam/shift/defectType 筛选] GROUP BY day`；
  3. `buildDailyCalendar()` 改消费这条结果；`DISTINCT camera_id`、`defectType EXISTS` 筛选在 SQL 侧保持与现内存谓词等价。
- **效果**：冷查从"拉全库 53 万行"降为"拉主窗 1–3 万行 + 日历轻量 30 行"，预期 3.2 s → **<1 s**；且不改变任何 KPI/排行/热力图口径。
- **口径对齐**：沿用 2026-11-21 的 13 case 现场基线逐字节比对；确认 R-1/R-2 终态（热力图/班次对比仍返回全量，不受影响）。

### 第 2 层｜长窗走预聚合：>7 天用 `agg_stats_*`　风险：high（需口径评审）

- **做法**：窗口跨度 >7 天（或用户选"近 30 天"）时，历史自然日部分走 `agg_stats_quality_day` / `agg_stats_defect_day`（及 30m 表取 hour），今天与自然日边界走明细短窗，合并结果。
- **可覆盖块**：KPI 的 defectCount/imageCount/cameraCount（quality_day）、按天趋势与日历（day 表）、缺陷排行/透视/严重度（defect_day 的 defect_type/severity/defect_count）、热力图 hour 粒度（defect_30m 的 time_bucket）。
- **必须澄清的口径缺口**（评审重点）：
  | 缺口 | 说明 |
  |---|---|
  | 自然日边界 | day 表按自然日，用户窗口可能是 14:00~次日 14:00，边界须用明细补齐 |
  | 今天数据 | 预聚合水位到 T-1，今天必须走明细 |
  | effectiveDefectType | 预聚合存 `box.defect_type` 原文，主块用的是 defectTypeId 映射后的现场上报名，映射需单独处理 |
  | 良率 | 图片通道本就 `yieldRateAvailable=false`，与预聚合口径一致，无需补 |
  | 相机口径 | 预聚合按 `dim_camera.camera_id`（数字 ID），fast 路径按 `camera_code`，须确认同一相机对齐 |
- **不覆盖时回退**：预聚合水位落后 / 表缺失 / 口径不满足 → 回退第 1 层明细路径（不回退旧 `agg_*`）。

### 配套｜设备侧治理（与改造并行）　风险：low

`DB0161700` 画像：

| 维度 | 实测 |
|---|---|
| 12-15 图片 | 143,747 张（占当日全库 85%），集中在 00:00–06:00（03–05 点每小时 2.5 万） |
| 内容特征 | 每图**恰好 1 框且全 HIGH**；缺陷类型仅"弹性腰围异常"96,269 + "芯体折角"47,211 + "接头"267 |
| 上传批次 | 3,024 批，00:04–22:46 持续；心跳 1,382 条全天在线 |
| 历史劣迹 | 12-10 批量上传 1 字节坏图被隔离，3,512 个文件均来自该设备 |
| 建档状态 | 11-30 巡检补建档，备注"待现场确认"，暂挂 ZK54/CV13 工位 |

判定：**批量补传 / 压测 / 固件异常特征明显，非正常产线节奏**，是慢查询恶化的直接推手。需现场核查该相机是否返修后补传历史图、或误触发批量上报。**此项不属代码缺陷，不改服务端。**

## 4. 风险与回滚

| 层级 | 风险等级 | 主要风险 | 回滚方式 |
|---|---|---|---|
| 第 0 层 | low | 数据新鲜度 1→5 min | 改回常量值，重新出增量包 |
| 第 1 层 | medium | 日历块筛选语义（cam/shift/defectType）与内存谓词不等价 → 日历数字漂移 | 开关 `analytics.image-summary-fast` 保留 SQL 路径兜底；新增日历 SQL 加特性开关，异常即回落 |
| 第 2 层 | high | 12 块口径错位（边界/映射/相机口径）→ 看板数字错误 | 分层开关，长窗分支可单独关闭，默认关闭直到基线比对全绿 |

**通用纪律**：新增/改动端点须确认 `SecurityConfig`/`@PreAuthorize`/`verify.sh` 不受影响；改前端才需 vite build，纯后端走 `jar_manifest.py make-update` 增量包；发版显式 `JAVA_HOME=jdk1.8.0_333`；部署前做全量 classes CRC 比对；现场 verify.sh 以 PASS/FAIL 汇总为准。

## 5. 验证计划

1. **口径基线**：沿用 13 case 现场逐字节比对（fast 结果 vs SQL 路径），新增"长窗走预聚合"独立 case 集；热力图/班次对比确认 R-1/R-2 终态仍全量返回、`truncated=false`。
2. **性能**：`performance_schema` digest 头号 SQL 的 avg/max/扫描行数——目标 avg <1 s、扫描行 <3 万、24 s 尖峰消失；缓存命中率与 TTL 调整前后对比。
3. **回归**：`mvn -B test`（含 ArchUnit）→ 打包 → 部署 → `verify.sh` → 看板浏览器回归（`verify_*_browser.cjs`）→ 清测试数据。
4. **设备治理验证**：核查 DB0161700 后，观察次日单日图片量是否回落到 1–3 万区间。

## 6. 排期建议

| 阶段 | 内容 | 依赖 |
|---|---|---|
| 立即 | 第 0 层 TTL 兜底 + 设备侧核查 DB0161700 | 产品确认新鲜度 5 min 可接受 |
| 下一迭代 | 第 1 层拆查询（主推），含单测 + 13 case 基线比对 | 第 0 层上线观察 |
| 评审后立项 | 第 2 层长窗走预聚合 | §3 口径缺口逐项拍板 + 预聚合水位监控到位 |

> 结论：**先做第 0 层止血 + 设备治理**，再以第 1 层作为主改造（精准、口径风险可控）；第 2 层收益最大但口径复杂，建议单独立项评审后再动。
