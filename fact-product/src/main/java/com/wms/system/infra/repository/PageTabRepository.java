package com.wms.system.infra.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 页面页签展示配置仓储（2026-12-11 新增）。
 *
 * <p>顶栏页签原先前端 {@code Layout.vue} 写死，现场想临时藏掉某个页签
 * （例如未采购授权模块、或某页签在特定产线不适用）只能改前端重新发版。
 * 现在收敛到 {@code sys_page_tab}：改库 → 重新登录即生效。
 *
 * <p>约定（与 {@code 14_page_tab.sql} 表注释一致）：
 * <ul>
 *   <li>{@code is_visible=0} 是隐藏，不是删除；</li>
 *   <li>{@code min_role=0} 所有登录用户；{@code 1} 仅管理员；</li>
 *   <li>表空（部署前/未初始化）时返回空列表，由前端回退内置默认页签 ——
 *       <b>绝不在这里塞默认值</b>，否则「管理员全部隐藏」与「表没初始化」无法区分。</li>
 * </ul>
 */
@Repository
public class PageTabRepository {

    /** 构造器注入：便于 H2 单测直接 new（与 DefectImageRepository 一致）。 */
    private final JdbcTemplate jdbcTemplate;

    public PageTabRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static final String SELECT_COLUMNS =
            "SELECT tab_id tabId, tab_key tabKey, tab_name tabName, route_path routePath, " +
                    "icon_key iconKey, sort_order sortOrder, is_visible isVisible, min_role minRole, " +
                    "remark, update_time updateTime FROM sys_page_tab ";

    /** 全量页签（含隐藏），按展示顺序 + ID 升序。管理端用。 */
    public List<Map<String, Object>> listAll() {
        return jdbcTemplate.queryForList(SELECT_COLUMNS + "ORDER BY sort_order, tab_id");
    }

    /**
     * 指定角色可见的页签。
     *
     * @param admin 是否管理员；非管理员只能看到 {@code min_role<=0} 的行
     */
    public List<Map<String, Object>> listVisibleForRole(boolean admin) {
        if (admin) {
            return jdbcTemplate.queryForList(
                    SELECT_COLUMNS + "WHERE is_visible=1 ORDER BY sort_order, tab_id");
        }
        return jdbcTemplate.queryForList(
                SELECT_COLUMNS + "WHERE is_visible=1 AND min_role<=0 ORDER BY sort_order, tab_id");
    }

    /** 表内是否有任何配置行（用于区分「未初始化」与「全部隐藏」）。 */
    public boolean hasAnyRow() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM sys_page_tab", Integer.class);
        return count != null && count > 0;
    }

    /** 改单行展示状态与顺序；返回受影响行数（0 = tab_key 不存在）。 */
    public int updateTab(String tabKey, Integer isVisible, Integer sortOrder, String tabName,
                         String routePath, String iconKey, Integer minRole) {
        StringBuilder sql = new StringBuilder("UPDATE sys_page_tab SET update_time=NOW()");
        List<Object> args = new ArrayList<>();
        if (isVisible != null) {
            sql.append(", is_visible=?"); args.add(isVisible);
        }
        if (sortOrder != null) {
            sql.append(", sort_order=?"); args.add(sortOrder);
        }
        if (tabName != null) {
            sql.append(", tab_name=?"); args.add(tabName);
        }
        if (routePath != null) {
            sql.append(", route_path=?"); args.add(routePath);
        }
        if (iconKey != null) {
            sql.append(", icon_key=?"); args.add(iconKey);
        }
        if (minRole != null) {
            sql.append(", min_role=?"); args.add(minRole);
        }
        if (args.isEmpty()) {
            return 0;
        }
        sql.append(" WHERE tab_key=?");
        args.add(tabKey);
        return jdbcTemplate.update(sql.toString(), args.toArray());
    }

    // ==================== 建表与种子 ====================

    /** 确保表存在（幂等）。DDL 与 14_page_tab.sql 保持一致。 */
    public void ensureTable() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS sys_page_tab (" +
                "tab_id BIGINT PRIMARY KEY AUTO_INCREMENT," +
                "tab_key VARCHAR(50) NOT NULL," +
                "tab_name VARCHAR(50) NOT NULL," +
                "route_path VARCHAR(200) NOT NULL," +
                "icon_key VARCHAR(50) NULL," +
                "sort_order INT NOT NULL DEFAULT 0," +
                "is_visible TINYINT NOT NULL DEFAULT 1," +
                "min_role TINYINT NOT NULL DEFAULT 0," +
                "remark VARCHAR(200) NULL," +
                "update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                "UNIQUE KEY uk_tab_key (tab_key)," +
                "KEY idx_visible_sort (is_visible, sort_order)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='页面页签展示配置'");
    }

    /**
     * 写入内置页签（已存在则跳过，绝不覆盖现场改过的值）。
     *
     * <p>与 14_page_tab.sql 的种子完全一致；两者都跑不会重复（uk_tab_key + NOT EXISTS），
     * 但用途不同：SQL 用于建库/增量升级，本方法用于运行期表被误删后的自愈。
     */
    public void seedDefaults() {
        seed("camera-status", "相机状态", "/camera-status", "camera", 10, "相机实时状态，现场最常用，建议永远保留");
        seed("stats-images", "图像记录", "/stats/images", "image", 20, "缺陷图片记录与筛选");
        // 2026-12-12 报表中心上线：替代「产线统计 / 统计日报 / 统计对比」三页。
        // 旧三页不再作为新环境的默认页签 —— 它们的口径（图片口径）已废止，
        // 在新库上还默认展示旧页，等于让新现场继续看算错的数。
        seed("report-center", "报表中心", "/report-center", "report", 30,
                "8 Tab 统一报表（概览/日报/月报/产线/工位横比/对比/缺陷/口径）· 计数口径");
        seed("exceptions", "异常中心", "/exceptions", "alert", 50, "服务器/相机/图片/业务/安全五域异常统一入口");
        seed("server-monitor", "服务器监控", "/server-monitor", "server", 60, "服务器负载与运行指标");
        seed("system-license", "服务器授权", "/system/license", "license", 70, "授权状态、剩余天数、机器码");
    }

    private void seed(String key, String name, String path, String icon, int order, String remark) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sys_page_tab WHERE tab_key=?", Integer.class, key);
        if (count != null && count > 0) {
            return;
        }
        jdbcTemplate.update(
                "INSERT INTO sys_page_tab(tab_key,tab_name,route_path,icon_key,sort_order,is_visible,min_role,remark) " +
                        "VALUES(?,?,?,?,?,1,0,?)",
                key, name, path, icon, order, remark);
    }
}
