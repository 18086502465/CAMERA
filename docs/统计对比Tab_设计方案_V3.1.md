# 统计对比 Tab 设计方案 V3.1

> **版本**：V3.0（2026-12-11）
> **相对 V2.0 的变化**：新增「100 万行红线治理」「备份表体系」「日/周/月三级聚合表」「02:45 调度」四章；
> 聚合表由「复用现有 4 张 `agg_*`」改为「新建 8 张 `agg_stats_*`」（原因见 §3.3）。
> **本文档替代 V2.0**。V1.0/V2.0 保留在 `docs/` 下仅作演进留痕。

---

## 目录

| 章节 | 内容 |
|---|---|
| 一 | 用户决策锁定项（V2.0 → V3.0） |
| 二 | 现场实测：100 万行红线核算 |
| 三 | 表体系设计：备份表 + 日/周/月聚合表 + 心跳小时表 |
| 四 | 调度设计（02:45 触发） |
| 五 | 行数红线守卫 |
| 六 | 指标口径与查询路由 |
| 七 | 交付物清单与验证结果 |
| 八 | 部署步骤与回滚 |
| 九 | 待拍板项 |

---

## 一、用户决策锁定项

| # | 决策 | 状态 |
|---|---|---|
| 1 | 页签放在「统计日报」之后（sort=45） | [Y] 已锁定 |
| 2 | 时间粒度 6 种（时/班/日/周/月/季），不加「年」 | [Y] 已锁定 |
| 3 | NG率文案为「NG率（NG/检测）」并附口径说明 | [Y] 已锁定 |
| 4 | 缺陷类型下拉支持搜索/单选/多选/全选/清空/TOP5 | [Y] 已锁定 |
| 5 | 导出不做 | [Y] 已锁定（按钮与接口均不做） |
| 6 | **各表数据尽量不超过 100 万行，不能超过 200 万行** | [Y] 已锁定（软 100w 告警 / 硬 200w 裁剪） |
| 7 | **设计并创建备份表** | [Y] V3.0 新增 |
| 8 | **设计并创建日表、周表、月表** | [Y] V3.0 新增 |
| 9 | **统计数据从统计表快速获取** | [Y] V3.0 新增 |
| 10 | **调度时间 02:45 触发** | [Y] 已锁定 |
| 11 | **明细表保留期维持 31 天，不因行数压力压缩** | [Y] 已锁定 |
| 12 | **`agg_stats_defect_day` 允许超线** | [Y] 已锁定 |
| 13 | **首次上线手动跑 backfill** | [Y] 已锁定 |
| 14 | **归档月表纳入回补，补齐更早历史** | [Y] 已锁定 |

---

## 二、现场实测：100 万行红线核算

> 以下为 2026-12-11 对现场库 `wms-new` 的**只读**实测，所有保留期决策以此为准。

### 2.1 各表当前行数与触线时间

| 表 | 当前行数 | 峰值日增 | 现有保留策略 | 按现策略的峰值行数 | 触 100w 时间 | 风险 |
|---|---:|---:|---|---:|---|---|
| `fact_camera_heartbeat` | **391,555** | 24,663 | **无任何清理任务** | 无上限 | **约 24 天** | **[N] P0** |
| `defect_image_file` | 350,695 | 36,569 | 31 天归档 | 113 万 | 已超 | [N] P0 |
| `defect_image_box` | 351,229 | 36,666 | 31 天归档 | 113 万 | 已超 | [N] P0 |
| `camera_images` | 351,156 | 36,569 | 30 天删除 | 110 万 | 已超 | [N] P0 |
| `defect_image_upload_log` | 259,501 | **166,192** | 7 天删除 | 116 万 | 已超 | [N] P0 |
| `defect_image_batch` | 67,114 | 4,855 | 31 天归档 | 15 万 | 安全 | [Y] |
| `sys_operation_log` | 67,344 | 20,785 | 保留 5 万条 | 5 万 | 安全 | [Y] |
| `defect_image_file_hist_202611` | 4,012 | — | 730 天 | 单月可达 113 万 | — | [~] |

### 2.2 三个必须处理的硬约束

**① `fact_camera_heartbeat` 完全没有清理任务。**
代码全量搜索确认：只有 4 处引用（写入 + 3 处查询），**没有任何 DELETE/TRUNCATE**。
按峰值日增 24,663 行算，**约 24 天后破 100 万行**。它还是「检测总数」指标的唯一数据源，
一旦被裁剪，统计对比的历史数据就没了 —— 所以必须先有聚合、再有清理。

**② 日增量波动达 33 倍。**
12-10 单日 36,569 行，12-01 仅 1,103 行（产线开停）。这意味着
**纯按天数保留无法保证行数上限** —— 峰值月 31 天可达 113 万行。
必须采用「天数 + 行数」双阈值：先按天数删超期行，仍超硬上限再按时间列删最旧。

**③ 上传流水峰值异常。**
`defect_image_upload_log` 12-10 单日 166,192 行（SUCCESS 163,930 + FAILED 2,262），
是 12-09 的 6 倍。7 天保留在连续高峰下会破 100 万，降到 3 天。

