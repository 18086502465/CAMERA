package com.wms.system.app;

import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEvent;
import com.wms.shared.exception.infra.ExceptionEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 异常中心应用服务（聚合、摘要、失败率）。
 *
 * <p><b>ArchUnit 说明</b>：本类在 {@code system} 域，但依赖 {@code defect} 域的
 * {@code UploadLogRepository} —— 这会撞铁律①（跨域不得依赖他人 infra）。
 * 因此这里<b>不直接注入</b>它，而是把「上传失败率趋势」的计算放在
 * {@code defect} 域自己的 Controller 里（{@code DefectImageUploadRateController}），
 * 本服务只负责异常事件本身的查询与处理。
 * 上传流水属于 defect 域私有数据，谁算谁取，不跨域。
 */
@Service
public class ExceptionEventService {

    private static final Logger log = LoggerFactory.getLogger(ExceptionEventService.class);

    /** 单次批量解决的上限（防止误传几万条 ID 打爆 SQL） */
    private static final int BATCH_RESOLVE_MAX = 200;

    @Autowired
    private ExceptionEventRepository repository;

    /**
     * 分页查询异常事件。
     *
     * @return {@code {total, page, size, truncated, records}}
     */
    public Map<String, Object> queryPage(String category, String eventType, String severity,
                                         Boolean resolved, String cameraCode,
                                         LocalDateTime startTime, LocalDateTime endTime,
                                         String keyword, Integer page, Integer size) {
        ExceptionEventRepository.ExceptionQuery q = new ExceptionEventRepository.ExceptionQuery();
        q.category = normalizeCategory(category);
        q.eventType = blankToNull(eventType);
        q.severity = blankToNull(severity);
        q.resolved = resolved;
        q.cameraCode = blankToNull(cameraCode);
        q.startTime = startTime;
        q.endTime = endTime;
        q.keyword = blankToNull(keyword);
        q.page = page == null || page < 1 ? 1 : page;
        q.size = size == null || size < 1 ? 20 : Math.min(size, 500);

        Object[] result = repository.queryPage(q);
        long total = (Long) result[0];
        @SuppressWarnings("unchecked")
        List<ExceptionEvent> rows = (List<ExceptionEvent>) result[1];

        List<Map<String, Object>> records = new ArrayList<>(rows.size());
        for (ExceptionEvent e : rows) {
            records.add(e.toMap());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("page", q.page);
        out.put("size", q.size);
        out.put("truncated", size != null && size > 500);
        out.put("records", records);
        return out;
    }

    /**
     * 三个 tab 的角标数据。
     *
     * <p>返回结构固定包含三个大类（即使库里一条都没有也返回 0），
     * 前端不必判断 key 是否存在。
     */
    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (ExceptionCategory c : ExceptionCategory.values()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("open", 0L);
            one.put("total", 0L);
            one.put("highOpen", 0L);
            one.put("todayNew", 0L);
            out.put(c.name(), one);
        }
        long todayNewTotal = 0L;
        try {
            for (Map<String, Object> row : repository.summaryByCategory()) {
                String cat = String.valueOf(row.get("category"));
                if (!out.containsKey(cat)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> one = (Map<String, Object>) out.get(cat);
                one.put("open", toLong(row.get("openCount")));
                one.put("total", toLong(row.get("totalCount")));
                one.put("highOpen", toLong(row.get("highOpenCount")));
                long todayNew = toLong(row.get("todayNew"));
                one.put("todayNew", todayNew);
                todayNewTotal += todayNew;
            }
        } catch (Exception e) {
            log.warn("异常中心摘要聚合失败: {}", e.getMessage());
        }
        out.put("todayNewTotal", todayNewTotal);
        return out;
    }

    /** 事件类型分布（tab 内的小统计）。 */
    public List<Map<String, Object>> countByEventType(String category, Integer hours) {
        return repository.countByEventType(normalizeCategory(category), hours);
    }

    /** 详情（含 detail_json 原文，前端自行解析渲染）。 */
    public Map<String, Object> detail(Long eventId) {
        ExceptionEvent e = repository.findById(eventId);
        return e == null ? null : e.toMap();
    }

    /** 人工标记已解决。 */
    public boolean resolve(Long eventId, String by, String comment) {
        return repository.resolve(eventId, by, comment);
    }

    /** 认领事件（P1-8 三态：未解决 → 处理中）。 */
    public boolean acknowledge(Long eventId, String by) {
        return repository.acknowledge(eventId, by);
    }

    /**
     * 批量标记已解决。
     *
     * @return 实际更新条数；ids 为空或超上限返回 -1（调用方转 400）
     */
    public int resolveBatch(List<Long> ids, String by, String comment) {
        if (ids == null || ids.isEmpty() || ids.size() > BATCH_RESOLVE_MAX) {
            return -1;
        }
        return repository.resolveBatch(ids, by, comment);
    }

    private static String normalizeCategory(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String upper = raw.trim().toUpperCase();
        for (ExceptionCategory c : ExceptionCategory.values()) {
            if (c.name().equals(upper)) {
                return upper;
            }
        }
        // 非法值返回原串，让查询自然返回空（而不是悄悄退化成「查全部」）
        return upper;
    }

    private static String blankToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    private static long toLong(Object v) {
        if (v == null) {
            return 0L;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
