package com.wms.system.infra.task;

import com.wms.shared.common.event.LicenseAlertEvent;
import com.wms.shared.license.LicenseState;
import com.wms.shared.license.LicenseStatus;
import com.wms.system.app.LicenseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 授权巡检任务测试（2026-12-15 新增：EXPIRING 进告警）。
 *
 * <p>冻结：①VALID → EXPIRING 时发布非恢复的提醒事件（监听器落 WARNING 告警）；
 * ②同一状态再次巡检不重复发（避免每小时刷一条）；③EXPIRING → VALID（续期）时发恢复事件
 * 关闭既有告警。
 */
class LicenseCheckTaskTest {

    private LicenseState state(LicenseStatus status, Long daysLeft) {
        LicenseState s = new LicenseState();
        s.setStatus(status);
        s.setMessage(status.getLabel() + "，剩余 " + daysLeft + " 天");
        s.setDaysLeft(daysLeft);
        s.setExpireAt("2027-12-15");
        return s;
    }

    @Test
    @DisplayName("VALID → EXPIRING 发提醒事件 → 同状态不重复 → 续期回 VALID 发恢复事件")
    void expiringPublishesAlertAndRecovery() {
        LicenseService svc = mock(LicenseService.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);
        LicenseCheckTask task = new LicenseCheckTask();
        ReflectionTestUtils.setField(task, "licenseService", svc);
        ReflectionTestUtils.setField(task, "eventPublisher", pub);

        when(svc.getState()).thenReturn(state(LicenseStatus.VALID, 100L));
        task.check();
        verify(pub, never()).publishEvent(any(Object.class));

        when(svc.getState()).thenReturn(state(LicenseStatus.EXPIRING, 10L));
        task.check();
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(pub, times(1)).publishEvent(captor.capture());
        LicenseAlertEvent first = (LicenseAlertEvent) captor.getValue();
        assertEquals("EXPIRING", first.getStatus());
        assertFalse(first.isRecovered(), "EXPIRING 应发提醒事件，不能当成恢复");
        assertEquals(Long.valueOf(10), first.getDaysLeft());

        // 同一状态再次巡检：不重复发
        task.check();
        verify(pub, times(1)).publishEvent(any(Object.class));

        // 续期回到 VALID：发恢复事件关闭告警
        when(svc.getState()).thenReturn(state(LicenseStatus.VALID, 365L));
        task.check();
        ArgumentCaptor<Object> secondCaptor = ArgumentCaptor.forClass(Object.class);
        verify(pub, times(2)).publishEvent(secondCaptor.capture());
        LicenseAlertEvent second = (LicenseAlertEvent) secondCaptor.getValue();
        assertTrue(second.isRecovered(), "回到 VALID 必须发恢复事件");
    }

    @Test
    @DisplayName("EXPIRING → EXPIRED 刷新告警（状态切换仍发事件，恢复标记 false）")
    void expiringToExpiredRefreshesAlert() {
        LicenseService svc = mock(LicenseService.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);
        LicenseCheckTask task = new LicenseCheckTask();
        ReflectionTestUtils.setField(task, "licenseService", svc);
        ReflectionTestUtils.setField(task, "eventPublisher", pub);

        when(svc.getState()).thenReturn(state(LicenseStatus.EXPIRING, 1L));
        task.check();
        when(svc.getState()).thenReturn(state(LicenseStatus.EXPIRED, -1L));
        task.check();

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(pub, times(2)).publishEvent(captor.capture());
        LicenseAlertEvent last = (LicenseAlertEvent) captor.getAllValues().get(1);
        assertEquals("EXPIRED", last.getStatus());
        assertFalse(last.isRecovered());
    }
}