### 2.3 红线口径与保留期（2026-12-11 用户拍板）

**红线口径**：软上限 **100 万**（只告警不删）／硬上限 **200 万**（备份后裁剪最旧）。

**保留期一律维持 31 天不变** —— 不因行数压力压缩热数据窗口。

| 表 | retain_days | 按天数删除的归属 | 峰值行数（31 天） | 结论 |
|---|---:|---|---:|---|
| `fact_camera_heartbeat` | **31**（新增） | **守卫**（当前无任何清理任务） | 76 万 | [Y] 低于软上限 |
| `defect_image_file` | 0 | 02:30 图片归档任务 | 113 万 | [~] 越过软上限告警，低于硬上限不裁剪 |
| `defect_image_box` | 0 | 02:30 图片归档任务 | 113 万 | [~] 同上 |
| `camera_images` | **31** | **守卫**（无归档任务覆盖） | 113 万 | [~] 同上 |
| `defect_image_upload_log` | 0 | 02:40 UploadLogCleanupTask（7 天） | 116 万（7 天） | [~] 同上 |
| `defect_image_batch` | 0 | 02:30 图片归档任务 | 15 万 | [Y] 安全 |
| `sys_operation_log` | 0 | 02:00 DataCleanupTask（留 5 万条） | 5 万 | [Y] 安全 |

#### ★★ 为什么大部分表 `retain_days=0`：删除权必须唯一

按天数删除**只允许一个任务负责**。若守卫也按 31 天删图片表，会与 02:30 归档任务抢同一批数据：

```
02:30 归档任务：把 31 天前的明细搬进 hist_YYYYMM 月表 → 删主表
03:10 守卫任务：发现还有 31 天前的行（归档滞后/失败）→ 备份到 bak_ 表 → 删主表
```

结果：**数据进了 `bak_` 备份表，而「图像记录」页按月表路由、读不到备份表** ——
历史图片在页面上凭空消失。备份表只能人工回灌，不是页面能看到的。

因此纪律是：**归档/清理任务管天数，守卫只管行数兜底**。
真正需要守卫按天数兜底的只有 `fact_camera_heartbeat`（无任何清理任务）与
`camera_images`（归档任务不覆盖它）。

#### 业务影响

- 「图像记录」页面默认窗口**保持 31 天不变**（原本担心要压缩，现已排除）。
- 图片三表峰值月会持续触发 `TABLE_ROW_SOFT_LIMIT` 告警 —— **这是预期行为，不是故障**，
  告警文案已说明「超硬上限时才会自动裁剪」。

---

## 三、表体系设计

### 3.1 整体结构

```
现场实时写入
  defect_image_file / box（明细，31 天）
  fact_camera_heartbeat（明细，30 天）
        │
        │ ① 每日 02:45  StatsRollupTask
        ▼
统计聚合表（8 张，长期保留，体积恒定）
  agg_stats_quality_30m / _day / _week / _month
  agg_stats_defect_30m  / _day / _week / _month
        │                    ▲
        │ ② 查询路由          │ ② 每日 03:10 TableRowGuardTask
        ▼                    │
   统计对比 Tab          备份表 bak_<表>_<yyyyMMddHHmm>
   （时/班/日/周/月/季）  （裁剪前先备份，保留 90 天）
```

### 3.2 备份表设计

**命名**：`bak_<原表名>_<yyyyMMddHHmm>`（12 位时间戳，精确到分钟）

**结构**：`CREATE TABLE … LIKE <原表>` 复制全部列与索引，另加两列元数据：

| 列 | 类型 | 说明 |
|---|---|---|
| `bak_time` | DATETIME | 备份执行时刻 |
| `bak_reason` | VARCHAR(200) | 备份原因（如「超保留期 31 天」「超硬上限 2000000 行」） |

**生命周期**：保留 `backup_retain_days`（明细表 90 天、上传流水 30 天）后整表 DROP。

**为什么聚合表不备份**：`agg_stats_*` 可由明细完整重建（`StatsRollupTask.backfill`），
备份是浪费。`sys_table_row_guard.backup_enabled=0`。

**安全设计**（这是本任务唯一能造成数据丢失的地方）：

| 防护 | 实现 |
|---|---|
| 表名白名单 | `^[a-z][a-z0-9_]{2,99}$`，拒绝大写、分号、反引号、注释符 |
| 备份表名白名单 | `^bak_[a-z][a-z0-9_]{2,80}_\d{12}$`，杜绝误 DROP 业务表 |
| 时间戳解析失败即跳过 | 返回 `null`，调用方 `continue` —— 宁可多留几张备份表，绝不误删 |
| 备份与删除同事务 | 备份失败 → 整个事务回滚 → 绝不出现「删了没备份」 |
| 显式列清单 | 不用 `SELECT *`，防源表补列后与备份表列序错位 |

**裁剪顺序（不可颠倒）**：
1. 按 `retain_days` 删超期行（备份后删）
2. 仍超 `hard_limit` → 按时间列删**最旧**的行（备份后删）
3. 单轮最多删 `max-trim-per-run`（默认 20 万）行，剩余留给下一轮

