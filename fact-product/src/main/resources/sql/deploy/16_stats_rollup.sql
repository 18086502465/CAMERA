-- =============================================================================
-- 16_stats_rollup.sql —— 统计对比预聚合体系 + 表行数红线守卫（2026-12-11）
--
-- 背景（现场 wms-new 只读实测，2026-12-11）：
--   1) 现有 agg_quality_day / agg_defect_type_day **0 行**，根因是数据源
--      agg_quality_30m 无人写入（现场设备走 defect-images/upload 通道）。
--      调度每天 02:00 跑、状态 SUCCESS、产出 0 行 ——「成功但没干活」。
--   2) 现场图片通道的缺陷类型是**自由文本**（实测 54 种，如「左右贴反包」，
--      与 dim_defect_type 的 15 条标准码 **100% 映射不上**，351,262 行全部 unmatched）。
--      因此新聚合表用 defect_type 文本作维度键，不再依赖 defect_type_id。
--   3) 明细表已逼近行数红线：软上限 100 万只告警、硬上限 200 万才裁剪，
--      保留期维持 31 天（见 sys_table_row_guard 初始化的注释）。
--
-- 本脚本内容：
--   ① 8 张统计聚合表（quality / defect × 30m / day / week / month）
--   ② sys_table_row_guard 行数红线守卫配置表
--   ③ 统计聚合任务记录表 stats_rollup_job
--
-- 幂等：全部 CREATE TABLE IF NOT EXISTS + NOT EXISTS 插入，可重复执行。
-- 部署顺序：先执行本脚本（16），再执行 17_heartbeat_hour.sql，再启动新版本 jar
--          （与 15 号脚本同纪律）。17 号脚本建的心跳小时表由同一个 02:45 任务产出，
--          缺表会让整轮聚合失败并告警 —— 这是刻意的，宁可报错也不要悄悄少一张表。
-- 不含任何 DELETE/DROP —— 纯建表与配置，对现有数据零风险。
-- =============================================================================

SET NAMES utf8mb4;

