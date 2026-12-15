package com.wms.controller;

import com.wms.analytics.app.listener.ImageContentInvalidAlertListener;
import com.wms.analytics.infra.repository.AnomalyAlertRepository;
import com.wms.shared.common.event.ImageContentInvalidEvent;
import com.wms.shared.common.event.ImageUploadSuccessEvent;
import com.wms.shared.exception.ExceptionEventPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 坏包接入告警契约测试（2026-12-15）。
 *
 * <p>现场 DB0161700 一夜 2400+ 次 1 字节坏包，此前只写异常事件表，
 * 告警列表和首页「实时告警」看不到。本测试冻结：
 * 坏包 → 落 IMAGE_CONTENT_INVALID 告警（标题带相机号、正文带频次与通俗原因）；
 * 相机恢复上传正常图片 → 告警自动关闭 + 异常事件标记恢复。
 */
@ExtendWith(MockitoExtension.class)
class ImageContentInvalidAlertTest {

    @Mock
    private AnomalyAlertRepository anomalyAlertRepository;

    @Mock
    private ExceptionEventPort exceptionEventPort;

    @InjectMocks
    private ImageContentInvalidAlertListener listener;

    @Test
    @DisplayName("坏包 → 落 IMAGE_CONTENT_INVALID 告警（HIGH，标题带相机号，正文带频次）")
    void invalidImageRaisesAlertWithPlainText() {
        when(anomalyAlertRepository.insertCameraAlert(anyInt(), anyInt(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(101L);

        for (int i = 0; i < 3; i++) {
            listener.onImageContentInvalid(new ImageContentInvalidEvent(
                    "DB0161700", "(500)弹性腰围异常_20261215064949_358.jpg",
                    "图片内容解析失败，请确认文件不是损坏图片", "20261215/DB0161700/x.json", 1L));
        }

        ArgumentCaptor<String> type = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> level = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> msg = ArgumentCaptor.forClass(String.class);
        verify(anomalyAlertRepository, org.mockito.Mockito.times(3)).insertCameraAlert(anyInt(), anyInt(),
                type.capture(), level.capture(), title.capture(), msg.capture());

        assertEquals("IMAGE_CONTENT_INVALID", type.getValue());
        assertEquals("HIGH", level.getValue());
        assertTrue(title.getValue().contains("DB0161700"), "标题应带相机号：" + title.getValue());
        assertTrue(msg.getValue().contains("1 字节"), "正文应把原因翻成人话：" + msg.getValue());
        assertTrue(msg.getValue().contains("最近 1 小时 3 次"), "正文应含最近 1 小时次数：" + msg.getValue());
        assertTrue(msg.getValue().contains("累计 3 次"), "正文应含累计次数：" + msg.getValue());
    }

    @Test
    @DisplayName("相机重新上传成功 → 自动关闭告警并标记异常事件恢复")
    void successAutoResolvesAlert() {
        when(anomalyAlertRepository.insertCameraAlert(anyInt(), anyInt(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(202L);

        listener.onImageContentInvalid(new ImageContentInvalidEvent(
                "DB0161700", "a.jpg", "x", "20261215/DB0161700/x.json", 1L));
        listener.onUploadSuccess(new ImageUploadSuccessEvent("DB0161700"));

        verify(anomalyAlertRepository).resolveCameraAlert(eq(202L), eq("AUTO_RECOVER"));
        verify(exceptionEventPort).markRecovered("camera:DB0161700", "IMAGE_CONTENT_INVALID");
    }

    @Test
    @DisplayName("没有坏包告警的相机上传成功 → 只查一次兜底，不写库；仅补一次异常事件恢复")
    void successWithoutAlertDoesNothing() {
        when(anomalyAlertRepository.findUnresolvedAlertId(anyInt(), anyInt(), eq("IMAGE_CONTENT_INVALID")))
                .thenReturn(null);

        listener.onUploadSuccess(new ImageUploadSuccessEvent("DA0000001"));
        listener.onUploadSuccess(new ImageUploadSuccessEvent("DA0000001"));

        verify(anomalyAlertRepository).findUnresolvedAlertId(anyInt(), anyInt(), eq("IMAGE_CONTENT_INVALID"));
        verify(anomalyAlertRepository, never()).resolveCameraAlert(any(), anyString());
        // 监听器上线前只写了异常事件的情况：恢复也补一次（每台相机重启后只补一次）
        verify(exceptionEventPort, org.mockito.Mockito.times(1))
                .markRecovered("camera:DA0000001", "IMAGE_CONTENT_INVALID");
    }

    @Test
    @DisplayName("重启后首次成功上传：库里有残留未恢复告警 → 补一次关闭")
    void successAfterRestartRecoversResidualAlert() {
        when(anomalyAlertRepository.findUnresolvedAlertId(anyInt(), anyInt(), eq("IMAGE_CONTENT_INVALID")))
                .thenReturn(303L);

        listener.onUploadSuccess(new ImageUploadSuccessEvent("DB0161700"));

        verify(anomalyAlertRepository).resolveCameraAlert(eq(303L), eq("AUTO_RECOVER"));
        verify(exceptionEventPort).markRecovered("camera:DB0161700", "IMAGE_CONTENT_INVALID");
    }
}
