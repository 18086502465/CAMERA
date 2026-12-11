package com.wms.system.infra.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 页面页签配置仓储测试（2026-12-11）。
 *
 * <p>锁死四条语义（改代码前先看这里，都是现场会踩的）：
 * <ol>
 *   <li><b>空表 != 全部隐藏</b>：{@code hasAnyRow()=false} 让前端回退内置默认，
 *       否则新装环境一片空白导航；</li>
 *   <li><b>seedDefaults 不覆盖现场配置</b>：已存在的 tab_key 必须原样保留
 *       （现场把 min_role 改成 1，重启后不能被种子冲回 0）；</li>
 *   <li><b>min_role 过滤只作用于普通用户</b>：管理员能看到 min_role=1 的页签；</li>
 *   <li><b>is_visible=0 只是隐藏</b>：行还在、能被 updateTab 重新打开。</li>
 * </ol>
 *
 * <p>H2 内存库手写 DDL（MySQL 的 ENGINE/CHARSET/COMMENT 语法 H2 不认），
 * 只验查询与更新逻辑，不验 ensureTable 的方言文本。
 */
class PageTabRepositoryTest {

    private JdbcTemplate jdbc;
    private PageTabRepository repository;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setUrl("jdbc:h2:mem:pagetab;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false");
        ds.setDriverClassName("org.h2.Driver");
        jdbc = new JdbcTemplate(ds);
        repository = new PageTabRepository(jdbc);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE sys_page_tab (" +
                "tab_id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "tab_key VARCHAR(50) NOT NULL, " +
                "tab_name VARCHAR(50) NOT NULL, " +
                "route_path VARCHAR(200) NOT NULL, " +
                "icon_key VARCHAR(50) NULL, " +
                "sort_order INT NOT NULL DEFAULT 0, " +
                "is_visible TINYINT NOT NULL DEFAULT 1, " +
                "min_role TINYINT NOT NULL DEFAULT 0, " +
                "remark VARCHAR(200) NULL, " +
                "update_time TIMESTAMP NULL DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE UNIQUE INDEX uk_tab_key ON sys_page_tab(tab_key)");
    }

    @Test
    @DisplayName("空表：hasAnyRow=false，列表为空 —— 前端据此回退内置默认页签")
    void emptyTableMeansNotConfigured() {
        assertFalse(repository.hasAnyRow());
        assertTrue(repository.listAll().isEmpty());
        assertTrue(repository.listVisibleForRole(true).isEmpty());
    }

    @Test
    @DisplayName("seedDefaults 写入 8 个内置页签（含统计对比），按 sort_order 升序")
    void seedDefaultsCreatesSevenTabs() {
        repository.seedDefaults();
        List<Map<String, Object>> all = repository.listAll();
        assertEquals(8, all.size());
        assertEquals("camera-status", all.get(0).get("tabKey"));
        // 统计对比排在「统计日报」之后、「异常中心」之前（sort=45）
        assertEquals("daily-report", all.get(3).get("tabKey"));
        assertEquals("stats-compare", all.get(4).get("tabKey"));
        assertEquals("system-license", all.get(7).get("tabKey"));
        assertTrue(repository.hasAnyRow());
        // 种子默认全部可见、所有角色可见
        for (Map<String, Object> row : all) {
            assertEquals(1, ((Number) row.get("isVisible")).intValue());
            assertEquals(0, ((Number) row.get("minRole")).intValue());
        }
    }

    @Test
    @DisplayName("seedDefaults 幂等且不覆盖现场改过的值（重启不冲掉 min_role/is_visible）")
    void seedDefaultsNeverOverwritesExistingRows() {
        repository.seedDefaults();
        repository.updateTab("system-license", 0, 70, null, null, null, 1);

        repository.seedDefaults();   // 模拟重启

        List<Map<String, Object>> all = repository.listAll();
        assertEquals(8, all.size(), "重复 seed 不能插入重复行");
        Map<String, Object> license = find(all, "system-license");
        assertEquals(0, ((Number) license.get("isVisible")).intValue(), "现场隐藏状态被种子冲掉了");
        assertEquals(1, ((Number) license.get("minRole")).intValue(), "现场 min_role 被种子冲掉了");
    }

    @Test
    @DisplayName("min_role 过滤：普通用户看不到仅管理员页签，管理员能看到")
    void minRoleFiltersForNormalUserOnly() {
        repository.seedDefaults();
        repository.updateTab("server-monitor", null, null, null, null, null, 1);

        assertEquals(7, repository.listVisibleForRole(false).size(), "普通用户应只看到 7 个");
        assertEquals(8, repository.listVisibleForRole(true).size(), "管理员应看到全部 8 个");
        assertEquals(8, repository.listAll().size(), "listAll 不看 min_role");
    }

    @Test
    @DisplayName("is_visible=0 只隐藏不清除：行仍在，可再次打开")
    void hiddenTabStaysInTable() {
        repository.seedDefaults();
        repository.updateTab("exceptions", 0, null, null, null, null, null);

        assertEquals(7, repository.listVisibleForRole(true).size());
        assertEquals(8, repository.listAll().size(), "隐藏后行必须还在（删除会导致无法恢复）");

        repository.updateTab("exceptions", 1, null, null, null, null, null);
        assertEquals(8, repository.listVisibleForRole(true).size());
    }

    @Test
    @DisplayName("updateTab 支持改名/改路径/改排序；tab_key 不存在返回 0")
    void updateTabUpdatesFields() {
        repository.seedDefaults();

        int updated = repository.updateTab("daily-report", null, 5, "生产日报", "/daily-report", "calendar", null);
        assertEquals(1, updated);

        List<Map<String, Object>> all = repository.listAll();
        Map<String, Object> report = find(all, "daily-report");
        assertEquals("生产日报", report.get("tabName"));
        assertEquals(5, ((Number) report.get("sortOrder")).intValue());
        assertEquals("daily-report", all.get(0).get("tabKey"), "sort_order=5 后应排到第一位");

        assertEquals(0, repository.updateTab("not-exists", 1, null, null, null, null, null));
        assertEquals(0, repository.updateTab("daily-report", null, null, null, null, null, null),
                "没有任何字段可改时应返回 0（不生成 WHERE 后面空语句）");
    }

    private Map<String, Object> find(List<Map<String, Object>> rows, String tabKey) {
        for (Map<String, Object> row : rows) {
            if (tabKey.equals(row.get("tabKey"))) {
                assertNotNull(row);
                return row;
            }
        }
        throw new AssertionError("未找到页签: " + tabKey);
    }
}
