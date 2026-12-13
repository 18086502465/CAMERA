package com.wms.system.infra.task;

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
 * 慢查询 / 连接数巡检（2026-12-10 P1-4，体系规划 M3）。
 *
 * <p><b>补的洞</b>：现场 {@code slow_query_log=OFF}，无历史可查；日报主表 29 万行，
 * 一旦出现慢 SQL 拖垮接口，没有任何告警通道。
 *
 * <p><b>口径</b>：查 {@code information_schema.processlist}（实时），
 * 执行时间 &gt; 阈值（默认 5 秒）的非空闲会话数 ≥ 最小条数（默认 3）→ 告警；
 * 同时上报总连接数与占最大连接数比例。低于阈值自动解除。
 *
 * <p><b>为什么不依赖慢查询日志</b>：现场 slow log 关闭，开启需改 MySQL 配置 + 重启，
 * 属于现场变更；processlist 只读、零配置，巡检即可覆盖「此刻正在跑的慢 SQL」。
 * 真要历史分析另行开启 slow log（本任务不替你改现场配置）。
 *
 * <p><b>注意</b>：processlist 里 TIME 是「该会话当前语句已执行秒数」，
 * Command='Sleep' 的空闲连接要排除，否则长连接会误报。
 */
@Component
public class SlowQueryWatchTask {

    private static final Logger log = LoggerFactory.getLogger(SlowQueryWatchTask.class);

    static final String RULE_KEY = "system.slow-query";
    static final String EVENT_TYPE = "SLOW_QUERY";
    static final String SOURCE_KEY = "db:slow-query";
    private static final String SQL_SLOW =
            "SELECT COUNT(*) FROM information_schema.processlist "
                    + "WHERE COMMAND <> 'Sleep' AND TIME > ? AND DB IS NOT NULL";
    private static final String SQL_CONN =
            "SELECT COUNT(*) FROM information_schema.processlist";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private ExceptionEventPort exceptionEventPort;

    @Autowired(required = false)
    private AlertRuleService ruleService;

    /** 任务心跳（P1-2）：旁路，缺失不影响本任务 */
    @Autowired(required = false)
    private TaskHeartbeatPort taskHeartbeatPort;

    @Scheduled(cron = "${app.alert.slow-query.cron:0 */5 * * * ?}")
    public void check() {
        // 心跳放在 return 之前：规则被关掉时调度仍在跑，不该被判失联
        if (taskHeartbeatPort != null) {
            taskHeartbeatPort.touch("system.slow-query-watch");
        }
        if (exceptionEventPort == null || (ruleService != null && !ruleService.isEnabled(RULE_KEY))) {
            return;
        }
        try {
            int thresholdSec = ruleService == null ? 5 : ruleService.intValue(RULE_KEY, "slowSeconds", 5);
            int minCount = ruleService == null ? 3 : ruleService.intValue(RULE_KEY, "minSlowCount", 3);
            Long slow = jdbcTemplate.queryForObject(SQL_SLOW, Long.class, thresholdSec);
            Long total = jdbcTemplate.queryForObject(SQL_CONN, Long.class);
            int slowCount = slow == null ? 0 : slow.intValue();
            int connCount = total == null ? 0 : total.intValue();

            if (slowCount >= minCount) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("slowCount", slowCount);
                detail.put("thresholdSeconds", thresholdSec);
                detail.put("totalConnections", connCount);
                ExceptionSeverity sev = ruleService == null
                        ? ExceptionSeverity.WARNING
                        : ruleService.severityOf(RULE_KEY, ExceptionSeverity.WARNING);
                exceptionEventPort.report(
                        ExceptionCategory.SERVER,
                        EVENT_TYPE,
                        sev,
                        SOURCE_KEY,
                        "数据库慢查询（" + slowCount + " 条）",
                        "当前有 " + slowCount + " 条执行超过 " + thresholdSec
                                + " 秒的非空闲会话（总连接 " + connCount
                                + "）。可能拖慢接口响应。用 SHOW PROCESSLIST 定位具体 SQL，"
                                + "检查索引与执行计划；必要时开启 slow_query_log 做历史分析。",
                        detail,
                        "SHOW FULL PROCESSLIST 定位慢 SQL；EXPLAIN 检查索引；按需开启慢查询日志。",
                        null,
                        null);
                log.warn("[慢查询巡检] {} 条会话超过 {} 秒", slowCount, thresholdSec);
            } else {
                int n = exceptionEventPort.markRecovered(SOURCE_KEY, EVENT_TYPE);
                if (n > 0) {
                    log.info("[慢查询巡检] 慢查询已回落，自动解除告警");
                }
            }
        } catch (Exception e) {
            log.warn("[慢查询巡检] 执行出错（信息库不可访问时静默跳过）: {}", e.getMessage());
        }
    }
}
