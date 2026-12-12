package com.wms.device.app;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wms.device.api.dto.CameraHeartbeatResponseDTO;
import com.wms.device.api.dto.CameraStatusHeartbeatDTO;
import com.wms.device.domain.CameraNotConfiguredException;
import com.wms.device.domain.model.CameraStatus;
import com.wms.device.infra.mapper.CameraStatusMapper;
import com.wms.device.infra.repository.CameraDirectoryRepository;
import com.wms.device.app.ICameraStatusService;
import com.wms.device.app.event.CameraAlertEvent;
import com.wms.shared.common.TtlCache;
import com.wms.shared.exception.AlertRuleService;
import com.wms.shared.util.LogThrottle;
import org.springframework.context.ApplicationEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.annotation.PostConstruct;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 相机状态服务实现。
 */
@Service
@Slf4j
public class CameraStatusServiceImpl implements ICameraStatusService {

    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter MILLIS_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final String CONFIG_VERSION = "v1.0.0";

    /**
     * 心跳校验失败日志的节流间隔（毫秒）。
     *
     * <p>★ 2026-11-19 评审 P0-2：未登记设备的心跳每 5 秒一次，
     * 不节流会占业务日志 80.5%、把真实告警淹没。10 分钟一条足够定位问题。
     */
    private static final long HEARTBEAT_LOG_THROTTLE_MS = 10 * 60 * 1000L;

    /** 规则缺失/读取失败时的默认心跳超时（分钟），与现场 sys_alert_rule 配置一致 */
    private static final int DEFAULT_HEARTBEAT_TIMEOUT_MINUTES = 5;

    /** 在线状态取值（不落库，仅随接口返回） */
    private static final String STATE_ONLINE = "ONLINE";
    private static final String STATE_OFFLINE = "OFFLINE";

    @Autowired
    private CameraStatusMapper cameraStatusMapper;

    /**
     * ★ 2026-12-12：在线口径与离线告警共用同一个规则源。
     * 旁路注入（required=false）：规则表缺失时退回默认 5 分钟，不影响主流程。
     */
    @Autowired(required = false)
    private AlertRuleService alertRuleService;

    /** DDD P3 批次③：SQL 已下沉到各域 Repository，本类只保留业务编排 */
    @Autowired
    private CameraDirectoryRepository cameraDirectoryRepository;
    @Autowired
    private SystemSettingReader systemSettingReader;
    /** DDD P4：告警经事件发布，analytics 域监听落库（解耦跨域依赖） */
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    /** v3 H-4：告警去重节流（同相机同类型 30 分钟内只落 1 条） */
    @Autowired
    private CameraAlertThrottle alertThrottle;
    /** 2026-12-08：未建档设备持续上报告警（被拒 1 小时 3 次以上）。旁路能力，缺失不得阻断心跳 */
    @Autowired(required = false)
    private UnconfiguredDeviceTracker unconfiguredDeviceTracker;

    private final Map<String, CameraStatusCache> statusCache = new ConcurrentHashMap<>();

    /**
     * 系统设置数值缓存（60s TTL）——<b>2026-12-12 性能评审 P1-1</b>。
     *
     * <p>现场实测：{@code SELECT setting_value FROM sys_system_setting WHERE setting_key=?}
     * 在 60.1 小时内执行 <b>2,216,952 次（10.24 次/秒）</b>，全部来自每次心跳读 3 个告警阈值
     * （CPU / 内存 / 温度）。这三个数字是运维偶尔才改的配置，却按心跳频率（3.08 次/秒）回库读。
     *
     * <p>阈值改动的最长生效延迟 = 60s，与「告警规则按分钟级判定」的既有节奏一致。
     */
    private final TtlCache<String, Double> decimalSettingCache = new TtlCache<>(60_000L, 64);

    /**
     * 心跳超时阈值缓存（60s TTL）：{@code heartbeatTimeoutMinutes()} 在分页查询、统计、
     * 在线状态填充三处都会被调用，原先每次都去读 {@code sys_alert_rule}。
     * 与 {@link #decimalSettingCache} 同一取舍：改动 60s 内生效。
     */
    private final TtlCache<String, Integer> heartbeatTimeoutCache = new TtlCache<>(60_000L, 4);
    private static final String HEARTBEAT_TIMEOUT_CACHE_KEY = "heartbeat-timeout-minutes";

    /**
     * 心跳历史写入节流（评审 P1-1）：心跳 5 秒/台，36 台一天 62 万行会撑爆历史表。
     * 按 camera_code 记录上次写历史的时间戳，每分钟最多写 1 条 —— 温度/状态趋势看分钟级足够。
     * 进程内状态、重启清零可接受（重启后首条补写，不影响趋势连续性）。
     */
    private final Map<String, Long> historyWriteAt = new ConcurrentHashMap<>();
    private static final long HISTORY_WRITE_INTERVAL_MS = 60 * 1000L;

    private static class CameraStatusCache {
        Integer recognizeCount;
        Integer correctCount;
        Integer abnormalCount;

        CameraStatusCache(Integer recognizeCount, Integer correctCount, Integer abnormalCount) {
            this.recognizeCount = recognizeCount;
            this.correctCount = correctCount;
            this.abnormalCount = abnormalCount;
        }
    }

    /**
     * 启动期一次性补列自检（★ 2026-11-21 起不再在心跳热路径重复调用）。
     * 失败仍按 Repository 既有语义只记 WARN、不阻断启动。
     */
    @PostConstruct
    public void initSchema() {
        ensureCameraStatusColumns();
    }

