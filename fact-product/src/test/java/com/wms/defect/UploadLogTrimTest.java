package com.wms.defect;

import com.wms.defect.infra.repository.UploadLogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 上传流水「按条数保留」的回归测试（2026-12-12 决策：只留最近 50 万条）。
 *
 * <p>背景：原策略是「删除 7 天前的行」，而现场日均写入 7.4 万行 ——
 * 库容跟着写入速率漂移，速率翻倍库就翻倍，容量不可预期。
 * 改为按条数保留后必须冻结三条行为：
 * <ol>
 *   <li>只保留最近 keepRows 条，剩下的全部删除；</li>
 *   <li>表内不足 keepRows 条时一行都不删（不能把不足的也清掉）；</li>
 *   <li>keepRows ≤ 0 视为「本轮不清理」，绝不能被当成「保留 0 条」把流水清空。</li>
 * </ol>
 *
 * <p>用 H2（MySQL 模式）真表跑，验证的是 SQL 本身 —— 不是 mock 出来的调用次数。
 */
class UploadLogTrimTest {

    private JdbcTemplate jdbc;
    private UploadLogRepository repository;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setUrl("jdbc:h2:mem:uploadlogtrim;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=false");
        ds.setDriverClassName("org.h2.Driver");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE defect_image_upload_log (" +
                "log_id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "camera_id VARCHAR(50) NOT NULL, " +
                "file_name VARCHAR(255) NOT NULL, " +
                "upload_time DATETIME NOT NULL, " +
                "status VARCHAR(10) NOT NULL)");
        repository = new UploadLogRepository();
        ReflectionTestUtils.setField(repository, "jdbcTemplate", jdbc);
    }

    private void seed(int rows) {
        for (int i = 1; i <= rows; i++) {
            jdbc.update("INSERT INTO defect_image_upload_log(camera_id, file_name, upload_time, status) " +
                    "VALUES ('DA1', 'f" + i + ".jpg', NOW(), 'SUCCESS')");
        }
    }

    private int count() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM defect_image_upload_log", Integer.class);
        return n == null ? 0 : n;
    }

    private long minId() {
        Long v = jdbc.queryForObject("SELECT MIN(log_id) FROM defect_image_upload_log", Long.class);
        return v == null ? -1 : v;
    }

    @Test
    @DisplayName("只保留最近 keepRows 条，其余删除")
    void trimsToKeepRows() {
        seed(12);
        int deleted = repository.trimToKeepRows(5);
        assertEquals(7, deleted, "12 条留 5 条，应删 7 条");
        assertEquals(5, count(), "剩余应为 5 条");
        // 留下的是最新的 5 条：最小 log_id 应为 8（1~7 已删）
        assertEquals(8L, minId(), "留下的必须是最新的 5 条，不能误删新数据");
    }

    @Test
    @DisplayName("不足 keepRows 条时一行都不删")
    void keepsWhenBelowLimit() {
        seed(3);
        assertEquals(0, repository.trimToKeepRows(500000));
        assertEquals(3, count());
    }

    @Test
    @DisplayName("keepRows ≤ 0 视为关闭清理，不能清空流水")
    void nonPositiveKeepsEverything() {
        seed(4);
        assertEquals(0, repository.trimToKeepRows(0));
        assertEquals(0, repository.trimToKeepRows(-1));
        assertEquals(4, count(), "配 0/负数只应跳过，绝不能把流水清空");
    }
}
