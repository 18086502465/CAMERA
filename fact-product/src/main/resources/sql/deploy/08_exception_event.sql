-- =============================================================================
-- 08_exception_event.sql —— 统一异常事件表（2026-12-08）
--
-- 背景：现场排查发现「图片上传失败率无监控手段」，且现有 fact_anomaly_alert
--   无法承载三类异构异常（服务器 / 相机 / 图片上报）：
--     ① 字段语义混杂 —— line_id/station_id/workstation_id 三套产线维度并存，
--        message 与 alert_message、severity 与 alert_level 重复，脚本与 Java 各写各的；
--     ② 只能「插入或更新」，没有 occurrence_count，同一问题 30 分钟一条把页面刷爆；
--     ③ 没有 category 维度，服务器异常与相机异常混在一个列表里靠 alert_type 猜；
--     ④ 图片解析失败的原始样本被删除（本次已改为隔离），需要 detail_json + ref_path
--        把「魔数/截断判据/隔离样本路径」一起存下来才叫「可展示、可取证」。
--
-- 本表是「异常中心」的唯一数据源。fact_anomaly_alert 保持不动（现有告警页继续读它），
-- 迁移期双写，稳定后前端切换到本表。
--
-- 幂等：CREATE TABLE IF NOT EXISTS，可重复执行。
-- =============================================================================

