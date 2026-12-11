-- =============================================================================
-- 17_heartbeat_hour.sql —— 相机心跳小时聚合表（2026-12-11 新增）
--
-- 背景（现场 wms-new 只读实测，2026-12-11）：
--   1) fact_camera_heartbeat 实测 392,611 行、峰值日增 24,663 行，
--      **此前没有任何清理任务**；16 号脚本给它配了 31 天保留期（守卫按天数删）。
--   2) 明细一旦裁剪，31 天前的「心跳条数 / 状态分布 / 温度 / CPU / 内存 /
--      检测计数」就**永久消失** —— 且心跳表**没有归档月表**（与图片三表不同），
--      裁剪后无从回补。
--   3) 现有 agg_stats_quality_30m 只保留 180 天、且只带检测计数，
--      不含状态分布与设备健康指标，撑不起「按小时看历史」。
--
-- 因此本表把心跳明细按**整点小时**压成一行，长期保留（默认 3 年），
-- 承接明细裁剪后的历史。它是**设备健康维度**的小时表，与
-- agg_stats_quality_30m（质量维度、30 分钟桶）是互补关系，不是重复：
--   · 本表独有：心跳条数 / 运行·故障·停止·待机分布 / 温度·CPU·内存的均值与极值 /
--                故障信息条数 / 该小时首末心跳时间
--   · 两表共有：detect / ok / ng（口径完全一致，可交叉对账）
--
-- ★ 本表**不可由明细重建**：31 天后明细已被守卫裁剪，聚合行是唯一历史。
--   所以守卫配置里 backup_enabled=1（与 agg_stats_* 的 0 相反）。
--
-- 幂等：CREATE TABLE IF NOT EXISTS + NOT EXISTS 插入，可重复执行。
-- 部署顺序：16 → 17 → 启动新 jar。纯建表与配置，无 DELETE/DROP。
-- =============================================================================

SET NAMES utf8mb4;