    @Override
    public CameraHeartbeatResponseDTO processHeartbeat(CameraStatusHeartbeatDTO dto, String deviceId) {
        try {
            if (dto.getCameraStatus() != null && (dto.getCameraStatus() < 0 || dto.getCameraStatus() > 3)) {
                throw new IllegalArgumentException("无效的相机状态: " + dto.getCameraStatus());
            }

            // ★ 2026-11-06 修正：计数缓存的键改用 **camera_code**（deviceId），不用 camera_name。
            //   本方法里的 saveCameraStatus 早在 2026-11-04 就改成 code-first 了（防心跳串号），
            //   但**这处 statusCache 漏改**，仍以 camera_name 为键 —— 现场 camera_name
            //   跨产线重名（ZK54 的 CV1_Cam1/DA8119487 ↔ ZK23 的 CV1_Cam1/DA8119489，
            //   CV2_Cam1 同理），于是两台相机**共用同一个缓存槽位**：
            //     ① 计数互相覆盖 → 两台相机的累计检测数几乎相同（实测 348952 / 348953）；
            //     ② 互相"变小"→ 误报「检测到 XX 计数器重置」（11-05 07:52 一次冒出 7 条）；
            //     ③ 一台设备的 resetFlag 会把**另一台**的缓存一起清掉。
            String cacheKey = countCacheKey(deviceId, dto.getCameraName());
            if (Boolean.TRUE.equals(dto.getResetFlag())) {
                clearCameraCountCache(cacheKey, dto.getCameraName());
            }

            String cameraName = dto.getCameraName();
            CameraStatusCache cache = statusCache.get(cacheKey);
            if (cache != null && dto.getRecognizeCount() != null && dto.getRecognizeCount() < cache.recognizeCount) {
                log.info("检测到 {} 计数器重置，old={}, new={}", cameraName, cache.recognizeCount, dto.getRecognizeCount());
            }
            if (dto.getRecognizeCount() != null) {
                statusCache.put(cacheKey, new CameraStatusCache(
                        dto.getRecognizeCount(),
                        dto.getCorrectCount() != null ? dto.getCorrectCount() : 0,
                        dto.getAbnormalCount() != null ? dto.getAbnormalCount() : 0
                ));
            }

            saveCameraStatus(dto, deviceId);
            // 心跳成功说明设备已建档：若之前报过 DEVICE_NOT_CONFIGURED，在此自动解除
            if (unconfiguredDeviceTracker != null) {
                unconfiguredDeviceTracker.onAccepted(deviceId);
            }
            checkAndAlert(dto, deviceId);
            recordHeartbeatHistory(dto, deviceId);
            return buildResponse();
        } catch (IllegalArgumentException e) {
            // ★ 2026-11-19 评审 P0-2：心跳是 5 秒/台的高频链路，这条日志**必须节流**。
            //   现场实测：5 台未登记设备每 5 秒打一次心跳（被拒后继续），
            //   日志量占业务日志 80.5%、WARN 7 天 26 万条（ERROR 才 1560 条），
            //   **真正的告警被彻底淹没**。
            //   同时这里是**唯一的记录点** —— Controller 层原来会 catch 同一个异常
            //   再记一条内容完全相同的 WARN（同一件事记两遍，实测成对出现）。
            //   Controller 层已改为不再重复记录（见 CameraStatusHeartbeatController）。
            //
            //   节流按 deviceId 分键：某台设备首次（或超 10 分钟）才记一条，
            //   其它设备各自独立 —— 不会出现"一台设备的噪音压制其它设备"的情况。
            //   key 前缀带场景名，避免与其它 LogThrottle 用途互相压制。
            if (LogThrottle.allow("heartbeat-invalid:" + deviceId, HEARTBEAT_LOG_THROTTLE_MS)) {
                log.warn("参数校验失败: {}", e.getMessage());
            }
            // 未建档是持续性问题，不能只留一条节流的 WARN 日志（现场 2 台设备状态全丢无人知）。
            // 计数与去重在 Tracker 内部完成，不会把心跳热路径压垮。
            if (e instanceof CameraNotConfiguredException && unconfiguredDeviceTracker != null) {
                unconfiguredDeviceTracker.onRejected(deviceId);
            }
            throw e;
        } catch (Exception e) {
            log.error("处理心跳异常", e);
            throw new RuntimeException("处理心跳失败: " + e.getMessage(), e);
        }
    }

