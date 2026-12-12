-- ============================================================
-- 报表中心页签上线 + 旧报表页签隐藏（2026-12-12）
--
-- 本次决策：「新建 TAB 进行展示；原有的旧 TAB 进行隐藏。」
--
-- 做什么：
--   1) 新增 tab_key='report-center'（报表中心，8 Tab 统一页），sort=30；
--   2) 隐藏三个旧页签：line-analytics / daily-report / stats-compare。
--
-- ★ 隐藏 = is_visible=0，**不删行**。
--   删行会让页签彻底消失且无法自动恢复（前端只在整表为空时回退内置默认），
--   现场就再也没法用 SQL 把它打开。置 0 是可逆的，运维把 0 改回 1、
--   重新登录就恢复了 —— 这正是新页出问题时的回滚通道。
--
-- ★ 旧路由保留。
--   现场有人收藏了 /daily-report 这类直链，删路由会让他们看到 404。
--   旧页面口径已废止，留着是「能打开但别用」，比 404 好。
--
-- ★ 改完必须重新登录（或退出再登录）才生效。
--   页签在前端登录时拉取并缓存在 localStorage，这是刻意设计（避免管理员
--   改一行库就把在线用户正在用的页面顶掉）。
--
-- 幂等：NOT EXISTS + 条件 UPDATE，可重复执行。
-- 依赖：14_page_tab.sql（建表）。与 18_stats_compare_tab.sql 无关（它插的那行会被本脚本隐藏）。
-- ============================================================

SET NAMES utf8mb4;

-- 1) 新增报表中心页签
INSERT INTO sys_page_tab(tab_key, tab_name, route_path, icon_key, sort_order, is_visible, min_role, remark)
SELECT 'report-center', '报表中心', '/report-center', 'report', 30, 1, 0,
       '8 Tab 统一报表：概览/日报/月报/产线/工位横比/对比/缺陷/口径 · 计数口径 v2'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key = 'report-center');

-- 若该行已存在（重复执行或现场手工加过），保证它是可见的
UPDATE sys_page_tab
SET is_visible = 1
WHERE tab_key = 'report-center' AND is_visible = 0;

-- 2) 隐藏三个旧报表页签（只改 is_visible，不删行）
UPDATE sys_page_tab
SET is_visible = 0,
    remark = CONCAT(IFNULL(remark, ''), '｜2026-12-12 已由「报表中心」替代（口径废止），保留直链，置 is_visible=1 可恢复')
WHERE tab_key IN ('line-analytics', 'daily-report', 'stats-compare')
  AND is_visible = 1;

-- 校验（部署后人工看一眼，应看到 report-center 可见、三项 is_visible=0）
-- SELECT tab_key, tab_name, route_path, sort_order, is_visible FROM sys_page_tab ORDER BY sort_order, tab_id;
