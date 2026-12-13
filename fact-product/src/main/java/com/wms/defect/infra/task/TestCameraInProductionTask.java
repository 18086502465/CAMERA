package com.wms.defect.infra.task;

import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import com.wms.shared.task.TaskHeartbeatPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TEST 相机混入产线巡检（2026-12-10 P1-7，体系规划 M2）。
 *
 * <p><b>现场证据</b>：35 台有效相机中 16 台是 TEST（46%）；{@code DB0161700(待确认)}
 * 14 天图片量排第 4（17822 张），却因 camera_type=TEST 每小时被清理脚本删除 ——
 * 统计数据与清理策略互相打架，产线侧完全无感知。
 *
 * <p><b>口径</b>：每日汇总一条（不是每相机一条，避免刷屏），列出近 24h
 * <b>实际有图片上报</b>的 TEST 相机数量与清单。真正参与生产的 TEST 相机应被核实
 * 是否误标；纯测试不上传的 TEST 相机不报。
 *
 * <p><b>自动恢复</b>：TEST 相机全部停止上报（或改为 REAL）后解除。
 */
@Component
public class TestCameraInProductionTask {

    private static final Logger log = LoggerFactory.getLogger(TestCameraInProductionTask.class);

    static final String EVENT_TYPE = "TEST_CAMERA_IN_PRODUCTION";
    static final String SOURCE_KEY = "test-camera:global";
    /** 规则键：与 sys_alert_rule（12_alert_rules_p1.sql）登记的值必须一致，否则规则页改不动它。 */
    static final String RULE_KEY = "business.test-camera-production";
    private static final String SQL =
            "SELECT d.camera_code, COUNT(*) AS cnt "
                    + "FROM defect_image_file f JOIN dim_camera d ON d.camera_code = f.camera_id "
                    + "WHERE d.is_deleted = 0 AND d.camera_type = 'TEST' "
                    + "  AND f.capture_time >= DATE_SUB(NOW(), INTERVAL 24 HOUR) "
                    + "GROUP BY d.camera_code ORDER BY cnt DESC LIMIT 20";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @Autowired(required = false)
    private AlertRuleService ruleService;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    @Scheduled(cron = "${app.alert.test-camera.cron:0 30 7 * * ?}")
    public void check() {
        // 心跳放在所有 return 之前：规则被关掉、端口缺失时调度**仍在跑**，
        // 若只在真正执行后写，关规则会让巡检误报 TASK_STALE（假故障）。
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("defect.test-camera-in-production");
        }
        if (exceptionEventPort == null || (ruleService != null && !ruleService.isEnabled(RULE_KEY))) {
            return;
        }
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(SQL);
            if (rows.isEmpty()) {
                int n = exceptionEventPort.markRecovered(SOURCE_KEY, EVENT_TYPE);
                if (n > 0) {
                    log.info("[TEST相机巡检] 已无 TEST 相机上报，自动解除混入告警");
                }
                return;
            }
            StringBuilder names = new StringBuilder();
            for (Map<String, Object> row : rows) {
                if (names.length() > 0) {
                    names.append("、");
                }
                names.append(row.get("camera_code")).append("(").append(row.get("cnt")).append("张)");
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("cameraCount", rows.size());
            detail.put("cameras", names.toString());

            ExceptionSeverity sev = ruleService == null
                    ? ExceptionSeverity.WARNING
                    : ruleService.severityOf(RULE_KEY, ExceptionSeverity.WARNING);
            exceptionEventPort.report(
                    ExceptionCategory.BUSINESS,
                    EVENT_TYPE,
                    sev,
                    SOURCE_KEY,
                    "TEST 相机混入产线（" + rows.size() + " 台）",
                    "近 24 小时有 " + rows.size() + " 台 camera_type=TEST 的相机仍在上报图片："
                            + names + "。这些相机按清理策略每小时被删图，统计与清理互相打架。"
                            + "请核实是否误标为 TEST；若确为产线在用，改为 REAL 并纳入保护集。",
                    detail,
                    "核对 dim_camera.camera_type：产线在用相机改为 REAL；纯测试相机停用上报。",
                    null,
                    null);
            log.warn("[TEST相机巡检] {} 台 TEST 相机仍有产量", rows.size());
        } catch (Exception e) {
            log.warn("[TEST相机巡检] 执行出错: {}", e.getMessage());
        }
    }
}