    private void saveCameraStatus(CameraStatusHeartbeatDTO dto, String deviceId) {
        // ★ 2026-11-21 性能 P1-1：移除热路径的 ensureCameraStatusColumns()。
        //   原实现每次心跳都跑 9 次 INFORMATION_SCHEMA.COLUMNS 检查（8 列 + 1 列 dim_camera），
        //   现场 ~7 次/秒心跳 → 12.7 小时累计 298 万次元数据查询，与报表争抢 DB 资源。
        //   DDL 自愈仍由 @PostConstruct initSchema() 在启动时完成（语义不变）；
        //   Repository 层 ensure* 的幂等判断与「失败只 WARN」契约均保留，未删除。
        LocalDateTime reportTime = parseReportTime(dto.getTimestamp());

        CameraStatus status = new CameraStatus();
        status.setCameraName(dto.getCameraName());
        status.setCameraCode(deviceId);
        status.setStatus(mapStatusInt(dto.getCameraStatus()));
        status.setProductName(dto.getProductName());
        status.setReportTime(reportTime);
        status.setLastHeartbeatAt(reportTime);
        status.setCpuUsage(dto.getCpuUsage() != null ? BigDecimal.valueOf(dto.getCpuUsage()) : null);
        status.setMemoryUsage(dto.getMemoryUsage() != null ? BigDecimal.valueOf(dto.getMemoryUsage()) : null);
        status.setTemperature(dto.getTemperature() != null ? BigDecimal.valueOf(dto.getTemperature()) : null);
        status.setTotalCount(dto.getRecognizeCount());
        status.setOkCount(dto.getCorrectCount());
        status.setNgCount(dto.getAbnormalCount());
        status.setRecognizeCount(dto.getRecognizeCount());
        status.setCorrectCount(dto.getCorrectCount());
        status.setAbnormalCount(dto.getAbnormalCount());
        status.setErrorMessage(dto.getErrorMessage());
        status.setIsActive(1);
        status.setCreateTime(LocalDateTime.now());
        status.setUpdateTime(LocalDateTime.now());
        if (dto.getRecognizeCount() != null && dto.getRecognizeCount() > 0 && dto.getCorrectCount() != null) {
            status.setYieldRate(BigDecimal.valueOf(dto.getCorrectCount() * 100.0 / dto.getRecognizeCount()).setScale(2, RoundingMode.HALF_UP));
        }

        // ★ 2026-11-04 修正（数据串号隐患）：
        //   原实现**先按 camera_name 匹配、编号兜底**，而 camera_name 在现场并不唯一
        //   （实测 camera_status 里 CV1_Cam1 / CV2_Cam1 各有 2 行，分别属于
        //   杭州临平一期 ZK54 与二期 ZK23 两套工位）。
        //   只要设备上报的名称与配置名一致，LIMIT 1 就会把心跳写进**另一台相机**的行 ——
        //   表现为该相机的心跳时间/计数被另一台设备覆盖，现场极难察觉。
        //
        //   camera_code 上有唯一索引 uk_camera_code，是设备的天然身份标识，
        //   因此改为：**编号优先，名称仅在无编号时兜底**。
        //   这与同文件的 findCameraForAlert（已是 code-first）口径一致。
        CameraStatus existing = null;

        if (StringUtils.hasText(deviceId)) {
            existing = cameraStatusMapper.selectOne(
                    new LambdaQueryWrapper<CameraStatus>()
                            .eq(CameraStatus::getCameraCode, deviceId)
                            .last("LIMIT 1")
            );
        }

        if (existing == null && StringUtils.hasText(dto.getCameraName())) {
            // 名称兜底：仅当名称唯一时才敢用。命中多行说明配置有重名，
            // 此时无法判断该写哪一台 —— 宁可拒绝也不静默写错行。
            List<CameraStatus> byName = cameraStatusMapper.selectList(
                    new LambdaQueryWrapper<CameraStatus>()
                            .eq(CameraStatus::getCameraName, dto.getCameraName())
            );
            if (byName.size() > 1) {
                log.warn("相机名称 {} 在系统中存在 {} 条配置，无法唯一定位，拒绝写入以避免串号。请补齐设备编号或修正重名。",
                        dto.getCameraName(), byName.size());
                throw new IllegalArgumentException(
                        "相机名称重复，无法确定目标设备: " + dto.getCameraName()
                                + "（请改用设备编号上报，或在配置中修正重名）");
            }
            if (byName.size() == 1) {
                existing = byName.get(0);
            }
        }

        if (existing != null) {
            // ★ 2026-12-12 性能评审 P1-1：由「整行 updateById」改为「补丁实体 updateById」。
            //
            //   原写法把完整 status 交给 updateById，生成的语句是
            //   SET camera_name=?, camera_code=?, line_id=?, workstation_id=?, status=?, ...
            //   —— 前四列每次心跳都在重写**永远不变的值**，而 camera_code 上有唯一索引
            //   uk_camera_code、camera_name 上有普通索引：等于每条心跳都去动两个索引页。
            //   实测单次 5.32ms（38 行的表，正常应 <1ms），60.1 小时累计 3,543 秒。
            //
            //   现在只把「真正会变的运行时列」放进补丁对象：MyBatis-Plus 默认
            //   FieldStrategy.NOT_NULL 会把未设置的列自动排除在 SET 之外，因此
            //   「null 不覆盖」的语义与改造前完全一致，只是少了 4 个常量列。
            //
            //   另外原写法会把 create_time 覆盖成「本次心跳时刻」（status 在上面对新建行
            //   设了 createTime），使建档时间失去意义 —— 补丁里不再包含该列。
            //
            //   口径不变：层级字段（camera_code/line_id/workstation_id）本来就取自 existing，
            //   写回去是空操作；camera_code 仅在历史行为空时补一次设备号。
            CameraStatus heartbeatPatch = new CameraStatus();
            heartbeatPatch.setId(existing.getId());
            heartbeatPatch.setStatus(status.getStatus());
            heartbeatPatch.setLastHeartbeatAt(status.getLastHeartbeatAt());
            heartbeatPatch.setReportTime(status.getReportTime());
            heartbeatPatch.setUpdateTime(status.getUpdateTime());
            heartbeatPatch.setIsActive(status.getIsActive());
            // 旧行 camera_code 为空（只能靠名称匹配到的历史数据）→ 补上设备号，只发生一次
            if (!StringUtils.hasText(existing.getCameraCode()) && StringUtils.hasText(deviceId)) {
                heartbeatPatch.setCameraCode(deviceId);
            }
            heartbeatPatch.setProductName(status.getProductName());
            heartbeatPatch.setCpuUsage(status.getCpuUsage());
            heartbeatPatch.setMemoryUsage(status.getMemoryUsage());
            heartbeatPatch.setTemperature(status.getTemperature());
            heartbeatPatch.setTotalCount(status.getTotalCount());
            heartbeatPatch.setOkCount(status.getOkCount());
            heartbeatPatch.setNgCount(status.getNgCount());
            heartbeatPatch.setRecognizeCount(status.getRecognizeCount());
            heartbeatPatch.setCorrectCount(status.getCorrectCount());
            heartbeatPatch.setAbnormalCount(status.getAbnormalCount());
            heartbeatPatch.setErrorMessage(status.getErrorMessage());
            heartbeatPatch.setYieldRate(status.getYieldRate());
            cameraStatusMapper.updateById(heartbeatPatch);
        } else {
            // ★ 2026-11-19 评审 P0-2：改用自定义异常，让"未登记设备"成为类型信息，
            //   处理方可以精确分流（Controller 据此不重复记日志）。
            throw new CameraNotConfiguredException(deviceId);
        }
    }

