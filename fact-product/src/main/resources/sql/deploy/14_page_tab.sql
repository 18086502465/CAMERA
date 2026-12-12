-- ============================================================
-- 页面页签展示配置（2026-12-11 新增）
--
-- 目的：顶部导航页签（产线总览 / 相机在线 / 相机清单 / 图片记录 / 产线分析 /
--       生产日报 / 数据对比 / 异常告警 / 系统运行 / 授权管理）不再写死在前端
--       Layout.vue，而是由本表驱动。现场运维可直接改库控制「哪些页签展示、哪些隐藏」，
--       或调整名称/顺序/图标/最低角色，**重新登录后生效**。
--
-- 语义约定（务必遵守）：
--   1) is_visible=0 是「隐藏」，不是「删除」。删行会让该页签彻底消失且
--      无法自动恢复（前端只在整表空时回退内置默认）。
--   2) min_role=0 所有登录用户可见；1 仅管理员可见。
--   3) route_path 必须是前端已存在的路由，写错不会报错，只是点了跳 404。
--   4) icon_key 只接受前端白名单：camera/image/chart/calendar/alert/server/license，
--      其它值前端一律降级为默认图标（防止脏数据渲染异常）。
--   5) 前端在**登录时**拉取并缓存在本地，之后刷新页面沿用缓存 —— 所以
--      「改库后必须重新登录（或退出再登录）」才会看到变化，这是刻意设计，
--      避免管理员改一行库就把在线用户正在用的页面顶掉。
--
-- 幂等：CREATE TABLE IF NOT EXISTS + 逐条 NOT EXISTS 插入，可重复执行。
-- ============================================================

SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS sys_page_tab (
  tab_id BIGINT PRIMARY KEY AUTO_INCREMENT,
  tab_key VARCHAR(50) NOT NULL COMMENT '页签唯一标识，前端用（勿随意修改）',
  tab_name VARCHAR(50) NOT NULL COMMENT '页签显示名称',
  route_path VARCHAR(200) NOT NULL COMMENT '前端路由路径，必须以 / 开头',
  icon_key VARCHAR(50) NULL COMMENT '图标键，前端白名单 camera/image/chart/calendar/alert/server/license',
  sort_order INT NOT NULL DEFAULT 0 COMMENT '升序排列，建议 10/20/30 留插入空间',
  is_visible TINYINT NOT NULL DEFAULT 1 COMMENT '1=展示 0=隐藏（重新登录后生效）',
  min_role TINYINT NOT NULL DEFAULT 0 COMMENT '0=所有登录用户 1=仅管理员',
  remark VARCHAR(200) NULL COMMENT '备注，说明该页签用途',
  update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_tab_key (tab_key),
  KEY idx_visible_sort (is_visible, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='页面页签展示配置';

-- ★ 2026-12-12 调整：页签名称统一为现场友好叫法，并放出两个孤儿页
--   （/dashboard 产线总览、/cameras 相机清单 —— 此前顶部无入口，只能手输 URL）。
--   顺序按「总览 → 设备 → 图片 → 分析 → 报表 → 对比 → 告警 → 系统」排：
--     产线总览 / 相机在线 / 相机清单 / 图片记录 / 产线分析 /
--     生产日报 / 数据对比 / 异常告警 / 系统运行 / 授权管理
--   ⚠️ 已有环境不靠本文件改名（下面全是 NOT EXISTS 插入，不会覆盖既有行）：
--      线上已用 UPDATE 一次性改过；现场自行改过名称的环境保持原样，不被覆盖。

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'dashboard','产线总览','/dashboard','chart',5,1,0,'产线经营总览（2026-12-12 放出，原孤儿页 /dashboard）'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='dashboard');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'camera-status','相机在线','/camera-status','camera',10,1,0,'按心跳判定在线/离线，现场最常用，建议永远保留'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='camera-status');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'cameras','相机清单','/cameras','camera',15,0,0,'2026-12-12 已并入「相机在线」，路由保留为重定向；本页签默认隐藏，可手动恢复'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='cameras');

-- ★ 2026-12-12 合并：已有环境把「相机清单」页签隐藏（行保留，随时可恢复显示）。
--   /cameras 仍然可访问（前端路由 redirect 到 /camera-status），只是不再占一个页签位置。
UPDATE sys_page_tab SET is_visible = 0 WHERE tab_key = 'cameras';

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'stats-images','图片记录','/stats/images','image',20,1,0,'按相机聚合缺陷图片，可展开分页查看'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='stats-images');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'line-analytics','产线分析','/line-analytics','chart',30,1,0,'产线维度多维统计分析'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='line-analytics');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'daily-report','生产日报','/daily-report','calendar',40,1,0,'按天快照的生产日报（月历 + 当日维度）'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='daily-report');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'stats-compare','数据对比','/stats/compare','compare',45,1,0,'多产线/工位同时间轴横向对比'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='stats-compare');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'exceptions','异常告警','/exceptions','alert',50,1,0,'服务器/相机/图片/业务/安全五域异常统一入口'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='exceptions');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'server-monitor','系统运行','/server-monitor','server',60,1,0,'服务器 CPU/内存/磁盘/IO 实时指标'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='server-monitor');

INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark)
SELECT 'system-license','授权管理','/system/license','license',70,1,0,'授权状态、剩余天数、机器码与导入'
WHERE NOT EXISTS (SELECT 1 FROM sys_page_tab WHERE tab_key='system-license');
