package com.wms.system.api;

import com.wms.shared.common.PageParams;
import com.wms.shared.common.ResultVO;
import com.wms.system.app.ExceptionEventService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 异常告警中心接口（2026-12-08 新增）。
 *
 * <p><b>定位</b>：服务器异常 / 相机异常 / 图片上报异常的统一入口。数据源是新表
 * {@code sys_exception_event}，<b>不读</b>旧表 {@code fact_anomaly_alert}
 * —— 旧表字段语义混杂（产线维度三套并存、message/alert_message 重复），
 * 第一期双写并存，现有告警页不受影响。
 *
 * <p><b>权限</b>（遵守项目既有原则「读开放给所有登录用户，写只给管理员」）：
 * <ul>
 *   <li>列表 / 摘要 / 详情 / 类型分布：登录即可 —— 现场工人也要能看异常；</li>
 *   <li>resolve / resolve-batch：{@code hasRole('ADMIN')} —— 任意登录用户都能抹掉
 *       故障证据是 2026-11-25 评审 H5 已经修过一次的坑，不能再犯。</li>
 * </ul>
 * 新增端点必须同步 {@code SecurityConfig} 与 {@code verify.sh}（项目既有纪律）。
 */
@RestController
@RequestMapping("/api/v1/exceptions")
public class ExceptionEventController {

    private static final Logger log = LoggerFactory.getLogger(ExceptionEventController.class);

    /**
     * 时间参数解析用 STRICT + {@code uuuu}。
     *
     * <p>项目既有纪律（见 CODEBUDDY.md）：默认的 SMART 解析器会把 {@code 2026-02-30}
     * 悄悄改成 02-28，年份用 {@code yyyy} 时在跨年边界会解析到错误年份。
     */
    private static final DateTimeFormatter FLEXIBLE =
            DateTimeFormatter.ofPattern("[uuuu-MM-dd HH:mm:ss][uuuu-MM-dd'T'HH:mm[:ss]]");

    @Autowired
    private ExceptionEventService service;