    /**
     * 心跳历史采样写入（评审 P1-1，2026-11-21）。
     *
     * <p>每个相机每分钟最多写 1 条到 {@code fact_camera_heartbeat}，供设备温度/状态趋势回溯。
     * 三条纪律：
     * <ol>
     *   <li><b>只采样成功上报的已配置相机</b>——本方法在 saveCameraStatus 之后调用，
     *       未配置相机会先抛 CameraNotConfiguredException，走不到这里；</li>
     *   <li><b>节流在写库之前</b>——5 秒心跳 36 台若不节流一天 62 万行；每分钟每条足够画趋势；</li>
     *   <li><b>任何失败都不影响心跳主流程</b>——仓储层吞异常，本方法再兜一层 catch。</li>
     * </ol>
     */
    private void recordHeartbeatHistory(CameraStatusHeartbeatDTO dto, String deviceId) {
        try {
            long now = System.currentTimeMillis();
            Long last = historyWriteAt.get(deviceId);
            if (last != null && now - last < HISTORY_WRITE_INTERVAL_MS) return;
            // 先占位再写，避免并发心跳重复写（写失败也占位，下一分钟再试）
            historyWriteAt.put(deviceId, now);
            Long cameraId = cameraDirectoryRepository.findCameraIdByCode(deviceId);
            cameraDirectoryRepository.insertHeartbeatHistory(
                    cameraId, deviceId, null, dto.getProductName(),
                    parseReportTime(dto.getTimestamp()), dto.getCameraStatus(),
                    toLong(dto.getRecognizeCount()), toLong(dto.getCorrectCount()), toLong(dto.getAbnormalCount()),
                    toDecimal(dto.getCpuUsage()), toDecimal(dto.getMemoryUsage()), toDecimal(dto.getTemperature()),
                    dto.getErrorMessage());
        } catch (Exception e) {
            // 绝不冒泡：历史写入是Best-effort，心跳上报/告警才是主流程
            if (LogThrottle.allow("heartbeat-history-hotpath:" + deviceId, 10 * 60 * 1000L)) {
                log.warn("心跳历史采样跳过（不影响上报）: {}", e.getMessage());
            }
        }
    }

    private static Long toLong(Integer v) { return v == null ? null : v.longValue(); }
    private static BigDecimal toDecimal(Double v) { return v == null ? null : BigDecimal.valueOf(v); }

    @Override
    public List<Map<String, Object>> getHeartbeatTrend(String cameraCode, int hours, int limit) {
        int h = Math.max(1, Math.min(24, hours));
        int lim = Math.max(10, Math.min(500, limit));
        return cameraDirectoryRepository.listHeartbeatTrend(cameraCode, LocalDateTime.now().minusHours(h), lim);
    }

