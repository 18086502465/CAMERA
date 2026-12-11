-- =============================================================================
-- 13_perf_index.sql —— 缺陷图片列表排序覆盖索引（2026-12-10，性能优化 P1）
--
-- 背景（现场实测 2026-12-10）：
--   /v1/defect-images/history（图像记录页）与 /recent 的排序是
--     ORDER BY f.create_time DESC, f.upload_time DESC, f.image_id DESC
--   但既有索引里**没有以 create_time 打头**的可用索引：
--     · idx_defect_file_camera_id_time(camera_id, create_time, image_id) —— 以 camera_id 打头
--     · idx_defect_file_camera_name_time(camera_name, create_time, image_id) —— 以 camera_name 打头
--     · idx_defect_file_capture_time(capture_time, image_id) —— 排序列是 capture_time 不是 create_time
--   于是这两个查询走 **type=ALL 全表扫 33 万行 + Using filesort**（EXPLAIN 实测），
--   全局 history 页稳定 1.1s、recent 0.9s。
--
-- 方案：补 (create_time, upload_time, image_id) 覆盖索引。
--   三列 ORDER BY 同向（均 DESC）→ 反向索引扫描即可拿到前 N 行，消除 filesort。
--   语义零变化（不改任何 SQL 的排序字段，只让优化器有索引可用）。
--
-- 代价：写放大（每张图 INSERT 多维护一个 3 列索引）。本表已有 7 个二级索引，
--   多一个对写入影响有限；换取读路径 1.1s → <100ms，对"打开图像记录页"的体感值得。
--
-- 幂等：复用 06_index_tuning.sql 定义的 cds_add_index_if_missing 存储过程；
--   若单独执行本文件，先自建该过程。属于 06→13 幂等补丁，不进 01→05 建库序列。
-- 执行：mysql -u... wms-new < 13_perf_index.sql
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

-- 图像记录页 / recent 排序覆盖索引
CALL cds_add_index_if_missing('defect_image_file', 'idx_defect_file_create_time_sort',
    '`create_time`, `upload_time`, `image_id`');

DROP PROCEDURE IF EXISTS cds_add_index_if_missing;