> **为什么删最旧而不是删最多**：删最多会随机命中新数据，删最旧保证高价值的新数据永远在。

### 3.3 为什么新建 8 张 `agg_stats_*` 而不是复用现有 4 张 `agg_*`

V2.0 曾决定「复用现有 4 张表修数据源」。深度调研后**推翻**，理由三条：

| # | 原因 | 证据 |
|---|---|---|
| 1 | **缺陷类型维度对不上** | 现有 `agg_defect_type_*` 的维度键是 `defect_type_id`（NOT NULL），依赖 `dim_defect_type` 的 15 条标准码。而现场 `defect_image_box.defect_type` 是**自由文本 54 种**（「左右贴反包」等），实测 **351,262 行 100% 映射不上**。强行用 `defect_type_id` 会丢光全部数据 |
| 2 | **需要周表/月表** | 现有只有 30m 和 day 两级，周/月/季要在查询侧从日表 GROUP BY。新建 week/month 表后，季度查询只需读月表（几百行） |
| 3 | **现有 4 张表 0 行、无历史包袱** | 现场实测 `agg_quality_day`/`agg_defect_type_day` 均 0 行、`agg_quality_30m` 仅 1 行孤儿。新建不产生迁移成本，也不会出现「两套口径对账」问题 |

**保留现有 4 张 `agg_*` 不动** —— 它们服务于已冻结的 batch-upload 通道契约。

### 3.4 八张聚合表

| 表 | 时间键 | 粒度 | 保留 | 行数估算 |
|---|---|---|---|---|
| `agg_stats_quality_30m` | `time_bucket` DATETIME | 相机 × 班次 × 30 分钟 | 180 天 | 实测 812 行/天 → 14.6 万 |
| `agg_stats_quality_day` | `date_bucket` DATE | 相机 × 班次 × 日 | 1095 天 | 812 行/天 → 88 万 |
| `agg_stats_quality_week` | `week_start` DATE | 相机 × 班次 × 周 | 1825 天 | 约 2 万 |
| `agg_stats_quality_month` | `month_start` DATE | 相机 × 班次 × 月 | 3650 天 | 约 1 万 |
| `agg_stats_defect_30m` | `time_bucket` | 相机 × 班次 × 30 分钟 × 类型 | 90 天 | 实测 989 行/天 → 8.9 万 |
| `agg_stats_defect_day` | `date_bucket` | 相机 × 班次 × 日 × 类型 | 1095 天 | 989 行/天 → 108 万 [~] |
| `agg_stats_defect_week` | `week_start` | 相机 × 班次 × 周 × 类型 | 1825 天 | 约 13 万 |
| `agg_stats_defect_month` | `month_start` | 相机 × 班次 × 月 × 类型 | 3650 天 | 约 6 万 |

> **`agg_stats_defect_day` 3 年约 108 万行，略超红线**。守卫任务会在超 100 万时自动裁剪最旧数据
> （3 年前的日粒度数据，对月/季粒度无影响 —— 月表保留 10 年）。若要严格不触线，
> 把该表 `retain_days` 从 1095 改为 1000（2.7 年）。

**维度列**（8 张表共有）：`factory_id` / `line_id` / `workstation_id` / `camera_id` / `shift_id`

**质量表指标列**：`detect_count` / `ok_count` / `ng_count` / `defect_count` / `image_count`

**缺陷表指标列**：`defect_type`（VARCHAR(100) 文本）/ `severity` / `defect_count`

**唯一键**：`quality` 为 `(时间键, camera_id, shift_id)`；
`defect` 为 `(时间键, camera_id, shift_id, defect_type, severity)`

### 3.5 心跳小时聚合表 `agg_heartbeat_hour`（2026-12-11 新增，17 号脚本）

**为什么必须有它**：`fact_camera_heartbeat` 由守卫按 **31 天**裁剪，且心跳**没有归档月表**
（与图片三表不同）—— 明细一旦删掉，31 天前的「心跳条数 / 状态分布 / 温度 / CPU / 内存」
就**永久消失、无从回补**。本表把这些指标按**整点小时**压成一行长期保留，是明细裁剪后唯一的历史。

**与 `agg_stats_quality_30m` 是互补而非重复**：

| 维度 | `agg_heartbeat_hour` | `agg_stats_quality_30m` |
|---|---|---|
| 粒度 | 整点小时 | 30 分钟桶 |
| 保留 | **1095 天（3 年）** | 180 天 |
| 独有指标 | 心跳条数 / 运行·故障·停止·待机分布 / 温度·CPU·内存均值与极值 / 故障信息条数 / 首末心跳时间 | 缺陷框数 / 图片张数 |
| 共有指标 | `detect` / `ok` / `ng`（口径完全一致，可交叉对账） | 同左 |
| 可否由明细重建 | **[N] 不可**（明细 31 天后被裁剪） | [Y] 可 |
| 守卫 `backup_enabled` | **1** | 0 |