    /**
     * 心跳告警判定（v3 H-4 改造，2026-11-06）。
     *
     * <p><b>改造前</b>：4 类条件各自 {@code insertAnomalyAlert}，每条心跳（5s）都判定一次
     * → 一台相机持续故障就是 17,280 条 CRITICAL/天，告警表被同一条信息刷满。
     *
     * <p><b>改造后</b>：所有判定统一走 {@link CameraAlertThrottle#evaluate}，
     * 由它给出 RAISE / SUPPRESS / RECOVER / NONE 四种动作：
     * <ul>
     *   <li>新增故障：插入 1 条；</li>
     *   <li>30 分钟内重复：只累加抑制计数，<b>不写库</b>；</li>
     *   <li>超过 30 分钟仍持续：续报 1 条并把上一条置 SUPERSEDED（同时刻只有 1 条未恢复）；</li>
     *   <li>条件消失并稳定 2 分钟：把未恢复条目标记为已恢复（AUTO_RECOVER）。</li>
     * </ul>
     *
     * <p>键用 {@code camera_code|alert_type}：camera_code 是设备第一身份标识，
     * camera_name 现场跨产线重名（详见 saveCameraStatus 的注释），不能做键。
     */
    private void checkAndAlert(CameraStatusHeartbeatDTO dto, String deviceId) {
        CameraStatus camera = findCameraForAlert(dto, deviceId);
        Integer lineId = camera != null && camera.getLineId() != null ? camera.getLineId() : 0;
        Integer workstationId = camera != null && camera.getWorkstationId() != null ? camera.getWorkstationId() : 0;
        String cameraCode = camera != null && StringUtils.hasText(camera.getCameraCode()) ? camera.getCameraCode() : deviceId;
        String cameraName = camera != null && StringUtils.hasText(camera.getCameraName()) ? camera.getCameraName() : dto.getCameraName();
        String subject = "相机 " + safe(cameraName) + "(" + safe(cameraCode) + ")";
        long now = System.currentTimeMillis();

        // ---- 1) 相机故障 ----
        boolean fault = dto.getCameraStatus() != null && dto.getCameraStatus() == 2;
        evaluateAlert(cameraCode, "CAMERA_FAULT", fault, lineId, workstationId, "CRITICAL", "相机故障",
                subject + " 上报故障状态；故障信息：" + safe(dto.getErrorMessage()), now);

        // ---- 2) 计数逻辑异常 ----
        boolean countMismatch = false;
        int diff = 0;
        if (dto.getRecognizeCount() != null && dto.getCorrectCount() != null && dto.getAbnormalCount() != null) {
            diff = Math.abs(dto.getRecognizeCount() - (dto.getCorrectCount() + dto.getAbnormalCount()));
            countMismatch = diff > 1;
        }
        evaluateAlert(cameraCode, "COUNT_MISMATCH", countMismatch, lineId, workstationId, "WARNING", "相机计数异常",
                subject + " 识别总数与 OK/缺陷数不一致，差值：" + diff, now);

        // ---- 3~5) 资源阈值（CPU / 内存 / 温度）----
        // ★ 2026-12-12：改走 60s 缓存。原先每次心跳 3 条 SQL、实测 221 万次/60 小时，
        //   全是读 3 个不会变的数字（详见 decimalSettingCache 的注释）。
        double cpuWarning = getDecimalSettingCached("alert.cpuWarning", 90D);
        double memoryWarning = getDecimalSettingCached("alert.memoryWarning", 90D);
        double temperatureWarning = getDecimalSettingCached("alert.temperatureWarning", 70D);

        boolean cpuHigh = dto.getCpuUsage() != null && dto.getCpuUsage() > cpuWarning;
        evaluateAlert(cameraCode, "CPU_HIGH", cpuHigh, lineId, workstationId, "WARNING", "相机CPU过高",
                subject + " CPU 使用率 " + dto.getCpuUsage() + "%，超过阈值 " + cpuWarning
                        + "%。建议检查算法进程、设备散热和后台任务。", now);

        boolean memoryHigh = dto.getMemoryUsage() != null && dto.getMemoryUsage() > memoryWarning;
        evaluateAlert(cameraCode, "MEMORY_HIGH", memoryHigh, lineId, workstationId, "WARNING", "相机内存过高",
                subject + " 内存使用率 " + dto.getMemoryUsage() + "%，超过阈值 " + memoryWarning
                        + "%。建议检查内存泄漏、缓存堆积和服务重启策略。", now);

        boolean temperatureHigh = dto.getTemperature() != null && dto.getTemperature() > temperatureWarning;
        evaluateAlert(cameraCode, "TEMPERATURE_HIGH", temperatureHigh, lineId, workstationId, "WARNING", "相机温度过高",
                subject + " 设备温度 " + dto.getTemperature() + "℃，超过阈值 " + temperatureWarning
                        + "℃。建议检查机柜散热、风扇和环境温度。", now);
    }

    /**
     * 单类告警的统一判定 + 动作执行。
     *
     * <p>消息在真正需要落库时才拼装"已持续 X 分钟 / 期间抑制 N 条"，
     * 恢复时也落一条 INFO 日志 —— 现场排障时"什么时候恢复的"和"什么时候坏的"一样重要。
     */
    private void evaluateAlert(String cameraCode, String alertType, boolean active,
                               Integer lineId, Integer workstationId, String level,
                               String title, String message, long now) {
        String key = (StringUtils.hasText(cameraCode) ? cameraCode.trim() : "unknown") + "|" + alertType;
        CameraAlertThrottle.Outcome outcome = alertThrottle.evaluate(key, active, now);

        if (outcome.shouldRaise()) {
            Long supersedeId = outcome.getSupersedeAlertId();
            if (supersedeId != null) {
                // 续报：先关掉上一条，保证同一时刻同一相机同一类型只有 1 条未恢复
                resolveAlertQuietly(lineId, workstationId, alertType, title, supersedeId);
            }
            String text = message;
            if (outcome.getSuppressedCount() > 0) {
                long lastingMinutes = Math.max(1L, (now - outcome.getActiveSinceMillis()) / 60_000L);
                text = message + "（该告警已持续约 " + lastingMinutes + " 分钟，期间抑制重复告警 "
                        + outcome.getSuppressedCount() + " 条）";
            }
            CameraAlertEvent event = new CameraAlertEvent(lineId, workstationId, alertType, level, title, text);
            eventPublisher.publishEvent(event);
            alertThrottle.bindAlertId(key, event.getAlertId());
            log.warn("【告警】{}", text);
        } else if (outcome.shouldRecover()) {
            Long alertId = outcome.getResolvedAlertId();
            if (alertId != null) {
                resolveAlertQuietly(lineId, workstationId, alertType, title, alertId);
            }
            long lastingMinutes = outcome.getActiveSinceMillis() > 0
                    ? Math.max(1L, (now - outcome.getActiveSinceMillis()) / 60_000L) : 0L;
            log.info("【恢复】相机 {} 的告警 {} 已恢复，持续约 {} 分钟，期间抑制 {} 条",
                    cameraCode, alertType, lastingMinutes, outcome.getSuppressedCount());
        }
    }