-- -----------------------------------------------------------------------------
-- ① 质量聚合：检测总数 / OK / NG / 缺陷数（口径见设计文档第 8 节）
--
--    维度最细到「相机 × 班次」，上级（产线/工位/工厂）一律由 GROUP BY 上卷，
--    **不存厂级汇总行** —— 避免 fact_daily_line_report 「厂级行 + 产线行并存，
--    直接 SUM 翻倍」的既有坑。
--
--    product_id 固定 0：心跳表 product_id 实测全为 NULL，图片表无该列。
-- -----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS agg_stats_quality_30m (
  agg_id        BIGINT      NOT NULL AUTO_INCREMENT,
  time_bucket   DATETIME    NOT NULL COMMENT '30 分钟桶起点',
  factory_id    INT         NOT NULL DEFAULT 0,
  line_id       INT         NOT NULL DEFAULT 0,
  workstation_id INT        NOT NULL DEFAULT 0,
  camera_id     BIGINT      NOT NULL DEFAULT 0 COMMENT 'dim_camera.camera_id',
  shift_id      BIGINT      NOT NULL DEFAULT 0 COMMENT 'dim_shift.shift_id，夜班按班次开始日归属',
  detect_count  BIGINT      NOT NULL DEFAULT 0 COMMENT '检测总数=心跳 recognize_count 累计差分',
  ok_count      BIGINT      NOT NULL DEFAULT 0 COMMENT 'OK 数=correct_count 差分',
  ng_count      BIGINT      NOT NULL DEFAULT 0 COMMENT 'NG 数=abnormal_count 差分',
  defect_count  BIGINT      NOT NULL DEFAULT 0 COMMENT '缺陷框数=SUM(defect_image_file.defect_count)',
  image_count   BIGINT      NOT NULL DEFAULT 0 COMMENT '缺陷图片张数=COUNT(defect_image_file)',
  update_time   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_q30 (time_bucket, camera_id, shift_id),
  KEY idx_q30_line (line_id, time_bucket),
  KEY idx_q30_station (workstation_id, time_bucket),
  KEY idx_q30_factory (factory_id, time_bucket)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-质量30分钟聚合（时/班粒度数据源）';

CREATE TABLE IF NOT EXISTS agg_stats_quality_day (
  agg_id        BIGINT      NOT NULL AUTO_INCREMENT,
  date_bucket   DATE        NOT NULL,
  factory_id    INT         NOT NULL DEFAULT 0,
  line_id       INT         NOT NULL DEFAULT 0,
  workstation_id INT        NOT NULL DEFAULT 0,
  camera_id     BIGINT      NOT NULL DEFAULT 0,
  shift_id      BIGINT      NOT NULL DEFAULT 0,
  detect_count  BIGINT      NOT NULL DEFAULT 0,
  ok_count      BIGINT      NOT NULL DEFAULT 0,
  ng_count      BIGINT      NOT NULL DEFAULT 0,
  defect_count  BIGINT      NOT NULL DEFAULT 0,
  image_count   BIGINT      NOT NULL DEFAULT 0,
  update_time   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_qd (date_bucket, camera_id, shift_id),
  KEY idx_qd_line (line_id, date_bucket),
  KEY idx_qd_station (workstation_id, date_bucket),
  KEY idx_qd_factory (factory_id, date_bucket)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-质量日聚合';

CREATE TABLE IF NOT EXISTS agg_stats_quality_week (
  agg_id        BIGINT      NOT NULL AUTO_INCREMENT,
  week_start    DATE        NOT NULL COMMENT 'ISO 周的周一',
  factory_id    INT         NOT NULL DEFAULT 0,
  line_id       INT         NOT NULL DEFAULT 0,
  workstation_id INT        NOT NULL DEFAULT 0,
  camera_id     BIGINT      NOT NULL DEFAULT 0,
  shift_id      BIGINT      NOT NULL DEFAULT 0,
  detect_count  BIGINT      NOT NULL DEFAULT 0,
  ok_count      BIGINT      NOT NULL DEFAULT 0,
  ng_count      BIGINT      NOT NULL DEFAULT 0,
  defect_count  BIGINT      NOT NULL DEFAULT 0,
  image_count   BIGINT      NOT NULL DEFAULT 0,
  update_time   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_qw (week_start, camera_id, shift_id),
  KEY idx_qw_line (line_id, week_start),
  KEY idx_qw_station (workstation_id, week_start),
  KEY idx_qw_factory (factory_id, week_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-质量周聚合（由日表上卷）';

CREATE TABLE IF NOT EXISTS agg_stats_quality_month (
  agg_id        BIGINT      NOT NULL AUTO_INCREMENT,
  month_start   DATE        NOT NULL COMMENT '当月 1 日',
  factory_id    INT         NOT NULL DEFAULT 0,
  line_id       INT         NOT NULL DEFAULT 0,
  workstation_id INT        NOT NULL DEFAULT 0,
  camera_id     BIGINT      NOT NULL DEFAULT 0,
  shift_id      BIGINT      NOT NULL DEFAULT 0,
  detect_count  BIGINT      NOT NULL DEFAULT 0,
  ok_count      BIGINT      NOT NULL DEFAULT 0,
  ng_count      BIGINT      NOT NULL DEFAULT 0,
  defect_count  BIGINT      NOT NULL DEFAULT 0,
  image_count   BIGINT      NOT NULL DEFAULT 0,
  update_time   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_qm (month_start, camera_id, shift_id),
  KEY idx_qm_line (line_id, month_start),
  KEY idx_qm_station (workstation_id, month_start),
  KEY idx_qm_factory (factory_id, month_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-质量月聚合（由日表上卷，季度由月表上卷）';

-- -----------------------------------------------------------------------------
-- ② 缺陷类型聚合
--
--    ★ defect_type 用**文本**作维度：现场 box.defect_type 是自由文本（54 种），
--      与 dim_defect_type 的 15 条标准码 100% 映射不上。defect_type_id 保留列但
--      恒为 0，仅为将来接入标准码留位。
--    ★ severity 现场实测只有 'HIGH'(level=3) 一种，仍保留列以支持后续扩展。
-- -----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS agg_stats_defect_30m (
  agg_id        BIGINT       NOT NULL AUTO_INCREMENT,
  time_bucket   DATETIME     NOT NULL,
  factory_id    INT          NOT NULL DEFAULT 0,
  line_id       INT          NOT NULL DEFAULT 0,
  workstation_id INT         NOT NULL DEFAULT 0,
  camera_id     BIGINT       NOT NULL DEFAULT 0,
  shift_id      BIGINT       NOT NULL DEFAULT 0,
  defect_type   VARCHAR(100) NOT NULL COMMENT 'box.defect_type 原始文本',
  severity      VARCHAR(20)  NOT NULL DEFAULT '' COMMENT 'box.severity',
  defect_count  BIGINT       NOT NULL DEFAULT 0 COMMENT '缺陷框数',
  update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_d30 (time_bucket, camera_id, shift_id, defect_type, severity),
  KEY idx_d30_type (defect_type, time_bucket),
  KEY idx_d30_line (line_id, time_bucket),
  KEY idx_d30_station (workstation_id, time_bucket),
  KEY idx_d30_factory (factory_id, time_bucket)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-缺陷类型30分钟聚合';

CREATE TABLE IF NOT EXISTS agg_stats_defect_day (
  agg_id        BIGINT       NOT NULL AUTO_INCREMENT,
  date_bucket   DATE         NOT NULL,
  factory_id    INT          NOT NULL DEFAULT 0,
  line_id       INT          NOT NULL DEFAULT 0,
  workstation_id INT         NOT NULL DEFAULT 0,
  camera_id     BIGINT       NOT NULL DEFAULT 0,
  shift_id      BIGINT       NOT NULL DEFAULT 0,
  defect_type   VARCHAR(100) NOT NULL,
  severity      VARCHAR(20)  NOT NULL DEFAULT '',
  defect_count  BIGINT       NOT NULL DEFAULT 0,
  update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_dd (date_bucket, camera_id, shift_id, defect_type, severity),
  KEY idx_dd_type (defect_type, date_bucket),
  KEY idx_dd_line (line_id, date_bucket),
  KEY idx_dd_station (workstation_id, date_bucket),
  KEY idx_dd_factory (factory_id, date_bucket)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-缺陷类型日聚合';

CREATE TABLE IF NOT EXISTS agg_stats_defect_week (
  agg_id        BIGINT       NOT NULL AUTO_INCREMENT,
  week_start    DATE         NOT NULL,
  factory_id    INT          NOT NULL DEFAULT 0,
  line_id       INT          NOT NULL DEFAULT 0,
  workstation_id INT         NOT NULL DEFAULT 0,
  camera_id     BIGINT       NOT NULL DEFAULT 0,
  shift_id      BIGINT       NOT NULL DEFAULT 0,
  defect_type   VARCHAR(100) NOT NULL,
  severity      VARCHAR(20)  NOT NULL DEFAULT '',
  defect_count  BIGINT       NOT NULL DEFAULT 0,
  update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_dw (week_start, camera_id, shift_id, defect_type, severity),
  KEY idx_dw_type (defect_type, week_start),
  KEY idx_dw_line (line_id, week_start),
  KEY idx_dw_station (workstation_id, week_start),
  KEY idx_dw_factory (factory_id, week_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-缺陷类型周聚合';

CREATE TABLE IF NOT EXISTS agg_stats_defect_month (
  agg_id        BIGINT       NOT NULL AUTO_INCREMENT,
  month_start   DATE         NOT NULL,
  factory_id    INT          NOT NULL DEFAULT 0,
  line_id       INT          NOT NULL DEFAULT 0,
  workstation_id INT         NOT NULL DEFAULT 0,
  camera_id     BIGINT       NOT NULL DEFAULT 0,
  shift_id      BIGINT       NOT NULL DEFAULT 0,
  defect_type   VARCHAR(100) NOT NULL,
  severity      VARCHAR(20)  NOT NULL DEFAULT '',
  defect_count  BIGINT       NOT NULL DEFAULT 0,
  update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_dm (month_start, camera_id, shift_id, defect_type, severity),
  KEY idx_dm_type (defect_type, month_start),
  KEY idx_dm_line (line_id, month_start),
  KEY idx_dm_station (workstation_id, month_start),
  KEY idx_dm_factory (factory_id, month_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计对比-缺陷类型月聚合';

-- -----------------------------------------------------------------------------
-- ③ 行数红线守卫配置表
--
--    需求（2026-12-11 用户拍板）：
--      · 各表数据**尽量**不超过 100 万行 —— 软上限，只告警不删；
--      · **不能**超过 200 万行 —— 硬上限，超限先备份再裁剪最旧；
--      · 明细表保留期维持 **31 天**不变（不因行数压力压缩热数据窗口）。
--    做法：soft_limit 触发告警（TABLE_ROW_SOFT_LIMIT），hard_limit 触发
--          「先备份到 bak_<表名>_<yyyyMMddHHmm>，再按 time_column 删最旧」，
--          备份表保留 backup_retain_days 天后整表 DROP。
--
--    ★ 为什么不用「按天数保留」单一口径：现场日增量波动极大
--      （12-10 单日 36,569 行，12-01 仅 1,103 行，相差 33 倍），
--      纯按天数保留无法保证行数上限；纯按行数裁剪又会误删高价值数据。
--      两者取交集：先按 retain_days 删超期行，再按 hard_limit 兜底裁剪。
--
--    ★★ 竞态纪律：按天数删除只允许**一个**任务负责。
--      · defect_image_file / box / batch → 02:30 图片归档任务（搬进月表后删主表）
--      · defect_image_upload_log        → 02:40 UploadLogCleanupTask（7 天）
--      · sys_operation_log              → 02:00 DataCleanupTask（按条数留 5 万）
--      这些表在守卫里一律 retain_days=0，守卫**只做行数兜底**。
--      否则归档一旦滞后，守卫会把尚未归档的明细直接删掉（虽有备份表兜底，
--      但图像记录页按月表路由，备份表里的数据它读不到）——历史会凭空消失。
--      真正需要守卫按天数兜底的只有「无任何清理任务」的 fact_camera_heartbeat。
--
--    ★ 31 天保留期的行数核算（峰值日增 × 31 天）：
--      defect_image_file / box / camera_images 峰值 36,569~36,666 → 约 113 万行，
--      **会越过 100 万软上限并告警，但低于 200 万硬上限不会被裁剪** ——
--      这是用户明确接受的：「尽量不超过 100 万，不能超过 200 万」。
-- -----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS sys_table_row_guard (
  guard_id           BIGINT       NOT NULL AUTO_INCREMENT,
  table_name         VARCHAR(100) NOT NULL COMMENT '被守卫的表名（白名单校验）',
  time_column        VARCHAR(50)  NOT NULL COMMENT '裁剪用的时间列',
  soft_limit         BIGINT       NOT NULL DEFAULT 1000000 COMMENT '软上限 100 万：超限仅告警，不删数据',
  hard_limit         BIGINT       NOT NULL DEFAULT 2000000 COMMENT '硬上限 200 万：超限先备份再裁剪最旧数据',
  retain_days        INT          NOT NULL DEFAULT 0        COMMENT '按天数保留，0=不按天数裁剪',
  backup_retain_days INT          NOT NULL DEFAULT 90       COMMENT '备份表保留天数，超期 DROP',
  backup_enabled     TINYINT      NOT NULL DEFAULT 1        COMMENT '1=裁剪前先写备份表',
  is_enabled         TINYINT      NOT NULL DEFAULT 1,
  remark             VARCHAR(300) NULL,
  last_check_time    DATETIME     NULL,
  last_check_rows    BIGINT       NULL,
  update_time        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (guard_id),
  UNIQUE KEY uk_guard_table (table_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='表行数红线守卫配置（软 100 万告警 / 硬 200 万裁剪）';

-- 初始化守卫配置（每张表一行，NOT EXISTS 保证可重复执行）
-- 保留天数依据 2026-12-11 实测日增量反推，见每行 remark。

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'fact_camera_heartbeat','report_time',1000000,2000000,31,90,1,1,
       '★最紧急：实测 391,555 行、峰值日增 24,663 行、**当前无任何清理任务**。保留 31 天按峰值约 76 万行，低于软上限'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='fact_camera_heartbeat');

-- ★ 2026-12-23 用户拍板：defect_image_file / defect_image_box / camera_images 三张图片主表
--   软上限 100 万→200 万（与硬上限同值，消除 140~150 万行的日常软上限告警；硬上限 200 万裁剪不变）。
--   存量库由部署 SQL 执行等价 UPDATE，见 docs/archive/待优化项梳理与服务器确认-2026-12-23.md。

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'defect_image_file','capture_time',2000000,2000000,0,90,1,1,
       '实测 350,695 行、峰值日增 36,569 行。★retain_days=0：按天数删除归 02:30 图片归档任务所有（它把 31 天前数据搬进月表），守卫若也按天数删会在归档滞后时把未归档数据删掉，图像记录页就查不到历史了。守卫只做 200 万行数兜底；12-23 软上限调至 200 万'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='defect_image_file');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'defect_image_box','create_time',2000000,2000000,0,90,1,1,
       '与 defect_image_file 同生命周期（峰值日增 36,666 行）。★retain_days=0 同上：按天数删除归归档任务，守卫只做行数兜底；两者必须同步裁剪，否则产生孤儿框；12-23 软上限调至 200 万'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='defect_image_box');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'camera_images','capture_time',2000000,2000000,31,90,1,1,
       '兼容表，实测 351,156 行。保留 31 天按峰值约 113 万行。只删行不碰磁盘（磁盘归 730 天脚本）；12-23 软上限调至 200 万'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='camera_images');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'defect_image_upload_log','upload_time',1000000,2000000,0,30,1,1,
       '★实测 259,501 行、峰值日增 166,192 行（12-10）！按天数删除已由 02:40 UploadLogCleanupTask 负责（7 天，2026-12-08 决策），故 retain_days=0 不重复删；守卫只做 200 万行数兜底。峰值 7 天约 116 万行 → 越过软上限告警'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='defect_image_upload_log');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'defect_image_batch','upload_time',1000000,2000000,0,90,1,1,
       '实测 67,114 行、日增约 4,855 行，远低于软上限。★retain_days=0 同上：归档任务负责按月搬移，守卫仅作行数兜底'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='defect_image_batch');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'sys_operation_log','operation_time',1000000,2000000,0,90,1,1,
       '已有「保留最近 50000 条」按条数裁剪（DataCleanupTask），这里只做红线兜底，retain_days=0 不按天数删'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='sys_operation_log');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_defect_30m','time_bucket',1000000,2000000,90,0,0,1,
       '预聚合表可由明细重建，**不备份**（backup_enabled=0）。实测峰值 7,103 行/天，90 天约 64 万行'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_defect_30m');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_quality_30m','time_bucket',1000000,2000000,180,0,0,1,
       '39 相机 × 48 桶 = 1,872 行/天，180 天约 34 万行。不备份（可重建）'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_quality_30m');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_quality_day','date_bucket',1000000,2000000,1095,0,0,1,
       '39 相机 × 2 班次 = 78 行/天，3 年约 8.5 万行。支撑周/月/季粒度'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_quality_day');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_defect_day','date_bucket',1000000,2000000,1095,0,0,1,
       '实测 546 行/天，3 年约 60 万行。★用户拍板「可以超线」：允许越过软上限告警，不因行数压缩 3 年保留期'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_defect_day');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_quality_week','week_start',1000000,2000000,1825,0,0,1,
       '约 78 行/周，5 年约 2 万行'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_quality_week');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_defect_week','week_start',1000000,2000000,1825,0,0,1,
       '约 500 行/周，5 年约 13 万行'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_defect_week');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_quality_month','month_start',1000000,2000000,3650,0,0,1,
       '约 78 行/月，10 年约 9.4 千行'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_quality_month');

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_stats_defect_month','month_start',1000000,2000000,3650,0,0,1,
       '约 500 行/月，10 年约 6 万行'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_stats_defect_month');

-- -----------------------------------------------------------------------------
-- ④ 统计聚合任务记录表
--
--    ★ 教训：现有 analytics_aggregation_job 记录了「SUCCESS + 0 行」的假成功。
--      本表增加 rows_written 与 zero_rows_flag，**产出行数为 0 一律记 FAILED**，
--      并要求 message 写明原因。
-- -----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS stats_rollup_job (
  job_id        BIGINT      NOT NULL AUTO_INCREMENT,
  job_type      VARCHAR(40) NOT NULL COMMENT 'ROLLUP_30M / ROLLUP_DAY / ROLLUP_WEEK / ROLLUP_MONTH / BACKFILL',
  status        VARCHAR(20) NOT NULL COMMENT 'RUNNING / SUCCESS / FAILED / SKIPPED',
  start_date    DATE        NULL,
  end_date      DATE        NULL,
  quality_rows  INT         NOT NULL DEFAULT 0,
  defect_rows   INT         NOT NULL DEFAULT 0,
  -- 2026-12-11 新增：心跳小时表（17 号脚本）写入行数。
  -- 与 quality/defect 分列，因为三者的「0 行」含义不同：心跳为 0 说明相机全离线，
  -- 质量/缺陷为 0 说明明细没数据 —— 排障时必须能一眼分开。
  heartbeat_rows INT        NOT NULL DEFAULT 0,
  zero_rows_flag TINYINT    NOT NULL DEFAULT 0 COMMENT '1=本轮产出 0 行（按失败处理）',
  message       VARCHAR(500) NULL,
  error_detail  TEXT        NULL,
  trigger_source VARCHAR(30) NOT NULL DEFAULT 'SCHEDULE' COMMENT 'SCHEDULE / MANUAL / BACKFILL',
  start_time    DATETIME    NULL,
  finish_time   DATETIME    NULL,
  create_time   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (job_id),
  KEY idx_job_create (create_time),
  KEY idx_job_status (status),
  KEY idx_job_type (job_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='统计聚合任务记录（0 行产出按失败记）';

-- -----------------------------------------------------------------------------
-- ⑤ 自检：应看到 8 张聚合表 + 守卫表 + 任务表，守卫配置 15 行
-- -----------------------------------------------------------------------------

SELECT '聚合表' AS kind, COUNT(1) AS cnt
  FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = DATABASE()
   AND TABLE_NAME LIKE 'agg_stats_%'
UNION ALL
SELECT '守卫配置行', COUNT(1) FROM sys_table_row_guard
UNION ALL
SELECT '任务表', COUNT(1) FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stats_rollup_job';
