package com.wms.device.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@TableName("camera_status")
public class CameraStatus implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("camera_name")
    private String cameraName;

    @TableField("camera_code")
    private String cameraCode;

    @TableField("line_id")
    private Integer lineId;

    @TableField("workstation_id")
    private Integer workstationId;

    @TableField("status")
    private String status;

    @TableField("cpu_usage")
    private BigDecimal cpuUsage;

    @TableField("memory_usage")
    private BigDecimal memoryUsage;

    @TableField("temperature")
    private BigDecimal temperature;

    @TableField("ok_count")
    private Integer okCount;

    @TableField("ng_count")
    private Integer ngCount;

    @TableField("total_count")
    private Integer totalCount;

    @TableField("yield_rate")
    private BigDecimal yieldRate;

    @TableField("latest_image_path")
    private String latestImagePath;

    @TableField("last_heartbeat_at")
    private LocalDateTime lastHeartbeatAt;

    @TableField("last_upload_at")
    private LocalDateTime lastUploadAt;

    /**
     * 该相机**自身**的典型上传间隔（P90，秒）—— 由近 7 天相邻两张图的时间差学习得到。
     *
     * <p><b>为什么需要它</b>（★ 2026-12-12）：上传时效此前用写死的 30s/120s 判定，
     * 而现场各相机采集节奏差异极大（实测 P90 从 10 秒到 28 分钟，DB1615354 中位 80 秒、
     * P99 达 12 小时）。按固定阈值算，**19 台有图相机会部被判「上传 离线」**——
     * 判据错了，不是相机错了。
     *
     * <p>改为「与自己比」：P90 以内算正常，P99 以内算延迟，超出才算离线。
     * 与断流告警（{@code DataStallWatchTask} 用同相机同时段基线）口径一致：都是相对自身历史。
     *
     * <p>由 {@code CameraUploadCadenceTask} 每 30 分钟刷新，读路径零成本。
     */
    @TableField("expected_upload_p90_seconds")
    private Integer expectedUploadP90Seconds;

    /**
     * 该相机自身上传间隔的 P99（秒），用于「延迟 → 离线」的边界。
     * 与 {@link #expectedUploadP90Seconds} 同源同批刷新。
     */
    @TableField("expected_upload_p99_seconds")
    private Integer expectedUploadP99Seconds;

    @TableField("product_name")
    private String productName;

    @TableField("report_time")
    private LocalDateTime reportTime;

    @TableField("recognize_count")
    private Integer recognizeCount;

    @TableField("correct_count")
    private Integer correctCount;

    @TableField("abnormal_count")
    private Integer abnormalCount;

    @TableField("error_message")
    private String errorMessage;

    @TableField("is_active")
    private Integer isActive;

    /**
     * 相机类型（2026-11-05 新增）。
     *
     * <p>REAL = 真实产线相机 → 数据<b>不参与</b>定时清理；
     * TEST = 测试相机 → 参与清理（无效图片 + 对应库记录）。
     *
     * <p>与 {@code dim_camera.camera_type} 保持一致（双表一致模式），
     * 其中 {@code dim_camera} 为权威源。
     */
    @TableField("camera_type")
    private String cameraType;

    @TableField("create_time")
    private LocalDateTime createTime;

    @TableField("update_time")
    private LocalDateTime updateTime;

    @TableField(exist = false)
    private String stationName;

    @TableField(exist = false)
    private String stationCode;

    @TableField(exist = false)
    private String stationLabel;

    @TableField(exist = false)
    private Integer factoryId;

    @TableField(exist = false)
    private String lineName;

    @TableField(exist = false)
    private String lineCode;

    /**
     * 工厂名称（瞬态，由 dim_factory 关联填充）。
     *
     * <p>★ 2026-11-20：相机卡片要展示「工厂」，而 {@code camera_status} 表只存
     * {@code factory_id}（数字），没有名字 —— 前端只能显示 ID 或留空。
     * 工厂归属的真源是 {@code dim_production_line.factory_id → dim_factory.factory_name}。
     */
    @TableField(exist = false)
    private String factoryName;

    /**
     * 通信在线状态（瞬态，非库列，值：ONLINE / OFFLINE）—— 由最后一次心跳时间推导。
     *
     * <p><b>为什么必须与 {@code status} 分开</b>（★ 2026-12-12）：
     * {@code camera_status.status} 是**设备自报的工况**（RUNNING/STOPPED/FAULT/STANDBY），
     * 只在心跳到达时被覆盖写入。设备一掉线，心跳链路就断了，**没有任何代码再去改这一列** ——
     * 库里的值永久停在最后一次心跳时的工况。现场实测：35 台相机 status 全为 RUNNING，
     * 其中 DA6560407/DA6560418 已失联 10 天、DB0269565 失联 20 天，页面仍显示「运行中」，
     * 统计接口返回 running=35 / offline=0，与心跳事实完全矛盾。
     *
     * <p>「设备在不在线上」属于通信链路事实，只能由心跳时间判定；
     * 「设备在干什么」属于设备自报工况。二者不是一回事，不能共用一个字段。
     * 本字段与心跳超时告警（{@code CameraHeartbeatWatchTask}）**共用同一个阈值配置**
     * （{@code camera.heartbeat-timeout.timeoutMinutes}，现场 5 分钟），
     * 保证「页面显示离线」与「系统产生离线告警」发生在同一时刻，不再各算一套。
     */
    @TableField(exist = false)
    private String onlineState;

    /**
     * 距最后一次心跳的秒数（瞬态，非库列）；从未上报过心跳时为 {@code null}。
     * 供前端区分「延迟」与「离线」并显示离线时长，避免前端再自定一套阈值。
     */
    @TableField(exist = false)
    private Integer heartbeatAgeSeconds;

    // ========== Getter/Setter ==========
    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getCameraName() { return cameraName; }
    public void setCameraName(String cameraName) { this.cameraName = cameraName; }

    public String getCameraCode() { return cameraCode; }
    public void setCameraCode(String cameraCode) { this.cameraCode = cameraCode; }

    public Integer getLineId() { return lineId; }
    public void setLineId(Integer lineId) { this.lineId = lineId; }

    public Integer getWorkstationId() { return workstationId; }
    public void setWorkstationId(Integer workstationId) { this.workstationId = workstationId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public BigDecimal getCpuUsage() { return cpuUsage; }
    public void setCpuUsage(BigDecimal cpuUsage) { this.cpuUsage = cpuUsage; }

    public BigDecimal getMemoryUsage() { return memoryUsage; }
    public void setMemoryUsage(BigDecimal memoryUsage) { this.memoryUsage = memoryUsage; }

    public BigDecimal getTemperature() { return temperature; }
    public void setTemperature(BigDecimal temperature) { this.temperature = temperature; }

    public Integer getOkCount() { return okCount; }
    public void setOkCount(Integer okCount) { this.okCount = okCount; }

    public Integer getNgCount() { return ngCount; }
    public void setNgCount(Integer ngCount) { this.ngCount = ngCount; }

    public Integer getTotalCount() { return totalCount; }
    public void setTotalCount(Integer totalCount) { this.totalCount = totalCount; }

    public BigDecimal getYieldRate() { return yieldRate; }
    public void setYieldRate(BigDecimal yieldRate) { this.yieldRate = yieldRate; }

    public String getLatestImagePath() { return latestImagePath; }
    public void setLatestImagePath(String latestImagePath) { this.latestImagePath = latestImagePath; }

    public LocalDateTime getLastHeartbeatAt() { return lastHeartbeatAt; }
    public void setLastHeartbeatAt(LocalDateTime lastHeartbeatAt) { this.lastHeartbeatAt = lastHeartbeatAt; }

    public LocalDateTime getLastUploadAt() { return lastUploadAt; }
    public void setLastUploadAt(LocalDateTime lastUploadAt) { this.lastUploadAt = lastUploadAt; }

    public String getProductName() { return productName; }
    public void setProductName(String productName) { this.productName = productName; }

    public LocalDateTime getReportTime() { return reportTime; }
    public void setReportTime(LocalDateTime reportTime) { this.reportTime = reportTime; }

    public Integer getRecognizeCount() { return recognizeCount; }
    public void setRecognizeCount(Integer recognizeCount) { this.recognizeCount = recognizeCount; }

    public Integer getCorrectCount() { return correctCount; }
    public void setCorrectCount(Integer correctCount) { this.correctCount = correctCount; }

    public Integer getAbnormalCount() { return abnormalCount; }
    public void setAbnormalCount(Integer abnormalCount) { this.abnormalCount = abnormalCount; }

    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }

    public Integer getIsActive() { return isActive; }
    public void setIsActive(Integer isActive) { this.isActive = isActive; }

    public String getCameraType() { return cameraType; }
    public void setCameraType(String cameraType) { this.cameraType = cameraType; }

    public LocalDateTime getCreateTime() { return createTime; }
    public void setCreateTime(LocalDateTime createTime) { this.createTime = createTime; }

    public LocalDateTime getUpdateTime() { return updateTime; }
    public void setUpdateTime(LocalDateTime updateTime) { this.updateTime = updateTime; }

    public String getStationName() { return stationName; }
    public void setStationName(String stationName) { this.stationName = stationName; }

    public String getStationCode() { return stationCode; }
    public void setStationCode(String stationCode) { this.stationCode = stationCode; }

    public String getStationLabel() { return stationLabel; }
    public void setStationLabel(String stationLabel) { this.stationLabel = stationLabel; }

    public Integer getFactoryId() { return factoryId; }
    public void setFactoryId(Integer factoryId) { this.factoryId = factoryId; }

    public String getLineName() { return lineName; }
    public void setLineName(String lineName) { this.lineName = lineName; }

    public String getLineCode() { return lineCode; }
    public void setLineCode(String lineCode) { this.lineCode = lineCode; }

    public String getFactoryName() { return factoryName; }
    public void setFactoryName(String factoryName) { this.factoryName = factoryName; }

    public String getOnlineState() { return onlineState; }
    public void setOnlineState(String onlineState) { this.onlineState = onlineState; }

    public Integer getHeartbeatAgeSeconds() { return heartbeatAgeSeconds; }
    public void setHeartbeatAgeSeconds(Integer heartbeatAgeSeconds) { this.heartbeatAgeSeconds = heartbeatAgeSeconds; }

    public Integer getExpectedUploadP90Seconds() { return expectedUploadP90Seconds; }
    public void setExpectedUploadP90Seconds(Integer expectedUploadP90Seconds) { this.expectedUploadP90Seconds = expectedUploadP90Seconds; }

    public Integer getExpectedUploadP99Seconds() { return expectedUploadP99Seconds; }
    public void setExpectedUploadP99Seconds(Integer expectedUploadP99Seconds) { this.expectedUploadP99Seconds = expectedUploadP99Seconds; }
}