    /**
     * 关闭一条未恢复告警（续报接续 / 条件恢复）。
     *
     * <p><b>为什么走事件而不是直接调 Repository</b>：{@code fact_anomaly_alert} 属于
     * analytics 域，device 域直接写它就是 P4 已经消灭掉的跨域违规（ArchUnit 会拦）。
     * 恢复事件由 analytics 监听器执行 UPDATE，失败只记 WARN，绝不阻断心跳。
     */
    private void resolveAlertQuietly(Integer lineId, Integer workstationId, String alertType,
                                     String title, Long alertId) {
        try {
            eventPublisher.publishEvent(CameraAlertEvent.resolved(lineId, workstationId,
                    alertType, title, alertId));
        } catch (Exception e) {
            log.warn("发布告警关闭事件失败: alertId={}, {}", alertId, e.getMessage());
        }
    }

    private CameraStatus findCameraForAlert(CameraStatusHeartbeatDTO dto, String deviceId) {
        try {
            if (StringUtils.hasText(deviceId)) {
                CameraStatus camera = cameraStatusMapper.selectOne(new LambdaQueryWrapper<CameraStatus>()
                        .eq(CameraStatus::getCameraCode, deviceId)
                        .last("LIMIT 1"));
                if (camera != null) return camera;
            }
            if (dto != null && StringUtils.hasText(dto.getCameraName())) {
                return cameraStatusMapper.selectOne(new LambdaQueryWrapper<CameraStatus>()
                        .eq(CameraStatus::getCameraName, dto.getCameraName())
                        .last("LIMIT 1"));
            }
        } catch (Exception e) {
            log.warn("查询相机告警上下文失败: {}", e.getMessage());
        }
        return null;
    }

    private double getDecimalSetting(String key, double defaultValue) {
        try {
            String value = systemSettingReader.findSettingValue(key);
            if (StringUtils.hasText(value)) {
                return Double.parseDouble(value.trim());
            }
        } catch (Exception e) {
            log.debug("读取系统设置 {} 失败，使用默认值 {}", key, defaultValue);
        }
        return defaultValue;
    }

    /** 带 60s 缓存的阈值读取（心跳热路径专用，见 {@link #decimalSettingCache}）。 */
    private double getDecimalSettingCached(String key, double defaultValue) {
        Double cached = decimalSettingCache.get(key);
        if (cached != null) {
            return cached;
        }
        double value = getDecimalSetting(key, defaultValue);
        decimalSettingCache.put(key, value);
        return value;
    }

    private String safe(String value) {
        return StringUtils.hasText(value) ? value : "-";
    }

    private CameraHeartbeatResponseDTO buildResponse() {
        CameraHeartbeatResponseDTO response = new CameraHeartbeatResponseDTO();
        response.setServerTime(LocalDateTime.now().format(DATE_TIME_FORMATTER));
        response.setNextInterval(5000);
        response.setConfigVersion(CONFIG_VERSION);
        return response;
    }

    /**
     * 计数缓存的键 —— **camera_code 优先**（camera_name 仅在无编号时兜底）。
     *
     * <p>加前缀区分，避免 deviceId 与 cameraName 恰好同值时互相覆盖。
     */
    private String countCacheKey(String deviceId, String cameraName) {
        if (StringUtils.hasText(deviceId)) {
            return "code:" + deviceId.trim();
        }
        return "name:" + (cameraName == null ? "" : cameraName.trim());
    }

    private void clearCameraCountCache(String cacheKey, String cameraName) {
        statusCache.remove(cacheKey);
        log.info("已清除相机 {} 的计数缓存", cameraName);
    }

    private String mapStatusInt(Integer statusCode) {
        if (statusCode == null) return "OFFLINE";
        switch (statusCode) {
            case 0: return "STOPPED";
            case 1: return "RUNNING";
            case 2: return "FAULT";
            case 3: return "STANDBY";
            default: return "OFFLINE";
        }
    }

    private String mapStatusParam(Integer statusCode) {
        if (statusCode == null) return null;
        switch (statusCode) {
            case 0: return "STOPPED";
            case 1: return "RUNNING";
            case 2: return "FAULT";
            case 3: return "STANDBY";
            case 9: return "OFFLINE";
            default: return String.valueOf(statusCode);
        }
    }

    private LocalDateTime parseReportTime(String timestamp) {
        if (!StringUtils.hasText(timestamp)) return LocalDateTime.now();
        try {
            String value = timestamp.trim();
            if (value.contains(".")) return LocalDateTime.parse(value, MILLIS_FORMATTER);
            if (value.contains("T")) return LocalDateTime.parse(value.replace("Z", ""));
            return LocalDateTime.parse(value, DATE_TIME_FORMATTER);
        } catch (Exception e) {
            return LocalDateTime.now();
        }
    }