**行数核算**（现场实测 24 台有心跳相机、39 台已建档）：
`24 × 24 = 576 行/天 → 3 年约 63 万行`；`39 × 24 = 936 行/天 → 3 年约 102 万行`（越过软上限仅告警，
低于 200 万硬上限不裁剪）。

**关键设计点**：

| 项 | 设计 | 原因 |
|---|---|---|
| 唯一键 | `(hour_bucket, camera_id)` | `camera_code` **不能进键** —— 它来自心跳行本身，同相机一小时内改码会拆行撞键、让整轮聚合失败；用 `MAX()` 取代表值 |
| `shift_id` | 由桶唯一确定，不参与键 | 班次边界 08:00 / 20:00 都落在整点上，一个小时桶必然整体落在某一班次内 |
| 产品维度 | **不收** | 实测一台相机一天内会换产品（13 种 `product_name`），进键会拆行且「这一小时算哪种产品」无定义 |
| 维度关联 | **LEFT JOIN** `dim_camera` | 未建档相机（现场存在）的心跳也是真实历史，INNER JOIN 会整条丢掉；缺失记 0 |
| 差分丢行 | **不丢行**，只把计数贡献记 0 | 设备离线、计数器重置这些「异常时刻」恰恰是健康回溯最需要看的，丢行等于抹掉故障现场 |
| 补漏 | 定时任务额外跑 `catchUpHeartbeatHour()` | 漏跑的那几天一旦明细被裁就永久丢失；水位落后越过 31 天保留期时**必须告警** |

**实测校验（2026-12-11，现场只读）**：12-10 单日产出 408 行 / 21 台相机，
`heartbeat_count` 合计 **23,145** = 明细当日行数 **23,145**（零丢失）；
`detect=2,834,946`、`ok=2,653,039`、`ng=181,907`，`ok+ng=detect` 完全吻合，
与 `agg_stats_quality_30m` 同口径一致。

### 3.6 关键设计纪律

| 纪律 | 说明 |
|---|---|
| **只存最细粒度** | 只存相机 × 班次，上级（产线/工位/工厂）一律 GROUP BY 上卷。**不存厂级汇总行** —— 避免 `fact_daily_line_report`「厂级行 + 产线行并存，直接 SUM 翻倍」的既有坑 |
| **周口径 = ISO 周** | 周一为第一天。MySQL 用 `DATE_SUB(d, INTERVAL WEEKDAY(d) DAY)`，Java 用 `LocalDate.with(DayOfWeek.MONDAY)`。已用现场库验证两者一致（12-11 周五 → 12-07；12-06 周日 → 11-30） |
| **月口径** | `DATE_FORMAT(date_bucket, '%Y-%m-01')` |
| **季度不建表** | 由月表在查询侧 GROUP BY（月表 10 年仅约 1 万行，聚合成本可忽略） |
| **幂等** | 全部「先 DELETE 区间再 INSERT」，重复执行结果一致 |
| **差分读窗口向前多读 1 天** | `LAG()` 需要「上一条心跳」作基准。原实现把 `WHERE report_time` 直接卡在目标区间上，**区间内每台相机的第一条心跳 `LAG` 为 NULL、增量被整条丢弃**。现场实测 21 天里有 3 天各丢 169 / 398 / 456 次检测。改为「读窗口向前多读 1 天算差分，外层按桶过滤回目标区间」，代价仅约 2.4 万行扫描 |
| **心跳侧 LEFT JOIN 维度** | 未建档相机的心跳也是真实检测量，INNER JOIN 会整条丢掉。现场实测当前 100% 匹配，属防御性改动 |

---

## 四、调度设计（02:45 触发）

### 4.1 夜间任务时序

| 时间 | 任务 | 说明 |
|---|---|---|
| 00:05 | `DailyReportGenerationTask` | 产线日报物化 |
| 01:00 | 数据库全量备份（shell） | — |
| 02:00 | `DataCleanupTask` | camera_images / 30min 归档 / 操作日志 |
| 02:30 | `DefectImageArchiveTask` | 图片月度归档 |
| 02:40 | `UploadLogCleanupTask` | 上传流水清理 |
| **02:45** | **`StatsRollupTask`** | **统计对比预聚合（本次新增）** |
| **03:10** | **`TableRowGuardTask`** | **行数红线守卫（本次新增）** |
| 03:00 | 令牌缺失汇总 | — |

**为什么聚合必须在 02:30 归档之后**：归档会把 31 天前的明细搬进月表，
聚合若跑在归档前，读到的明细窗口与归档后不一致，会导致跨天边界重复或缺失。

**为什么守卫必须在 02:45 聚合之后**：守卫会裁剪明细，聚合必须先读到完整明细。

### 4.2 聚合任务设计

