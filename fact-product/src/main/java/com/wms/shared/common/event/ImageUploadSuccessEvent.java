package com.wms.shared.common.event;

import java.io.Serializable;

/**
 * 图片上传成功事件（defect 域 → analytics 域，2026-12-15）。
 *
 * <p>用途只有一个：某台相机恢复正常上传后，把它的「图片打不开」告警自动关掉。
 * 监听器只做一次常数级的内存查找（没告警过的相机直接忽略），不写库。
 *
 * <p>与 {@link ImageContentInvalidEvent} 成对，遵循「有告警就要有恢复」的既有约定。
 */
public class ImageUploadSuccessEvent implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 相机编码 */
    private final String cameraId;

    public ImageUploadSuccessEvent(String cameraId) {
        this.cameraId = cameraId;
    }

    public String getCameraId() {
        return cameraId;
    }
}