    @Override
    public IPage<CameraStatus> pageQuery(Integer pageNum, Integer pageSize, String keyword, Integer status, Set<Integer> workstationIds) {
        LambdaQueryWrapper<CameraStatus> wrapper = new LambdaQueryWrapper<>();
        // ★ 2026-11-02 新增：过滤已逻辑删除（is_active=0）的相机。
        //   删除改为逻辑删除后，若不过滤，被删的相机会继续出现在列表里，
        //   但它的映射与令牌已被级联清理 —— 用户会看到一个"半死不活"的条目。
        //   与 dim_camera.is_deleted 保持同一口径。
        wrapper.eq(CameraStatus::getIsActive, 1);
        if (workstationIds != null && !workstationIds.isEmpty()) {
            wrapper.in(CameraStatus::getWorkstationId, workstationIds);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(CameraStatus::getCameraName, keyword).or().like(CameraStatus::getCameraCode, keyword));
        }
        if (status != null) {
            LocalDateTime threshold = LocalDateTime.now().minusMinutes(heartbeatTimeoutMinutes());
            if (status == 9) {
                // ★ 2026-12-12：离线不再查 status 列（该列永远等不到 'OFFLINE' 写入），
                //   改为与 getStats 同一判定：心跳超时，或从未上报过心跳。
                wrapper.and(w -> w.isNull(CameraStatus::getLastHeartbeatAt)
                        .or().lt(CameraStatus::getLastHeartbeatAt, threshold));
            } else {
                // 非离线状态必须同时在线：掉线设备最后一次自报的工况不能当作现状，
                // 否则「筛选 运行」会把 10 天前失联的相机一起选出来。
                wrapper.ge(CameraStatus::getLastHeartbeatAt, threshold)
                        .eq(CameraStatus::getStatus, mapStatusParam(status));
            }
        }
        wrapper.orderByDesc(CameraStatus::getLastHeartbeatAt).orderByDesc(CameraStatus::getUpdateTime);
        return cameraStatusMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    @Override
    public int heartbeatTimeoutMinutes() {
        if (alertRuleService == null) {
            return DEFAULT_HEARTBEAT_TIMEOUT_MINUTES;
        }
        // ★ 2026-12-12 性能评审 P1-1：本方法被分页查询 / 统计 / 在线状态填充反复调用，
        //   原先每次都读一次 sys_alert_rule。改走 60s 缓存（见 heartbeatTimeoutCache）。
        Integer cached = heartbeatTimeoutCache.get(HEARTBEAT_TIMEOUT_CACHE_KEY);
        if (cached != null) {
            return cached;
        }
        try {
            int value = Math.max(1, alertRuleService.intValue(HEARTBEAT_RULE_KEY, "timeoutMinutes",
                    DEFAULT_HEARTBEAT_TIMEOUT_MINUTES));
            heartbeatTimeoutCache.put(HEARTBEAT_TIMEOUT_CACHE_KEY, value);
            return value;
        } catch (Exception e) {
            // 读失败不写缓存：下一轮应尽快重试，而不是把默认值锁 60s
            log.warn("读取心跳超时阈值失败，按默认 {} 分钟处理: {}", DEFAULT_HEARTBEAT_TIMEOUT_MINUTES, e.getMessage());
            return DEFAULT_HEARTBEAT_TIMEOUT_MINUTES;
        }
    }

