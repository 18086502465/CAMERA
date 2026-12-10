-- =============================================================================
-- 12_alert_rules_p1.sql —— 告警二期 P1 两条新规则登记（2026-12-10）
--
-- 为什么单独一份：09_alert_rules.sql 是 P0 那批（心跳/断流/未建档/令牌/失败率），
--   10_task_heartbeat.sql 只登记了 system.task-stale。P1 的「慢查询巡检」
--   （SlowQueryWatchTask）与「TEST 相机混入产线」（TestCameraInProductionTask）
--   代码里都按 rule_key 读启停/级别/阈值 —— **规则表缺行时按兜底值运行**，
--   功能不会坏，但规则页上看不到、改不动，运维等于失去这个开关。
--   故补这一份把它们纳入表管理。
--
-- 幂等：INSERT ... WHERE NOT EXISTS（与 09 同款 seed 写法），可重复执行。
-- 与 06~11 一样属于幂等补丁，不进 init-database.sh 的 01→05 建库序列。
-- =============================================================================

INSERT INTO `sys_alert_rule`
  (`rule_key`, `category`, `event_type`, `enabled`, `severity`, `threshold_json`,
   `window_minutes`, `min_samples`, `silence_enabled`, `silence_start`, `silence_end`,
   `owner`, `suggested_action`, `description`)
SELECT
  'system.slow-query', 'SERVER', 'SLOW_QUERY', 1, 'WARNING',
  CAST('{"slowSeconds":5,"minSlowCount":3}' AS JSON),
  10, 0, 0, NULL, NULL,
  '研发-后端',
  CAST('看异常详情的慢会话数与连接数；确认是报表/导出类大查询还是缺索引，必要时临时加索引或错峰。' AS CHAR(500)),
  CAST('information_schema.processlist 中执行超 5 秒的非空闲会话 ≥3 条（每 5 分钟巡检）。' AS CHAR(500))
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_alert_rule` WHERE `rule_key` = 'system.slow-query'
);

INSERT INTO `sys_alert_rule`
  (`rule_key`, `category`, `event_type`, `enabled`, `severity`, `threshold_json`,
   `window_minutes`, `min_samples`, `silence_enabled`, `silence_start`, `silence_end`,
   `owner`, `suggested_action`, `description`)
SELECT
  'business.test-camera-production', 'BUSINESS', 'TEST_CAMERA_IN_PRODUCTION', 1, 'WARNING',
  CAST('{"windowHours":24,"maxListed":20}' AS JSON),
  1440, 0, 0, NULL, NULL,
  '产线/产品',
  CAST('核对 dim_camera.camera_type：产线在用相机改为 REAL 并纳入保护集；纯测试相机停用上报。' AS CHAR(500)),
  CAST('近 24 小时仍有图片上报的 TEST 相机（每日 07:30 汇总一条）；这些图每小时会被清理。' AS CHAR(500))
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_alert_rule` WHERE `rule_key` = 'business.test-camera-production'
);

-- 核对：SELECT rule_key, enabled, severity, threshold_json FROM sys_alert_rule
--       WHERE rule_key IN ('system.slow-query','business.test-camera-production');
