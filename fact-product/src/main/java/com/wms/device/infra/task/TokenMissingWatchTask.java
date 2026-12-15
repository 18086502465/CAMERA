package com.wms.device.infra.task;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 设备令牌缺失巡检（2026-12-08 新增，P0 第四项）。
 *
 * <p>现场证据：{@code cfg_camera_token} <b>0 条记录</b>，35 台有效相机全部走兼容模式放行；
 * 同时 8091 监听 {@code *:8091} 对全网开放 —— 任何人都能伪造心跳和上传图片。
 * 这不是"配置未做"这么轻，是数据可信度问题。
 *
 * <p>每天 03:00 汇总一条（不是每相机一条）：一台一台报会把 SECURITY tab 刷满，
 * 而现场需要的是「还有多少台没配、具体是哪几台」。配置完成后次日自动解除。
 */
@Component
public class TokenMissingWatchTask {

    private static final Logger log = LoggerFactory.getLogger(TokenMissingWatchTask.class);

    static final String RULE_KEY = "security.token-missing";
    static final String EVENT_TYPE = "TOKEN_MISSING";
    private static final String SOURCE_KEY = "token:global";
    private static final String SQL =
            "SELECT d.camera_code FROM dim_camera d "
                    + "LEFT JOIN cfg_camera_token t ON t.camera_code = d.camera_code "
                    + "  AND t.is_enabled = 1 AND (t.expire_time IS NULL OR t.expire_time > NOW()) "
                    + "WHERE d.is_deleted = 0 AND d.camera_type = 'REAL' AND t.token_id IS NULL "
                    + "ORDER BY d.camera_code";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @Autowired
    private AlertRuleService ruleService;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    @Scheduled(cron = "${app.alert.token-missing.cron:0 0 3 * * ?}")
    public void check() {
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("device.token-missing");
        }
        if (exceptionEventPort == null || !ruleService.isEnabled(RULE_KEY)) {
            return;
        }
        try {
            List<String> missing = loadMissingCameras();
            if (missing.isEmpty()) {
                int n = exceptionEventPort.markRecovered(SOURCE_KEY, EVENT_TYPE);
                if (n > 0) {
                    log.info("[令牌巡检] 有效 REAL 相机令牌已全部配置，自动解除告警");
                }
                return;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("missingCount", missing.size());
            detail.put("cameras", missing);
            String preview = missing.size() <= 8
                    ? String.join("、", missing)
                    : String.join("、", missing.subList(0, 8)) + " 等 " + missing.size() + " 台";

            exceptionEventPort.report(
                    ExceptionCategory.SECURITY,
                    EVENT_TYPE,
                    ruleService.severityOf(RULE_KEY, ExceptionSeverity.HIGH),
                    SOURCE_KEY,
                    "相机没配设备令牌",
                    "有 " + missing.size() + " 台真实相机还没配置设备令牌：" + preview
                            + "。现在系统仍然放行不带令牌的上报，服务端口又对全网开放，别人可以伪造这些相机的数据。"
                            + "请尽快在相机配置里为它们生成令牌。",
                    detail,
                    ruleService.suggestedActionOf(RULE_KEY,
                            "给缺令牌的相机生成并下发设备令牌；配好以后第二天巡检会自动解除这条告警。"),
                    null,
                    null,
                    ruleService.isSilenced(RULE_KEY));
            log.warn("[令牌巡检] 缺失令牌 {} 台: {}", missing.size(), preview);
        } catch (Exception e) {
            log.error("[令牌巡检] 执行出错: {}", e.getMessage(), e);
        }
    }

    private List<String> loadMissingCameras() {
        try {
            List<String> codes = jdbcTemplate.queryForList(SQL, String.class);
            return codes == null ? Collections.emptyList() : new ArrayList<>(codes);
        } catch (DataAccessException e) {
            log.warn("[令牌巡检] 查询失败: {}", e.getMessage());
            return Collections.emptyList();
        }
    }
}