| 项 | 设计 |
|---|---|
| 类 | `com.wms.analytics.infra.task.StatsRollupTask` |
| cron | `0 45 2 * * ?`（`app.stats.rollup.cron` 可配，改配置不改包） |
| 处理范围 | T-1 全天 + 滚动重算近 3 天（`lookback-days`） |
| 步骤 | ① 30m 层从明细构建（唯一重扫明细的一步）→ ①b 心跳小时层（同样扫明细）→ ② 日 → ③ 周 → ④ 月（逐级上卷）→ ⑤ 心跳小时表补漏 `catchUpHeartbeatHour()` |
| 幂等 | 先 DELETE 区间再 INSERT，重跑结果一致 |
| 任务心跳 | `analytics.stats-rollup` → `sys_task_heartbeat` |
| 失败告警 | `STATS_ROLLUP_FAILED`（`fact_anomaly_alert`），成功后自动恢复 |
| **成功判定** | **三层明细聚合（30m 质量 / 30m 缺陷 / 心跳小时）全为 0 才记 FAILED** + `zero_rows_flag=1`。只看质量/缺陷会漏掉「心跳小时表悄悄不更新」—— 而它恰恰是唯一不可重建的产物 |

**为什么必须滚动重算 3 天**：心跳累计计数的差分依赖「上一条心跳」，
相机补传或计数器修正会让昨天已算过的桶发生变化。只算 T-1 会留下永久性偏差。

**为什么「0 行 = 失败」是硬要求**：现有 `analytics_aggregation_job` 每天 02:00 状态 SUCCESS
却产出 0 行（源表无人写入），任务「成功」但完全没干活 —— 这是本项目最危险的失败模式：
监控全绿、数据永远空。新任务在 `stats_rollup_job.zero_rows_flag` 打标并落告警。

### 4.3 实测性能

| 场景 | 耗时（含 SSH 往返） |
|---|---:|
| 质量 30m 聚合（1 天，8.1 万心跳 + 3.6 万图片） | 1.33 s |
| 缺陷类型 30m 聚合（1 天，3.6 万框） | 0.84 s |

**口径校验通过**：实测 12-10 全天 `detect=2,834,946`、`ok=2,653,039`、`ng=181,907`，
`ok + ng = 2,834,946 = detect`，**完全吻合**；图片数 36,569 与 `defect_image_file` 当日行数一致。

### 4.4 首次上线回补（**必须手动触发**）

`StatsRollupTask.backfill()` 按月切分逐段回补（不一次跑全区间，避免心跳差分扫全表拖死数据库）。

**两步顺序不可颠倒**：

| 步 | 动作 | 区间口径 |
|---|---|---|
| ① | 主表区间逐月回补（`runRollup`） | 按**自然日**整段 DELETE 再重建 |
| ② | 归档月表逐月回补 | 按归档表**实际覆盖的桶范围**合并 |

反过来先跑归档月，会被主表那一轮的整段 DELETE 抹掉 —— 归档月与主表在同月内时间接续
（实测归档月止于 11-10 02:29，主表起于 11-10 02:35）。

#### 归档月回补的实现要点

- 表名白名单 `defect_image_(file|box)_hist_\d{6}`，与 defect 域各自校验（不跨域引用）。
- 只返回 file 与 box **都存在**的月份 —— 缺任一张会漏数据，宁可整月跳过。
- 质量表用 `ON DUPLICATE KEY UPDATE` **只更新 `defect_count` / `image_count`**，
  绝不覆盖心跳差分出来的 `detect/ok/ng`。
- 区间按 `MIN/MAX(capture_time)` 对齐到 30 分钟桶，**不按自然月** —— 否则会误删主表已聚合的行。

#### ★ 归档月的口径边界（必须让使用者知道）

`fact_camera_heartbeat` **没有归档月表**。所以 31 天前的历史：

| 报表 | 归档月能否补 | 说明 |
|---|---|---|
| 缺陷数 | [Y] 能 | `SUM(defect_image_file.defect_count)` |
| 缺陷类型 | [Y] 能 | `defect_image_box` 按文本分组 |
| 检测总数 | [N] 不能 | 心跳明细已被守卫按 31 天裁剪，无处可补 |
| NG率 | [N] 不能 | 分母（检测总数）缺失 |

页面在历史月份会显示检测总数 0、NG率「—」。这不是 bug，是数据源本身的边界。

#### 手动触发方式（2026-12-11 新增管理端接口）

原设计写的是「通过管理端接口触发，或临时把 cron 改成每分钟」—— 但**当时并没有这个接口**，
只能改 cron + 重启服务，运维极易遗忘。2026-12-11 补齐了 `StatsRollupController`，
路径 `/api/v1/analytics/stats-rollup`，**全部端点 ADMIN**（回补会整段 DELETE 重建
聚合表并逐月扫明细，绝不能对普通登录用户开放）：

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/backfill` | 一次性回补全部历史（主表逐月 + 归档月逐月）。**同步接口，耗时数分钟，超时给足 10 分钟** |
| POST | `/run` | 手动跑一轮聚合，body 可选 `startDate`/`endDate`（缺省=昨天）。**单次区间上限 62 天**，超出拒绝 —— 历史回补必须走 `/backfill` 的逐月切分，不许一条 SQL 扫全表 |
| POST | `/heartbeat-catch-up` | 只补心跳小时表（从水位下一小时补到 T-1）。紧急抢救入口：不必连带重建八张 `agg_stats_*` |
| GET | `/status?limit=10` | 心跳小时表水位 `heartbeatWatermark`、明细最早时间 `heartbeatDetailEarliest`、最近任务记录 |

```bash
# 部署后立即执行（否则 03:10 守卫裁剪 31 天前明细时，未聚合的那批历史会被永久删除）
TOKEN=$(curl -s -X POST http://127.0.0.1:8091/api/auth/login \
  -H 'Content-Type: application/json' -d '{"username":"admin","password":"<口令>"}' \
  | grep -oE '"token":"[^"]*"' | cut -d'"' -f4)

