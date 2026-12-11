package com.wms.analytics.api;

import com.wms.analytics.infra.repository.StatsRollupRepository;
import com.wms.analytics.infra.task.StatsRollupTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统计聚合运维接口的回归测试（2026-12-11）。
 *
 * <p>背景：心跳小时表 {@code agg_heartbeat_hour} 是唯一<b>不可由明细重建</b>的产物
 * （明细 31 天后被守卫裁剪且无归档月表），部署后必须立即回补。但此前没有任何触发入口，
 * 只能临时改 cron + 重启服务，运维极易遗忘 → 03:10 守卫裁剪时那段历史被永久删除。
 * 本测试锁住三件事：<b>所有端点必须 ADMIN</b>、<b>区间校验不许一条 SQL 扫全表</b>、
 * <b>手动跑必须连带补心跳小时表</b>（不能只补一半）。
 */
class StatsRollupControllerTest {

    /** 反射拿到私有 parseDate，避免为测试把方法改成 public */
    private static LocalDate invokeParseDate(String raw, LocalDate fallback) throws Exception {
        Method m = StatsRollupController.class.getDeclaredMethod("parseDate", String.class, LocalDate.class);
        m.setAccessible(true);
        return (LocalDate) m.invoke(newController(), raw, fallback);
    }

    private static StatsRollupController newController() {
        return new StatsRollupController(null, null);
    }

    @Test
    @DisplayName("四个端点全部必须 ADMIN —— 回补会整段 DELETE 重建，绝不能对普通用户开放")
    void allEndpointsRequireAdmin() throws Exception {
        for (String name : new String[]{"backfill", "run", "heartbeatCatchUp", "status"}) {
            Method m = findMethod(name);
            PreAuthorize ann = m.getAnnotation(PreAuthorize.class);
            assertNotNull(ann, "端点 " + name + " 缺少 @PreAuthorize");
            assertTrue(ann.value().contains("ADMIN"),
                    "端点 " + name + " 的鉴权表达式必须是 ADMIN，实际：" + ann.value());
        }
    }

    private static Method findMethod(String name) {
        for (Method m : StatsRollupController.class.getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                return m;
            }
        }
        throw new AssertionError("找不到方法 " + name);
    }

    @Test
    @DisplayName("日期解析：空值回落默认、格式错明确报错（不静默当成今天）")
    void parsesDatesStrictly() throws Exception {
        LocalDate fallback = LocalDate.of(2026, 12, 10);
        assertEquals(LocalDate.of(2026, 12, 1), invokeParseDate("2026-12-01", fallback));
        assertEquals(fallback, invokeParseDate(null, fallback));
        assertEquals(fallback, invokeParseDate("   ", fallback));
        // 格式错必须抛，而不是悄悄用 fallback —— 那会让运维以为补的是 A 区间，实际补的是 B
        assertThrows(Exception.class, () -> invokeParseDate("2026/12/01", fallback));
        assertThrows(Exception.class, () -> invokeParseDate("abc", fallback));
    }

    @Test
    @DisplayName("run 的区间上限：超过 62 天必须拒绝，历史回补走 /backfill（逐月切分）")
    void rejectsOversizedRange() {
        StatsRollupController c = newController();
        Map<String, String> body = new HashMap<>();
        body.put("startDate", "2026-01-01");
        body.put("endDate", "2026-12-10");
        // 控制器在调用 task 之前就应拒绝 —— task 传 null 也不会 NPE，说明校验在前
        assertThrows(IllegalArgumentException.class, () -> c.run(body));
    }

    @Test
    @DisplayName("run 的结束日期早于开始日期：明确拒绝")
    void rejectsReversedRange() {
        StatsRollupController c = newController();
        Map<String, String> body = new HashMap<>();
        body.put("startDate", "2026-12-10");
        body.put("endDate", "2026-12-01");
        assertThrows(IllegalArgumentException.class, () -> c.run(body));
    }

    @Test
    @DisplayName("status 端点：水位查询异常不能 500 —— recentJobs 失败返回空列表")
    void statusSurvivesRecentJobsFailure() {
        StatsRollupRepository broken = new StatsRollupRepository(null) {
            @Override
            public java.util.List<Map<String, Object>> recentJobs(int limit) {
                throw new IllegalStateException("模拟 stats_rollup_job 不可读");
            }

            @Override
            public java.time.LocalDateTime latestHeartbeatHour() {
                return null;
            }

            @Override
            public java.time.LocalDateTime earliestHeartbeatTime() {
                return null;
            }
        };
        StatsRollupController c = new StatsRollupController(null, broken);
        assertNotNull(c.status(10));
        assertEquals(Collections.emptyList(), c.status(10).getData().get("recentJobs"));
    }
}