CREATE TABLE IF NOT EXISTS `sys_exception_event` (
  `event_id`         bigint       NOT NULL AUTO_INCREMENT COMMENT '主键',
  -- ---- 分类 ----
  `category`         varchar(20)  NOT NULL COMMENT '大类：SERVER=服务器/运维，CAMERA=相机，IMAGE=图片上报，BUSINESS=业务与数据质量，SECURITY=安全与合规（2026-12-08 扩为五类）',
  `event_type`       varchar(50)  NOT NULL COMMENT '细分类型，见设计文档枚举表',
  `severity`         varchar(20)  NOT NULL DEFAULT 'WARNING' COMMENT 'CRITICAL/HIGH/WARNING/INFO',
  -- ---- 去重 ----
  `source_key`       varchar(200) NOT NULL COMMENT '去重键：同一对象同一类型合并为一条，如 camera:DA6560407 / mount:/main',
  `occurrence_count` int          NOT NULL DEFAULT '1' COMMENT '累计发生次数（去重后累加，不刷屏）',
  `first_seen_at`    datetime     NOT NULL COMMENT '首次发生时间',
  `last_seen_at`     datetime     NOT NULL COMMENT '最近发生时间（列表默认按它倒序）',
  -- ---- 内容 ----
  `title`            varchar(200) NOT NULL COMMENT '一句话标题（列表主列）',
  `message`          varchar(2000) NOT NULL COMMENT '正文。★ 关键信息放前 500 字：列表与通知会截断',
  `detail_json`      json         DEFAULT NULL COMMENT '结构化上下文：魔数/截断判据/阈值/实测值等，供详情抽屉渲染',
  `suggested_action` varchar(500) DEFAULT NULL COMMENT '建议处理措施（现场可直接照做）',
  -- ---- 关联对象 ----
  `camera_code`      varchar(50)  DEFAULT NULL COMMENT '关联相机编码（CAMERA / IMAGE 类必填）',
  `ref_path`         varchar(500) DEFAULT NULL COMMENT '关联样本或日志路径，如隔离样本 relativePath',
  -- ---- 处理状态 ----
  `is_resolved`      tinyint      NOT NULL DEFAULT '0' COMMENT '0=未解决 1=已解决',
  `resolved_by`      varchar(100) DEFAULT NULL COMMENT '处理人',
  `resolved_at`      datetime     DEFAULT NULL COMMENT '处理时间',
  `resolve_comment`  varchar(500) DEFAULT NULL COMMENT '处理说明',
  `create_time`      datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time`      datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`event_id`),
  -- 去重的唯一约束：同一对象 + 同一类型 → 只有一条，重复上报只累加 occurrence_count。
  -- ★ 2026-12-11 变更：原先把 is_resolved 放进唯一键（三列键 uk_source_type_open），
  --   允许「一条未解决 + 一条已解决」并存以保留「修好又坏」的时间线 —— 但未解决行转已解决时
  --   必然撞历史已解决行，markRecovered 恒返回 0，告警永远无法自动解除（现场 P0）。
  --   现改为两列键：复发时由应用层 report() 的 ON DUPLICATE 子句原地重新打开。
  --   存量库由 15_exception_event_uk.sql 迁移（本表 IF NOT EXISTS，已存在的库不受影响）。
  UNIQUE KEY `uk_source_type` (`source_key`, `event_type`),
  KEY `idx_category_time` (`category`, `last_seen_at`),
  KEY `idx_open_severity` (`is_resolved`, `severity`, `last_seen_at`),
  KEY `idx_camera` (`camera_code`),
  KEY `idx_event_type` (`event_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='统一异常事件表（服务器/相机/图片上报）——异常中心唯一数据源';

-- -----------------------------------------------------------------------------
-- 事件类型枚举（约定，不做外键约束；新增类型同步设计文档与前端字典）
--
-- SERVER（服务器 / 运维，多由 shell 脚本与定时任务写入）
--   DISK_USAGE_HIGH        分区水位超阈值
--   DISK_CAPACITY_LOW      按日增推算剩余可写天数不足
--   BACKUP_FAILED          数据库备份缺失/过期
--   CLEANUP_FAILED         清理脚本失败（图片/TEST 相机）
--   ARCHIVE_FAILED         月度归档失败
--   DAILY_REPORT_FAILED    日报快照生成失败
--   SCHEMA_INDEX_MISSING   启动期补建唯一索引失败
--   LICENSE_EXPIRED        授权到期/无效
--   SERVICE_RESTART        服务异常重启（NRestarts 增加）
--   MYSQL_SLOW_QUERY       慢查询/连接异常
--
-- CAMERA（相机，多由 device 域心跳链路与告警监听器写入）
--   HEARTBEAT_TIMEOUT      心跳超时离线（★ 现场实测当前完全缺失，是最大盲区）
--   HEARTBEAT_RECOVERED    离线后恢复（配对事件）
--   TEMPERATURE_HIGH       超温（现场 2 台 TEST 相机恒定 71℃）
--   CPU_HIGH / MEMORY_HIGH 资源超阈值
--   COUNTER_RESET          检测计数器重置
--   DEVICE_NOT_CONFIGURED  设备上报但未在 dim_camera 建档
--   TOKEN_INVALID          设备令牌校验失败
--
-- IMAGE（图片上报，defect 域上传链路写入）
--   IMAGE_CONTENT_INVALID  ImageIO 解码失败（★ 现场 14 天 4174 次，现已隔离样本）
--   IMAGE_SIZE_INVALID     疑似 1px/2px 占位图
--   FILE_NAME_MISMATCH     metadata 文件名与实际上传不一致
--   UNSUPPORTED_FORMAT     扩展名不在白名单
--   UPLOAD_FAILED          multipart 解析异常 / 客户端断流（Broken pipe）
--   UPLOAD_FAILURE_RATE    滑动窗口失败率超阈值（★ 新增能力，解决「失败率无监控」）
--
-- 2026-12-08 扩展的两个大类（列宽 varchar(20) 足够，无需改表结构；详见
--   docs/平台告警体系规划与设计.md）：
-- BUSINESS（业务与数据质量）
--   DATA_STALL             心跳正常但图片停止上报（按工位近 7 天同时段基线判定）
--   OUTPUT_DROP            图片量 / 产量环比骤降
--   TEST_CAMERA_IN_PROD    TEST 相机产生 REAL 产量
--   QUALITY_RATE_ABNORMAL  良品率 / 计数口径异常
-- SECURITY（安全与合规）
--   TOKEN_MISSING          有效相机无启用设备令牌
--   TOKEN_INVALID          设备令牌校验失败
--   ANONYMOUS_PROBE        匿名访问敏感端点暴增
--   UNAUTHORIZED_ACCESS    越权访问 / 白名单外访问
--   SENSITIVE_CONFIG_CHANGE 管理员变更敏感配置
-- -----------------------------------------------------------------------------

-- =============================================================================
-- 存量迁移（可选，第一期可不做）
--
-- 把 fact_anomaly_alert 的历史告警导入本表，便于异常中心一上线就有数据可看。
-- 映射规则：
--   category   按 alert_type 前缀判定：DISK_/BACKUP_/CLEANUP_/ARCHIVE_/DAILY_/SCHEMA_/LICENSE_ → SERVER
--              TEMPERATURE_/CPU_/MEMORY_/HEARTBEAT_ → CAMERA；UPLOAD_/IMAGE_ → IMAGE
--   source_key 无法还原对象时用 'legacy:alert:<alert_id>'，保证唯一键不冲突
-- =============================================================================
/*
INSERT INTO sys_exception_event
  (category, event_type, severity, source_key, occurrence_count,
   first_seen_at, last_seen_at, title, message, is_resolved,
   resolved_by, resolved_at, resolve_comment, create_time, update_time)
SELECT
  CASE
    WHEN a.alert_type LIKE 'DISK%' OR a.alert_type LIKE 'BACKUP%' OR a.alert_type LIKE 'CLEANUP%'
      OR a.alert_type LIKE 'ARCHIVE%' OR a.alert_type LIKE 'DAILY%' OR a.alert_type LIKE 'SCHEMA%'
      OR a.alert_type LIKE 'LICENSE%' THEN 'SERVER'
    WHEN a.alert_type LIKE 'UPLOAD%' OR a.alert_type LIKE 'IMAGE%' THEN 'IMAGE'
    ELSE 'CAMERA'
  END AS category,
  IFNULL(a.alert_type, 'UNKNOWN') AS event_type,
  CASE UPPER(IFNULL(a.alert_level, a.severity, 'WARNING'))
    WHEN 'CRITICAL' THEN 'CRITICAL'
    WHEN 'HIGH' THEN 'HIGH'
    WHEN 'MEDIUM' THEN 'WARNING'
    WHEN 'LOW' THEN 'INFO'
    WHEN 'INFO' THEN 'INFO'
    ELSE 'WARNING'
  END AS severity,
  CONCAT('legacy:alert:', a.alert_id) AS source_key,
  1 AS occurrence_count,
  IFNULL(a.detect_time, a.create_time) AS first_seen_at,
  IFNULL(a.update_time, a.create_time) AS last_seen_at,
  IFNULL(a.alert_title, LEFT(IFNULL(a.alert_message, a.message), 100)) AS title,
  LEFT(IFNULL(a.alert_message, a.message), 2000) AS message,
  IFNULL(a.is_resolved, 0) AS is_resolved,
  a.resolved_by, a.resolved_at, a.resolve_comment,
  IFNULL(a.create_time, NOW()), IFNULL(a.update_time, NOW())
FROM fact_anomaly_alert a
WHERE NOT EXISTS (
  SELECT 1 FROM sys_exception_event e
   WHERE e.source_key = CONCAT('legacy:alert:', a.alert_id)
);
*/

-- =============================================================================
-- defect_image_upload_log —— 图片上传「尝试」流水表（2026-12-08 新增）
--
-- ★ 为什么必须有这张表：
--   现有 defect_image_file 只存**成功**入库的图，失败的图连一行都没有。
--   因此「上传失败率」在当前库结构下**根本算不出来** —— 现场 14 天 4174 次失败
--   全程无任何监控，正是这个原因。
--
-- 口径（必须写死，否则前后端/巡检各算各的）：
--   失败率 = SUM(status='FAILED') / COUNT(*) ，按 upload_time 滑动窗口统计。
--
-- 保留期：7 天（2026-12-08 决策）。失败率巡检窗口只需 60 分钟，
--   7 天足够做趋势对比与事后追溯；按现场日均 2 万张估算约 14 万行 / <30MB。
--   由 DataCleanupTask 每日清理（app.cleanup.upload-log-retain-days）。
-- =============================================================================

CREATE TABLE IF NOT EXISTS `defect_image_upload_log` (
  `log_id`      bigint       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `camera_id`   varchar(50)  NOT NULL COMMENT '相机编码（camera_code，全层 code-first）',
  `file_name`   varchar(255) NOT NULL COMMENT '设备端原始文件名',
  `upload_time` datetime     NOT NULL COMMENT '上传尝试时间（批次时间）',
  `status`      varchar(10)  NOT NULL COMMENT 'SUCCESS / FAILED',
  `error_code`  varchar(50)  DEFAULT NULL COMMENT '失败分类码（UploadFailure.code），成功为 NULL',
  `event_id`    bigint       DEFAULT NULL COMMENT '关联 sys_exception_event.event_id（失败时）',
  `batch_no`    varchar(100) DEFAULT NULL COMMENT '所属上传批次号',
  `file_size`   bigint       DEFAULT NULL COMMENT '文件字节数',
  `create_time` datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`log_id`),
  -- 巡检与趋势的主查询形态：WHERE upload_time >= ? [AND camera_id = ?] GROUP BY status
  KEY `idx_time_status` (`upload_time`, `status`),
  KEY `idx_camera_time` (`camera_id`, `upload_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='图片上传尝试流水（含失败）——失败率监控的数据源';