curl -s -X POST -m 600 -H "Authorization: Bearer ${TOKEN}" \
  http://127.0.0.1:8091/api/v1/analytics/stats-rollup/backfill

# 验收水位
curl -s -H "Authorization: Bearer ${TOKEN}" \
  http://127.0.0.1:8091/api/v1/analytics/stats-rollup/status
```

`/run` 与定时任务一样会**连带执行心跳小时表补漏**（`heartbeatCatchUp` 字段）——
手动跑不该只补一半。`/status` 的水位查询失败不会 500，`recentJobs` 异常时返回空列表。

验证点：`agg_stats_quality_day` 行数 > 0、`stats_rollup_job.status = SUCCESS`、
`backfill` 返回的 `archiveOk` 等于归档月数、`/status` 的 `heartbeatWatermark` 非空。

---

## 五、行数红线守卫

### 5.1 配置表 `sys_table_row_guard`

| 列 | 说明 |
|---|---|
| `table_name` | 被守卫的表（白名单校验） |
| `time_column` | 裁剪用的时间列 |
| `soft_limit` | 软上限，默认 **100 万** —— **只告警不删** |
| `hard_limit` | 硬上限，默认 **200 万** —— **备份后裁剪最旧数据** |
| `retain_days` | 按天数保留，0 = 不按天数裁剪 |
| `backup_retain_days` | 备份表保留天数，超期整表 DROP |
| `backup_enabled` | 1 = 裁剪前先写备份表（聚合表为 0） |
| `last_check_time` / `last_check_rows` | 巡检轨迹 |

**初始 15 行配置**（见 `16_stats_rollup.sql`）：6 张明细表 + 1 张日志表 + 8 张聚合表。

### 5.2 告警

| 事件 | 级别 | 触发 | 解除 |
|---|---|---|---|
| `TABLE_ROW_SOFT_LIMIT` | WARNING（超硬上限时 HIGH） | 行数 > `soft_limit` | 行数回落后 `markRecovered` 自动解除 |
| `TABLE_ROW_HARD_LIMIT_TRIMMED` | WARNING | 发生实际裁剪 | 人工确认 |

### 5.3 为什么用 `COUNT(1)` 而不是 `information_schema.TABLE_ROWS`

后者是 InnoDB 的**估算值**，误差可达 ±50%，拿它判红线会误判。
`COUNT(1)` 在百万行级走聚簇索引扫描，秒级可接受，本任务每天只跑一次。

---

## 六、指标口径与查询路由

### 6.1 四大指标

| 报表 | 口径 | 来源 |
|---|---|---|
| 检测总数 | 心跳 `recognize_count` 累计**相邻差分**（`LAG` 窗口函数） | `fact_camera_heartbeat` |
| 缺陷数 | `SUM(defect_image_file.defect_count)` | `defect_image_file` |
| 缺陷类型 | `defect_image_box` 按 `defect_type` 文本分组 `COUNT(1)` | `defect_image_box` |
| NG率 | `ΣNG ÷ Σ检测 × 100%`；分母 0 → NULL，页面显示「—」 | 上述两者 |

**计数器回绕处理**：相机重置导致差分为负 → `WHERE delta >= 0` **丢弃该条**，绝不写负数。

**为什么用 `LAG` 相邻差分而不是「桶内 MAX-MIN」**：后者会漏掉跨桶边界的那一段增量。
实测验证：`ok + ng = detect` 完全吻合。

### 6.2 班次归属

`dim_shift`：白班 08:00-20:00（`cross_day=0`）、夜班 20:00-08:00（`cross_day=1`）。

判定规则：`HOUR(t) >= 8 AND HOUR(t) < 20` → 白班（`shift_id=1`），否则夜班（`shift_id=2`）。
班次归属日 = `DATE(t - INTERVAL 8 HOUR)`：白班 08-20 减 8 → 00-12（当日）；
夜班 20-08 减 8 → 12-24 / 00-00（前一日），两种班次都落在正确的归属日。

### 6.3 查询路由

| 粒度 | 读取表 | 说明 |
|---|---|---|
| 时 | `agg_stats_*_30m` | 30 分钟桶按小时再合并（1 小时 = 2 桶） |
| 班 | `agg_stats_*_30m` | 按 `shift_id` + 班次归属日分组 |
| 日 | `agg_stats_*_day` | 直读 |
| 周 | `agg_stats_*_week` | 直读 |
| 月 | `agg_stats_*_month` | 直读 |
| 季 | `agg_stats_*_month` | 月表 GROUP BY（10 年约 1 万行） |
| 预聚合缺失 | 实时回退明细 | 响应标注 `dataSource=REALTIME`，前端显示「实时计算」标签 |

---

## 七、交付物清单与验证结果

### 7.1 交付物

| 文件 | 类型 | 说明 |
|---|---|---|
| `fact-product/src/main/resources/sql/deploy/16_stats_rollup.sql` | 新增 | 8 张聚合表 + 守卫配置表 + 任务表 + 15 行初始配置（纯建表与配置，**无 DELETE/DROP**） |
| `fact-product/src/main/resources/sql/deploy/17_heartbeat_hour.sql` | 新增 | 心跳小时表 + 守卫配置 1 行（**必须排在 16 之后**） |
| `fact-product/src/main/java/com/wms/analytics/infra/repository/StatsRollupRepository.java` | 新增 | 30m/day/week/month 四级聚合写入 + 心跳小时层 + 归档月回补 |
| `fact-product/src/main/java/com/wms/analytics/infra/task/StatsRollupTask.java` | 新增 | 02:45 调度 + 回补 + 心跳小时补漏 + 0 行判失败 |
| `fact-product/src/main/java/com/wms/system/infra/repository/TableRowGuardRepository.java` | 新增 | 备份表/白名单/裁剪/清理 |
| `fact-product/src/main/java/com/wms/system/infra/task/TableRowGuardTask.java` | 新增 | 03:10 行数守卫 |
| `fact-product/src/test/java/com/wms/system/TableRowGuardTest.java` | 新增 | 10 例：白名单/时间戳解析/周月口径/红线语义 |
| `fact-product/src/test/java/com/wms/analytics/HeartbeatHourRollupTest.java` | 新增 | 6 例：小时表唯一键/必须开备份/任务表列/前读窗口/脚本顺序 |
| `fact-product/src/main/resources/application.yml` | 修改 | 新增 `app.stats.rollup`（含 `heartbeat-detail-retain-days`）与 `app.guard.row-limit` 配置段 |
| `installer/linux/build-release.sh` | 修改 | `REQUIRED_SQL` 15 → 17（16 必须先于 17） |

### 7.2 验证结果

| 项 | 结果 |
|---|---|
| 后端编译 | [Y] BUILD SUCCESS |
| 后端全量测试 | [Y] **497 通过 / 0 失败**（491 → 497，新增 6 例 `HeartbeatHourRollupTest`） |
| 守卫专项测试 | [Y] 10/10 通过 |
| 心跳小时表契约测试 | [Y] 6/6 通过（唯一键 / 必须开备份 / 任务表列 / 前读窗口 / 脚本顺序） |
| ArchUnit 铁律 | [Y] 通过（守卫任务只用 `JdbcTemplate`，不注入任何其他域的 Repository/Mapper） |
| SQL DDL 语法 | [Y] `PREPARE` 语法校验通过（**只解析不执行，现场零改动**） |
| 聚合 SQL 实跑 | [Y] 质量 30m 1.33s、缺陷 30m 0.84s；`ok+ng=detect` 口径吻合 |
| **心跳小时聚合实跑** | [Y] 12-10 单日 408 行 / 21 相机；`heartbeat_count=23,145` = 明细当日行数 23,145（**零丢失**）；`detect=2,834,946 / ok=2,653,039 / ng=181,907`，与 30m 质量表同口径一致 |
| **前读 1 天修正验证** | [Y] 现场 21 天逐日比对：不带前读时有 **3 天**各丢 169 / 398 / 456 次检测，修正后为零 |
| 周/月口径 | [Y] 现场库验证 `DATE_SUB(WEEKDAY)` 与 Java `with(MONDAY)` 一致 |
| yml 语法 | [Y] 解析通过，`app.stats.rollup` / `app.guard.row-limit` 读取正常 |
| `build-release.sh` | [Y] `bash -n` 通过 |
| 前端 lint / 单测 / build | [Y] lint 通过、`node --test` 4 文件全绿、vite build 成功 |
| 文档守卫 | [Y] `check_doc_links.py` 通过、`check_legacy_paths.py` 通过 |
| 现场库改动 | **[Y] 零改动**（全部只读验证） |

---

## 八、部署步骤与回滚

### 8.1 部署顺序（必须严格按序）

```bash
# ① 备份（16 号脚本无 DELETE/DROP，但聚合任务与守卫会改数据，仍建议全量备份）
sudo mysqldump -uroot -p --single-transaction wms-new > /backup/wms-new_$(date +%Y%m%d_%H%M).sql

