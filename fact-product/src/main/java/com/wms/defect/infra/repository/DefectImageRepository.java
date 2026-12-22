package com.wms.defect.infra.repository;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import com.wms.defect.app.ArchiveMonthRange;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 缺陷图片仓储（DDD P3 批次⑤ 收敛）。
 *
 * <p>承载 {@code defect_image_batch} / {@code defect_image_file} /
 * {@code defect_image_box} 三张表的直接 SQL。
 *
 * <p><b>设计取舍</b>：本类的 SQL 拼装与 RowMapper 与查询逻辑<b>强耦合</b>
 * （同一段 SQL 既要拼 WHERE、又要映射结果集），拆开会让 SQL 散落两处，
 * 反而更难维护。因此这里把「拼 SQL + 映射 + 执行」作为一个整体搬入，
 * Service 侧只保留业务编排（文件落盘、参数校验、批次状态流转）。
 *
 * <p><b>必须原样保留的三处性能修复</b>（2026-11-04 服务器实测，改动会退化到 3 秒慢 SQL）：
 * <ul>
 *   <li>{@code cameraStatusJoinSql()} —— 直接按 {@code camera_code = f.camera_id} 关联，
 *       不再用相关子查询（扫描行数 302 万 → 7.4 万，耗时降低 22 倍）；</li>
 *   <li>{@code listCameraSummaries} —— 两段式聚合，JOIN 只对 10 行汇总做；</li>
 *   <li>{@code listRecentForSummaries} —— 先窗口函数编号再 JOIN，
 *       外层只对 50 行做 JOIN（快 47%）。</li>
 * </ul>
 */
@Repository
public class DefectImageRepository {

    private static final Logger log = LoggerFactory.getLogger(DefectImageRepository.class);

    private final JdbcTemplate jdbcTemplate;

    /**
     * 事件发布器（唯一索引建失败时发告警事件用）。
     *
     * <p>可选注入 → 为空时跳过发事件，不影响启动与其它功能。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    /** 主表热数据天数（与 DefectImageArchiveTask 共用同一配置，保证路由边界与归档一致） */
    @Value("${app.archive.images.hot-days:31}")
    private int hotDays;

    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    public DefectImageRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== SQL 片段 ====================

    /** 图片查询的 SELECT 列 */
    private String imageSelectSql() {
        return "SELECT f.image_id, f.batch_id, f.camera_id, f.camera_name, f.file_name, f.original_file_name, " +
                "f.image_path, f.image_url, f.capture_time, f.upload_time, f.create_time, f.file_size, f.width, f.height, " +
                "f.defect_count, f.high_count, f.medium_count, f.low_count, " +
                "cs.line_id, cs.workstation_id, cs.camera_code, ws.station_name, ws.station_code, " +
                "pl.line_name, pl.line_code, pl.factory_id ";
    }

    /**
     * 相机状态表的关联子句。
     *
     * <p><b>2026-11-04 性能修复</b>：原实现是<b>相关子查询</b>：
     * <pre>
     * LEFT JOIN camera_status cs ON cs.id = (
     *   SELECT cs2.id FROM camera_status cs2
     *   WHERE (cs2.camera_code = f.camera_id OR cs2.camera_name = f.camera_name)
     *   ORDER BY CASE WHEN cs2.camera_code = f.camera_id THEN 0 ELSE 1 END, cs2.id DESC LIMIT 1)
     * </pre>
     * MySQL 8 会把这种写法优化成 <b>DEPENDENT SUBQUERY</b>：
     * 对 {@code defect_image_file} 的<b>每一行</b>都重新执行一次
     * {@code camera_status} 的全表扫描 + 临时表 + filesort。
     *
     * <p>实测（服务器 2026-11-04，{@code defect_image_file} 7.4 万行）：
     * <pre>
     * # Rows_examined: 3020590   Query_time: 3.517   ← 现状
     * # Query_time: 0.156                                ← 修复后
     * </pre>
     * 扫描行数从 302 万降到 7.4 万（就是表本身行数），耗时降低 <b>22 倍</b>。
     * 慢查询日志里每分钟一次的 3 秒慢 SQL 就是这条。
     *
     * <p><b>最终方案</b>：直接按 {@code camera_code = f.camera_id} 关联。
     *
     * <p>依据（服务器 2026-11-04 实测）：
     * <ul>
     *   <li>{@code defect_image_file.camera_id} 存的是<b>设备编号</b>，
     *       与 {@code camera_status.camera_code} 一一对应
     *       （10/10 组匹配，0 组落空）；</li>
     *   <li>{@code camera_status.camera_code} 上有唯一索引
     *       {@code uk_camera_code} → JOIN 走 {@code eq_ref}，单次索引查找；</li>
     *   <li>原 {@code OR cs2.camera_name = f.camera_name} 分支实测
     *       <b>0 条命中</b>（图片里的 camera_name 是中文工位名，
     *       与 camera_status.camera_name 的「CV5-Cam1」式命名完全不相交），
     *       属于历史兼容残留，可以安全移除。</li>
     * </ul>
     *
     * <p>语义等价性已用服务器实跑 diff 验证：修复前后按相机分组的
     * {@code cs_id / line_id / workstation_id / image_count / defect_count}
     * <b>完全一致</b>。
     */
    private String cameraStatusJoinSql() {
        // ★ 2026-11-18 评审 S-05：补 `cs.is_active = 1` —— 排除**已逻辑删除**的相机。
        //   删除是逻辑删除（camera_status.is_active=0，行还在库里），不加这个条件时
        //   软删相机的历史图片会被算进"未筛选产线"的总数 → 与筛选后的数字对不上。
        //   实测：软删相机 4 台（图片量 0），当前恰好不污染，但这是"恰好没数据"
        //   而不是"逻辑上排除" —— 相机下线后其历史图片仍在保留期内，就会被算进去。
        //   ⚠️ 不改成 JOIN dim_camera：camera_status 独有 status / camera_name 等运行态字段，
        //   且实测两表的绑定关系当前完全一致（0 行差异），换表收益为零、风险不小。
        //   权威表口径（dim_camera）由 upsertDimCamera 保证与 camera_status 同步。
        return "LEFT JOIN camera_status cs ON cs.camera_code = f.camera_id AND cs.is_active = 1 ";
    }

