-- =============================================================================
-- 09_alert_rules.sql —— 告警规则表 + 静默标记（2026-12-08）
--
-- 背景：老板拍板「规则入表 + 静默窗口要设」。阈值不再散落在 yml / 脚本 / 代码里，
--   统一放 sys_alert_rule，由巡检任务每次执行时读取；现场改规则只改数据、不改代码。
--   代价是「现场与模板漂移」风险 —— 规则表由应用侧 API 管理，verify.sh 增加断言。
--
-- 静默语义：静默期间事件**照常入库**，只是 is_silenced=1，列表标记「静默中」。
--   这样不会丢历史，也不会用「没告警」误表示「监控正常」。
--
-- 幂等：全文件可重复执行（CREATE IF NOT EXISTS + 动态 ALTER + INSERT WHERE NOT EXISTS）。
-- 注意：01→05 仍是全新建库序列，本文件与 06/07/08 一样属于幂等补丁，不进 init-database.sh。
-- =============================================================================

CREATE TABLE IF NOT EXISTS `sys_alert_rule` (
  `rule_id`          bigint       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `rule_key`         varchar(64)  NOT NULL COMMENT '规则标识，如 camera.heartbeat-timeout',
  `category`         varchar(20)  NOT NULL COMMENT '归属域：SERVER/CAMERA/IMAGE/BUSINESS/SECURITY',
  `event_type`       varchar(50)  NOT NULL COMMENT '产生的事件类型',
  `enabled`          tinyint      NOT NULL DEFAULT 1 COMMENT '1=启用 0=停用（停用后巡检不产生事件）',
  `severity`         varchar(20)  NOT NULL DEFAULT 'WARNING' COMMENT '默认级别；任务可按超阈值倍数升级',
  `threshold_json`   json         DEFAULT NULL COMMENT '阈值参数，键名由各巡检任务约定，见下方初始化值',
  `window_minutes`   int          NOT NULL DEFAULT 60 COMMENT '统计窗口（分钟）',
  `min_samples`      int          NOT NULL DEFAULT 0 COMMENT '最小样本量；0=不设下限',
  `silence_enabled`  tinyint      NOT NULL DEFAULT 0 COMMENT '1=启用静默窗口',
  `silence_start`    varchar(5)   DEFAULT NULL COMMENT '静默开始 HH:mm（含）',
  `silence_end`      varchar(5)   DEFAULT NULL COMMENT '静默结束 HH:mm（不含）；end<=start 表示跨午夜',
  `owner`            varchar(100) DEFAULT NULL COMMENT '规则负责人/团队',
  `suggested_action` varchar(500) DEFAULT NULL COMMENT '事件建议处理措施',
  `description`      varchar(500) DEFAULT NULL COMMENT '规则说明',
  `create_time`      datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time`      datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`rule_id`),
  UNIQUE KEY `uk_rule_key` (`rule_key`),
  KEY `idx_category` (`category`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='告警规则配置（阈值/启停/静默窗口）';

-- MySQL 8 不支持 ADD COLUMN IF NOT EXISTS，用 information_schema 动态判断（幂等）
SET @cds_col_exists = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'sys_exception_event'
    AND COLUMN_NAME = 'is_silenced'
);
SET @cds_ddl = IF(@cds_col_exists = 0,
  'ALTER TABLE `sys_exception_event` ADD COLUMN `is_silenced` tinyint NOT NULL DEFAULT 0 COMMENT ''1=静默窗口内产生，仅记录不推送'' AFTER `resolve_comment`',
  'SELECT 1');
PREPARE cds_stmt FROM @cds_ddl;
EXECUTE cds_stmt;
DEALLOCATE PREPARE cds_stmt;

-- -----------------------------------------------------------------------------
-- 初始化规则（只插入不存在的，不覆盖现场已改过的阈值）
--
-- 阈值口径（老板 2026-12-08 拍板）：
--   心跳离线      5 分钟
--   数据断流      同工位近 7 天同时段均值的 10%（基线样本 < 30 不判）
--   产量骤降      同时段均值的 50%（基线样本 < 30 不判）
--   未建档设备    1 小时内被拒 ≥ 3 次
--   令牌缺失      有效 REAL 相机无启用令牌即报（每日汇总）
-- -----------------------------------------------------------------------------
INSERT INTO `sys_alert_rule`
  (`rule_key`, `category`, `event_type`, `enabled`, `severity`, `threshold_json`,
   `window_minutes`, `min_samples`, `silence_enabled`, `silence_start`, `silence_end`,
   `owner`, `suggested_action`, `description`)
SELECT * FROM (
  SELECT
    'camera.heartbeat-timeout' AS rule_key, 'CAMERA' AS category,
    'HEARTBEAT_TIMEOUT' AS event_type, 1 AS enabled, 'HIGH' AS severity,
    CAST('{"timeoutMinutes":5}' AS JSON) AS threshold_json,
    60 AS window_minutes, 0 AS min_samples, 0 AS silence_enabled, NULL AS silence_start, NULL AS silence_end,
    '现场设备' AS owner,
    CAST('检查相机供电/网线与采集程序；心跳恢复后告警自动解除。' AS CHAR(500)) AS suggested_action,
    CAST('心跳超过 5 分钟未更新即离线。独立巡检扫表，不依赖设备上报。' AS CHAR(500)) AS description
  UNION ALL SELECT
    'business.data-stall', 'BUSINESS', 'DATA_STALL', 1, 'HIGH',
    CAST('{"baselineRatio":0.10,"minBaseline":30,"windowMinutes":30}' AS JSON),
    30, 0, 0, NULL, NULL,
    '产线/研发',
    CAST('确认相机是否在线：若心跳已离线按 HEARTBEAT_TIMEOUT 处理；心跳正常则查采集程序与上传链路。' AS CHAR(500)),
    CAST('心跳正常但图片停止上报；与近 7 天同时段基线比低于 10%。' AS CHAR(500))
  UNION ALL SELECT
    'business.output-drop', 'BUSINESS', 'OUTPUT_DROP', 1, 'WARNING',
    CAST('{"dropRatio":0.50,"minBaseline":30,"windowMinutes":30}' AS JSON),
    30, 0, 0, NULL, NULL,
    '产线/产品',
    CAST('对比同时段历史产量，确认是否停线、换型或采集异常。' AS CHAR(500)),
    CAST('图片量低于同时段基线 50%，但未到数据断流程度。' AS CHAR(500))
  UNION ALL SELECT
    'camera.unconfigured-device', 'CAMERA', 'DEVICE_NOT_CONFIGURED', 1, 'WARNING',
    CAST('{"windowMinutes":60,"minCount":3}' AS JSON),
    60, 0, 0, NULL, NULL,
    '现场设备',
    CAST('在相机档案中登记该 deviceId 并建立工位映射，告警随首次成功心跳自动解除。' AS CHAR(500)),
    CAST('未建档设备持续上报：1 小时内被拒 3 次以上。' AS CHAR(500))
  UNION ALL SELECT
    'security.token-missing', 'SECURITY', 'TOKEN_MISSING', 1, 'HIGH',
    CAST('{}' AS JSON),
    1440, 0, 0, NULL, NULL,
    '安全/运维',
    CAST('为缺失令牌的有效 REAL 相机生成设备令牌并下发；配置完成后次日巡检自动解除。' AS CHAR(500)),
    CAST('有效 REAL 相机无启用设备令牌（每日 03:00 汇总）。' AS CHAR(500))
  UNION ALL SELECT
    'image.upload-failure-rate', 'IMAGE', 'UPLOAD_FAILURE_RATE', 1, 'HIGH',
    CAST('{"thresholdPercent":5,"minSamples":20}' AS JSON),
    60, 20, 0, NULL, NULL,
    '研发-后端',
    CAST('到异常中心查看失败原因与隔离样本，重点排查失败率最高的相机。' AS CHAR(500)),
    CAST('滑动窗口上传失败率超阈值（已有任务改为读本表阈值）。' AS CHAR(500))
) AS seed
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_alert_rule` r WHERE r.rule_key = seed.rule_key
);

-- 便于核对：执行后可 SELECT rule_key, enabled, threshold_json FROM sys_alert_rule ORDER BY rule_key;