    @Override
    public void fillOnlineState(List<CameraStatus> cameras) {
        if (cameras == null || cameras.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime threshold = now.minusMinutes(heartbeatTimeoutMinutes());
        for (CameraStatus camera : cameras) {
            if (camera == null) {
                continue;
            }
            LocalDateTime heartbeatAt = camera.getLastHeartbeatAt();
            if (heartbeatAt == null) {
                // 从未上报过心跳：不能算在线（现场 4 台属此类，原口径全部显示"运行中"）
                camera.setOnlineState(STATE_OFFLINE);
                camera.setHeartbeatAgeSeconds(null);
                continue;
            }
            long ageSeconds = Duration.between(heartbeatAt, now).getSeconds();
            if (ageSeconds < 0) {
                // 设备时钟略快于服务器：按"刚刚上报"处理，避免页面上出现负数
                ageSeconds = 0;
            }
            camera.setHeartbeatAgeSeconds((int) Math.min(Integer.MAX_VALUE, ageSeconds));
            camera.setOnlineState(heartbeatAt.isBefore(threshold) ? STATE_OFFLINE : STATE_ONLINE);
        }
    }

    /**
     * 相机状态统计。
     *
     * <p><b>★ 2026-12-12 口径修正</b>——原实现只有一句
     * {@code SELECT status, COUNT(*) FROM camera_status GROUP BY status}，
     * 按设备**最后自报的工况**分组求和。问题是该列只在心跳到达时被覆盖：
     * 设备一掉线，心跳链路就断了，没有任何代码会去改这一列 ——
     * 于是掉线相机的工况永久冻结在最后一次心跳时的值。
     *
     * <p>现场后果（实测）：35 台 status 全为 RUNNING → 接口返回
     * {@code running=35 / offline=0}，而按心跳事实其中 16 台早已离线
     * （12 台心跳超时，其中 DA6560407 失联 10 天、DB0269565 失联 20 天；4 台从未上报过心跳）。
     * 状态页因此长期显示"全部运行中"，把最需要发现的掉线设备掩盖掉了。
     *
     * <p><b>修正后的判定</b>：先判通信（{@code last_heartbeat_at} 是否超过心跳阈值），
     * 离线的一律计入 {@code offline}，不再看它最后自报了什么；
     * 只有在线设备才按其工况细分 run/stop/fault/standby。
     * 五类互斥且 {@code running+stopped+fault+standby+offline == total}。
     *
     * <p>阈值与离线告警同源（{@link #heartbeatTimeoutMinutes()}），
     * 因此"页面显示离线"与"系统产生离线告警"是同一时刻，不再各算一套。
     */
    @Override
    public Map<String, Object> getStats() {
        int timeoutMinutes = heartbeatTimeoutMinutes();
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(timeoutMinutes);
        List<CameraStatus> all = cameraStatusMapper.selectList(
                new LambdaQueryWrapper<CameraStatus>().eq(CameraStatus::getIsActive, 1));

        int running = 0;
        int stopped = 0;
        int fault = 0;
        int standby = 0;
        int offline = 0;
        for (CameraStatus camera : all) {
            String su = camera.getStatus() == null ? "" : camera.getStatus().toUpperCase();
            boolean online = camera.getLastHeartbeatAt() != null
                    && !camera.getLastHeartbeatAt().isBefore(threshold);
            if (!online) {
                // 心跳超时（含从未上报）：无论最后自报什么工况，都只能算离线
                offline++;
            } else if (su.contains("RUN") || su.equals("ONLINE") || su.equals("1")) {
                running++;
            } else if (su.contains("STOP") || su.equals("0")) {
                stopped++;
            } else if (su.contains("FAULT") || su.equals("2")) {
                fault++;
            } else if (su.contains("STANDBY") || su.contains("PAUSED") || su.equals("3")) {
                standby++;
            } else {
                // 仍在线但工况自报 OFFLINE/无法识别：归离线，保证五类互斥、求和等于总数
                offline++;
            }
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", all.size());
        stats.put("running", running);
        stats.put("stopped", stopped);
        stats.put("fault", fault);
        stats.put("standby", standby);
        stats.put("offline", offline);
        // 在线台数 = 总数 - 离线；单独给一个字段，前端不必再做加法
        stats.put("online", running + stopped + fault + standby);
        // 把判定阈值一起返回，前端展示"离线 N 分钟"时用同一个数，不再自定 30s/120s
        stats.put("heartbeatTimeoutMinutes", timeoutMinutes);
        stats.put("accuracyRate", 0);
        return stats;
    }

    @Override
    public List<Map<String, Object>> getRecognizeStats() {
        return cameraStatusMapper.getRecognizeStats();
    }

    @Override
    public List<CameraStatus> listAll() {
        return cameraStatusMapper.selectList(null);
    }

    /**
     * 按主键取单台相机（不存在或已逻辑删除返回 null）。
     *
     * <p>★ 2026-11-18 评审 M-02：与 {@code pageQuery} 保持同一口径 ——
     *   过滤 {@code is_active=0} 的相机（已逻辑删除的不该出现在详情页）。
     */
    @Override
    public CameraStatus getById(Long id) {
        if (id == null) {
            return null;
        }
        return cameraStatusMapper.selectOne(new LambdaQueryWrapper<CameraStatus>()
                .eq(CameraStatus::getId, id)
                .eq(CameraStatus::getIsActive, 1)
                .last("LIMIT 1"));
    }

    private void ensureCameraStatusColumns() {
        ensureColumn("product_name", "ALTER TABLE camera_status ADD COLUMN product_name VARCHAR(100) NULL COMMENT '当前生产产品'");
        ensureColumn("report_time", "ALTER TABLE camera_status ADD COLUMN report_time DATETIME NULL COMMENT '设备上报时间'");
        ensureColumn("recognize_count", "ALTER TABLE camera_status ADD COLUMN recognize_count INT DEFAULT 0 COMMENT '识别总数累计值'");
        ensureColumn("correct_count", "ALTER TABLE camera_status ADD COLUMN correct_count INT DEFAULT 0 COMMENT '识别正确数'");
        ensureColumn("abnormal_count", "ALTER TABLE camera_status ADD COLUMN abnormal_count INT DEFAULT 0 COMMENT '识别异常数'");
        ensureColumn("error_message", "ALTER TABLE camera_status ADD COLUMN error_message VARCHAR(500) NULL COMMENT '故障信息'");
        ensureColumn("last_upload_at", "ALTER TABLE camera_status ADD COLUMN last_upload_at DATETIME NULL COMMENT '最后缺陷图片上传时间'");
        // ★ 2026-12-12 上传时效改为「与该相机自身节奏比」：
        //   现场 P90 间隔从 10 秒到 28 分钟不等，固定 30s/120s 把 19 台正常相机全判成「上传 离线」。
        //   这两列由 CameraUploadCadenceTask 每 30 分钟刷新（近 7 天相邻图片间隔的 P90/P99）。
        ensureColumn("expected_upload_p90_seconds", "ALTER TABLE camera_status ADD COLUMN expected_upload_p90_seconds INT NULL COMMENT '该相机自身上传间隔P90(秒)，近7天学习'");
        ensureColumn("expected_upload_p99_seconds", "ALTER TABLE camera_status ADD COLUMN expected_upload_p99_seconds INT NULL COMMENT '该相机自身上传间隔P99(秒)，近7天学习'");
        // ★ 2026-11-05 相机类型：REAL=真实产线相机（定时清理不碰），TEST=测试相机（参与清理）。
        //   与 dim_camera.camera_type 双表一致，dim_camera 为权威源。
        //   缺列时若不补，MyBatis-Plus 的 insert/update 会抛 Unknown column 'camera_type'。
        ensureColumn("camera_type", "ALTER TABLE camera_status ADD COLUMN camera_type VARCHAR(20) NOT NULL DEFAULT 'TEST' COMMENT '相机类型：REAL=真实产线相机（不参与清理），TEST=测试相机（参与清理）'");
        // 档案表同步补列（dim_camera 是清理任务判定的权威源，缺列会导致查询失败）
        ensureDimCameraColumn("camera_type", "ALTER TABLE dim_camera ADD COLUMN camera_type VARCHAR(20) NOT NULL DEFAULT 'TEST' COMMENT '相机类型：REAL=真实产线相机（不参与清理），TEST=测试相机（参与清理）'");
    }

    private void ensureColumn(String columnName, String alterSql) {
        // DDD P3 批次③：SQL 下沉到 CameraDirectoryRepository
        // （INFORMATION_SCHEMA 判断 + 失败记 WARN 继续的语义在 Repository 内保留）
        cameraDirectoryRepository.ensureCameraStatusColumn(columnName, alterSql);
    }

    /** dim_camera 的补列（与 camera_status 同机制，异常语义一致：失败只记 WARN 后继续） */
    private void ensureDimCameraColumn(String columnName, String alterSql) {
        cameraDirectoryRepository.ensureDimCameraColumn(columnName, alterSql);
    }
}
