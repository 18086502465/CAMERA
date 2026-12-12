-- =============================================================================
-- 19_perf_index_2.sql —— 统计相机汇总 / 图片明细窗口的覆盖索引（2026-12-12，查询效率评审）
--
-- 现场实测（2026-12-12，10.2.77.72，defect_image_file 33.4 万行）：
--   ① 相机状态页 camera-summaries 的内层聚合
--        GROUP BY COALESCE(NULLIF(camera_id,''), camera_name)  → 1.9s
--      实测瓶颈是「表达式分组 → 临时表」，索引救不了；SQL 已改为按
--      (camera_id, camera_name) 普通列分组（0.53s）。但没有覆盖索引时
--      仍要回表 33 万行取 defect_count/high_count/…，这条索引让分组走覆盖索引。
--   ② 产线统计 line-summary 的单遍取数（主窗 ∪ 近 30 天日历窗 ∪ 环比窗）
--        SELECT … FROM defect_image_file f LEFT JOIN defect_image_box b
--         WHERE f.capture_time BETWEEN ? AND ?
--      原来 EXPLAIN 是 type=ALL 全表扫 35 万行 + 12.7 万次回表（7 天窗 1.0s）。
--      补 (capture_time, image_id, camera_id, counts…) 后变 covering index range scan，
--      7 天窗 1.0s → 0.63s，30 天窗 2.7s → 1.67s（实测 EXPLAIN ANALYZE）。
--   ③ 统计对比的水位/最早日期查询
--        SELECT MIN(report_time) FROM fact_camera_heartbeat   → 0.1s 全表扫
--      既有索引 idx_camera_time(camera_id, report_time) 首列是 camera_id，
--      MIN(report_time) 用不上；补单列索引后可 index-first-row 直取。
--
-- 代价：defect_image_file 多两个二级索引（约 20MB / 表 151MB），
--   写入放大对现场（约 8 张图/分钟）可忽略；读路径从秒级降到亚秒级。
--
-- 幂等：复用 06_index_tuning.sql 定义的 cds_add_index_if_missing；
--   单独执行本文件时先自建该过程。属于 06→13 之后的幂等补丁，不进 01→05 建库序列。
-- 执行：mysql -u... wms-new < 19_perf_index_2.sql
-- =============================================================================

DROP PROCEDURE IF EXISTS cds_add_index_if_missing;

DELIMITER $$
CREATE PROCEDURE cds_add_index_if_missing(
    IN p_table VARCHAR(64),
    IN p_index VARCHAR(64),
    IN p_cols  VARCHAR(255)
)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name   = p_table
          AND index_name   = p_index
    ) THEN
        SET @ddl = CONCAT('ALTER TABLE `', p_table, '` ADD INDEX `', p_index, '` (', p_cols, ')');
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
        SELECT CONCAT('已创建索引 ', p_table, '.', p_index) AS result;
    ELSE
        SELECT CONCAT('索引已存在，跳过 ', p_table, '.', p_index) AS result;
    END IF;
END$$
DELIMITER ;

-- ① 图片明细「时间窗口 × 相机 × 计数」覆盖索引：
--    服务 line-summary 单遍取数、统计对比实时补算、日报明细块。
CALL cds_add_index_if_missing('defect_image_file', 'idx_dif_cover_capture',
    '`capture_time`, `image_id`, `camera_id`, `defect_count`, `high_count`, `medium_count`, `low_count`');

-- ② 相机维度聚合覆盖索引：
--    服务 camera-summaries 的 GROUP BY camera_id, camera_name（流式聚合不回表）。
CALL cds_add_index_if_missing('defect_image_file', 'idx_dif_cover_camera',
    '`camera_id`, `camera_name`, `capture_time`, `upload_time`, `create_time`, `defect_count`, `high_count`, `medium_count`, `low_count`');

-- ③ 心跳时间单列索引：MIN(report_time) / 按时间窗巡检不再全表扫。
CALL cds_add_index_if_missing('fact_camera_heartbeat', 'idx_hb_report_time', '`report_time`');

DROP PROCEDURE IF EXISTS cds_add_index_if_missing;
