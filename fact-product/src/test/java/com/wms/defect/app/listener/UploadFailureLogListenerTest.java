package com.wms.defect.app.listener;

import com.wms.defect.infra.repository.UploadLogRepository;
import com.wms.shared.common.event.UploadFailedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * multipart 解析失败补记上传流水（2026-12-09）。
 *
 * <p>冻结三件事：
 * <ol>
 *   <li><b>解析失败必须进流水</b> —— 否则失败率分母少了这一整类，
 *       现场 DA9299030 两天 889 次失败看板完全看不见；</li>
 *   <li><b>客户端断连不得补记</b> —— 断连多在写响应阶段，图可能已成功入库，
 *       补一条 FAILED 会把成功算成失败；</li>
 *   <li><b>设备号缺失时用占位</b> —— 表字段 NOT NULL，null 会直接抛 SQL 异常。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class UploadFailureLogListenerTest {

    @Mock
    private UploadLogRepository uploadLogRepository;

    @InjectMocks
    private UploadFailureLogListener listener;

    @Test
    @DisplayName("multipart 解析失败 → 记一条 FAILED 流水（含相机号与错误码）")
    void multipartFailureIsLogged() {
        listener.onUploadFailed(new UploadFailedEvent("DA9299030",
                "Processing of multipart/form-data request failed; nested exception is java.net.SocketTimeoutException",
                "MultipartException"));

        ArgumentCaptor<String> camera = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> fileName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<LocalDateTime> time = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<String> errorCode = ArgumentCaptor.forClass(String.class);
        verify(uploadLogRepository).log(camera.capture(), fileName.capture(), time.capture(),
                eq(false), errorCode.capture(), isNull(), isNull(), isNull());

        assertEquals("DA9299030", camera.getValue());
        assertEquals(UploadFailureLogListener.UNPARSED_FILE_NAME, fileName.getValue());
        assertEquals(UploadFailureLogListener.ERROR_CODE, errorCode.getValue());
    }

    @Test
    @DisplayName("客户端断连（写响应阶段）不得补记 —— 图可能已入库，补记会把成功算成失败")
    void clientAbortIsNotLogged() {
        listener.onUploadFailed(new UploadFailedEvent("DA8119489",
                "Broken pipe", "ClientAbortException"));

        verify(uploadLogRepository, never()).log(anyString(), anyString(), any(LocalDateTime.class),
                anyBoolean(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("解析失败且拿不到设备号 → 用 UNKNOWN 占位，不写 null（表字段 NOT NULL）")
    void unknownDeviceUsesPlaceholder() {
        listener.onUploadFailed(new UploadFailedEvent(null, "Failed to parse multipart", "MultipartException"));

        verify(uploadLogRepository).log(eq(UploadFailureLogListener.UNKNOWN_CAMERA),
                eq(UploadFailureLogListener.UNPARSED_FILE_NAME), any(LocalDateTime.class),
                eq(false), eq(UploadFailureLogListener.ERROR_CODE), isNull(), isNull(), isNull());
    }

    @Test
    @DisplayName("落库异常不影响主流程（旁路记账必须吞异常）")
    void repositoryFailureIsSwallowed() {
        org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
                .when(uploadLogRepository).log(anyString(), anyString(), any(LocalDateTime.class),
                        anyBoolean(), anyString(), any(), any(), any());

        // 不抛异常即通过
        listener.onUploadFailed(new UploadFailedEvent("DA9299030", "parse failed", "MultipartException"));
    }
}
