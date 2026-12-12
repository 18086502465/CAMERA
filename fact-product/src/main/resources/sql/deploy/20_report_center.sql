-- ============================================================
-- 报表中心入库表（2026-12-12 新增）
--
-- 背景：现有三张表各有一套口径，页面之间对不上（详见原型 v2 第 6/8 节）：
--   · fact_daily_line_report.defect_rate_kilo 全表恒 1000.00 —— 分母用了缺陷图片数，
--     等于分子，这个指标从上线起就没生效过；
--   · fact_daily_line_report 厂级行(line_id=0)与产线行混存，直接 SUM 翻倍；
--   · agg_stats_quality_day 唯一键不含 workstation_id，相机改绑工位后历史被覆盖。
--
-- 本脚本建 4 张表，把「报表口径」第一次固化成可入库、可锁版、可审计的数据：
--   1) dim_report_line_config       —— 按产线配置差异阈值（本次决策：差异按产线配置）
--   2) fact_report_daily_snapshot   —— 日报快照（数量类，可 SUM），日终自动落库
--   3) fact_report_monthly_snapshot —— 月报快照（含覆盖率，缺数据不假装完整）
--   4) sys_report_lock_log          —— 锁版/重算审计
--
-- ★ 口径基线（caliber_version=2，计数口径）
--   检测量   = Σ agg_stats_quality_day.detect_count（REAL 相机，排除计数器伪影行）
--   NG 张数  = Σ ng_count
--   NG率(‰)  = Σng ÷ Σdetect × 1000          ← 加权，绝不对各行 NG率取算术平均
--   缺陷框数 = Σ defect_count
--   缺陷密度 = Σdefect ÷ Σimage（框/张）
--   口径版本 1 = 旧图片口径（已废止，历史快照保留原版本号不覆写）
--
-- ★ 「按产线配置」的差异阈值
--   ng_box_diff_pct：NG 张数与缺陷框数的相对差异告警线。
--   两条口径各有意义（NG 判定的是"图"，缺陷框数的是"框"），一条产线上二者
--   长期偏离说明相机规则或上报链路有问题。阈值做不到全厂一个数：
--   ZK65 九工位串联、ZK06 两工位，正常波动带宽本就不同，故按线配置。
--
-- 幂等：CREATE TABLE IF NOT EXISTS + NOT EXISTS 种子，可重复执行。
-- 依赖：需在 01/02（dim_* 基础数据）之后执行；与 16/17 号（agg 表）无强依赖，
--       但报表数据来自 agg_stats_*，建议排在其后。
-- ============================================================

SET NAMES utf8mb4;