    /**
     * 分页列表。
     *
     * @param category  大类 SERVER / CAMERA / IMAGE（对应前端 tab）
     * @param eventType 细分类型
     * @param severity  CRITICAL / HIGH / WARNING / INFO
     * @param resolved  true=已解决 false=未解决 不传=全部
     * @param cameraCode 相机编码
     * @param startTime / endTime 按 last_seen_at 过滤
     * @param keyword   标题 / 正文 / 去重键 模糊匹配
     * @param page      页码（1 起）
     * @param size      每页条数（上限 {@link PageParams#MAX_SIZE}，超出截断并在响应里回显 truncated）
     */
    @GetMapping
    public ResultVO<Map<String, Object>> list(
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "eventType", required = false) String eventType,
            @RequestParam(value = "severity", required = false) String severity,
            @RequestParam(value = "resolved", required = false) Boolean resolved,
            @RequestParam(value = "cameraCode", required = false) String cameraCode,
            @RequestParam(value = "startTime", required = false) String startTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size) {

        int safePage = PageParams.normalizePage(page);
        int safeSize = PageParams.normalizeSize(size);

        Map<String, Object> data = service.queryPage(
                category, eventType, severity, resolved, cameraCode,
                parseTime(startTime, "startTime"), parseTime(endTime, "endTime"),
                keyword, safePage, safeSize);
        // 截断必上报（项目既有纪律：调用方要知道拿到的不是全部）
        data.put("truncated", PageParams.truncated(size, null));
        return ResultVO.success(data);
    }

    /** 三个 tab 的角标：每个大类的未解决数 / 总数 / 高危未解决数 + 今日新增。 */
    @GetMapping("/summary")
    public ResultVO<Map<String, Object>> summary() {
        return ResultVO.success(service.summary());
    }

    /** 事件类型分布（tab 内小统计，近 N 小时）。 */
    @GetMapping("/type-distribution")
    public ResultVO<List<Map<String, Object>>> typeDistribution(
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "hours", required = false, defaultValue = "168") Integer hours) {
        return ResultVO.success(service.countByEventType(category, hours));
    }

    /** 详情（含 detail_json 原文，前端自行解析渲染）。不存在返回 404。 */
    @GetMapping("/{id}")
    public ResponseEntity<ResultVO<Map<String, Object>>> detail(@PathVariable("id") Long id) {
        Map<String, Object> data = service.detail(id);
        if (data == null) {
            return ResponseEntity.status(404)
                    .body(ResultVO.fail(404, "异常事件不存在: " + id, null));
        }
        return ResponseEntity.ok(ResultVO.success(data));
    }

    /**
     * 标记已解决（写操作，ADMIN）。
     *
     * @param body {@code {comment}}，comment 可空
     */
    @PostMapping("/{id}/resolve")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ResultVO<String>> resolve(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, String> body) {
        String comment = body == null ? null : body.get("comment");
        boolean ok = service.resolve(id, currentUser(), comment);
        if (!ok) {
            return ResponseEntity.status(404)
                    .body(ResultVO.fail(404, "异常事件不存在或已解决: " + id, null));
        }
        return ResponseEntity.ok(ResultVO.success("已解决"));
    }

    /**
     * 认领事件（P1-8 三态中间态，写操作，ADMIN）。
     *
     * <p>认领后事件进入「处理中」，状态列显示认领人；未解决才能认领。
     */
    @PostMapping("/{id}/acknowledge")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ResultVO<String>> acknowledge(@PathVariable("id") Long id) {
        boolean ok = service.acknowledge(id, currentUser());
        if (!ok) {
            return ResponseEntity.status(404)
                    .body(ResultVO.fail(404, "异常事件不存在或已解决: " + id, null));
        }
        return ResponseEntity.ok(ResultVO.success("已认领"));
    }

    /**
     * 批量标记已解决（写操作，ADMIN）。
     *
     * <p>ids 为空或超过 200 条返回 400 —— 与「多选 ID>50→400」同一条纪律：
     * 不让误传几万条 ID 打爆单条 SQL。
     */
    @PostMapping("/resolve-batch")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ResultVO<Map<String, Object>>> resolveBatch(
            @RequestBody Map<String, Object> body) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        if (body == null || !(body.get("ids") instanceof List)) {
            return ResponseEntity.badRequest()
                    .body(ResultVO.fail(400, "请求体必须包含 ids 数组", data));
        }
        List<?> raw = (List<?>) body.get("ids");
        List<Long> ids = new ArrayList<>(raw.size());
        for (Object o : raw) {
            if (o instanceof Number) {
                ids.add(((Number) o).longValue());
            } else if (o != null) {
                try {
                    ids.add(Long.parseLong(String.valueOf(o)));
                } catch (NumberFormatException ignore) {
                    // 非法元素直接跳过，不让整批失败
                }
            }
        }
        String comment = body.get("comment") == null ? null : String.valueOf(body.get("comment"));
        int updated = service.resolveBatch(ids, currentUser(), comment);
        if (updated < 0) {
            return ResponseEntity.badRequest()
                    .body(ResultVO.fail(400, "ids 不能为空且单次不超过 200 条", data));
        }
        data.put("requested", ids.size());
        data.put("updated", updated);
        return ResponseEntity.ok(ResultVO.success(data));
    }

    /** 当前登录用户名（取不到时记 anonymous，resolve_comment 仍可追溯）。 */
    private String currentUser() {
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()) {
                return auth.getName();
            }
        } catch (Exception e) {
            log.debug("获取当前用户失败: {}", e.getMessage());
        }
        return "anonymous";
    }

    private LocalDateTime parseTime(String raw, String field) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim(), FLEXIBLE);
        } catch (DateTimeParseException e) {
            // 非法时间参数不能静默当 null（那会让筛选条件悄悄失效、返回全量数据）
            throw new IllegalArgumentException(field + " 格式非法，应为 yyyy-MM-dd HH:mm:ss: " + raw);
        }
    }
}
