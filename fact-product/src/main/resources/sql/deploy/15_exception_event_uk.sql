-- =============================================================================
-- 15_exception_event_uk.sql —— 异常事件唯一键变更（2026-12-11，现场 P0 修复）
--
-- 背景（现场实测）：
--   原唯一键 uk_source_type_open (source_key, event_type, is_resolved) 允许
--   「一条未解决 + 一条已解决」并存（设计初衷是保留「修好又坏」的时间线）。
--   但未解决行要转已解决时（markRecovered / 人工 resolve），必然与历史已解决行
--   撞唯一键 → MySQL 抛 Duplicate entry → markRecovered 返回 0 → 告警永远挂着。
--   调用方是 `if (n > 0) log.info` 才打日志 → 整个失败过程完全静默。
--   现场实测：17 条 HEARTBEAT_TIMEOUT 未解决，其中 10 台相机心跳早已恢复。
--   即「第一次解除成功，第二次起永远解除不了」。
--
-- 变更：唯一键改为 uk_source_type (source_key, event_type)，每个事件源同一类型
--   永远只有一行。复发时由应用层 report() 的 ON DUPLICATE 子句原地重新打开
--   （is_resolved=0、清空 resolved_/acknowledged_ 各列、first_seen_at 与
--   occurrence_count 按新一轮重新计时）。
--   ★ 代价：不再保留历史周期时间线 —— 这是为了「解除可靠」做的取舍。
--
-- ★★ 执行前必须先备份该表（本脚本会 DELETE 重复行，不可逆）：
--     mysqldump -uroot -p --single-transaction wms-new sys_exception_event > /tmp/sys_exception_event_bak.sql
--
-- 幂等：可重复执行（删除与建索引都先查 information_schema 判断）。
-- 部署顺序：必须「先执行本脚本，再启动新版本 jar」。
--   若只发版不执行本脚本，新代码在旧唯一键下行为与现在一致（问题依旧，不会更坏）。
-- =============================================================================

SET NAMES utf8mb4;

-- -----------------------------------------------------------------------------
-- ① 合并重复行：同 (source_key, event_type) 同时存在「未解决」与「已解决」时，
--    保留未解决行、删除已解决行（旧唯一键下这两行可以并存）。
--    只有已解决行的键（当前无未解决事件）保持不动。
-- -----------------------------------------------------------------------------
DELETE r
  FROM `sys_exception_event` r
  JOIN `sys_exception_event` o
    ON o.source_key  = r.source_key
   AND o.event_type  = r.event_type
   AND o.is_resolved = 0
 WHERE r.is_resolved = 1;

-- -----------------------------------------------------------------------------
-- ② 兜底：同键仍有多行时（旧键理论上只允许 1 open + 1 resolved，
--    但库可能被手工改过），只保留 event_id 最大的一行。
--    用自连接而非派生表，避免 MySQL「同表子查询删除」限制。
-- -----------------------------------------------------------------------------
DELETE e
  FROM `sys_exception_event` e
  JOIN `sys_exception_event` k
    ON k.source_key = e.source_key
   AND k.event_type = e.event_type
   AND k.event_id   > e.event_id;

-- -----------------------------------------------------------------------------
-- ③ 删除旧唯一键（含 is_resolved 的三列键）
-- -----------------------------------------------------------------------------
SET @old_uk = (
  SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE()
     AND TABLE_NAME   = 'sys_exception_event'
     AND INDEX_NAME   = 'uk_source_type_open'
);
SET @drop_uk = IF(@old_uk > 0,
  'ALTER TABLE `sys_exception_event` DROP INDEX `uk_source_type_open`',
  'SELECT 1');
PREPARE drop_uk_stmt FROM @drop_uk;
EXECUTE drop_uk_stmt;
DEALLOCATE PREPARE drop_uk_stmt;

-- -----------------------------------------------------------------------------
-- ④ 新建唯一键 (source_key, event_type)
-- -----------------------------------------------------------------------------
SET @new_uk = (
  SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
   WHERE TABLE_SCHEMA = DATABASE()
     AND TABLE_NAME   = 'sys_exception_event'
     AND INDEX_NAME   = 'uk_source_type'
);
SET @add_uk = IF(@new_uk = 0,
  'ALTER TABLE `sys_exception_event` ADD UNIQUE KEY `uk_source_type` (`source_key`, `event_type`)',
  'SELECT 1');
PREPARE add_uk_stmt FROM @add_uk;
EXECUTE add_uk_stmt;
DEALLOCATE PREPARE add_uk_stmt;

-- -----------------------------------------------------------------------------
-- ⑤ 自检：执行后应看到 uk_source_type 两列，且 uk_source_type_open 不存在
-- -----------------------------------------------------------------------------
SELECT INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE()
   AND TABLE_NAME   = 'sys_exception_event'
   AND NON_UNIQUE   = 0
   AND INDEX_NAME  <> 'PRIMARY'
 ORDER BY INDEX_NAME, SEQ_IN_INDEX;