# ② 先执行 SQL（建表 + 配置，幂等可重跑）—— 16 必须先于 17
mysql -uroot -p wms-new < 16_stats_rollup.sql
mysql -uroot -p wms-new < 17_heartbeat_hour.sql
#   自检应输出：聚合表 8 + 小时表 1、守卫配置行 16、任务表 1

# ③ 再启动新 jar
sudo systemctl restart camera-detection

# ④ 验证聚合任务
#   等 02:45 自动跑，或手动触发；应看到 agg_stats_quality_day 有 800+ 行/天
```

> ★ **17 号脚本必须排在 16 之后**：它往 `sys_table_row_guard` 插配置行，而该表由 16 建。
> `build-release.sh` 的 `REQUIRED_SQL` 已按此顺序固化。

### 8.2 首次上线必须先跑回补

新 jar 启动后，聚合表是空的。必须手动触发一次 `backfill`：

```bash
# 通过管理端接口（待实现）或临时改 cron 为每分钟跑一次验证后改回
# 验证点：agg_stats_quality_day 行数 > 0、stats_rollup_job.status = SUCCESS
```

> **注意**：不跑回补就直接等 02:45，只能拿到 T-1 一天的数据，月/季粒度会是空的。

> ★ **心跳小时表更紧急**：它**只能回补心跳明细现存窗口**（现场实测明细起于 2026-11-21，
> 31 天保留且无归档月表）—— 更早的小时历史补不回来，从部署之日起向后积累。
> 部署后必须**立即**跑一次 backfill，否则等 03:10 守卫裁剪时，尚未聚合的那批明细会被删掉。

### 8.3 回滚

| 场景 | 回滚方式 |
|---|---|
| 聚合表数据有问题 | `TRUNCATE agg_stats_*` 后重跑 `backfill`（聚合表可完全重建） |
| **心跳小时表数据有问题** | **[N] 无法重建** —— 明细 31 天后已裁剪且无归档月表。只能从 `bak_agg_heartbeat_hour_*` 备份表回灌 |
| 守卫裁剪误删 | 从 `bak_<表>_<yyyyMMddHHmm>` 回灌：`INSERT INTO <表> SELECT <列清单> FROM bak_...` |
| 代码有问题 | 回退 jar；SQL 16/17 是纯建表，**不删表也不影响旧版本运行** |
| 保留期配错 | 改 `sys_table_row_guard.retain_days` 后重跑守卫任务（裁剪前会先备份） |

---

## 九、已拍板项与遗留问题

### 9.1 本轮已拍板（2026-12-11）

| # | 问题 | 决策 | 落地位置 |
|---|---|---|---|
| 1 | 图片热数据是否压缩保留期 | **保留 31 天不变**，只要求「尽量不超 100w、不能超 200w」 | `16_stats_rollup.sql` 守卫配置 |
| 2 | `agg_stats_defect_day` 3 年约 60 万行是否压缩保留期 | **可以超线**，保留 1095 天不变 | 守卫配置 `retain_days=1095` |
| 3 | 首次上线如何回补 | **手动跑** `backfill()` | 部署手册 8.2 节 |
| 4 | 更早历史是否补 | **需要补充**，归档月表纳入回补 | `StatsRollupRepository` 新增 3 个方法 |

### 9.2 遗留问题（不阻塞本轮）

| # | 问题 | 建议 | 影响 |
|---|---|---|---|
| 1 | 心跳表无归档月表，历史「检测总数 / NG率」补不回来 | **已部分解决**：新增 `agg_heartbeat_hour` 小时表（3 年），部署后向后积累；**部署前的历史仍补不回来** | 部署前 31 天外的小时历史 |
| 2 | 相机汇总卡片（`camera-summaries`）不读归档月表 | 选上月时间时，卡片数字与展开的分页记录数会不一致；建议后续补归档路由 | 图像记录页体验 |
| 3 | 备份表保留 90 天是否够 | 够（裁剪是低频事件）；**心跳小时表已单独设为 180 天**（它不可重建） | 磁盘占用 |
| 4 | 是否需要管理端页面展示守卫状态与手动触发 | 建议做（当前只能改库或调接口） | 运维体验 |
| 5 | `camera_images` 无归档任务覆盖，由守卫按 31 天删除 | 接受（兼容表，页面不读它） | — |
| 6 | 心跳小时表暂无查询接口（仅落库） | 建议后续给 `/cameras/{code}/heartbeat-trend` 加「明细为空时回退小时表」分支 | 历史趋势页只能看 31 天 |

---

## 附：与 V2.0 的差异对照

| 项 | V2.0 | V3.0 |
|---|---|---|
| 聚合表 | 复用现有 4 张 `agg_*`，修数据源 | 新建 8 张 `agg_stats_*`（含周表/月表） |
| 缺陷类型维度 | `defect_type_id`（依赖维表） | `defect_type` 文本（现场 100% 映射不上维表） |
| 调度时间 | 02:30（后改 02:45） | **02:45**（用户拍板） |
| 行数治理 | 未涉及 | `sys_table_row_guard` + 守卫任务 + 备份表 |
| 明细保留期 | 未调整 | **全部维持 31 天不变**；心跳表新增 31 天清理（原本完全没有） |
| 备份 | 未涉及 | `bak_<表>_<yyyyMMddHHmm>`，白名单 + 同事务 |
| 行数红线 | 未涉及 | **软 100 万告警 / 硬 200 万备份后裁剪**（用户拍板） |
| 历史回补 | 不读月表，只能回补主表区间 | **归档月表纳入回补**，按实际桶范围合并 |
| 删除权归属 | 未明确 | **归档/清理任务管天数，守卫只管行数兜底**（防删除竞态） |