-- -----------------------------------------------------------------------------
-- ① 心跳小时聚合表
--
--    维度：相机 × 整点小时。班次边界 08:00 / 20:00 都落在整点上，
--    所以**一个小时桶必然整体落在某一个班次内**，shift_id 由桶唯一确定，
--    放进唯一键不会把同一小时拆成两行。
--
--    ★ 为什么用 LEFT JOIN dim_camera 而不是 INNER JOIN：
--      未建档相机（现场存在，如 DA8119456）的心跳也是真实历史，
--      INNER JOIN 会把它们整条丢掉。维度缺失时记 0，相机身份靠
--      camera_id + camera_code 保留。
--
--    ★ 为什么不把 product_name 放进维度：现场实测一台相机一天内会换产品
--      （13 种 product_name），放进唯一键会把一小时拆成多行、且「这一小时
--      到底算哪种产品」没有定义。产品维度由 camera_status 当前值承载。
-- -----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS agg_heartbeat_hour (
  agg_id            BIGINT       NOT NULL AUTO_INCREMENT,
  hour_bucket       DATETIME     NOT NULL COMMENT '整点桶起点（HH:00:00）',
  camera_id         BIGINT       NOT NULL DEFAULT 0 COMMENT 'fact_camera_heartbeat.camera_id',
  camera_code       VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '设备第一身份标识',
  factory_id        INT          NOT NULL DEFAULT 0 COMMENT 'dim_camera 关联，缺失记 0',
  line_id           INT          NOT NULL DEFAULT 0,
  workstation_id    INT          NOT NULL DEFAULT 0,
  shift_id          BIGINT       NOT NULL DEFAULT 0 COMMENT '1=白班 08-20，2=夜班 20-08',

  heartbeat_count   INT          NOT NULL DEFAULT 0 COMMENT '该小时心跳条数（写入侧按相机节流，约 57-58 条/小时）',
  run_count         INT          NOT NULL DEFAULT 0 COMMENT 'camera_status=1 运行',
  fault_count       INT          NOT NULL DEFAULT 0 COMMENT 'camera_status=2 故障',
  stop_count        INT          NOT NULL DEFAULT 0 COMMENT 'camera_status=0 停止',
  standby_count     INT          NOT NULL DEFAULT 0 COMMENT 'camera_status=3 待机',
  error_count       INT          NOT NULL DEFAULT 0 COMMENT 'error_message 非空的条数',

  detect_count      BIGINT       NOT NULL DEFAULT 0 COMMENT '检测总数=recognize_count 相邻差分（与 agg_stats_quality_30m 同口径）',
  ok_count          BIGINT       NOT NULL DEFAULT 0 COMMENT 'correct_count 差分',
  ng_count          BIGINT       NOT NULL DEFAULT 0 COMMENT 'abnormal_count 差分',

  temp_avg          DECIMAL(6,2) NULL COMMENT '温度均值（实测区间 0~93℃）',
  temp_max          DECIMAL(6,2) NULL,
  temp_min          DECIMAL(6,2) NULL,
  cpu_avg           DECIMAL(6,2) NULL COMMENT 'CPU 均值（实测区间 0~71.5%）',
  cpu_max           DECIMAL(6,2) NULL,
  mem_avg           DECIMAL(6,2) NULL COMMENT '内存均值（实测区间 10~51%）',
  mem_max           DECIMAL(6,2) NULL,

  first_report_time DATETIME     NULL COMMENT '该小时最早一条心跳',
  last_report_time  DATETIME     NULL COMMENT '该小时最晚一条心跳',
  update_time       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,

  PRIMARY KEY (agg_id),
  UNIQUE KEY uk_hbh (hour_bucket, camera_id),
  KEY idx_hbh_code (camera_code, hour_bucket),
  KEY idx_hbh_line (line_id, hour_bucket),
  KEY idx_hbh_station (workstation_id, hour_bucket),
  KEY idx_hbh_factory (factory_id, hour_bucket)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='相机心跳小时聚合（承接 31 天明细裁剪后的长期历史，不可由明细重建）';

-- -----------------------------------------------------------------------------
-- ② 行数红线守卫配置
--
--    行数核算（现场实测 24 台有心跳的相机、39 台已建档）：
--      24 台 × 24 小时 = 576 行/天 → 3 年 1095 天 ≈ 63 万行
--      39 台 × 24 小时 = 936 行/天 → 3 年 1095 天 ≈ 102 万行（越过软上限，仅告警）
--    两者都**低于 200 万硬上限**，不会被裁剪 —— 与用户拍板的口径一致：
--    「尽量不超过 100 万，不能超过 200 万」。
--
--    ★ retain_days=1095（3 年）而不是更长：本表是小时粒度，3 年以上的小时数据
--      实际只会用于「某天某小时设备是否正常」，日/周/月粒度由
--      agg_stats_quality_day/week/month 承担（3~10 年）。再长只会白占行数。
--
--    ★ backup_enabled=1：本表**不可由明细重建**（明细 31 天后被裁剪），
--      与 agg_stats_* 的 0 相反。守卫裁剪前必须先备份。
-- -----------------------------------------------------------------------------

INSERT INTO sys_table_row_guard(table_name,time_column,soft_limit,hard_limit,retain_days,backup_retain_days,backup_enabled,is_enabled,remark)
SELECT 'agg_heartbeat_hour','hour_bucket',1000000,2000000,1095,180,1,1,
       '★心跳小时聚合（24 相机×24h=576 行/天，3 年约 63 万行；39 台则约 102 万行越过软上限仅告警）。★backup_enabled=1：明细 31 天后被守卫裁剪且心跳无归档月表，本表是唯一历史、**不可重建**，裁剪前必须备份'
WHERE NOT EXISTS (SELECT 1 FROM sys_table_row_guard WHERE table_name='agg_heartbeat_hour');

-- -----------------------------------------------------------------------------
-- ③ 自检：应看到 1 张小时表 + 守卫配置新增 1 行
-- -----------------------------------------------------------------------------

SELECT '小时聚合表' AS kind, COUNT(1) AS cnt
  FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agg_heartbeat_hour'
UNION ALL
SELECT '守卫配置总行数', COUNT(1) FROM sys_table_row_guard
UNION ALL
SELECT '心跳守卫保留天数', retain_days FROM sys_table_row_guard
 WHERE table_name = 'fact_camera_heartbeat';
