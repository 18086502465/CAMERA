-- =============================================================================
-- 11_event_ack.sql —— 异常事件认领闭环字段（2026-12-10，P1-8 / 体系规划 §3.5）
--
-- 背景：此前只有「已解决」，没有「谁在处理」。运维看到告警后无法标记认领，
--   团队之间重复处理或互相以为对方在处理。加两列支持三态：
--   未解决（is_resolved=0 且 acknowledged_at IS NULL）
--   → 处理中（is_resolved=0 且 acknowledged_at IS NOT NULL）
--   → 已解决（is_resolved=1）
--
-- 幂等：MySQL 8 不支持 ADD COLUMN IF NOT EXISTS，用 information_schema 动态判断。
-- 与 06→10 一样属于幂等补丁，不进 init-database.sh 的 01→05 建库序列。
-- =============================================================================

SET @ack_by_exists = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'sys_exception_event'
    AND COLUMN_NAME = 'acknowledged_by'
);
SET @ack_ddl = IF(@ack_by_exists = 0,
  'ALTER TABLE `sys_exception_event` ADD COLUMN `acknowledged_by` varchar(100) DEFAULT NULL COMMENT ''认领人'' AFTER `resolved_by`',
  'SELECT 1');
PREPARE ack_by_stmt FROM @ack_ddl;
EXECUTE ack_by_stmt;
DEALLOCATE PREPARE ack_by_stmt;

SET @ack_at_exists = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'sys_exception_event'
    AND COLUMN_NAME = 'acknowledged_at'
);
SET @ack_at_ddl = IF(@ack_at_exists = 0,
  'ALTER TABLE `sys_exception_event` ADD COLUMN `acknowledged_at` datetime DEFAULT NULL COMMENT ''认领时间'' AFTER `acknowledged_by`',
  'SELECT 1');
PREPARE ack_at_stmt FROM @ack_at_ddl;
EXECUTE ack_at_stmt;
DEALLOCATE PREPARE ack_at_stmt;
