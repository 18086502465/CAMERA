-- =============================================================================
-- 10_task_heartbeat.sql —— 定时任务心跳表 + 失联巡检规则（2026-12-10，P1-2 / H6）
--
-- 背景：现场踩过「改脚本模板不改现场 cron，磁盘巡检一直监控错分区」——任务静默
--   停摆无人感知。各关键 @Scheduled 任务入口写 sys_task_heartbeat，独立巡检
--   TaskStaleWatchTask 扫表，超 2×预期周期未更新 → TASK_STALE（SERVER 域）。
--
-- 幂等：CREATE TABLE IF NOT EXISTS + INSERT ... WHERE NOT EXISTS，可重复执行。
-- 与 06/07/08/09 一样属于幂等补丁，不进 init-database.sh 的 01→05 建库序列。
-- =============================================================================

CREATE TABLE IF NOT EXISTS `sys_task_heartbeat` (
  `task_key`      varchar(100) NOT NULL COMMENT '任务唯一键，如 device.heartbeat-watch',
  `last_run_at`   datetime     NOT NULL COMMENT '最近一次执行时间',
  `first_seen_at` datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次登记时间',
  PRIMARY KEY (`task_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='定时任务心跳（失联巡检数据源）';

-- 规则登记：巡检任务按 rule_key 读启停/级别；规则表缺失时任务内有兜底，不影响告警。
INSERT INTO `sys_alert_rule`
  (`rule_key`, `category`, `event_type`, `enabled`, `severity`, `threshold_json`,
   `window_minutes`, `min_samples`, `silence_enabled`, `silence_start`, `silence_end`,
   `owner`, `suggested_action`, `description`)
SELECT
  'system.task-stale', 'SERVER', 'TASK_STALE', 1, 'HIGH',
  CAST('{"minThresholdMinutes":10}' AS JSON),
  60, 0, 0, NULL, NULL,
  '运维/研发',
  CAST('检查任务是否被禁用、现场 cron 是否与模板一致；恢复后告警自动解除。' AS CHAR(500)),
  CAST('关键定时任务超过 2×预期周期未更新心跳即失联告警。' AS CHAR(500))
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_alert_rule` WHERE `rule_key` = 'system.task-stale'
);
