package com.wms.shared.common.event;

import java.io.Serializable;

/**
 * 图片内容无效事件（defect 域 → analytics 域，2026-12-15）。
 *
 * <p><b>为什么在 shared 定义</b>：图片校验失败发生在 {@code defect} 域
 * （{@link com.wms.defect.app.DefectImageServiceImpl}），而 {@code fact_anomaly_alert}
 * 的落库在 {@code analytics} 域 —— 按 ArchUnit 铁律①跨域不得直接依赖对方 infra，
 * 所以事件类型定义在 shared，由 analytics 的监听器落告警。
 *
 * <p><b>背景</b>：现场相机 DB0161700 在 2026-12-15 凌晨连续上传 1 字节坏包 2400+ 次，
 * 此前只进了异常事件表（{@code sys_exception_event}）与隔离目录，
 * 现有的告警列表与首页「实时告警」完全看不到 —— 本次接入告警。
 */
public class ImageContentInvalidEvent implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 相机编码（设备上报的 cameraId） */
    private final String cameraId;
    /** 本次失败的文件名（设备端原始名） */
    private final String fileName;
    /** 打不开的简短原因（如 "文件只有 1 字节" / "传输被截断"） */
    private final String reason;
    /** 隔离样本相对路径（未保留样本时为 null） */
    private final String quarantinePath;
    /** 原始文件字节数（未知为 null） */
    private final Long fileSize;

    public ImageContentInvalidEvent(String cameraId, String fileName, String reason,
                                    String quarantinePath, Long fileSize) {
        this.cameraId = cameraId;
        this.fileName = fileName;
        this.reason = reason;
        this.quarantinePath = quarantinePath;
        this.fileSize = fileSize;
    }

    public String getCameraId() {
        return cameraId;
    }

    public String getFileName() {
        return fileName;
    }

    public String getReason() {
        return reason;
    }

    public String getQuarantinePath() {
        return quarantinePath;
    }

    public Long getFileSize() {
        return fileSize;
    }
}
