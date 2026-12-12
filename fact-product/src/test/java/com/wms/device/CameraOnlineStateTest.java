package com.wms.device;

import com.wms.device.app.CameraStatusServiceImpl;
import com.wms.device.domain.model.CameraStatus;
import com.wms.device.infra.mapper.CameraStatusMapper;
import com.wms.shared.exception.AlertRuleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 相机「在线口径」契约测试（★ 2026-12-12）。
 *
 * <p><b>被修复的缺陷</b>：{@code camera_status.status} 是**设备自报工况**
 * （RUNNING/STOPPED/FAULT/STANDBY），只在心跳到达时被覆盖写入。
 * 设备一旦掉线，心跳链路就断了，没有任何代码再去改这一列 ——
 * 掉线相机的工况永久冻结在最后一次心跳时的值。
 *
 * <p>现场后果（实测）：35 台 status 全为 {@code RUNNING} →
 * 统计接口返回 {@code running=35 / offline=0}，
 * 而按心跳事实其中 16 台早已离线（DA6560407 失联 10 天、DB0269565 失联 20 天，
 * 另有 4 台从未上报过心跳）。状态页因此长期显示"全部运行中"，
 * 把最需要被发现的掉线设备掩盖掉。
 *
 * <p><b>本测试冻结的口径</b>：
 * <ol>
 *   <li>心跳超时（或从未上报）的相机，**无论自报什么工况，都不计入 running**；</li>
 *   <li>{@code running+stopped+fault+standby+offline == total}，五类互斥；</li>
 *   <li>在线判定阈值取自 {@code camera.heartbeat-timeout.timeoutMinutes}，
 *       与心跳离线告警**同源**，不另设一套；</li>
 *   <li>按「离线」筛选时不再查 {@code status='OFFLINE'}（该值永远不会被写入），
 *       而是按心跳时间判定。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CameraOnlineStateTest {

    private static final String RULE_KEY = "camera.heartbeat-timeout";

    /**
     * MyBatis-Plus 的条件构造器要等到生成 SQL 片段时才解析 Lambda 列名，
     * 单测里必须先登记实体元数据，否则 {@code getSqlSegment()} 抛
     * "can not find lambda cache for this entity"。
     */
    @org.junit.jupiter.api.BeforeAll
    static void initTableInfo() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                new com.baomidou.mybatisplus.core.MybatisConfiguration();
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""), CameraStatus.class);
    }

    @Mock
    private CameraStatusMapper cameraStatusMapper;

    @Mock
    private AlertRuleService alertRuleService;

    private CameraStatusServiceImpl service(int timeoutMinutes) throws Exception {
        CameraStatusServiceImpl impl = new CameraStatusServiceImpl();
        inject(impl, "cameraStatusMapper", cameraStatusMapper);
        if (timeoutMinutes > 0) {
            when(alertRuleService.intValue(eq(RULE_KEY), eq("timeoutMinutes"), anyInt()))
                    .thenReturn(timeoutMinutes);
            inject(impl, "alertRuleService", alertRuleService);
        }
        return impl;
    }

    private static CameraStatus camera(String code, String status, LocalDateTime heartbeatAt) {
        CameraStatus c = new CameraStatus();
        c.setCameraCode(code);
        c.setCameraName(code);
        c.setStatus(status);
        c.setLastHeartbeatAt(heartbeatAt);
        c.setIsActive(1);
        return c;
    }

    @Test
    @DisplayName("★ 掉线但自报 RUNNING 的相机不得计入「运行中」（原 bug 的核心）")
    void offlineCameraMustNotCountAsRunning() throws Exception {
        CameraStatusServiceImpl impl = service(5);
        // 三台全部自报 RUNNING —— 这正是修复前库里 35 行的真实状态
        CameraStatus online = camera("ONLINE-1", "RUNNING", LocalDateTime.now().minusSeconds(10));
        CameraStatus stale = camera("STALE-1", "RUNNING", LocalDateTime.now().minusMinutes(10));
        CameraStatus never = camera("NEVER-1", "RUNNING", null);
        when(cameraStatusMapper.selectList(any()))
                .thenReturn(Arrays.asList(online, stale, never));

        Map<String, Object> stats = impl.getStats();

        assertEquals(3, stats.get("total"), "总数");
        // ★ 核心断言：修复前这里是 3（全部 RUNNING），实际只有 1 台在线
        assertEquals(1, stats.get("running"), "只有心跳未超时的那台算运行中");
        assertEquals(2, stats.get("offline"), "心跳超时 + 从未上报 = 2 台离线");
        assertEquals(1, stats.get("online"), "在线台数");
        assertEquals(5, stats.get("heartbeatTimeoutMinutes"), "阈值随统计一起返回，前端不再自定");
    }

    @Test
    @DisplayName("五类互斥且求和等于总数")
    void statusBucketsArePartition() throws Exception {
        CameraStatusServiceImpl impl = service(5);
        when(cameraStatusMapper.selectList(any())).thenReturn(Arrays.asList(
                camera("A", "RUNNING", LocalDateTime.now().minusSeconds(5)),
                camera("B", "STOPPED", LocalDateTime.now().minusSeconds(5)),
                camera("C", "FAULT", LocalDateTime.now().minusSeconds(5)),
                camera("D", "STANDBY", LocalDateTime.now().minusSeconds(5)),
                camera("E", "RUNNING", LocalDateTime.now().minusHours(3)),
                camera("F", "FAULT", null)
        ));

        Map<String, Object> stats = impl.getStats();
        int sum = (Integer) stats.get("running") + (Integer) stats.get("stopped")
                + (Integer) stats.get("fault") + (Integer) stats.get("standby")
                + (Integer) stats.get("offline");
        assertEquals(stats.get("total"), sum, "五类之和必须等于总数，否则页面 KPI 自相矛盾");
        assertEquals(1, stats.get("fault"), "只有在线的那台 FAULT 计入故障；失联的 F 归离线");
        assertEquals(2, stats.get("offline"), "E 超时 + F 从未上报");
    }

    @Test
    @DisplayName("阈值取自告警规则（同源），规则缺失时退回 5 分钟")
    void timeoutComesFromAlertRule() throws Exception {
        assertEquals(2, service(2).heartbeatTimeoutMinutes(), "规则 timeoutMinutes=2");

        CameraStatusServiceImpl noRule = new CameraStatusServiceImpl();
        inject(noRule, "cameraStatusMapper", cameraStatusMapper);
        assertEquals(5, noRule.heartbeatTimeoutMinutes(), "无规则服务时默认 5 分钟");
    }

    @Test
    @DisplayName("fillOnlineState 填充 ONLINE/OFFLINE 与心跳年龄")
    void fillOnlineStateMarksEachCamera() throws Exception {
        CameraStatusServiceImpl impl = service(5);
        CameraStatus fresh = camera("FRESH", "RUNNING", LocalDateTime.now().minusSeconds(10));
        CameraStatus stale = camera("STALE", "RUNNING", LocalDateTime.now().minusMinutes(30));
        CameraStatus never = camera("NEVER", "RUNNING", null);

        impl.fillOnlineState(Arrays.asList(fresh, stale, never));

        assertEquals("ONLINE", fresh.getOnlineState());
        assertNotNull(fresh.getHeartbeatAgeSeconds());
        assertTrue(fresh.getHeartbeatAgeSeconds() >= 9 && fresh.getHeartbeatAgeSeconds() <= 15,
                "心跳年龄应约 10 秒，实际 " + fresh.getHeartbeatAgeSeconds());

        assertEquals("OFFLINE", stale.getOnlineState());
        assertTrue(stale.getHeartbeatAgeSeconds() >= 1800, "离线年龄应约 1800 秒");

        assertEquals("OFFLINE", never.getOnlineState(), "从未上报心跳不能算在线");
        assertNull(never.getHeartbeatAgeSeconds(), "从未上报时年龄为 null（不伪造 0）");
    }

    @Test
    @DisplayName("设备时钟快于服务器时年龄不为负")
    void futureHeartbeatIsClampedToZero() throws Exception {
        CameraStatusServiceImpl impl = service(5);
        CameraStatus future = camera("FAST", "RUNNING", LocalDateTime.now().plusMinutes(3));
        impl.fillOnlineState(java.util.Collections.singletonList(future));
        assertEquals(0, future.getHeartbeatAgeSeconds(), "时钟偏差不能让页面出现负数");
        assertEquals("ONLINE", future.getOnlineState());
    }

    @Test
    @DisplayName("★ 按「离线」筛选查心跳时间，不再查永远不会写入的 status='OFFLINE'")
    void offlineFilterUsesHeartbeatTime() throws Exception {
        CameraStatusServiceImpl impl = service(5);
        when(cameraStatusMapper.selectPage(any(), any()))
                .thenReturn(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>());

        impl.pageQuery(1, 20, null, 9, null);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CameraStatus>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        org.mockito.Mockito.verify(cameraStatusMapper).selectPage(any(), captor.capture());
        String sql = captor.getValue().getSqlSegment().toLowerCase();

        assertTrue(sql.contains("last_heartbeat_at"), "离线筛选必须基于心跳时间，实际条件：" + sql);
        assertTrue(sql.contains("is null"), "「从未上报心跳」也要算离线，实际条件：" + sql);
        boolean hasOfflineParam = captor.getValue().getParamNameValuePairs().values().stream()
                .anyMatch(v -> "OFFLINE".equals(String.valueOf(v).toUpperCase()));
        assertTrue(!hasOfflineParam, "不应再依赖 status='OFFLINE'（该值永远写不进去），实际参数："
                + captor.getValue().getParamNameValuePairs());
    }

    @Test
    @DisplayName("按「运行」筛选只返回在线相机")
    void runningFilterRequiresOnline() throws Exception {
        CameraStatusServiceImpl impl = service(5);
        when(cameraStatusMapper.selectPage(any(), any()))
                .thenReturn(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>());

        impl.pageQuery(1, 20, null, 1, null);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CameraStatus>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        org.mockito.Mockito.verify(cameraStatusMapper).selectPage(any(), captor.capture());
        String sql = captor.getValue().getSqlSegment().toLowerCase();

        assertTrue(sql.contains("last_heartbeat_at"), "运行筛选必须排除掉线设备，实际条件：" + sql);
        boolean hasRunningParam = captor.getValue().getParamNameValuePairs().values().stream()
                .anyMatch(v -> "RUNNING".equals(String.valueOf(v).toUpperCase()));
        assertTrue(hasRunningParam, "工况条件仍应为 RUNNING，实际参数："
                + captor.getValue().getParamNameValuePairs());
    }

    private static void inject(Object target, String fieldName, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                java.lang.reflect.Field f = type.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }
}
