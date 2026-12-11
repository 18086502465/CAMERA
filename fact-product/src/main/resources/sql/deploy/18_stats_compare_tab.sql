-- ============================================================
-- 统计对比页签（2026-12-11 新增）
--
-- 目的：把「统计对比」页签写进 sys_page_tab，sort=45 排在「统计日报」之后、
--       「异常中心」之前，is_visible=1 默认展示、min_role=0 所有登录用户可见。
--
-- 为什么单独一个脚本而不是改 14_page_tab.sql：
--   14 号脚本已在现场执行过，改它不会让已部署的库自动多出这一行
--   （种子是 NOT EXISTS 语义，只在缺行时插入）。新增独立脚本，
--   部署时按 14 → 18 顺序执行即可，已有的现场不会被覆盖。
--
-- 幂等：NOT EXISTS 保护，可重复执行；现场若已手动加过同 tab_key 的行则跳过。
--
-- 依赖：必须排在 14_page_tab.sql 之后（表由 14 号建）。
--       icon_key=compare 已在 PageTabController.ICON_WHITELIST 与
--       前端 utils/page-tabs.js 的 PAGE_TAB_ICONS 双向登记。
-- ============================================================

SET NAMES utf8mb4;

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'stats-compare','统计对比','/stats/compare','compare',45,1,0,'多维度多指标对比（预聚合表驱动）'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='stats-compare');