-- ------------------------------------------------------------
-- 1) 产线报表配置
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS dim_report_line_config (
  config_id           BIGINT       NOT NULL AUTO_INCREMENT,
  line_id             INT          NOT NULL COMMENT '产线 ID，对应 dim_production_line.line_id',
  line_code           VARCHAR(32)  NULL COMMENT '冗余产线编码，便于人工核库',
  line_name           VARCHAR(100) NULL COMMENT '冗余产线名称',
  ng_box_diff_pct     DECIMAL(10,2) NOT NULL DEFAULT 10.00 COMMENT 'NG张数 vs 缺陷框数 相对差异告警阈值(%)',
  min_sample          INT          NOT NULL DEFAULT 100 COMMENT '最小样本量，低于则该行不参与排名/告警',
  shift_split_enabled TINYINT      NOT NULL DEFAULT 1 COMMENT '1=日报按班次拆分展示 0=仅全天',
  is_enabled          TINYINT      NOT NULL DEFAULT 1 COMMENT '0=该产线不进报表（如纯测试线）',
  remark              VARCHAR(200) NULL,
  create_time         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  update_time         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (config_id),
  UNIQUE KEY uk_line_id (line_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='产线报表配置（差异阈值按线）';

-- ------------------------------------------------------------
-- 2) 日报快照
--
-- scope 三档，同一张表存三种粒度：
--   FACTORY —— 全厂汇总，line_id=0 workstation_id=0，只此一行
--   LINE    —— 产线汇总，workstation_id=0
--   STATION —— 工位明细，workstation_id>0
--
-- ★ 为什么不分三张表：三档字段完全相同，分表会让"取某天全量"变成三次查询。
--   代价是必须永远带 scope 过滤 —— 与 fact_daily_line_report 的 line_id=0 是
--   同一类陷阱，所以唯一键把 scope 排在最前，且 DAO 层所有方法强制传 scope。
--
-- ★ 为什么数量类进主表、不塞 JSON：报表最常做的操作是 SUM/环比/排序，
--   放进 JSON 就再也 SUM 不了（这是旧表 top_defect_types 只能当字符串展示的原因）。
--   展示型的构成数据（缺陷类型 TOP5 等）走 agg_stats_defect_day 实时取，不落这里。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS fact_report_daily_snapshot (
  id                  BIGINT        NOT NULL AUTO_INCREMENT,
  report_date         DATE          NOT NULL,
  scope               VARCHAR(16)   NOT NULL COMMENT 'FACTORY / LINE / STATION',
  line_id             INT           NOT NULL DEFAULT 0,
  line_code           VARCHAR(32)   NULL,
  line_name           VARCHAR(100)  NULL,
  workstation_id      INT           NOT NULL DEFAULT 0,
  station_code        VARCHAR(32)   NULL,
  station_name        VARCHAR(100)  NULL,
  detect_count        BIGINT        NOT NULL DEFAULT 0 COMMENT 'Σdetect_count（REAL 相机，排除伪影行）',
  ok_count            BIGINT        NOT NULL DEFAULT 0,
  ng_count            BIGINT        NOT NULL DEFAULT 0,
  defect_count        BIGINT        NOT NULL DEFAULT 0 COMMENT '缺陷框数 Σdefect_count',
  image_count         BIGINT        NOT NULL DEFAULT 0 COMMENT '缺陷图片数 Σimage_count',
  ng_rate_kilo        DECIMAL(10,2) NULL COMMENT 'Σng/Σdetect*1000，detect=0 时 NULL（不是 0）',
  defect_density      DECIMAL(10,4) NULL COMMENT 'Σdefect/Σimage（框/张）',
  ng_box_diff_pct     DECIMAL(10,2) NULL COMMENT 'NG张数 vs 缺陷框数 差异(%)',
  diff_threshold_pct  DECIMAL(10,2) NULL COMMENT '判定时该线生效的阈值（留痕，配置改了也能还原）',
  diff_alert          TINYINT       NOT NULL DEFAULT 0 COMMENT '1=差异超阈值',
  camera_total        INT           NOT NULL DEFAULT 0,
  camera_online       INT           NOT NULL DEFAULT 0,
  caliber_version     INT           NOT NULL DEFAULT 2 COMMENT '口径版本：1=图片口径(废止) 2=计数口径',
  lock_mode           VARCHAR(16)   NOT NULL DEFAULT 'AUTO' COMMENT 'AUTO=日终自动锁 MANUAL=人工锁',
  locked_at           DATETIME      NULL COMMENT '首次锁版时间；NULL=草稿（当日实时态）',
  create_time         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  update_time         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_date_scope_line_ws (report_date, scope, line_id, workstation_id),
  KEY idx_date_scope (report_date, scope),
  KEY idx_line_date (line_id, report_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='报表中心-日报快照（计数口径）';

-- ------------------------------------------------------------
-- 3) 月报快照
--
-- ★ covered/expected/active_days 三个字段是月报的核心诚实性设计：
--   expected_days = 当月应有天数；covered_days = 实际有快照的天数；
--   active_days   = 有检测量(>0)的天数。
--   三者不等时页面必须显示覆盖率，禁止把"7 天数据"当成"月合计"直接给厂长看。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS fact_report_monthly_snapshot (
  id                  BIGINT        NOT NULL AUTO_INCREMENT,
  report_month        CHAR(7)       NOT NULL COMMENT 'yyyy-MM',
  scope               VARCHAR(16)   NOT NULL COMMENT 'FACTORY / LINE',
  line_id             INT           NOT NULL DEFAULT 0,
  line_code           VARCHAR(32)   NULL,
  line_name           VARCHAR(100)  NULL,
  detect_count        BIGINT        NOT NULL DEFAULT 0,
  ok_count            BIGINT        NOT NULL DEFAULT 0,
  ng_count            BIGINT        NOT NULL DEFAULT 0,
  defect_count        BIGINT        NOT NULL DEFAULT 0,
  image_count         BIGINT        NOT NULL DEFAULT 0,
  ng_rate_kilo        DECIMAL(10,2) NULL,
  defect_density      DECIMAL(10,4) NULL,
  covered_days        INT           NOT NULL DEFAULT 0 COMMENT '本月有快照的天数',
  expected_days       INT           NOT NULL DEFAULT 0 COMMENT '本月应有天数（按自然月）',
  active_days         INT           NOT NULL DEFAULT 0 COMMENT '检测量>0 的天数',
  caliber_version     INT           NOT NULL DEFAULT 2,
  locked_at           DATETIME      NULL,
  create_time         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  update_time         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_month_scope_line (report_month, scope, line_id),
  KEY idx_month (report_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='报表中心-月报快照（含覆盖率）';

-- ------------------------------------------------------------
-- 4) 锁版审计
--
-- 锁版语义（本次决策：日报自动保存，点开即当日真实数据）：
--   · 当日 —— 实时算，不落锁，页面标「实时」；
--   · 次日 00:10 —— 定时任务把前一天物化成快照并 locked_at=当天，标「已锁」；
--   · 已锁快照不可改 —— 数据修正走 version 链而非 UPDATE（caliber_version 不变时
--     由应用层拒绝写入；触发器是第二道保险，见下方）。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS sys_report_lock_log (
  log_id          BIGINT       NOT NULL AUTO_INCREMENT,
  report_type     VARCHAR(16)  NOT NULL COMMENT 'DAILY / MONTHLY',
  period_key      VARCHAR(16)  NOT NULL COMMENT '日报 yyyy-MM-dd；月报 yyyy-MM',
  scope           VARCHAR(16)  NULL,
  line_id         INT          NOT NULL DEFAULT 0,
  action          VARCHAR(16)  NOT NULL COMMENT 'LOCK / UNLOCK / RESNAPSHOT / TRIM',
  operator        VARCHAR(64)  NULL COMMENT 'AUTO 或登录名',
  affected_rows   INT          NOT NULL DEFAULT 0,
  remark          VARCHAR(255) NULL,
  create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (log_id),
  KEY idx_type_period (report_type, period_key),
  KEY idx_create_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='报表锁版与重算审计';

-- ------------------------------------------------------------
-- 5) 已锁快照不可变 —— 第二道保险（应用层是第一道）
--
-- 为什么还要触发器：应用层靠「先查 locked_at 再决定写不写」，而并发下
-- 两个事务都能读到 locked_at IS NULL。触发器把约束放到数据层，谁都绕不过。
--
-- 允许的两类更新：
--   a) 把草稿（locked_at IS NULL）第一次锁上；
--   b) 换口径版本（caliber_version 变化，属于"新口径新快照"，不是改数）。
-- 其它 UPDATE 一律 SIGNAL 拒绝。
--
-- ★ 触发器里不要用 CURRENT_TIMESTAMP 做业务判断，只做状态迁移校验。
-- ------------------------------------------------------------
DROP TRIGGER IF EXISTS trg_report_daily_snapshot_bu;

-- DELIMITER 是 mysql 客户端指令（不会发给服务器）。不写它的话，
-- 客户端遇到 BEGIN 体内的第一个分号就会把语句截断，报 1064 语法错。
DELIMITER $$

CREATE TRIGGER trg_report_daily_snapshot_bu
BEFORE UPDATE ON fact_report_daily_snapshot
FOR EACH ROW
BEGIN
  IF OLD.locked_at IS NOT NULL
     AND NEW.locked_at IS NOT NULL
     AND NEW.caliber_version = OLD.caliber_version
     AND (NEW.detect_count <> OLD.detect_count
          OR NEW.ng_count <> OLD.ng_count
          OR NEW.defect_count <> OLD.defect_count) THEN
    SIGNAL SQLSTATE '45000'
      SET MESSAGE_TEXT = '已锁日报快照不可修改：请以新的 caliber_version 重出快照';
  END IF;
END$$

DELIMITER ;

-- ------------------------------------------------------------
-- 6) 种子：为现有产线各建一行配置
--
-- 默认阈值 10%：ZK65 九工位串联，NG 与框数常在 5% 内一致；ZK06/ZK22 两工位
-- 单机位 NG 判定更粗，实测差异可以到 8~12%。10% 是能覆盖后者、又不会被
-- 前者日常波动持续触发的折中值。现场按线调，不要求全厂统一。
-- ------------------------------------------------------------
INSERT INTO dim_report_line_config(line_id, line_code, line_name, ng_box_diff_pct, min_sample, is_enabled, remark)
SELECT l.line_id, l.line_code, l.line_name, 10.00, 100, 1, '默认阈值，现场按线调整'
FROM dim_production_line l
WHERE NOT EXISTS (SELECT 1 FROM dim_report_line_config c WHERE c.line_id = l.line_id);

-- 纯测试线不进生产报表（ZK54 当前 18 台相机全为 TEST，REAL 为 0 台）
UPDATE dim_report_line_config c
SET c.is_enabled = 0, c.remark = '全线相机均为 TEST 类型，无 REAL 生产数据'
WHERE c.line_id = 3
  AND NOT EXISTS (
    SELECT 1 FROM dim_camera dc
    WHERE dc.line_id = c.line_id AND dc.camera_type = 'REAL' AND IFNULL(dc.is_deleted, 0) = 0
  );