    /**
     * 追加图片筛选条件（<b>行级</b>部分）。
     *
     * <p>只包含可以直接作用在 {@code defect_image_file f} 上的条件。
     * 需要 JOIN 别名（{@code cs} / {@code ws} / {@code pl}）的条件
     * （工厂、产线、工位、以及 keyword 里的维度字段）由
     * {@link #appendDimensionFilters} 单独追加。
     *
     * <p><b>2026-11-04 拆分原因</b>：{@code listCameraSummaries} 改成两段式聚合后，
     * 聚合子查询里<b>没有</b> {@code cs/ws/pl} 这三个别名，
     * 若把维度过滤写在内层会直接报「Unknown column」。
     */
    private void appendImageFilters(StringBuilder sql, List<Object> params,
                                    String cameraId, String cameraName,
                                    Integer factoryId, Integer lineId, Integer stationId,
                                    String keyword, String severity, String defectType,
                                    String resolution, LocalDateTime startTime, LocalDateTime endTime,
                                    String boxSource) {
        if (hasText(cameraId)) {
            sql.append("AND f.camera_id = ? ");
            params.add(cameraId);
        }
        if (hasText(cameraName)) {
            sql.append("AND f.camera_name = ? ");
            params.add(cameraName);
        }
        appendDimensionFilters(sql, params, factoryId, lineId, stationId, keyword);
        if (hasText(severity)) {
            // 2026-11-05：boxSource 由查询路由提供（历史范围时指向主表+月表的并集）
            sql.append("AND EXISTS (SELECT 1 FROM ").append(boxSource)
                    .append(" bs WHERE bs.image_id = f.image_id AND UPPER(bs.severity) = ?) ");
            params.add(severity.trim().toUpperCase(Locale.ROOT));
        }
        appendDefectTypeFilter(sql, params, boxSource, defectType);
        appendResolutionFilter(sql, params, resolution);
        if (startTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) >= ? ");
            params.add(Timestamp.valueOf(startTime));
        }
        if (endTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) <= ? ");
            params.add(Timestamp.valueOf(endTime));
        }
    }

    /**
     * 追加缺陷类型筛选 —— <b>精确匹配</b>，不再使用 {@code LIKE '%值%'}。
     *
     * <p><b>2026-11-14 修正原因</b>：原实现是模糊匹配，而现场 12 个类型名之间存在
     * 包含关系（「污点」是「小污点」「接头大污点」的子串，「接头」是「接头大块脏污」
     * 「接头大污点」的子串）。前端一旦改成下拉选具体值，模糊匹配就会返回错误的集合：
     * <pre>
     *   污点    精确 179 张 → 模糊 2323 张（多 2144，13 倍）
     *   接头   精确 2385 张 → 模糊 3078 张（多 693）
     * </pre>
     * 下拉 + 错误结果比没有下拉更糟，因此这里必须精确。
     *
     * <p>模糊检索能力没有丢失：{@code keyword} 参数里的缺陷类型分支仍是
     * {@code LIKE}（见 {@link #appendKeywordFilter}），需要"搜含某个字的类型"时用 keyword。
     */
    private void appendDefectTypeFilter(StringBuilder sql, List<Object> params,
                                        String boxSource, String defectType) {
        if (!hasText(defectType)) {
            return;
        }
        sql.append("AND EXISTS (SELECT 1 FROM ").append(boxSource)
                .append(" bt WHERE bt.image_id = f.image_id AND bt.defect_type = ?) ");
        params.add(defectType.trim());
    }

    /**
     * 追加分辨率筛选，入参形如 {@code 1000x800}。
     *
     * <p>用单个字符串而不是 {@code width}/{@code height} 两个参数：现场分辨率只有 3 种
     * 取值（1000x800 / 2000x2500 / 2048x1980），前端下拉天然是组合值，多传一个参数
     * 只会让 Controller→Service→Repository 三层各多一处改动，没有收益。
     *
     * <p>非法值（缺 x、非数字、空）直接忽略而不报错 —— 宁可放宽条件，
     * 也不要因为一个拼错的查询参数让整页 500。
     */
    private void appendResolutionFilter(StringBuilder sql, List<Object> params, String resolution) {
        if (!hasText(resolution)) {
            return;
        }
        String value = resolution.trim().toLowerCase(Locale.ROOT);
        int sep = value.indexOf('x');
        if (sep <= 0 || sep == value.length() - 1) {
            return;
        }
        try {
            int width = Integer.parseInt(value.substring(0, sep).trim());
            int height = Integer.parseInt(value.substring(sep + 1).trim());
            sql.append("AND f.width = ? AND f.height = ? ");
            params.add(width);
            params.add(height);
        } catch (NumberFormatException e) {
            log.warn("忽略非法的分辨率筛选参数: {}", resolution);
        }
    }

    /**
     * 追加维度筛选条件（需要 {@code cs / ws / pl} 别名）。
     *
     * <p>用于<b>单段查询</b>（JOIN 之后过滤）。
     */
    private void appendDimensionFilters(StringBuilder sql, List<Object> params,
                                        Integer factoryId, Integer lineId, Integer stationId,
                                        String keyword) {
        if (factoryId != null) {
            sql.append("AND pl.factory_id = ? ");
            params.add(factoryId);
        }
        if (lineId != null) {
            sql.append("AND cs.line_id = ? ");
            params.add(lineId);
        }
        if (stationId != null) {
            sql.append("AND cs.workstation_id = ? ");
            params.add(stationId);
        }
        appendKeywordFilter(sql, params, keyword);
    }

    /**
     * 追加 keyword 模糊搜索条件。
     *
     * <p>拆成两个版本：
     * <ul>
     *   <li>{@link #appendKeywordFilter} —— 需要 {@code cs/ws/pl} 别名的完整版；</li>
     *   <li>{@link #appendKeywordFilterRowLevel} —— 只用 {@code f} 表字段的精简版，
     *       用于两段式聚合的<b>内层</b>子查询（那里没有维度别名）。</li>
     * </ul>
     */
    private void appendKeywordFilter(StringBuilder sql, List<Object> params, String keyword) {
        if (!hasText(keyword)) {
            return;
        }
        String like = "%" + keyword.trim() + "%";
        sql.append("AND (f.camera_id LIKE ? OR f.camera_name LIKE ? OR f.file_name LIKE ? OR f.original_file_name LIKE ? ")
                .append("OR cs.camera_code LIKE ? OR ws.station_name LIKE ? OR ws.station_code LIKE ? OR pl.line_name LIKE ? ")
                .append("OR EXISTS (SELECT 1 FROM defect_image_box bkw WHERE bkw.image_id = f.image_id AND bkw.defect_type LIKE ?)) ");
        params.add(like); params.add(like); params.add(like); params.add(like);
        params.add(like); params.add(like); params.add(like); params.add(like); params.add(like);
    }

    /** keyword 的行级版本（只查 {@code f} 表字段 + 缺陷框）。 */
    private void appendKeywordFilterRowLevel(StringBuilder sql, List<Object> params, String keyword) {
        if (!hasText(keyword)) {
            return;
        }
        String like = "%" + keyword.trim() + "%";
        sql.append("AND (f.camera_id LIKE ? OR f.camera_name LIKE ? OR f.file_name LIKE ? OR f.original_file_name LIKE ? ")
                .append("OR EXISTS (SELECT 1 FROM defect_image_box bkw WHERE bkw.image_id = f.image_id AND bkw.defect_type LIKE ?)) ");
        params.add(like); params.add(like); params.add(like); params.add(like);
        params.add(like);
    }

    // ==================== 查询 ====================

    /**
     * 最近图片列表。
     *
     * <p>★ 注意：原实现的 RowMapper <b>不含</b> {@code defects} 字段 ——
     * 缺陷框是查完列表后<b>批量回填</b>的（避免逐图查询的 N+1）。
     * 本方法保持一致，并在内部完成批量回填。
     *
     * @param stationLabel 形参 {@code (stationCode, stationName) -> label}，
     *                      用于生成 {@code stationLabel} 字段（展示逻辑留在 Service）
     */
    public List<Map<String, Object>> listRecentImages(Integer limit, String cameraId, String cameraName,
                                                      Integer factoryId, Integer lineId, Integer stationId,
                                                      String keyword, String severity, String defectType,
                                                      String resolution, LocalDateTime startTime, LocalDateTime endTime,
                                                      java.util.function.BiFunction<String, String, String> stationLabel) {
        int safeLimit = limit == null ? 1000 : Math.max(1, Math.min(limit, 5000));
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT f.image_id, f.batch_id, f.camera_id, f.camera_name, f.file_name, f.original_file_name, ")
                .append("f.image_path, f.image_url, f.capture_time, f.upload_time, f.create_time, f.file_size, f.width, f.height, ")
                .append("f.defect_count, f.high_count, f.medium_count, f.low_count, ")
                .append("cs.line_id, cs.workstation_id, cs.camera_code, ws.station_name, ws.station_code, ")
                .append("pl.line_name, pl.line_code, pl.factory_id ")
                .append("FROM defect_image_file f ")
                .append(cameraStatusJoinSql())
                .append("LEFT JOIN dim_workstation ws ON ws.workstation_id = cs.workstation_id ")
                .append("LEFT JOIN dim_production_line pl ON pl.line_id = cs.line_id ")
                .append("WHERE 1=1 ");
        if (hasText(cameraId)) {
            sql.append("AND f.camera_id = ? ");
            params.add(cameraId);
        }
        if (hasText(cameraName)) {
            sql.append("AND f.camera_name = ? ");
            params.add(cameraName);
        }
        if (factoryId != null) {
            sql.append("AND pl.factory_id = ? ");
            params.add(factoryId);
        }
        if (lineId != null) {
            sql.append("AND cs.line_id = ? ");
            params.add(lineId);
        }
        if (stationId != null) {
            sql.append("AND cs.workstation_id = ? ");
            params.add(stationId);
        }
        if (hasText(keyword)) {
            String like = "%" + keyword.trim() + "%";
            sql.append("AND (f.camera_id LIKE ? OR f.camera_name LIKE ? OR f.file_name LIKE ? OR f.original_file_name LIKE ? ")
                    .append("OR cs.camera_code LIKE ? OR ws.station_name LIKE ? OR ws.station_code LIKE ? OR pl.line_name LIKE ? ")
                    .append("OR EXISTS (SELECT 1 FROM defect_image_box bkw WHERE bkw.image_id = f.image_id AND bkw.defect_type LIKE ?)) ");
            params.add(like); params.add(like); params.add(like); params.add(like);
            params.add(like); params.add(like); params.add(like); params.add(like); params.add(like);
        }
        if (hasText(severity)) {
            sql.append("AND EXISTS (SELECT 1 FROM defect_image_box bs WHERE bs.image_id = f.image_id AND UPPER(bs.severity) = ?) ");
            params.add(severity.trim().toUpperCase());
        }
        appendDefectTypeFilter(sql, params, "defect_image_box", defectType);
        appendResolutionFilter(sql, params, resolution);
        if (startTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) >= ? ");
            params.add(Timestamp.valueOf(startTime));
        }
        if (endTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) <= ? ");
            params.add(Timestamp.valueOf(endTime));
        }
        sql.append("ORDER BY f.create_time DESC, f.upload_time DESC, f.image_id DESC LIMIT ?");
        params.add(safeLimit);

        List<Map<String, Object>> images = jdbcTemplate.query(sql.toString(), params.toArray(), (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            long imageId = rs.getLong("image_id");
            item.put("imageId", imageId);
            item.put("batchId", rs.getLong("batch_id"));
            item.put("cameraId", rs.getString("camera_id"));
            item.put("cameraName", rs.getString("camera_name"));
            item.put("cameraCode", rs.getString("camera_code"));
            item.put("factoryId", rs.getObject("factory_id"));
            item.put("lineId", rs.getObject("line_id"));
            item.put("lineName", rs.getString("line_name"));
            item.put("lineCode", rs.getString("line_code"));
            item.put("workstationId", rs.getObject("workstation_id"));
            item.put("stationCode", rs.getString("station_code"));
            item.put("stationName", rs.getString("station_name"));
            item.put("stationLabel", stationLabel.apply(rs.getString("station_code"), rs.getString("station_name")));
            item.put("fileName", rs.getString("file_name"));
            item.put("originalFileName", rs.getString("original_file_name"));
            item.put("imagePath", rs.getString("image_path"));
            item.put("imageUrl", rs.getString("image_url"));
            item.put("captureTime", toLocalDateTime(rs.getTimestamp("capture_time")));
            item.put("uploadTime", toLocalDateTime(rs.getTimestamp("upload_time")));
            item.put("receiveTime", toLocalDateTime(rs.getTimestamp("create_time")));
            item.put("createTime", toLocalDateTime(rs.getTimestamp("create_time")));
            item.put("fileSize", rs.getLong("file_size"));
            item.put("width", rs.getObject("width"));
            item.put("height", rs.getObject("height"));
            item.put("defectCount", rs.getInt("defect_count"));
            item.put("highCount", rs.getInt("high_count"));
            item.put("mediumCount", rs.getInt("medium_count"));
            item.put("lowCount", rs.getInt("low_count"));
            return item;
        });
        // ★ 2026-11-04 性能修复：原实现在 RowMapper 里逐图调用 listDefects(imageId)，
        //   10 张图就是 10 次查询（N+1）。改为批量查一次再回填。
        Map<Long, List<Map<String, Object>>> defectsByImage = listDefectsByImageIds(images);
        for (Map<String, Object> item : images) {
            Object v = item.get("imageId");
            Long imageId = v instanceof Number ? ((Number) v).longValue() : null;
            List<Map<String, Object>> boxes = imageId == null ? null : defectsByImage.get(imageId);
            item.put("defects", boxes == null ? new ArrayList<>() : boxes);
        }
        return images;
    }

    /**
     * 相机汇总列表（两段式聚合）。
     *
     * <p>★ 2026-11-04 性能修复：改为<b>两段式聚合</b>。
     * 原实现是「先 JOIN camera_status 再 GROUP BY」，
     * JOIN 要对 7.4 万行逐行执行（即便已消除相关子查询，仍是 8 万次
     * 派生表查找 + 临时表分组），实测 359ms。
     * 现在改成：
     * <ul>
     *   <li>第 1 段：只扫 defect_image_file 做聚合 → 结果只有 10 行（按相机）；</li>
     *   <li>第 2 段：拿这 10 行去 JOIN camera_status / dim_workstation / dim_production_line。</li>
     * </ul>
     * JOIN 的行数从 7.4 万降到 10，实测 203ms（再快 43%）。
     *
     * <p>关联依据：defect_image_file.camera_id 存的是<b>设备编号</b>，
     * 与 camera_status.camera_code 一一对应（服务器实测 10/10 组匹配，
     * 0 组落空），因此可直接走 uk_camera_code 唯一索引。
     */
    public List<Map<String, Object>> listCameraSummaries(Integer latestLimit, String cameraId, String cameraName,
                                                         Integer factoryId, Integer lineId, Integer stationId,
                                                         String keyword, String severity, String defectType,
                                                         String resolution, LocalDateTime startTime, LocalDateTime endTime,
                                                         java.util.function.BiFunction<String, String, String> stationLabel) {
        int safeLatestLimit = latestLimit == null ? 5 : Math.max(1, Math.min(latestLimit, 20));
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        // 外层只处理 20 多行汇总：键仍用同一表达式，重复键（camera_id 为空的同名老数据）在这里合并
        sql.append("SELECT COALESCE(NULLIF(agg.camera_id, ''), agg.camera_name) camera_key, ")
                .append("MAX(agg.camera_id) camera_id, ")
                .append("COALESCE(MAX(cs.camera_name), MAX(agg.camera_name)) camera_name, ")
                .append("MAX(cs.camera_code) camera_code, MAX(cs.status) status, ")
                .append("MAX(cs.line_id) line_id, MAX(cs.workstation_id) workstation_id, ")
                .append("MAX(ws.station_name) station_name, MAX(ws.station_code) station_code, ")
                .append("MAX(pl.line_name) line_name, MAX(pl.line_code) line_code, MAX(pl.factory_id) factory_id, ")
                // ★ 2026-11-20：补工厂名（原先只返回 factory_id 数字，
                //   相机卡片要展示「工厂」必须 join dim_factory）
                .append("MAX(fac.factory_name) factory_name, ")
                .append("SUM(agg.image_count) image_count, SUM(agg.defect_count) defect_count, SUM(agg.high_count) high_count, ")
                .append("SUM(agg.medium_count) medium_count, SUM(agg.low_count) low_count, MAX(agg.latest_time) latest_time ")
                .append("FROM (")
                // ★ 2026-12-12 性能：内层改按 (camera_id, camera_name) 两个**普通列**分组。
                //   原写法 GROUP BY COALESCE(NULLIF(camera_id,''),camera_name) 是表达式分组，
                //   MySQL 只能建临时表聚合（现场 35 万行实测 1.9s）；
                //   改为普通列分组后可直接走 (camera_id, camera_name, ...) 覆盖索引做流式聚合，
                //   同一份数据实测 0.53s（≈3.6x）。相机键仍在最外层用同一表达式算出，语义不变。
                .append("SELECT f.camera_id camera_id, f.camera_name camera_name, ")
                .append("COUNT(1) image_count, SUM(f.defect_count) defect_count, SUM(f.high_count) high_count, ")
                .append("SUM(f.medium_count) medium_count, SUM(f.low_count) low_count, ")
                .append("MAX(COALESCE(f.capture_time, f.upload_time, f.create_time)) latest_time ")
                .append("FROM defect_image_file f ")
                .append("WHERE 1=1 ");
        // 内层子查询只有 f 表 —— 只能用行级条件（相机编号/名称、严重度、缺陷类型、时间范围）
        if (hasText(cameraId)) {
            sql.append("AND f.camera_id = ? ");
            params.add(cameraId);
        }
        if (hasText(cameraName)) {
            sql.append("AND f.camera_name = ? ");
            params.add(cameraName);
        }
        appendKeywordFilterRowLevel(sql, params, keyword);
        if (hasText(severity)) {
            sql.append("AND EXISTS (SELECT 1 FROM defect_image_box bs WHERE bs.image_id = f.image_id AND UPPER(bs.severity) = ?) ");
            params.add(severity.trim().toUpperCase(Locale.ROOT));
        }
        appendDefectTypeFilter(sql, params, "defect_image_box", defectType);
        appendResolutionFilter(sql, params, resolution);
        if (startTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) >= ? ");
            params.add(Timestamp.valueOf(startTime));
        }
        if (endTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) <= ? ");
            params.add(Timestamp.valueOf(endTime));
        }
        sql.append("GROUP BY f.camera_id, f.camera_name ")
                .append(") agg ")
                .append("LEFT JOIN camera_status cs ON cs.camera_code = agg.camera_id AND cs.is_active = 1 ")
                .append("LEFT JOIN dim_workstation ws ON ws.workstation_id = cs.workstation_id ")
                .append("LEFT JOIN dim_production_line pl ON pl.line_id = cs.line_id ")
                // ★ 2026-11-20：工厂名（dim_production_line.factory_id → dim_factory.factory_name）
                .append("LEFT JOIN dim_factory fac ON fac.factory_id = pl.factory_id AND fac.is_deleted = 0 ")
                .append("WHERE 1=1 ");
        // 外层才有过 cs/ws/pl 别名 —— 维度过滤（工厂/产线/工位）放这里
        if (factoryId != null) {
            sql.append("AND pl.factory_id = ? ");
            params.add(factoryId);
        }
        if (lineId != null) {
            sql.append("AND cs.line_id = ? ");
            params.add(lineId);
        }
        if (stationId != null) {
            sql.append("AND cs.workstation_id = ? ");
            params.add(stationId);
        }
        // keyword 的维度部分（相机编号/工位名/产线名）同样只能在外层过滤
        if (hasText(keyword)) {
            String like = "%" + keyword.trim() + "%";
            sql.append("AND (cs.camera_code LIKE ? OR ws.station_name LIKE ? OR ws.station_code LIKE ? OR pl.line_name LIKE ?) ");
            params.add(like); params.add(like); params.add(like); params.add(like);
        }
        sql.append("GROUP BY COALESCE(NULLIF(agg.camera_id, ''), agg.camera_name) ")
                .append("ORDER BY latest_time DESC, image_count DESC, camera_id ASC ");

        return jdbcTemplate.query(sql.toString(), params.toArray(), (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            String summaryCameraId = rs.getString("camera_id");
            String summaryCameraName = rs.getString("camera_name");
            item.put("cameraId", summaryCameraId);
            item.put("cameraName", summaryCameraName);
            item.put("cameraCode", rs.getString("camera_code"));
            item.put("status", rs.getString("status"));
            item.put("factoryId", rs.getObject("factory_id"));
            item.put("factoryName", rs.getString("factory_name"));
            item.put("lineId", rs.getObject("line_id"));
            item.put("lineName", rs.getString("line_name"));
            item.put("lineCode", rs.getString("line_code"));
            item.put("workstationId", rs.getObject("workstation_id"));
            item.put("stationCode", rs.getString("station_code"));
            item.put("stationName", rs.getString("station_name"));
            item.put("stationLabel", stationLabel.apply(rs.getString("station_code"), rs.getString("station_name")));
            item.put("imageCount", rs.getLong("image_count"));
            item.put("defectCount", rs.getLong("defect_count"));
            item.put("highCount", rs.getLong("high_count"));
            item.put("mediumCount", rs.getLong("medium_count"));
            item.put("lowCount", rs.getLong("low_count"));
            item.put("latestTime", toLocalDateTime(rs.getTimestamp("latest_time")));
            return item;
        });
    }

    /**
     * 批量取每个相机的最近 N 张图片（一次查询解决，不再 N+1）。
     *
     * <p><b>2026-12-12 性能重写（评审 P0-3）</b>：原实现用
     * {@code ROW_NUMBER() OVER (PARTITION BY COALESCE(NULLIF(camera_id,''), camera_name) ...)}。
     * 分区键是<b>计算表达式</b>，MySQL 既不能用它做索引定位、也不能利用索引顺序，
     * 只能「全表扫 + 全量 filesort」。线上 {@code performance_schema} 实测：
     * 797 次 / 60 小时、单次平均 <b>2,951 ms</b>、单次扫 <b>322,288 行</b>、
     * {@code no_index_used = 1.00}。
     *
     * <p>现在改为<b>每相机一条 Top-N 子查询再 UNION ALL</b>：
     * <ul>
     *   <li>分区退化为 {@code WHERE f.camera_id = ?}，命中
     *       {@code idx_defect_file_camera_id_time(camera_id, create_time, image_id)}；</li>
     *   <li>{@code ORDER BY ... LIMIT N} 可以提前终止，不再对全部行排序；</li>
     *   <li>生产库实测（同一批相机、返回 image_id <b>逐条一致</b>）：
     *       12 台 924ms → <b>237ms</b>；带 severity 筛选 7,450ms → <b>409ms</b>（18 倍）。</li>
     * </ul>
     *
     * <p><b>为什么可以去掉 COALESCE 兜底</b>：2026-12-12 实测 {@code defect_image_file}
     * 共 360,698 行，{@code camera_id} 为空或 NULL 的 <b>0 行</b>。为兼容历史数据仍保留
     * 「只有名称」的兜底子查询，但仅当确实存在「无 camera_id 且名称全局唯一」的相机时才生成
     * （现网永不生成，零成本）。
     *
     * <p><b>关于「加默认时间下界」的取舍</b>：评审曾建议无筛选时也加「近 30 天」下界。
     * 实测该下界在本轮数据（跨度 31 天）上收益接近 0，却会把「无筛选 = 覆盖全历史」
     * 改成「无筛选 = 只看近 31 天」—— 用户按 keyword 检索更早的图片会静默少图。
     * 性能收益已由 Top-N 重写拿到，故<b>不加</b>默认下界，时间窗仍只由调用方决定。
     *
     * <p>★ 2026-11-04 的修复仍然成立：JOIN 必须放在 Top-N <b>之后</b>，
     * 否则每行都要做 camera_status / dim_workstation / dim_production_line 关联。
     */
    public Map<String, List<Map<String, Object>>> listRecentForSummaries(
            List<Map<String, Object>> summaries, int safeLatestLimit,
            Integer factoryId, Integer lineId, Integer stationId,
            String keyword, String severity, String defectType,
            String resolution, LocalDateTime startTime, LocalDateTime endTime,
            java.util.function.BiFunction<String, String, String> stationLabel) {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        if (summaries == null || summaries.isEmpty() || safeLatestLimit <= 0) {
            return result;
        }
        // ★ 2026-11-05 相机身份改为 **code-first**（详见 utils/camera-identity.js 与
        //   docs/踩坑速查.md §10）：
        //   现场 camera_name **跨产线重名**（ZK54 的 CV1_Cam1/CV2_Cam1 与 ZK23 同名），
        //   若按名称匹配/分组，一台相机会拿到另一台的图片与统计。
        //   规则：只用 camera_id（= camera_code）；仅当它为空、**且**该名称在本次
        //   汇总结果中全局唯一时，才允许用 camera_name 兜底（老数据兼容）。
        Map<String, Integer> nameCounts = new LinkedHashMap<>();
        for (Map<String, Object> item : summaries) {
            String name = trimToEmpty(item.get("cameraName"));
            if (!name.isEmpty()) {
                nameCounts.merge(name, 1, Integer::sum);
            }
        }
        // 拆成两类：能按 camera_id 精确定位的（现网 100%），与只能按名称兜底的（历史数据）
        Set<String> idKeys = new LinkedHashSet<>();
        Set<String> nameKeys = new LinkedHashSet<>();
        for (Map<String, Object> item : summaries) {
            String id = trimToEmpty(item.get("cameraId"));
            if (!id.isEmpty()) {
                idKeys.add(id);
                continue;
            }
            String name = trimToEmpty(item.get("cameraName"));
            // 名称重名 → 不允许兜底（宁可该相机没有最近图片，也不能拿到别人的）
            if (!name.isEmpty() && nameCounts.getOrDefault(name, 0) == 1) {
                nameKeys.add(name);
            }
        }
        if (idKeys.isEmpty() && nameKeys.isEmpty()) {
            return result;
        }

        Timestamp startTs = startTime == null ? null : Timestamp.valueOf(startTime);
        Timestamp endTs = endTime == null ? null : Timestamp.valueOf(endTime);

        // 内层只取图片自身列（不做任何 JOIN），顺序与 Top-N 的排序键严格一致
        final String innerCols = "f.image_id, f.batch_id, f.camera_id, f.camera_name, f.file_name, f.original_file_name, "
                + "f.image_path, f.image_url, f.capture_time, f.upload_time, f.create_time, f.file_size, f.width, f.height, "
                + "f.defect_count, f.high_count, f.medium_count, f.low_count ";
        final String innerOrder = " ORDER BY f.create_time DESC, f.upload_time DESC, f.image_id DESC LIMIT ?";

        StringBuilder sql = new StringBuilder(160 * (idKeys.size() + nameKeys.size()) + 512);
        List<Object> params = new ArrayList<>();
        sql.append("SELECT r.image_id, r.batch_id, r.camera_id, r.camera_name, r.file_name, r.original_file_name, ")
                .append("r.image_path, r.image_url, r.capture_time, r.upload_time, r.create_time, r.file_size, r.width, r.height, ")
                .append("r.defect_count, r.high_count, r.medium_count, r.low_count, ")
                .append("cs.line_id, cs.workstation_id, cs.camera_code, ws.station_name, ws.station_code, ")
                .append("pl.line_name, pl.line_code, pl.factory_id ")
                .append("FROM (");
        boolean firstBranch = true;
        for (String key : idKeys) {
            if (!firstBranch) {
                sql.append(" UNION ALL ");
            }
            firstBranch = false;
            sql.append("(SELECT ").append(innerCols)
                    .append("FROM defect_image_file f WHERE f.camera_id = ? ");
            params.add(key);
            appendRecentImageFilters(sql, params, keyword, severity, defectType, resolution, startTs, endTs);
            sql.append(innerOrder).append(')');
            params.add(safeLatestLimit);
        }
        for (String name : nameKeys) {
            if (!firstBranch) {
                sql.append(" UNION ALL ");
            }
            firstBranch = false;
            sql.append("(SELECT ").append(innerCols)
                    .append("FROM defect_image_file f WHERE (f.camera_id IS NULL OR f.camera_id = '') ")
                    .append("AND f.camera_name = ? ");
            params.add(name);
            appendRecentImageFilters(sql, params, keyword, severity, defectType, resolution, startTs, endTs);
            sql.append(innerOrder).append(')');
            params.add(safeLatestLimit);
        }
        sql.append(") r ")
                .append("LEFT JOIN camera_status cs ON cs.camera_code = r.camera_id AND cs.is_active = 1 ")
                .append("LEFT JOIN dim_workstation ws ON ws.workstation_id = cs.workstation_id ")
                .append("LEFT JOIN dim_production_line pl ON pl.line_id = cs.line_id ")
                // 各分支内部已是最新在前，这里按同一组排序键收口，保证分组后每相机仍是最新在前。
                // 结果集只有「相机数 × N」（≤ 35 × 20）行，排序成本可忽略。
                .append("ORDER BY r.camera_id, r.create_time DESC, r.upload_time DESC, r.image_id DESC");

        List<Map<String, Object>> rows = jdbcTemplate.query(sql.toString(), params.toArray(), (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("imageId", rs.getLong("image_id"));
            item.put("batchId", rs.getLong("batch_id"));
            item.put("cameraId", rs.getString("camera_id"));
            item.put("cameraName", rs.getString("camera_name"));
            item.put("cameraCode", rs.getString("camera_code"));
            item.put("factoryId", rs.getObject("factory_id"));
            item.put("lineId", rs.getObject("line_id"));
            item.put("lineName", rs.getString("line_name"));
            item.put("lineCode", rs.getString("line_code"));
            item.put("workstationId", rs.getObject("workstation_id"));
            item.put("stationCode", rs.getString("station_code"));
            item.put("stationName", rs.getString("station_name"));
            item.put("stationLabel", stationLabel.apply(rs.getString("station_code"), rs.getString("station_name")));
            item.put("fileName", rs.getString("file_name"));
            item.put("originalFileName", rs.getString("original_file_name"));
            item.put("imagePath", rs.getString("image_path"));
            item.put("imageUrl", rs.getString("image_url"));
            item.put("captureTime", toLocalDateTime(rs.getTimestamp("capture_time")));
            item.put("uploadTime", toLocalDateTime(rs.getTimestamp("upload_time")));
            item.put("receiveTime", toLocalDateTime(rs.getTimestamp("create_time")));
            item.put("createTime", toLocalDateTime(rs.getTimestamp("create_time")));
            item.put("fileSize", rs.getLong("file_size"));
            item.put("width", rs.getObject("width"));
            item.put("height", rs.getObject("height"));
            item.put("defectCount", rs.getInt("defect_count"));
            item.put("highCount", rs.getInt("high_count"));
            item.put("mediumCount", rs.getInt("medium_count"));
            item.put("lowCount", rs.getInt("low_count"));
            return item;
        });

        // 按相机分组；缺陷框批量补齐（避免逐图查询）
        Map<Long, List<Map<String, Object>>> defectsByImage = listDefectsByImageIds(rows);
        for (Map<String, Object> row : rows) {
            Long imageId = row.get("imageId") == null ? null : ((Number) row.get("imageId")).longValue();
            List<Map<String, Object>> boxes = imageId == null ? null : defectsByImage.get(imageId);
            row.put("defects", boxes == null ? new ArrayList<>() : boxes);
            String key = row.get("cameraId") == null ? null : String.valueOf(row.get("cameraId"));
            if (key == null || key.isEmpty()) {
                key = row.get("cameraName") == null ? null : String.valueOf(row.get("cameraName"));
            }
            if (key == null) continue;
            result.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        return result;
    }

    /**
     * 每相机 Top-N 子查询的行级筛选（与图像记录页主查询口径完全一致）。
     *
     * <p>把筛选下推到子查询内部，语义仍是「该相机<b>满足筛选条件</b>的最新 N 张」，
     * 与原实现「先筛选、后 ROW_NUMBER」一致。时间窗仍只由调用方传入，
     * 不额外加默认下界 —— 无筛选时覆盖全历史是既有口径（有回归测试锁住）。
     */
    private void appendRecentImageFilters(StringBuilder sql, List<Object> params,
                                          String keyword, String severity, String defectType, String resolution,
                                          Timestamp startTs, Timestamp endTs) {
        appendKeywordFilterRowLevel(sql, params, keyword);
        if (hasText(severity)) {
            sql.append("AND EXISTS (SELECT 1 FROM defect_image_box bs WHERE bs.image_id = f.image_id AND UPPER(bs.severity) = ?) ");
            params.add(severity.trim().toUpperCase(Locale.ROOT));
        }
        appendDefectTypeFilter(sql, params, "defect_image_box", defectType);
        appendResolutionFilter(sql, params, resolution);
        if (startTs != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) >= ? ");
            params.add(startTs);
        }
        if (endTs != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) <= ? ");
            params.add(endTs);
        }
    }

    /** 对象转字符串并 trim，null 返回空串（仅供本类内部使用）。 */
    private String trimToEmpty(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    /** 批量取多张图片的缺陷框，避免 N 次单查（N+1）。 */
    public Map<Long, List<Map<String, Object>>> listDefectsByImageIds(List<Map<String, Object>> images) {
        Map<Long, List<Map<String, Object>>> result = new HashMap<>();
        if (images == null || images.isEmpty()) {
            return result;
        }
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> v : images) {
            Object id = v.get("imageId");
            if (id instanceof Number) {
                ids.add(((Number) id).longValue());
            }
        }
        if (ids.isEmpty()) {
            return result;
        }
        StringBuilder sql = new StringBuilder(
                "SELECT box_id, image_id, defect_type, severity, severity_level, x, y, width, height, area "
                        + "FROM defect_image_box WHERE image_id IN (");
        List<Object> params = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
            params.add(ids.get(i));
        }
        sql.append(") ORDER BY image_id ASC, box_id ASC");
        jdbcTemplate.query(sql.toString(), params.toArray(), rs -> {
            Map<String, Object> defect = new LinkedHashMap<>();
            defect.put("boxId", rs.getLong("box_id"));
            defect.put("type", rs.getString("defect_type"));
            defect.put("severity", rs.getString("severity"));
            defect.put("severityLevel", rs.getInt("severity_level"));
            defect.put("x", rs.getDouble("x"));
            defect.put("y", rs.getDouble("y"));
            defect.put("width", rs.getDouble("width"));
            defect.put("height", rs.getDouble("height"));
            defect.put("area", rs.getDouble("area"));
            long imageId = rs.getLong("image_id");
            result.computeIfAbsent(imageId, k -> new ArrayList<>()).add(defect);
        });
        return result;
    }

    /**
     * 图片历史分页。
     *
     * <p><b>2026-11-05 归档路由</b>：主表只保留近 {@code app.archive.images.hot-days}
     * （默认 31）天，更早数据在 {@code defect_image_file_hist_YYYYMM} 月表。
     * 本方法按查询时间范围自动选表：</p>
     * <ul>
     *   <li>无时间范围 / 范围全在热区 → 只查主表（毫秒级，默认查询路径）；</li>
     *   <li>范围涉及更早 → 主表(仅热区行) UNION ALL 各月月表，再走原有 JOIN/过滤/分页；</li>
     *   <li>月表不存在（该月无数据）→ 跳过，不报错。</li>
     * </ul>
     * <p>返回结构保持不变（records/total/page/size），前端零改造。</p>
     */
    public Map<String, Object> listHistoryPage(Integer page, Integer size, String cameraId, String cameraName,
                                               Integer factoryId, Integer lineId, Integer stationId,
                                               String keyword, String severity, String defectType,
                                               String resolution, LocalDateTime startTime, LocalDateTime endTime,
                                               java.util.function.BiFunction<String, String, String> stationLabel) {
        int safePage = page == null ? 1 : Math.max(1, page);
        int safeSize = size == null ? 10 : Math.max(1, Math.min(size, 100));
        int offset = (safePage - 1) * safeSize;

        // 表源路由（srcParams 必须在过滤器参数之前绑定）
        List<String> archiveMonths = archiveMonthsFor(startTime, endTime);
        List<Object> srcParams = new ArrayList<>();
        String fileSource = buildFileSource(archiveMonths, srcParams);
        String boxSource = buildBoxSource(archiveMonths);

        List<Object> countParams = new ArrayList<>(srcParams);
        StringBuilder countSql = new StringBuilder();
        countSql.append("SELECT COUNT(1) FROM ").append(fileSource).append("f ")
                .append(cameraStatusJoinSql())
                .append("LEFT JOIN dim_workstation ws ON ws.workstation_id = cs.workstation_id ")
                .append("LEFT JOIN dim_production_line pl ON pl.line_id = cs.line_id ")
                .append("WHERE 1=1 ");
        appendImageFilters(countSql, countParams, cameraId, cameraName, factoryId, lineId, stationId,
                keyword, severity, defectType, resolution, startTime, endTime, boxSource);
        Long total = jdbcTemplate.queryForObject(countSql.toString(), countParams.toArray(), Long.class);

        List<Object> params = new ArrayList<>(srcParams);
        StringBuilder sql = new StringBuilder();
        sql.append(imageSelectSql())
                .append("FROM ").append(fileSource).append("f ")
                .append(cameraStatusJoinSql())
                .append("LEFT JOIN dim_workstation ws ON ws.workstation_id = cs.workstation_id ")
                .append("LEFT JOIN dim_production_line pl ON pl.line_id = cs.line_id ")
                .append("WHERE 1=1 ");
        appendImageFilters(sql, params, cameraId, cameraName, factoryId, lineId, stationId,
                keyword, severity, defectType, resolution, startTime, endTime, boxSource);
        sql.append("ORDER BY f.create_time DESC, f.upload_time DESC, f.image_id DESC LIMIT ? OFFSET ?");
        params.add(safeSize);
        params.add(offset);

        List<Map<String, Object>> records = jdbcTemplate.query(sql.toString(), params.toArray(),
                (rs, rowNum) -> mapImageRow(rs, stationLabel));

        Map<String, Object> pageResult = new LinkedHashMap<>();
        pageResult.put("records", records);
        pageResult.put("total", total == null ? 0L : total);
        pageResult.put("page", safePage);
        pageResult.put("size", safeSize);
        return pageResult;
    }

    // ==================== 归档路由（2026-11-05） ====================

    /** 主表热数据下界 */
    private LocalDateTime hotCutoff() {
        return LocalDateTime.now().minusDays(hotDays);
    }

    /**
     * 计算本次查询需要并集的归档月份（只返回真实存在的月表）。
     * 区间计算本身在 {@link com.wms.defect.app.ArchiveMonthRange}（纯函数，已单测覆盖）。
     */
    private List<String> archiveMonthsFor(LocalDateTime startTime, LocalDateTime endTime) {
        return filterExistingMonths(ArchiveMonthRange.months(startTime, endTime, hotCutoff()));
    }

    /** 过滤出真实存在的月表月份（缺表跳过，不报错） */
    private List<String> filterExistingMonths(List<String> months) {
        if (months.isEmpty()) {
            return Collections.emptyList();
        }
        String prefix = "defect_image_file_hist_";
        Set<String> existing = new HashSet<>(jdbcTemplate.query(
                "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME LIKE ?",
                new Object[]{prefix + "%"},
                (rs, i) -> rs.getString(1).substring(prefix.length())));
        List<String> result = new ArrayList<>();
        for (String m : months) {
            if (existing.contains(m)) {
                result.add(m);
            }
        }
        return result;
    }

    /** 文件表源：纯主表，或「主表(热区) ∪ 各月表」派生表（参数先于过滤条件绑定） */
    private String buildFileSource(List<String> months, List<Object> params) {
        if (months.isEmpty()) {
            return "defect_image_file ";
        }
        String cols = DefectImageArchiveRepository.FILE_COLS;
        StringBuilder sb = new StringBuilder("(SELECT ").append(cols)
                .append(" FROM defect_image_file WHERE COALESCE(capture_time, upload_time, create_time) >= ? ");
        params.add(Timestamp.valueOf(hotCutoff()));
        for (String m : months) {
            sb.append("UNION ALL SELECT ").append(cols)
                    .append(" FROM ").append(DefectImageArchiveRepository.monthTable("file", m)).append(" ");
        }
        return sb.append(") ").toString();
    }

    /** 缺陷框表源（severity / defectType 过滤用）：纯主表或主表∪月表并集 */
    private String buildBoxSource(List<String> months) {
        if (months.isEmpty()) {
            return "defect_image_box";
        }
        StringBuilder sb = new StringBuilder(
                "(SELECT image_id, defect_type, severity FROM defect_image_box");
        for (String m : months) {
            sb.append(" UNION ALL SELECT image_id, defect_type, severity FROM ")
                    .append(DefectImageArchiveRepository.monthTable("box", m));
        }
        return sb.append(") ").toString();
    }

    /** 单张图片的缺陷框列表 */
    public List<Map<String, Object>> listDefects(Long imageId) {
        return jdbcTemplate.query(
                "SELECT box_id, defect_type, severity, severity_level, x, y, width, height, area FROM defect_image_box WHERE image_id=? ORDER BY box_id ASC",
                new Object[]{imageId},
                (rs, rowNum) -> {
                    Map<String, Object> defect = new LinkedHashMap<>();
                    defect.put("boxId", rs.getLong("box_id"));
                    defect.put("type", rs.getString("defect_type"));
                    defect.put("severity", rs.getString("severity"));
                    defect.put("severityLevel", rs.getInt("severity_level"));
                    defect.put("x", rs.getDouble("x"));
                    defect.put("y", rs.getDouble("y"));
                    defect.put("width", rs.getDouble("width"));
                    defect.put("height", rs.getDouble("height"));
                    defect.put("area", rs.getDouble("area"));
                    return defect;
                });
    }

    /** 按 image_url 反查磁盘路径（最多 3 条） */
    public List<String> listImagePathsByUrl(String imageUrl) {
        return jdbcTemplate.query(
                "SELECT image_path FROM defect_image_file WHERE image_url = ? ORDER BY image_id DESC LIMIT 3",
                new Object[]{imageUrl},
                (rs, rowNum) -> rs.getString("image_path")
        );
    }

    // ==================== 写入 ====================

    /** 清理失败图片的数据库残留 */
    public void cleanupFailedImageRows(Long batchId, Long imageId, String absolutePath) {
        if (imageId != null) {
            jdbcTemplate.update("DELETE FROM defect_image_box WHERE image_id=?", imageId);
            jdbcTemplate.update("DELETE FROM defect_image_file WHERE image_id=?", imageId);
        } else if (batchId != null && hasText(absolutePath)) {
            jdbcTemplate.update("DELETE FROM defect_image_file WHERE batch_id=? AND image_path=?", batchId, absolutePath);
        }
    }

    /** 更新批次汇总 */
    public void updateBatchSummary(Long batchId, int successCount, int failCount, int defectCount,
                                   int highCount, int mediumCount, int lowCount,
                                   String uploadStatus, String errorSummary) {
        jdbcTemplate.update("UPDATE defect_image_batch SET image_count=?, success_count=?, fail_count=?, defect_count=?, high_count=?, medium_count=?, low_count=?, upload_status=?, error_summary=? WHERE batch_id=?",
                successCount, successCount, failCount, defectCount, highCount, mediumCount, lowCount, uploadStatus, errorSummary, batchId);
    }

    // ==================== 插入（用 GeneratedKeyHolder 取自增 ID） ====================

    /** 插入批次记录，返回 batch_id */
    public Long insertBatch(String batchNo, String cameraId, String cameraName, String deviceId,
                            LocalDateTime uploadTime, int declaredImageCount, String metadataJson) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO defect_image_batch(batch_no, camera_id, camera_name, device_id, upload_time, declared_image_count, metadata_json, upload_status, create_time) VALUES(?,?,?,?,?,?,?,?,NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, batchNo);
            ps.setString(2, cameraId);
            ps.setString(3, cameraName);
            ps.setString(4, deviceId);
            ps.setTimestamp(5, Timestamp.valueOf(uploadTime));
            ps.setInt(6, declaredImageCount);
            ps.setString(7, metadataJson);
            ps.setString(8, "PROCESSING");
            return ps;
        }, keyHolder);
        return Objects.requireNonNull(keyHolder.getKey()).longValue();
    }

    /** 插入图片记录，返回 image_id */
    /**
     * 按 {@code (camera_id, file_name)} 查已入库的图片（幂等去重用）。
     *
     * <p><b>用途</b>（2026-11-19 评审 N-01 修正版）：设备端重传会让**同一张图**重复入库。
     * 实测：近 24h 现场有 <b>570 组 / 845 行</b>同 {@code (camera_id, file_name)} 重复
     * （{@code create_time} 间隔 0~16 秒），根因是设备上传后**未收到响应**（Broken pipe）
     * 就重传，而服务端没有幂等判断 —— 每张重复图都真实占库、占磁盘、
     * <b>并被计入缺陷框统计</b>（每条重复行的 {@code defect_image_box} 也重复插了一份）。
     *
     * <p>注意：<b>不能用 {@code capture_time} 判重</b> —— 现场同相机同秒会连拍多张
     * （文件名不同，是合法数据，实测 6047 组）。判重键必须是设备端的原始文件名。
     *
     * @return 已存在的 image_id；不存在返回 null
     */
    public Long findImageIdByCameraAndFileName(String cameraId, String fileName) {
        if (cameraId == null || fileName == null) {
            return null;
        }
        List<Long> ids = jdbcTemplate.query(
                "SELECT image_id FROM defect_image_file WHERE camera_id = ? AND file_name = ? LIMIT 1",
                (rs, i) -> rs.getLong(1), cameraId, fileName);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 按主键取已入库图片的 image_url（设备重传幂等跳过时用）。
     *
     * <p>背景（2026-11-25 现场诊断 O-1）：DAN 相机重传风暴下，每张重复图
     * 原本还要「解码 + 落盘 + 删除刚保存的副本」只为拿到一个 imageUrl，
     * 白白消耗 JVM/磁盘 I/O；而且返回的 URL 指向**已删除**的副本。
     * 这里走主键查一次真实 image_url，重复图不再落盘，响应 URL 也正确。
     *
     * @return image_url；imageId 为空或记录不存在时返回 null
     */
    public String findImageUrlById(Long imageId) {
        if (imageId == null) {
            return null;
        }
        List<String> urls = jdbcTemplate.query(
                "SELECT image_url FROM defect_image_file WHERE image_id = ?",
                (rs, i) -> rs.getString(1), imageId);
        return urls.isEmpty() ? null : urls.get(0);
    }

    public Long insertImageFile(Long batchId, String cameraId, String cameraName,
                                String fileName, String originalFileName, String absolutePath, String imageUrl,
                                LocalDateTime captureTime, LocalDateTime uploadTime,
                                Long fileSize, Integer width, Integer height,
                                int defectTotal, int defectHigh, int defectMedium, int defectLow) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO defect_image_file(batch_id, camera_id, camera_name, file_name, original_file_name, image_path, image_url, capture_time, upload_time, file_size, width, height, defect_count, high_count, medium_count, low_count, create_time) " +
                            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, batchId);
            ps.setString(2, cameraId);
            ps.setString(3, cameraName);
            ps.setString(4, fileName);
            ps.setString(5, originalFileName);
            ps.setString(6, absolutePath);
            ps.setString(7, imageUrl);
            ps.setTimestamp(8, Timestamp.valueOf(captureTime));
            ps.setTimestamp(9, Timestamp.valueOf(uploadTime));
            ps.setLong(10, fileSize == null ? 0L : fileSize);
            if (width == null) ps.setObject(11, null); else ps.setInt(11, width);
            if (height == null) ps.setObject(12, null); else ps.setInt(12, height);
            ps.setInt(13, defectTotal);
            ps.setInt(14, defectHigh);
            ps.setInt(15, defectMedium);
            ps.setInt(16, defectLow);
            return ps;
        }, keyHolder);
        return Objects.requireNonNull(keyHolder.getKey()).longValue();
    }

    /** 插入缺陷框 */
    public void insertDefectBox(Long imageId, Long batchId, String defectType, String severity,
                                 int severityLevel, Double x, Double y, Double width, Double height, Double area) {
        jdbcTemplate.update(
                "INSERT INTO defect_image_box(image_id, batch_id, defect_type, severity, severity_level, x, y, width, height, area, create_time) VALUES(?,?,?,?,?,?,?,?,?,?,NOW())",
                imageId,
                batchId,
                defectType,
                severity,
                severityLevel,
                x,
                y,
                width,
                height,
                area
        );
    }

    // ==================== 建表与字段补齐 ====================

    /** 建三张缺陷图片表 */
    public void createTables() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS defect_image_batch (" +
        "batch_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY," +
        "batch_no VARCHAR(100) NOT NULL," +
        "camera_id VARCHAR(100) NULL," +
        "camera_name VARCHAR(100) NOT NULL," +
        "device_id VARCHAR(100) NULL," +
        "upload_time DATETIME NOT NULL," +
        "declared_image_count INT DEFAULT 0," +
        "image_count INT DEFAULT 0," +
        "success_count INT DEFAULT 0," +
        "fail_count INT DEFAULT 0," +
        "defect_count INT DEFAULT 0," +
        "high_count INT DEFAULT 0," +
        "medium_count INT DEFAULT 0," +
        "low_count INT DEFAULT 0," +
        "upload_status VARCHAR(30) DEFAULT 'SUCCESS'," +
        "error_summary TEXT NULL," +
        "metadata_json LONGTEXT NULL," +
        "create_time DATETIME DEFAULT CURRENT_TIMESTAMP," +
        "UNIQUE KEY uk_defect_image_batch_no(batch_no)," +
        "KEY idx_defect_batch_camera(camera_name, upload_time)," +
        "KEY idx_defect_batch_upload(upload_time)," +
        "KEY idx_defect_batch_status_time(upload_status, upload_time)" +
        ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='缺陷图片上传批次'");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS defect_image_file (" +
        "image_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY," +
        "batch_id BIGINT NOT NULL," +
        "camera_id VARCHAR(100) NULL," +
        "camera_name VARCHAR(100) NOT NULL," +
        "file_name VARCHAR(255) NOT NULL," +
        "original_file_name VARCHAR(255) NULL," +
        "image_path VARCHAR(500) NOT NULL," +
        "image_url VARCHAR(500) NOT NULL," +
        "capture_time DATETIME NOT NULL," +
        "upload_time DATETIME NOT NULL," +
        "file_size BIGINT DEFAULT 0," +
        "width INT NULL," +
        "height INT NULL," +
        "defect_count INT DEFAULT 0," +
        "high_count INT DEFAULT 0," +
        "medium_count INT DEFAULT 0," +
        "low_count INT DEFAULT 0," +
        "create_time DATETIME DEFAULT CURRENT_TIMESTAMP," +
        "KEY idx_defect_file_batch(batch_id)," +
        "KEY idx_defect_file_camera(camera_name, upload_time)," +
        "KEY idx_defect_file_upload(upload_time)," +
        "KEY idx_defect_file_camera_id_time(camera_id, create_time, image_id)," +
        "KEY idx_defect_file_camera_name_time(camera_name, create_time, image_id)," +
        "KEY idx_defect_file_capture_time(capture_time, image_id)" +
        ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='缺陷图片文件'");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS defect_image_box (" +
        "box_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY," +
        "image_id BIGINT NOT NULL," +
        "batch_id BIGINT NOT NULL," +
        "defect_type VARCHAR(100) NOT NULL," +
        "severity VARCHAR(20) NOT NULL," +
        "severity_level INT NOT NULL," +
        "x DOUBLE DEFAULT 0," +
        "y DOUBLE DEFAULT 0," +
        "width DOUBLE DEFAULT 0," +
        "height DOUBLE DEFAULT 0," +
        "area DOUBLE DEFAULT 0," +
        "create_time DATETIME DEFAULT CURRENT_TIMESTAMP," +
        "KEY idx_defect_box_image(image_id)," +
        "KEY idx_defect_box_batch(batch_id)," +
        "KEY idx_defect_box_severity(severity)," +
        "KEY idx_defect_box_type(defect_type)," +
        "KEY idx_defect_box_severity_image(severity, image_id)" +
        ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='缺陷图片缺陷框'");
    }

    /** 检查并新增列（失败记 WARN，由后续 SQL 暴露真实错误） */
    public void ensureColumn(String tableName, String columnName, String alterSql) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                    Integer.class, tableName, columnName);
            if (count == null || count == 0) {
                jdbcTemplate.execute(alterSql);
            }
        } catch (DataAccessException e) {
            log.warn("检查/新增字段失败 {}.{}: {}", tableName, columnName, e.getMessage());
        }
    }

    /** 检查并新增索引（失败记 WARN，由后续 SQL 暴露真实错误） */
    /**
     * DDD P5：完整表结构保证（建表 + 补列 + 补索引），原样搬运自
     * DefectImageServiceImpl.doEnsureSchema（2026-11-05 收敛到 SchemaInitializer 调度，
     * 语义与 SQL 逐字保留）。ensureColumn/ensureIndex 内部自带 INFORMATION_SCHEMA
     * 判断与异常 WARN 兜底（既有语义），幂等可重入。
     */
    public void ensureSchemaFull() {
        createTables();
        ensureColumn("camera_status", "last_upload_at", "ALTER TABLE camera_status ADD COLUMN last_upload_at DATETIME NULL COMMENT '最后缺陷图片上传时间'");
        ensureColumn("defect_image_batch", "declared_image_count", "ALTER TABLE defect_image_batch ADD COLUMN declared_image_count INT DEFAULT 0 COMMENT 'metadata声明图片数'");
        ensureColumn("defect_image_batch", "success_count", "ALTER TABLE defect_image_batch ADD COLUMN success_count INT DEFAULT 0 COMMENT '成功入库图片数'");
        ensureColumn("defect_image_batch", "fail_count", "ALTER TABLE defect_image_batch ADD COLUMN fail_count INT DEFAULT 0 COMMENT '失败图片数'");
        ensureColumn("defect_image_batch", "upload_status", "ALTER TABLE defect_image_batch ADD COLUMN upload_status VARCHAR(30) DEFAULT 'SUCCESS' COMMENT '上传状态'");
        ensureColumn("defect_image_batch", "error_summary", "ALTER TABLE defect_image_batch ADD COLUMN error_summary TEXT NULL COMMENT '失败摘要'");
        ensureIndex("defect_image_file", "idx_defect_file_camera_id_time",
                "ALTER TABLE defect_image_file ADD INDEX idx_defect_file_camera_id_time(camera_id, create_time, image_id)");
        ensureIndex("defect_image_file", "idx_defect_file_camera_name_time",
                "ALTER TABLE defect_image_file ADD INDEX idx_defect_file_camera_name_time(camera_name, create_time, image_id)");
        ensureIndex("defect_image_file", "idx_defect_file_capture_time",
                "ALTER TABLE defect_image_file ADD INDEX idx_defect_file_capture_time(capture_time, image_id)");
        // ★ 2026-11-18 性能修复（评审 M-01）：统计接口的核心查询是
        //   「按 camera_id 过滤 + capture_time 范围」，而既有索引
        //   idx_defect_file_camera_id_time 的第二列是 **create_time**，
        //   导致时间范围只能回表逐行判断 —— 生产库 EXPLAIN 实测
        //   rows=3592 / filtered=8.03%（多扫 12 倍）。
        //   补 (camera_id, capture_time)：只定位相机 + 精确范围扫描。
        //   ⚠️ 不改既有索引 —— create_time 有其它查询在用（listHistoryPage 按它排序）。
        // ★ 2026-11-19 评审 N-01 修正版：上传幂等 —— 同一张图不允许重复入库。
        //   设备端未收到响应会重传（现场实测 570 组 / 845 行重复），此前每张重复图
        //   都真实占库占盘并被计入缺陷框统计。唯一索引是最后防线，
        //   应用层已有「先查后插」的快速路径（findImageIdByCameraAndFileName）。
        //   ⚠️ 现场库里已有重复数据 → 建索引前必须先清理，否则 ALTER 会失败。
        //      清理脚本见 docs/scripts/purge_duplicate_images.sql。
        ensureIndex("defect_image_file", "uk_defect_file_camera_file_name",
                "ALTER TABLE defect_image_file ADD UNIQUE INDEX uk_defect_file_camera_file_name(camera_id, file_name)",
                true);

        ensureIndex("defect_image_file", "idx_defect_file_camera_id_capture_time",
                "ALTER TABLE defect_image_file ADD INDEX idx_defect_file_camera_id_capture_time(camera_id, capture_time)");
        // ★ 2026-12-10 性能 P1：图像记录页 / recent 的排序
        //   ORDER BY create_time DESC, upload_time DESC, image_id DESC 没有以 create_time 打头的索引
        //   → 全表 33 万行 filesort（现场实测 history 1.1s）。补覆盖索引，三列同向可反向扫描取前 N 行。
        ensureIndex("defect_image_file", "idx_defect_file_create_time_sort",
                "ALTER TABLE defect_image_file ADD INDEX idx_defect_file_create_time_sort(create_time, upload_time, image_id)");
        ensureIndex("defect_image_box", "idx_defect_box_type",
                "ALTER TABLE defect_image_box ADD INDEX idx_defect_box_type(defect_type)");
        ensureIndex("defect_image_box", "idx_defect_box_severity_image",
                "ALTER TABLE defect_image_box ADD INDEX idx_defect_box_severity_image(severity, image_id)");
        ensureIndex("defect_image_batch", "idx_defect_batch_status_time",
                "ALTER TABLE defect_image_batch ADD INDEX idx_defect_batch_status_time(upload_status, upload_time)");
    }

    public void ensureIndex(String tableName, String indexName, String alterSql) {
        ensureIndex(tableName, indexName, alterSql, false);
    }

    /**
     * 幂等补建索引。
     *
     * <p>★ 2026-11-19 评审 P1-1：<b>唯一索引</b>建失败要<b>落告警</b>，普通索引只记 WARN。
     * <ul>
     *   <li>普通索引失败 = 性能问题，下次发版还能再建 → WARN 即可；</li>
     *   <li><b>唯一索引失败 = 幂等的最后一道防线缺失</b> → 设备端重传会静默产生
     *       重复数据（同一张图重复入库、缺陷框统计被同步放大），
     *       而原实现只记一条 WARN 就放弃：<b>不重试、无告警</b>，
     *       运维从日志里根本不会注意到 → 必须落告警。</li>
     * </ul>
     *
     * <p>失败<b>不阻断启动</b>（保持原行为）—— 索引缺失不会让服务起不来，
     * 但要让运维知道。事件走 shared → analytics 落库（跨域铁律①：不能直接调别的域的 Repository）。
     */
    public void ensureIndex(String tableName, String indexName, String alterSql, boolean uniqueIndex) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
                    Integer.class, tableName, indexName);
            if (count == null || count == 0) {
                jdbcTemplate.execute(alterSql);
            }
        } catch (DataAccessException e) {
            log.warn("检查/新增索引失败 {}.{}: {}", tableName, indexName, e.getMessage());
            if (uniqueIndex) {
                publishIndexFailure(tableName, indexName, e.getMessage());
            }
        }
    }

    /**
     * 发布「唯一索引建失败」事件（供 analytics 域落告警）。
     *
     * <p>事件发布失败不影响启动 —— 原始异常已在上面记过 WARN。
     */
    private void publishIndexFailure(String tableName, String indexName, String reason) {
        if (eventPublisher == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new com.wms.shared.common.event.SchemaIndexFailedEvent(
                    tableName, indexName, true, reason));
        } catch (Exception e) {
            log.warn("发布索引失败告警事件异常（不影响启动）: {}", e.getMessage());
        }
    }

    // ==================== 行映射 ====================

    private Map<String, Object> mapImageRow(ResultSet rs,
                                            java.util.function.BiFunction<String, String, String> stationLabel) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        long imageId = rs.getLong("image_id");
        item.put("imageId", imageId);
        item.put("batchId", rs.getLong("batch_id"));
        item.put("cameraId", rs.getString("camera_id"));
        item.put("cameraName", rs.getString("camera_name"));
        item.put("cameraCode", rs.getString("camera_code"));
        item.put("factoryId", rs.getObject("factory_id"));
        item.put("lineId", rs.getObject("line_id"));
        item.put("lineName", rs.getString("line_name"));
        item.put("lineCode", rs.getString("line_code"));
        item.put("workstationId", rs.getObject("workstation_id"));
        item.put("stationCode", rs.getString("station_code"));
        item.put("stationName", rs.getString("station_name"));
        item.put("stationLabel", stationLabel.apply(rs.getString("station_code"), rs.getString("station_name")));
        item.put("fileName", rs.getString("file_name"));
        item.put("originalFileName", rs.getString("original_file_name"));
        item.put("imagePath", rs.getString("image_path"));
        item.put("imageUrl", rs.getString("image_url"));
        item.put("captureTime", toLocalDateTime(rs.getTimestamp("capture_time")));
        item.put("uploadTime", toLocalDateTime(rs.getTimestamp("upload_time")));
        item.put("receiveTime", toLocalDateTime(rs.getTimestamp("create_time")));
        item.put("createTime", toLocalDateTime(rs.getTimestamp("create_time")));
        item.put("fileSize", rs.getLong("file_size"));
        item.put("width", rs.getObject("width"));
        item.put("height", rs.getObject("height"));
        item.put("defectCount", rs.getInt("defect_count"));
        item.put("highCount", rs.getInt("high_count"));
        item.put("mediumCount", rs.getInt("medium_count"));
        item.put("lowCount", rs.getInt("low_count"));
        item.put("defects", listDefects(imageId));
        return item;
    }

    // ==================== 通用 ====================

    /** 时间戳转 LocalDateTime（为空返回 null） */
    private LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /**
     * 缺陷类型下拉选项 —— 取自**实际上报数据**，不是 {@code dim_defect_type} 配置表。
     *
     * <p><b>为什么不能用配置表</b>（2026-11-14 实测）：{@code dim_defect_type} 里配的是
     * 「内装胶滴-小 / 前腰腹异物-大 / 边缘破损」这类 15 个标准类型，而设备实际写进
     * {@code defect_image_box.defect_type} 的是「接头 / 小污点 / 胶滴」这套 12 个现场叫法，
     * 两者**完全不相交，配置表的 15 个类型命中 0 张图**。用配置表做下拉，选了永远是 0 条。
     *
     * <p>只扫主表（31 天热数据）。类型属于稳定枚举，历史月表里的类型必然也在主表出现过；
     * 若某类型恰好只在归档月出现，下拉会缺这一项，此时用 keyword 模糊搜仍可命中。
     *
     * @return 每项含 {@code defectType}（类型名）与 {@code imageCount}（图片张数），按张数倒序
     */
    public List<Map<String, Object>> listDefectTypeOptions() {
        // ★ 必须 INNER JOIN defect_image_file：只统计「图片还在」的框。
        //   实测存在孤儿框（图片已按保留策略删除、缺陷框行未清，2026-11-14 现场 124 条），
        //   若只按 box 表 COUNT(DISTINCT image_id)，下拉会显示「接头（2495）」，
        //   而实际筛选只出 2469 条 —— 下拉数字和结果对不上，用户会以为筛选坏了。
        String sql = "SELECT b.defect_type AS defectType, COUNT(DISTINCT b.image_id) AS imageCount "
                + "FROM defect_image_box b "
                + "JOIN defect_image_file f ON f.image_id = b.image_id "
                + "WHERE b.defect_type IS NOT NULL AND b.defect_type <> '' "
                + "GROUP BY b.defect_type ORDER BY imageCount DESC, b.defect_type ASC";
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("defectType", rs.getString("defectType"));
            item.put("imageCount", rs.getLong("imageCount"));
            return item;
        });
    }

    /**
     * 分辨率下拉选项 —— 同样取自实际数据（{@code width}x{@code height}）。
     *
     * <p>现场存在 3 种取值且**发生过变更**（2026-11-04 23:22 两台相机从
     * 2000x2500 / 2048x1980 统一降到 1000x800），因此这里按图片张数倒序返回，
     * 让运维一眼看出当前主力分辨率是哪一档。只扫主表（31 天热数据）。
     *
     * @return 每项含 {@code resolution}（形如 {@code 1000x800}）与 {@code imageCount}
     */
    public List<Map<String, Object>> listResolutionOptions() {
        String sql = "SELECT CONCAT(width, 'x', height) AS resolution, COUNT(1) AS imageCount "
                + "FROM defect_image_file "
                + "WHERE width IS NOT NULL AND height IS NOT NULL AND width > 0 AND height > 0 "
                + "GROUP BY width, height ORDER BY imageCount DESC, width ASC, height ASC";
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("resolution", rs.getString("resolution"));
            item.put("imageCount", rs.getLong("imageCount"));
            return item;
        });
    }

    /**
     * 各相机**自身上传节奏**：近 N 天相邻两张图的间隔分位（P90 / P99，秒）。
     *
     * <p><b>为什么需要</b>（★ 2026-12-12）：上传时效原按写死的 30s/120s 判定，
     * 但现场采集节奏天差地别 —— 实测 P90 从 10 秒（DA9467294）到 28 分钟（DB1615354），
     * 而多数相机是「按工位节拍触发」，不是「定频 30 秒一张」。
     * 按固定阈值算，19 台有图相机**全部**显示「上传 离线」——判据错，不是相机错。
     *
     * <p>统计口径：
     * <ul>
     *   <li>间隔 = {@code LAG(create_time)} 与当前行的差，同一相机内按时间排序；</li>
     *   <li>丢弃 {@code gap <= 0}（同一毫秒补传）与 {@code gap > 6 小时}（跨班停机不是节奏）；</li>
     *   <li>P90 作「正常」上界，P99 作「延迟」上界 —— 即「比自己历史上 99% 的空档还长」才算离线。</li>
     * </ul>
     *
     * <p>★ 2026-12-22 拆批（按相机逐个算）：原实现一条窗口函数一次扫 7 天全表
     * （约 140 万行），每 30 分钟跑一次，现场 7 天 74 次全部在 10 秒读超时上失败
     * （CameraUploadCadenceTask 每天 48 次失败日志）。改为先取有图的相机清单，
     * 再对每台相机单独跑同一套窗口函数：{@code defect_image_file} 有
     * {@code idx_defect_file_camera_id_time (camera_id, create_time, image_id)}，
     * 单台 7 天走索引范围（约 4 万行）即可算完，口径与原 SQL 完全一致。
     *
     * @return 每项含 {@code cameraCode} / {@code p90Seconds} / {@code p99Seconds} / {@code samples}
     */
    public List<Map<String, Object>> listUploadCadence(int days) {
        int safeDays = days <= 0 ? 7 : Math.min(days, 30);
        // 注意：这里用 create_time（入库时间）而不是 capture_time ——
        //   节奏问的是「上传链路多久来一张」，capture_time 是设备拍摄时间，
        //   补传/积压时两者会差很久，用拍摄时间会算出一堆假的「零间隔」。
        List<String> cameras = jdbcTemplate.queryForList(
                "SELECT DISTINCT camera_id FROM defect_image_file"
                        + " WHERE create_time >= NOW() - INTERVAL ? DAY"
                        + " AND camera_id IS NOT NULL AND camera_id <> ''",
                String.class, safeDays);
        if (cameras == null || cameras.isEmpty()) {
            return new ArrayList<>();
        }
        String sql = "WITH d AS ("
                + "  SELECT TIMESTAMPDIFF(SECOND,"
                + "           LAG(create_time) OVER (ORDER BY create_time), create_time) AS gap"
                + "  FROM defect_image_file"
                + "  WHERE camera_id = ? AND create_time >= NOW() - INTERVAL ? DAY"
                + "), g AS ("
                + "  SELECT gap FROM d WHERE gap IS NOT NULL AND gap > 0 AND gap <= 21600"
                + "), r AS ("
                + "  SELECT gap,"
                + "         ROW_NUMBER() OVER (ORDER BY gap) AS rn,"
                + "         COUNT(*) OVER () AS cnt"
                + "  FROM g"
                + ")"
                + "SELECT COUNT(*) AS samples,"
                + "       CAST(MAX(CASE WHEN rn = CEIL(cnt * 0.90) THEN gap END) AS SIGNED) AS p90Seconds,"
                + "       CAST(MAX(CASE WHEN rn = CEIL(cnt * 0.99) THEN gap END) AS SIGNED) AS p99Seconds"
                + " FROM r HAVING COUNT(*) > 0";
        List<Map<String, Object>> out = new ArrayList<>();
        for (String camera : cameras) {
            out.addAll(jdbcTemplate.query(sql, (rs, rowNum) -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("cameraCode", camera);
                item.put("samples", rs.getInt("samples"));
                item.put("p90Seconds", rs.getObject("p90Seconds"));
                item.put("p99Seconds", rs.getObject("p99Seconds"));
                return item;
            }, camera, safeDays));
        }
        return out;
    }
}
