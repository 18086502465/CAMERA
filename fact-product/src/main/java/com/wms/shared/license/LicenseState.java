package com.wms.shared.license;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 授权运行时状态（对外的唯一视图）。
 *
 * <p>{@link #status} 是**判定结果**，{@link #writeBlocked} 是**实际动作** ——
 * 两者分开的原因：{@code expired-mode=warn} 时已过期（status=EXPIRED）但
 * 不拦写入（writeBlocked=false），现场产线不能因为授权到期直接停摆。
 */
@Data
public class LicenseState implements Serializable {
    private static final long serialVersionUID = 1L;

    /** 判定结果。 */
    private LicenseStatus status = LicenseStatus.MISSING;

    /** 状态说明，可直接展示给客户（含失败原因，如签名不符/机器码不匹配）。 */
    private String message;

    /** 是否可用（正常提供业务）。 */
    private boolean usable;

    /** 当前配置下是否拒绝设备写入。 */
    private boolean writeBlocked;

    private String licenseId;
    private String customer;
    private String issuedAt;
    private String expireAt;

    /** -1 = 不限。 */
    private Integer maxCameras;

    private List<String> features = new ArrayList<>();

    /** 本机机器码（授权页展示给客户复制回传）。 */
    private String machineCode;

    /** 指纹来源，如 machine-id；读不到时为 null。 */
    private String fingerprintSource;

    /** 剩余天数；未安装/无效时为 null。 */
    private Long daysLeft;

    /** 生效中的过期策略：warn / readonly / block。 */
    private String expiredMode;

    /**
     * 生效策略的来源：{@code license}（授权载荷 v2 内带，客户改不掉）或
     * {@code config}（服务器配置 {@code license.expired-mode}）。
     */
    private String expiredModeSource;

    /**
     * 当前生效的宽限天数（服务器配置 {@code license.grace-days}，默认 7）。
     * 只读展示用：前端据此说明「宽限期内即使 readonly/block 也不停设备上报」，
     * 不再把数字写死在页面文案里。
     */
    private Integer graceDays;

    /** 是否处于试用期（未安装授权且试用窗口未过）。 */
    private boolean trial;

    /** 试用剩余天数；非试用态为 null。 */
    private Long trialDaysLeft;

    /** 授权文件路径（排障用）。 */
    private String licenseFile;

    /** 服务端当前时间，避免客户机时钟漂移造成误解。 */
    private String serverTime;
}
