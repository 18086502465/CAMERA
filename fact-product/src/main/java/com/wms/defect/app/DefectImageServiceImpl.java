package com.wms.defect.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.defect.api.dto.DefectImageUploadMetadataDTO;
import com.wms.defect.api.dto.DefectImageUploadResultDTO;
import com.wms.device.domain.model.CameraImage;
import com.wms.device.domain.model.CameraStatus;
import com.wms.device.infra.mapper.CameraImageMapper;
import com.wms.device.infra.mapper.CameraStatusMapper;
import com.wms.defect.app.IDefectImageService;
import com.wms.defect.infra.repository.DefectImageRepository;
import com.wms.shared.common.TtlCache;
import com.wms.shared.util.LogThrottle;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.util.UriUtils;

import javax.imageio.ImageIO;
import javax.servlet.http.HttpServletRequest;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@Slf4j
public class DefectImageServiceImpl implements IDefectImageService {

    /**
     * 「图片来自未配置相机」日志的节流间隔（毫秒）。
     *
     * <p>★ 2026-11-19 评审 P0-2：与心跳路径同源 —— 未登记设备每 5 秒一次，
     * 不节流一天就能打出几万条 WARN，把真实告警淹没。
     */
    private static final long UPLOAD_LOG_THROTTLE_MS = 10 * 60 * 1000L;

    private static final DateTimeFormatter SECOND_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter MILLIS_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter DAY_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");
    // SEC-01（2026-11-06）：SVG 可携带 <script>，且不属于 ImageIO 可校验格式，一旦入库即构成存储型 XSS。
    // 白名单移除 svg，禁止其进入图片上传通道；如未来确需支持，必须先做内容消毒 + 附件下载双保险。
    private static final Set<String> IMAGE_EXTENSIONS = new HashSet<>(Arrays.asList("jpg", "jpeg", "png", "bmp", "gif", "webp"));
    private static final Set<String> IMAGEIO_REQUIRED_EXTENSIONS = new HashSet<>(Arrays.asList("jpg", "jpeg", "png", "bmp", "gif"));

    @Value("${defect-image.upload.dir:D:/45344/runtime/uploads/defect-images/}")
    private String defectImageDir;

    @Value("${defect-image.max-batch-images:100}")
    private int maxBatchImages;

    /** 2026-12-08：校验失败样本隔离区（取证用），见 {@link DefectImageQuarantine} */
    @Autowired(required = false)
    private DefectImageQuarantine defectImageQuarantine;

    /**
     * 2026-12-08：异常事件上报端口（异常告警中心）。
     *
     * <p>接口定义在 shared，三类异常（服务器/相机/图片）各域共用，不撞 ArchUnit 铁律①。
     * {@code required = false}：万一 Bean 装配缺失，上传主流程也不能挂 ——
     * 异常上报是旁路，不是上传的前置条件。
     */
    @Autowired(required = false)
    private com.wms.shared.exception.ExceptionEventPort exceptionEventPort;

    /** 2026-12-08：上传尝试流水（失败率监控的数据源） */
    @Autowired(required = false)
    private com.wms.defect.infra.repository.UploadLogRepository uploadLogRepository;

    /**
     * 2026-12-15：事件发布器 —— 坏包时通知 analytics 写告警，成功上传时通知它关告警。
     * required=false：事件是旁路，缺了也不能影响上传。
     */
    @Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    @Autowired
    private ObjectMapper objectMapper;

    /** DDD P3 批次⑤：SQL 已下沉到 DefectImageRepository */
    @Autowired
    private DefectImageRepository defectImageRepository;

    @Autowired
    private CameraImageMapper cameraImageMapper;

    @Autowired
    private CameraStatusMapper cameraStatusMapper;

    /** v3 H-3：单张图片写入的短事务（文件 IO 在事务外） */
    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private volatile org.springframework.transaction.support.TransactionTemplate txTemplate;

    /**
     * 表结构自检的时间戳缓存（避免每次请求都跑 DDL 与元数据查询）。
     *
     * @see #ensureSchema()
     */
    private volatile boolean schemaChecked = false;
    private volatile long lastSchemaCheckAt = 0L;
    /** 运行期表结构自检的最小间隔（毫秒）。 */
    private static final long SCHEMA_CHECK_INTERVAL_MS = 5 * 60 * 1000L;

    /**
     * 2026-11-21 性能第二批 P0-3：图像记录 / 统计页 / 日报页共用的筛选候选缓存。
     *
     * <p>原实现每次请求跑两次全表 JOIN + {@code COUNT(DISTINCT image_id)}，现场实测
     * 0.49 / 0.64 / 0.78s，且三个页面首屏都调。候选只来自实际上报数据，
     * 新图片入库时由 {@link #invalidateFilterOptionsIfNeeded} 判断：只有出现缓存里没有的
     * 缺陷类型/分辨率才失效（现场 1.2 万张/天，每张都失效会让 5min TTL 形同虚设），
     * 未命中失效路径时最多延迟 5 分钟，只影响下拉候选，不影响任何统计口径。
     */
    private final TtlCache<String, Map<String, Object>> filterOptionsCache =
            new TtlCache<>(5 * 60 * 1000L, 4);
    private static final String FILTER_OPTIONS_KEY = "all";

    /**
     * 冷缓存单飞锁（2026-12-08 现场复核）：缓存过期的瞬间若有 N 个并发请求，
     * 原实现会让 N 个请求同时跑两次全表 JOIN + COUNT DISTINCT —— 实测 10 并发全部 2.2–2.6s。
     * 这里只让第一个请求重算，其余等它写完缓存后直接命中。
     */
    private final Object filterOptionsLoadLock = new Object();

    /**
     * ★ 2026-12-10 性能：相机状态页 camera-summaries 短缓存（20 秒）。
     *
     * <p>现场实测（2026-12-10）：该接口全量查询稳定 <b>4.4s</b>——主汇总是对
     * {@code defect_image_file} 34 万行按相机 {@code GROUP BY COALESCE(...)} 建临时表（约 1.3s），
     * 再叠加批量取每相机最近图（窗口函数约 0.9s），加上应用层开销凑到 4s 级。
     * EXPLAIN 证实瓶颈是「全表 GROUP BY 建临时表」，改 SQL 写法收益有限（实测去掉外层
     * 冗余 GROUP BY 反而无改善），而索引对 {@code COALESCE} 表达式无效。
     *
     * <p>但相机状态页前端（CameraStatusView.vue）本就 <b>每 30 秒轮询一次</b>，
     * 对实时性要求很低。故加缓存：首次 4.4s，之后轮询命中（毫秒级）。
     * ★ 2026-12-12 修正 TTL 20s → 60s：原先 TTL 比轮询周期还短（20s &lt; 30s），
     * 加上入库即 clear()，缓存等于没开 —— 现场 digest 里这条聚合跑了 9,693 次、均 1.9s。
     * 现在改为 60s + 页面「刷新」按钮传 refresh=1 强制回源，兼顾实时性与负载。
     * 键包含全部筛选参数，不同筛选组合互不串扰；容量 32 足够（现场筛选组合有限）。
     */
    private final TtlCache<String, List<Map<String, Object>>> cameraSummariesCache =
            new TtlCache<>(60 * 1000L, 32);

    /**
     * 冷缓存单飞锁：过期瞬间**同一筛选组合**的并发请求只让一个回源，
     * 其余在锁内二次查缓存后返回。
     *
     * ★ 2026-12-12 修正：原先是一把**全局**锁（单例 Object）——
     *   不同筛选组合（无筛选 / 按产线 / 带 severity / 图像记录页的 latestLimit=5）
     *   互相排队。现场实测单次最慢 96 秒（digest MAX），一旦有慢查询在跑，
     *   其它页面的汇总请求全部被挂住，「相机在线打开很慢」就是这么来的。
     *   改为按 key 分 64 条带的锁：同 key 仍然单飞，不同 key 互不阻塞。
     */
    private static final int SUMMARY_LOCK_STRIPES = 64;
    private static final Object[] cameraSummariesLoadLocks = createSummaryLocks();

    private static Object[] createSummaryLocks() {
        Object[] locks = new Object[SUMMARY_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private static Object summaryLockFor(String cacheKey) {
        int h = cacheKey == null ? 0 : cacheKey.hashCode();
        return cameraSummariesLoadLocks[(h & 0x7fffffff) % SUMMARY_LOCK_STRIPES];
    }

    /**
     * 2026-11-25 现场诊断 O-1：设备重传幂等跳过的日志降噪计数器（按相机）。
     *
     * <p>现场 DAN 相机实测 1,300+ 次/小时重传，原实现每张一条 INFO（4,336 条/天）
     * 严重污染日志与磁盘 I/O。现在明细降到 DEBUG，每台相机每分钟最多一条 INFO
     * 汇总（带该窗口累计次数），既降噪又保留观测能力。
     */
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> duplicateUploadCounters =
            new ConcurrentHashMap<>();
    private static final long DUPLICATE_LOG_INTERVAL_MS = 60_000L;

    // DDD P5：启动期完整建表已由 com.wms.init.SchemaInitializer 统一调度；
    // 本类的 ensureSchema() 限频自愈守卫保留（表运行期被删时最多 5 分钟自愈）。

    /**
     * 缺陷图片批量上传。
     *
     * <p><b>v3 H-3（PERF-04，2026-11-06）：事务边界收窄 —— 方法级 {@code @Transactional} 已移除。</b>
     *
     * <p>改造前整个请求（最多 100 张图）被一个事务包住，事务内包含：
     * 磁盘写入（{@code Files.copy}）、{@code ImageIO.read} 解码、base64/JSON 解析，
     * 以及后续所有 INSERT。后果：
     * <ul>
     *   <li>一批 100 图会让<b>一条数据库连接被占用数秒</b>；心跳/统计/查询同时在抢连接，
     *       连接池（默认 200）一旦见底，故障会从"上传慢"直接扩散成全站 500；</li>
     *   <li>事务期间持有行锁/间隙锁，上传与归档、清理任务互相等待；</li>
     *   <li>解码慢（大图/网络盘）时事务时间不可控，binlog 里是一条巨大的长事务。</li>
     * </ul>
     *
     * <p>改造后：
     * <ul>
     *   <li>校验、解码、落盘<b>全部在事务外</b>（本来也不需要回滚能力，失败直接删文件）；</li>
     *   <li>每张图的「图片行 + 缺陷框 + 兼容表」收敛为一个<b>独立的短事务</b>
     *       （{@link #persistImageRows}），单张失败只回滚这一张，与原有的
     *       "逐张收集成功/失败"语义一致；</li>
     *   <li>批次行、批次汇总、相机最新图各是单条语句（自动提交），不需要事务。</li>
     * </ul>
     *
     * <p>行为等价性：原实现逐张 {@code try/catch} 并把失败记进 {@code results}，
     * 从不因单张失败回滚整批 —— 所以"整批事务"从来没有提供过真正的整批原子性，
     * 只是白白把文件 IO 关进了事务。
     */
    @Override
    public DefectImageUploadResultDTO upload(MultipartFile[] files, String metadataJson, String authorization, String deviceId) {
        ensureSchema();

        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            throw new IllegalArgumentException("缺少认证令牌，请在 Header 中传 Authorization: Bearer <token>");
        }
        if (!StringUtils.hasText(deviceId)) {
            throw new IllegalArgumentException("缺少设备ID，请在 Header 中传 X-Device-Id");
        }
        if (files == null || files.length == 0 || Arrays.stream(files).allMatch(MultipartFile::isEmpty)) {
            throw new IllegalArgumentException("files 不能为空，请使用 multipart/form-data 上传图片数组字段 files");
        }
        if (files.length > maxBatchImages) {
            throw new IllegalArgumentException("单批次最多支持 " + maxBatchImages + " 张图片，当前上传 " + files.length + " 张；请拆分为多个批次后重试");
        }
        if (!StringUtils.hasText(metadataJson)) {
            throw new IllegalArgumentException("metadata 不能为空，请在 form-data 中传 JSON 字符串字段 metadata");
        }

        metadataJson = normalizeMetadataJson(metadataJson);
        DefectImageUploadMetadataDTO metadata;
        try {
            metadata = objectMapper.readValue(metadataJson, DefectImageUploadMetadataDTO.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("metadata JSON 解析失败: " + e.getMessage(), e);
        }
        validateMetadata(metadata);

        String cameraId = firstNotBlank(metadata.getCameraId(), deviceId);
        String cameraName = firstNotBlank(metadata.getCameraName(), cameraId);
        LocalDateTime receiveTime = LocalDateTime.now();
        LocalDateTime uploadTime = parseTime(metadata.getUploadTime(), receiveTime);
        String batchNo = cameraId + "-" + uploadTime.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")) + "-" + UUID.randomUUID().toString().substring(0, 8);

        Map<String, MultipartFile> fileMap = Arrays.stream(files)
                .filter(f -> f != null && !f.isEmpty())
                .collect(Collectors.toMap(f -> fileNameKey(f.getOriginalFilename()), f -> f, (a, b) -> a, LinkedHashMap::new));
        validateFileNameMapping(files, fileMap, metadata);

        DefectImageUploadResultDTO result = new DefectImageUploadResultDTO();
        result.setBatchNo(batchNo);
        result.setCameraId(cameraId);
        result.setCameraName(cameraName);
        result.setImageCount(metadata.getImages().size());

        Long batchId = insertBatch(batchNo, cameraId, cameraName, deviceId, uploadTime, metadata.getImages().size(), metadataJson);
        result.setBatchId(batchId);

        int successCount = 0;
        int failCount = 0;
        int defectCount = 0;
        int highCount = 0;
        int mediumCount = 0;
        int lowCount = 0;
        String latestImageUrl = null;
        LocalDateTime latestCaptureTime = null;
        List<String> failureMessages = new ArrayList<>();

        for (DefectImageUploadMetadataDTO.ImageMetadata imageMeta : metadata.getImages()) {
            DefectImageUploadResultDTO.FileResult fileResult = new DefectImageUploadResultDTO.FileResult();
            fileResult.setFileName(imageMeta.getFileName());
            MultipartFile file = fileMap.get(fileNameKey(imageMeta.getFileName()));
            SavedImage saved = null;
            Long imageId = null;
            // 2026-12-08：本次尝试的上报状态，供外层记流水 / 避免重复上报异常事件
            UploadAttempt attempt = new UploadAttempt();

            try {
                if (file == null || file.isEmpty()) {
                    throw new IllegalArgumentException("metadata.images[].fileName 未匹配到上传文件: " + imageMeta.getFileName());
                }
                validateImageFile(file);

                // ★ 2026-11-19 评审 N-01 修正版：上传幂等 —— 同一张图不重复入库。
                //   设备端上传后若未收到响应（现场实测 Broken pipe 每天十几到上百次），
                //   会重传同一批图。此前服务端每张都重新入库 + 重新落盘，
                //   导致：① 库与磁盘被重复数据撑大；
                //   ② **每条重复行的 defect_image_box 也重复插了一份** →
                //      缺陷框统计被放大（现场实测 570 组 / 845 行重复）。
                //   判重键用设备端原始文件名（camera_id + file_name）：
                //   不用 capture_time —— 现场同相机同秒会连拍多张（文件名不同，是合法数据）。
                Long existingImageId = defectImageRepository.findImageIdByCameraAndFileName(cameraId, imageMeta.getFileName());
                if (existingImageId != null) {
                    // 已入库过 → 跳过写库。★ 2026-11-25 诊断 O-1：原实现为了拿 imageUrl
                    // 会「解码 + 落盘 + 删除副本」，在重传风暴下白白吃 JVM/磁盘 I/O，
                    // 而且返回的是**已删除副本**的 URL。现在直接按主键读真实 image_url，
                    // 重复图完全不落盘，响应 URL 也指向现场真实存在的那张图。
                    // ★ URL 查询失败绝不能进入外层 catch —— 那里的 cleanup 会按 image_id
                    //   删掉这张**已入库**的图（原实现 saveFile 先执行，天然避开了这个坑）。
                    String existingUrl;
                    try {
                        existingUrl = defectImageRepository.findImageUrlById(existingImageId);
                    } catch (Exception urlEx) {
                        existingUrl = null;
                        log.warn("查询已入库图片URL失败（不影响本次幂等跳过）: imageId={} {}", existingImageId, urlEx.getMessage());
                    }
                    imageId = existingImageId;
                    fileResult.setSuccess(true);
                    fileResult.setImageId(imageId);
                    fileResult.setImageUrl(existingUrl);
                    fileResult.setMessage("已存在（幂等跳过，设备重传）");
                    fileResult.setDuplicate(true);
                    successCount++;
                    DefectCounts dupCounts = countDefects(imageMeta.getDefects());
                    defectCount += dupCounts.total;
                    highCount += dupCounts.high;
                    mediumCount += dupCounts.medium;
                    lowCount += dupCounts.low;
                    if (latestCaptureTime == null) {
                        latestCaptureTime = parseTime(imageMeta.getCaptureTime(), uploadTime);
                        latestImageUrl = existingUrl;
                    }
                    // 明细降 DEBUG；每台相机每分钟最多一条 INFO 汇总，保留可观测性
                    java.util.concurrent.atomic.AtomicInteger counter = duplicateUploadCounters
                            .computeIfAbsent(cameraId, k -> new java.util.concurrent.atomic.AtomicInteger());
                    counter.incrementAndGet();
                    if (log.isDebugEnabled()) {
                        log.debug("缺陷图片幂等跳过（设备重传同一张图）: camera={} fileName={} imageId={}",
                                cameraId, imageMeta.getFileName(), imageId);
                    }
                    if (LogThrottle.allow("duplicate-upload:" + cameraId, DUPLICATE_LOG_INTERVAL_MS)) {
                        log.info("缺陷图片幂等跳过汇总（设备重传）: camera={} 最近约1分钟累计={}次 最近fileName={} imageId={}",
                                cameraId, counter.getAndSet(0), imageMeta.getFileName(), imageId);
                    }
                    result.getResults().add(fileResult);
                    continue;
                }

                saved = saveFile(file, cameraId, uploadTime, attempt);
                LocalDateTime captureTime = parseTime(imageMeta.getCaptureTime(), uploadTime);
                DefectCounts counts = countDefects(imageMeta.getDefects());

                // v3 H-3：DB 写入收敛到一个短事务（文件 IO / 解码已在上一步事务外完成）
                imageId = persistImageRows(batchId, cameraId, cameraName, imageMeta, saved, captureTime, uploadTime, counts);

                fileResult.setSuccess(true);
                fileResult.setImageId(imageId);
                fileResult.setImageUrl(saved.imageUrl);
                fileResult.setMessage("上传成功");

                successCount++;
                defectCount += counts.total;
                highCount += counts.high;
                mediumCount += counts.medium;
                lowCount += counts.low;
                if (latestCaptureTime == null || captureTime.isAfter(latestCaptureTime)) {
                    latestCaptureTime = captureTime;
                    latestImageUrl = saved.imageUrl;
                }
                // 2026-12-08：成功也要记流水 —— 失败率的分母是「尝试数」，只记失败会让失败率恒为 100%
                logUploadAttempt(cameraId, imageMeta.getFileName(), uploadTime, true, null, null, batchNo,
                        file == null ? null : file.getSize());
                // 2026-12-15：这台相机又能正常传图了 → 通知告警侧把「图片损坏」告警自动关掉
                publishImageUploadSuccess(cameraId);
            } catch (Exception e) {
                log.warn("缺陷图片处理失败: {}", imageMeta.getFileName(), e);
                cleanupFailedImage(batchId, imageId, saved);
                fileResult.setSuccess(false);
                UploadFailure failure = classifyUploadFailure(e);
                fileResult.setErrorCode(failure.code);
                fileResult.setMessage(e.getMessage());
                fileResult.setFailureReason(failure.reason);
                fileResult.setHandlingAdvice(failure.advice);
                failureMessages.add(imageMeta.getFileName() + ": " + e.getMessage());
                failCount++;

                // 2026-12-08：saveFile 内部已上报过内容解析失败（带隔离样本信息），
                // 这里只对「没走到 saveFile 就失败」的分支补报，避免同一张图产生两条事件。
                Long eventId = attempt.eventId;
                if (!attempt.reported) {
                    eventId = reportGenericUploadFailure(cameraId, imageMeta.getFileName(),
                            failure, e, file);
                }
                logUploadAttempt(cameraId, imageMeta.getFileName(), uploadTime, false,
                        failure.code, eventId, batchNo, file == null ? null : file.getSize());
            }
            result.getResults().add(fileResult);
        }

        updateBatchSummary(batchId, successCount, failCount, defectCount, highCount, mediumCount, lowCount, failureMessages);
        updateCameraLatestImage(cameraId, cameraName, deviceId, latestImageUrl, receiveTime);

        result.setSuccess(failCount == 0);
        result.setSuccessCount(successCount);
        result.setFailCount(failCount);
        result.setDefectCount(defectCount);
        result.setHighCount(highCount);
        result.setMediumCount(mediumCount);
        result.setLowCount(lowCount);
        return result;
    }

    @Override
    public List<Map<String, Object>> listRecent(Integer limit, String cameraId, String cameraName,
                                                Integer factoryId, Integer lineId, Integer stationId,
                                                String keyword, String severity, String defectType,
                                                String resolution, LocalDateTime startTime, LocalDateTime endTime) {
        ensureSchema();
        // DDD P3 批次⑤：SQL 与行映射已下沉到 DefectImageRepository
        return defectImageRepository.listRecentImages(limit, cameraId, cameraName,
                factoryId, lineId, stationId, keyword, severity, defectType, resolution,
                startTime, endTime, this::formatStationLabel);
    }

    @Override
    public List<Map<String, Object>> listCameraSummaries(Integer latestLimit, String cameraId, String cameraName,
                                                         Integer factoryId, Integer lineId, Integer stationId,
                                                         String keyword, String severity, String defectType,
                                                         String resolution, LocalDateTime startTime, LocalDateTime endTime,
                                                         Boolean refresh) {
        ensureSchema();
        // ★ 2026-12-10 性能：20s 短缓存 + 冷缓存单飞。键含全部筛选参数，命中直接返回（只读）。
        String cacheKey = "cam-sum|" + nz(latestLimit) + "|" + nz(cameraId) + "|" + nz(cameraName) + "|"
                + nz(factoryId) + "|" + nz(lineId) + "|" + nz(stationId) + "|" + nz(keyword) + "|"
                + nz(severity) + "|" + nz(defectType) + "|" + nz(resolution) + "|"
                + nz(startTime) + "|" + nz(endTime);
        boolean bypass = Boolean.TRUE.equals(refresh);
        if (!bypass) {
            List<Map<String, Object>> cachedSummaries = cameraSummariesCache.get(cacheKey);
            if (cachedSummaries != null) {
                return cachedSummaries;
            }
        }
        synchronized (summaryLockFor(cacheKey)) {
            if (!bypass) {
                List<Map<String, Object>> cachedSummaries = cameraSummariesCache.get(cacheKey);
                if (cachedSummaries != null) {
                    return cachedSummaries;
                }
            }
            List<Map<String, Object>> result = loadCameraSummaries(latestLimit, cameraId, cameraName,
                    factoryId, lineId, stationId, keyword, severity, defectType, resolution, startTime, endTime);
            cameraSummariesCache.put(cacheKey, result);
            return result;
        }
    }

    /** 缓存未命中时的真实查询（原 listCameraSummaries 主体，缓存键由调用方构造）。 */
    private List<Map<String, Object>> loadCameraSummaries(Integer latestLimit, String cameraId, String cameraName,
                                                          Integer factoryId, Integer lineId, Integer stationId,
                                                          String keyword, String severity, String defectType,
                                                          String resolution, LocalDateTime startTime, LocalDateTime endTime) {
        // DDD P3 批次⑤：两段式聚合 SQL 与行映射已下沉到 DefectImageRepository
        List<Map<String, Object>> summaries = defectImageRepository.listCameraSummaries(latestLimit,
                cameraId, cameraName, factoryId, lineId, stationId, keyword, severity, defectType,
                resolution, startTime, endTime, this::formatStationLabel);
        // ★ 2026-11-04 性能修复：原实现在 RowMapper 里对**每一行**汇总都调用
        //   listRecent(...) —— 10 个相机就是 10 次额外查询，且每次都带
        //   那个 3 秒的相关子查询 JOIN（N+1 + 慢 JOIN 叠加 = 6.4 秒）。
        //   现在改为：先拿到全部汇总，再**一次性**批量查最近图片。
        Map<String, List<Map<String, Object>>> recentByCamera =
                listRecentForSummaries(summaries, latestLimit == null ? 5 : Math.max(1, Math.min(latestLimit, 20)),
                        factoryId, lineId, stationId, keyword, severity, defectType, resolution, startTime, endTime);
        for (Map<String, Object> item : summaries) {
            String summaryCameraId = item.get("cameraId") == null ? null : String.valueOf(item.get("cameraId"));
            String summaryCameraName = item.get("cameraName") == null ? null : String.valueOf(item.get("cameraName"));
            List<Map<String, Object>> recent = recentByCamera.get(summaryCameraId);
            if (recent == null) {
                recent = recentByCamera.get(summaryCameraName);
            }
            item.put("latestImages", recent == null ? new ArrayList<>() : recent);
        }
        return summaries;
    }

    /**
     * 批量取每个相机的最近 N 张图片（一次查询解决，不再 N+1）。
     *
     * <p>用<b>窗口函数</b> {@code ROW_NUMBER() OVER (PARTITION BY camera_id ORDER BY ...)}
     * 在一次扫描里给每个相机分组编号，再取每组前 N 条。
     * MySQL 8.0 支持窗口函数。
     */
    private Map<String, List<Map<String, Object>>> listRecentForSummaries(
            List<Map<String, Object>> summaries, int safeLatestLimit,
            Integer factoryId, Integer lineId, Integer stationId,
            String keyword, String severity, String defectType,
            String resolution, LocalDateTime startTime, LocalDateTime endTime) {
        // DDD P3 批次⑤：窗口函数分组 SQL 与行映射已下沉到 DefectImageRepository
        return defectImageRepository.listRecentForSummaries(summaries, safeLatestLimit,
                factoryId, lineId, stationId, keyword, severity, defectType, resolution,
                startTime, endTime, this::formatStationLabel);
    }

    /** 批量取多张图片的缺陷框，避免 N 次单查（N+1）。 */
    private Map<Long, List<Map<String, Object>>> listDefectsByImageIds(List<Map<String, Object>> images) {
        // DDD P3 批次⑤：批量缺陷框查询已下沉到 DefectImageRepository
        return defectImageRepository.listDefectsByImageIds(images);
    }

    @Override
    public Map<String, Object> listHistoryPage(Integer page, Integer size, String cameraId, String cameraName,
                                               Integer factoryId, Integer lineId, Integer stationId,
                                               String keyword, String severity, String defectType,
                                               String resolution, LocalDateTime startTime, LocalDateTime endTime) {
        ensureSchema();
        // DDD P3 批次⑤：分页 SQL 与行映射已下沉到 DefectImageRepository
        return defectImageRepository.listHistoryPage(page, size, cameraId, cameraName,
                factoryId, lineId, stationId, keyword, severity, defectType, resolution,
                startTime, endTime, this::formatStationLabel);
    }

    @Override
    public ResponseEntity<Resource> loadImage(String relativePath, HttpServletRequest request) {
        try {
            if (!StringUtils.hasText(relativePath)) {
                return ResponseEntity.notFound().build();
            }
            String decoded = UriUtils.decode(relativePath, StandardCharsets.UTF_8);
            Path filePath = resolveImagePath(decoded);
            if (filePath == null) {
                return ResponseEntity.notFound().build();
            }
            if (!isAllowedImagePath(filePath)) {
                return ResponseEntity.badRequest().build();
            }
            Resource resource = new FileSystemResource(filePath);
            if (!resource.exists() || !resource.isReadable()) {
                return ResponseEntity.notFound().build();
            }
            // SEC-01 存量兜底（2026-11-06）：白名单收紧前已入库的历史 SVG 行不再以 image/svg+xml 同源渲染，
            // 一律作为附件下载返回，浏览器不会执行其中的脚本。上传通道已拒绝新 SVG。
            if ("svg".equalsIgnoreCase(extension(decoded))) {
                return ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .header(HttpHeaders.CONTENT_DISPOSITION,
                                "attachment; filename=\"" + filePath.getFileName() + "\"")
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .body(resource);
            }
            String contentType = Files.probeContentType(filePath);
            if (!StringUtils.hasText(contentType)) {
                contentType = contentTypeByExtension(extension(decoded));
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(contentType))
                    .header(HttpHeaders.CACHE_CONTROL, "max-age=3600")
                    .body(resource);
        } catch (Exception e) {
            log.warn("读取缺陷图片失败: {}", relativePath, e);
            return ResponseEntity.notFound().build();
        }
    }

    private Path resolveImagePath(String decoded) {
        try {
            Path root = Paths.get(defectImageDir).toAbsolutePath().normalize();
            Path configuredPath = root.resolve(decoded).normalize();
            if (configuredPath.startsWith(root) && Files.exists(configuredPath) && Files.isReadable(configuredPath)) {
                return configuredPath;
            }

            String imageUrl = "/api/v1/defect-images/file/" + decoded.replace('\\', '/');
            List<String> paths = defectImageRepository.listImagePathsByUrl(imageUrl);
            for (String path : paths) {
                if (!StringUtils.hasText(path)) continue;
                Path dbPath = Paths.get(path).toAbsolutePath().normalize();
                if (Files.exists(dbPath) && Files.isReadable(dbPath)) {
                    return dbPath;
                }
            }
        } catch (Exception e) {
            log.warn("解析缺陷图片路径失败: {}", decoded, e);
        }
        return null;
    }

    private boolean isAllowedImagePath(Path filePath) {
        if (filePath == null) return false;
        String normalized = filePath.toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.contains("/defect-images/") || normalized.endsWith("/defect-images");
    }

    private void validateMetadata(DefectImageUploadMetadataDTO metadata) {
        if (metadata == null) {
            throw new IllegalArgumentException("metadata 不能为空");
        }
        if (!StringUtils.hasText(metadata.getCameraId())) {
            throw new IllegalArgumentException("metadata.cameraId 不能为空，请填写系统配置中的相机编号，并与请求头 X-Device-Id 保持一致");
        }
        if (metadata.getImages() == null || metadata.getImages().isEmpty()) {
            throw new IllegalArgumentException("metadata.images 不能为空");
        }
        if (metadata.getImages().size() > maxBatchImages) {
            throw new IllegalArgumentException("metadata.images 单批次最多支持 " + maxBatchImages + " 张图片，当前声明 " + metadata.getImages().size() + " 张；请拆分为多个批次后重试");
        }
        for (DefectImageUploadMetadataDTO.ImageMetadata image : metadata.getImages()) {
            if (!StringUtils.hasText(image.getFileName())) {
                throw new IllegalArgumentException("metadata.images[].fileName 不能为空");
            }
            if (image.getDefects() == null) {
                image.setDefects(Collections.emptyList());
            }
        }
    }

    private void validateFileNameMapping(MultipartFile[] files, Map<String, MultipartFile> fileMap,
                                         DefectImageUploadMetadataDTO metadata) {
        Set<String> metadataNames = new LinkedHashSet<>();
        Set<String> duplicateMetadataNames = new LinkedHashSet<>();
        for (DefectImageUploadMetadataDTO.ImageMetadata image : metadata.getImages()) {
            String key = fileNameKey(image.getFileName());
            if (!metadataNames.add(key)) {
                duplicateMetadataNames.add(cleanOriginalFileName(image.getFileName()));
            }
        }
        if (!duplicateMetadataNames.isEmpty()) {
            throw new IllegalArgumentException("metadata.images[].fileName 存在重复文件名: " + String.join(", ", duplicateMetadataNames));
        }

        List<String> uploadNames = Arrays.stream(files)
                .filter(f -> f != null && !f.isEmpty())
                .map(f -> cleanOriginalFileName(f.getOriginalFilename()))
                .collect(Collectors.toList());
        if (uploadNames.size() != fileMap.size()) {
            throw new IllegalArgumentException("multipart files 存在重复文件名，请确保每张图片文件名唯一: " + String.join(", ", uploadNames));
        }

        Set<String> uploadedNames = fileMap.keySet();
        List<String> missing = metadata.getImages().stream()
                .map(DefectImageUploadMetadataDTO.ImageMetadata::getFileName)
                .filter(name -> !uploadedNames.contains(fileNameKey(name)))
                .map(this::cleanOriginalFileName)
                .collect(Collectors.toList());
        List<String> extra = uploadNames.stream()
                .filter(name -> !metadataNames.contains(fileNameKey(name)))
                .collect(Collectors.toList());
        if (!missing.isEmpty() || !extra.isEmpty() || uploadedNames.size() != metadataNames.size()) {
            throw new IllegalArgumentException("上传文件与 metadata.images 必须一一对应；缺少 metadata 文件: "
                    + (missing.isEmpty() ? "无" : String.join(", ", missing))
                    + "；未在 metadata 声明的上传文件: "
                    + (extra.isEmpty() ? "无" : String.join(", ", extra)));
        }
    }

    private void cleanupFailedImage(Long batchId, Long imageId, SavedImage saved) {
        try {
            defectImageRepository.cleanupFailedImageRows(batchId, imageId,
                    saved == null ? null : saved.absolutePath);
        } catch (Exception dbCleanupError) {
            log.warn("清理失败图片数据库残留失败: {}", dbCleanupError.getMessage());
        }
        try {
            if (saved != null && StringUtils.hasText(saved.absolutePath)) {
                Files.deleteIfExists(Paths.get(saved.absolutePath));
            }
        } catch (Exception fileCleanupError) {
            log.warn("清理失败图片文件残留失败: {}", fileCleanupError.getMessage());
        }
    }

    /**
     * 校验失败文件的去向：<b>优先移入隔离区保留证据</b>，隔离不可用时才删除。
     *
     * <p>★ 2026-12-08（现场排查 P0）：原实现无条件 {@code Files.deleteIfExists}，
     * 导致现场 14 天 4174 次「扩展名 .jpg 但 ImageIO 解不出」的失败样本<b>全部被销毁</b>，
     * 研发无法判断是「相机输出格式不被 JDK8 ImageIO 支持」还是「传输截断」。
     * 现在交给 {@link DefectImageQuarantine} 移入隔离目录并写 sidecar（含魔数、截断判据、
     * 是否可被浏览器渲染），下次失败即可直接定性。
     *
     * <p>隔离失败时仍会删除，避免失败文件无限堆积 —— 隔离是「取证增强」，
     * 不能反过来把磁盘撑满（磁盘满会让上传与 DB 写入一起失败，是更严重的故障）。
     *
     * <p>★ 2026-12-08 追加：同时把结论上报异常告警中心（{@code sys_exception_event}），
     * {@code detail_json} 里带魔数/截断判据/隔离路径，{@code ref_path} 指向隔离样本 ——
     * 这样前端「图片上报异常」tab 能直接看到并预览，而不是只留一条 journald 日志。
     *
     * @return 已上报的异常事件 ID（未上报返回 {@code null}）
     */
    private Long quarantineOrDelete(Path target, String original, String cameraId,
                                    String reason, String errorMessage) {
        DefectImageQuarantine.QuarantineRecord rec = null;
        if (defectImageQuarantine != null && defectImageQuarantine.isEnabled()) {
            rec = defectImageQuarantine.quarantine(target, original, cameraId, reason, errorMessage);
            if (rec != null) {
                return reportImageException(cameraId, original, reason, errorMessage, rec);
            }
        }
        try {
            Files.deleteIfExists(target);
        } catch (IOException delEx) {
            log.warn("删除校验失败文件失败: {} {}", target, delEx.getMessage());
        }
        // 隔离不可用时样本仍被销毁 —— 照样要上报，否则这次失败在异常中心里彻底不可见
        return reportImageException(cameraId, original, reason, errorMessage, null);
    }

    /**
     * 上报一条图片异常事件到异常告警中心。
     *
     * <p><b>去重键</b>用 {@code camera:<code>} —— 同一台相机同一类问题合并成一条并累加
     * {@code occurrence_count}，不会因为一天几百次失败把列表刷爆。
     *
     * <p>{@code severity} 的取舍：内容解析失败在<b>持续发生</b>时才是 HIGH
     * （说明相机或传输链路有问题），单次偶发只是 WARNING。这里统一给 HIGH ——
     * 现场实测这类失败会成片爆发，且当前完全没有监控，宁可敏感也不要漏。
     *
     * @param rec 隔离记录（样本已被销毁时为 {@code null}）
     * @return 事件 ID；端口未装配或写入失败返回 {@code null}
     */
    private Long reportImageException(String cameraId, String original, String reason,
                                      String errorMessage, DefectImageQuarantine.QuarantineRecord rec) {
        // 2026-12-15：告警列表（fact_anomaly_alert）也接上这条 —— 与异常事件互不影响，
        // 任一旁路缺失都不会影响另一条，更不会影响上传主流程。
        publishImageContentInvalid(cameraId, original, reason, errorMessage, rec);

        if (exceptionEventPort == null) {
            return null;
        }
        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("fileName", original);
            if (rec != null) {
                detail.put("detectedFormat", rec.detectedFormat);
                detail.put("truncated", rec.truncated);
                detail.put("browserRenderable", rec.browserRenderable);
                detail.put("jdk8Decodable", rec.jdk8Decodable);
                detail.put("headHex", rec.headHex);
                detail.put("tailHex", rec.tailHex);
                detail.put("fileSize", rec.fileSize);
                detail.put("declaredExtension", rec.declaredExtension);
                detail.put("quarantinePath", rec.relativePath);
            } else {
                // 样本已销毁：明确标出来，避免研发以为「有样本可看」而白等
                detail.put("sampleRetained", false);
            }
            detail.put("errorMessage", errorMessage);

            String title = "相机 " + cameraId + " 传来损坏图片：" + original;
            String message = "相机 " + cameraId + " 上传的 " + original + " 打不开：" + plainImageError(rec, errorMessage)
                    + "。这张图没有入库，"
                    + (rec == null ? "也没有留下原始文件。" : "原始文件已放到隔离目录，供排查使用。");
            String advice = rec != null && rec.truncated
                    ? "文件不完整，多半是传输中途断了：检查这台相机的网线、交换机和上传超时设置。"
                    : "检查这台相机的图片输出设置；偶尔一次可以不管，连续出现请重启采集程序或检查网络。";

            return exceptionEventPort.report(
                    com.wms.shared.exception.ExceptionCategory.IMAGE,
                    reason,
                    com.wms.shared.exception.ExceptionSeverity.HIGH,
                    "camera:" + cameraId,
                    title,
                    message,
                    detail,
                    advice,
                    cameraId,
                    rec == null ? null : rec.relativePath);
        } catch (Exception e) {
            // 旁路失败绝不影响上传主流程
            log.warn("上报图片异常事件失败（不影响上传）: camera={} file={} err={}",
                    cameraId, original, e.getMessage());
            return null;
        }
    }

    /** 坏包同时通知告警侧（由 analytics 的监听器写 fact_anomaly_alert） */
    private void publishImageContentInvalid(String cameraId, String original, String reason,
                                            String errorMessage, DefectImageQuarantine.QuarantineRecord rec) {
        if (eventPublisher == null) {
            return;
        }
        try {
            Long size = rec == null ? null : Long.valueOf(rec.fileSize);
            eventPublisher.publishEvent(new com.wms.shared.common.event.ImageContentInvalidEvent(
                    cameraId, original,
                    errorMessage == null || errorMessage.trim().isEmpty() ? reason : errorMessage,
                    rec == null ? null : rec.relativePath, size));
        } catch (Exception e) {
            log.warn("发布图片损坏事件失败（不影响上传）: camera={} file={} err={}",
                    cameraId, original, e.getMessage());
        }
    }

    /** 成功上传一张新图 → 通知告警侧自动关闭该相机的「图片损坏」告警 */
    private void publishImageUploadSuccess(String cameraId) {
        if (eventPublisher == null || cameraId == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new com.wms.shared.common.event.ImageUploadSuccessEvent(cameraId));
        } catch (Exception e) {
            log.debug("发布图片上传成功事件失败（不影响上传）: camera={} err={}", cameraId, e.getMessage());
        }
    }

    /** 把图片解析异常翻成一句人话（告警/事件正文用） */
    private static String plainImageError(DefectImageQuarantine.QuarantineRecord rec, String errorMessage) {
        if (rec != null && rec.fileSize <= 16) {
            return "文件只有 " + rec.fileSize + " 字节，不是有效图片";
        }
        String raw = errorMessage == null ? "" : errorMessage;
        if (raw.contains("占位") || raw.contains("尺寸过小")) {
            return "图片尺寸过小，像是占位图";
        }
        if (raw.contains("截断") || raw.contains("结束标记")) {
            return "文件不完整，可能在传输中被截断";
        }
        return "文件内容不是有效的图片";
    }

    private void validateImageFile(MultipartFile file) {        String original = cleanOriginalFileName(file.getOriginalFilename());
        String ext = extension(original);
        if (!IMAGE_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException("不支持的图片格式: " + ext);
        }
    }

    private UploadFailure classifyUploadFailure(Exception e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("fileName") || msg.contains("未匹配") || msg.contains("匹配")) {
            return new UploadFailure(
                    "FILE_NAME_MISMATCH",
                    "metadata 文件名与实际上传文件不一致",
                    "请确认 multipart 文件字段 files/file 中的原始文件名，与 metadata.images[].fileName 完全一致，包含扩展名。");
        }
        if (msg.contains("解析") || msg.contains("损坏") || msg.contains("内容")) {
            return new UploadFailure(
                    "IMAGE_CONTENT_INVALID",
                    "图片内容解析失败，可能是空文件、损坏文件或扩展名与内容不一致",
                    "请从设备端重新导出原始图片后上传；如仍失败，请检查传输过程是否截断或被压缩工具破坏。");
        }
        if (msg.contains("格式") || msg.contains("扩展")) {
            return new UploadFailure(
                    "UNSUPPORTED_IMAGE_FORMAT",
                    "图片格式不支持或扩展名缺失",
                    "请上传 jpg/jpeg/png/bmp/webp 等受支持图片，并确保扩展名与真实文件内容一致。");
        }
        if (msg.contains("尺寸") || msg.contains("占位")) {
            return new UploadFailure(
                    "IMAGE_SIZE_INVALID",
                    "图片尺寸异常，疑似无效占位图",
                    "请确认相机采集结果不是 1px/2px 占位图，重新采集后再上传。");
        }
        return new UploadFailure(
                "UPLOAD_FAILED",
                "图片上传处理失败",
                "请检查认证 Header、设备编号、metadata JSON、文件完整性和服务端上传目录权限。");
    }

    /**
     * 记录一次上传尝试（成功或失败）。
     *
     * <p>★ 成功也必须记：失败率的分母是「尝试数」。只记失败会让失败率恒等于 100%，
     * 监控立刻失去意义 —— 这正是原实现「失败连一行都没有」导致失败率无从计算的根本原因。
     *
     * <p>幂等跳过的重传图<b>不记</b>流水：它既不是新的成功也不是失败，
     * 记进去会把分母撑大、把真实失败率稀释掉。
     */
    private void logUploadAttempt(String cameraId, String fileName, LocalDateTime uploadTime,
                                  boolean success, String errorCode, Long eventId,
                                  String batchNo, Long fileSize) {
        if (uploadLogRepository == null) {
            return;
        }
        uploadLogRepository.log(cameraId, fileName, uploadTime, success, errorCode, eventId, batchNo, fileSize);
    }

    /**
     * 上报「没走到 saveFile 就失败」的异常（文件名不匹配、格式不支持、DB 写入失败等）。
     *
     * <p>与 {@link #reportImageException} 的分工：那个在 saveFile 内部调用，
     * 手上有隔离样本与魔数结论；这个在外层兜底，只有异常信息。
     * 靠 {@code attempt.reported} 保证同一张图不会两条事件。
     */
    private Long reportGenericUploadFailure(String cameraId, String fileName, UploadFailure failure,
                                            Exception e, MultipartFile file) {
        if (exceptionEventPort == null) {
            return null;
        }
        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("fileName", fileName);
            detail.put("errorCode", failure.code);
            detail.put("exception", e.getClass().getName());
            detail.put("errorMessage", e.getMessage());
            if (file != null) {
                detail.put("fileSize", file.getSize());
                detail.put("contentType", file.getContentType());
            }
            return exceptionEventPort.report(
                    com.wms.shared.exception.ExceptionCategory.IMAGE,
                    failure.code,
                    com.wms.shared.exception.ExceptionSeverity.WARNING,
                    "camera:" + cameraId,
                    "相机 " + cameraId + " 有一张图没传上：" + fileName,
                    "相机 " + cameraId + " 上传的 " + fileName + " 没有成功：" + failure.reason
                            + "。具体报错：" + e.getMessage(),
                    detail,
                    failure.advice,
                    cameraId,
                    null);
        } catch (Exception reportEx) {
            log.warn("上报上传失败事件出错（不影响上传）: camera={} file={} err={}",
                    cameraId, fileName, reportEx.getMessage());
            return null;
        }
    }

    private SavedImage saveFile(MultipartFile file, String cameraId, LocalDateTime uploadTime,
                                UploadAttempt attempt) throws IOException {
        String original = cleanOriginalFileName(file.getOriginalFilename());
        String ext = extension(original);
        String day = uploadTime.format(DAY_FORMATTER);
        String cameraDir = sanitizePathSegment(firstNotBlank(cameraId, "unknown-camera"));
        String savedName = uploadTime.format(DateTimeFormatter.ofPattern("HHmmssSSS")) + "_" + UUID.randomUUID().toString().substring(0, 8) + "." + ext;
        Path relative = Paths.get(day, cameraDir, savedName);
        Path root = Paths.get(defectImageDir).toAbsolutePath().normalize();
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root)) {
            throw new IOException("非法文件路径");
        }
        Files.createDirectories(target.getParent());
        Files.copy(file.getInputStream(), target, StandardCopyOption.REPLACE_EXISTING);

        Integer width = null;
        Integer height = null;
        try {
            BufferedImage img = ImageIO.read(target.toFile());
            if (img != null) {
                width = img.getWidth();
                height = img.getHeight();
            }
            if (img == null && IMAGEIO_REQUIRED_EXTENSIONS.contains(ext)) {
                throw new IOException("图片内容解析失败，请确认文件不是损坏图片且扩展名与内容一致: " + original);
            }
            if (width != null && height != null && (width <= 2 || height <= 2)) {
                throw new IOException("图片尺寸过小，疑似无效占位图: " + width + "x" + height);
            }
        } catch (IOException e) {
            // 事件已在此处上报，attempt 记住 eventId，外层只记流水、不重复上报
            attempt.eventId = quarantineOrDelete(target, original, cameraId, "IMAGE_CONTENT_INVALID", e.getMessage());
            attempt.reported = true;
            throw e;
        } catch (Exception e) {
            IOException wrapped = new IOException("图片内容解析失败: " + original, e);
            attempt.eventId = quarantineOrDelete(target, original, cameraId, "IMAGE_CONTENT_INVALID", e.toString());
            attempt.reported = true;
            throw wrapped;
        }

        SavedImage saved = new SavedImage();
        saved.originalFileName = original;
        saved.fileName = savedName;
        saved.relativePath = relative.toString().replace('\\', '/');
        saved.absolutePath = target.toString();
        saved.imageUrl = "/api/v1/defect-images/file/" + saved.relativePath;
        saved.fileSize = file.getSize();
        saved.width = width;
        saved.height = height;
        return saved;
    }

    private Long insertBatch(String batchNo, String cameraId, String cameraName, String deviceId,
                             LocalDateTime uploadTime, int declaredImageCount, String metadataJson) {
        // DDD P3 批次⑤：INSERT 已下沉到 DefectImageRepository
        return defectImageRepository.insertBatch(batchNo, cameraId, cameraName, deviceId,
                uploadTime, declaredImageCount, metadataJson);
    }

    /**
     * 单张图片的数据库写入（v3 H-3：短事务边界）。
     *
     * <p>三件事要么全成、要么全不成：图片主记录、缺陷框、兼容表 {@code camera_images}。
     * 事务内只有 INSERT，没有任何文件 IO / 解码 / 网络调用，正常耗时在毫秒级。
     *
     * <p>为什么用编程式事务而不是给私有方法加 {@code @Transactional}：
     * Spring 的事务是代理实现，<b>同类内部调用不走代理</b>，注解会静默失效 ——
     * 这是最容易"改了以为生效、其实没生效"的坑。
     */
    private Long persistImageRows(Long batchId, String cameraId, String cameraName,
                                  DefectImageUploadMetadataDTO.ImageMetadata imageMeta,
                                  SavedImage saved, LocalDateTime captureTime, LocalDateTime uploadTime,
                                  DefectCounts counts) {
        Long imageId = txTemplate().execute(status -> {
            Long inserted = insertImageFile(batchId, cameraId, cameraName, imageMeta, saved, captureTime, uploadTime, counts);
            insertDefectBoxes(batchId, inserted, imageMeta.getDefects());
            insertLegacyCameraImage(cameraName, saved, captureTime);
            return inserted;
        });
        // 2026-12-08 性能：提交后只按「是否出现新候选值」决定是否失效，
        // 避免每张图都击穿 5min 缓存（现场实测页面首调 1.34–1.63s）。
        invalidateFilterOptionsIfNeeded(saved.width, saved.height, imageMeta.getDefects());
        // ★ 2026-12-12 性能修正：**不再**在这里清 camera-summaries 缓存。
        //   原实现每入库一张图就 clear() 一次，现场约 8 张/分钟 → 20s TTL 形同虚设，
        //   相机状态页每次 30s 轮询都在打那条 4~6s 的全量聚合（现场 digest 记录 9,693 次、
        //   平均 1.9s，是全库最重的读）。缓存值最多滞后 20 秒，而页面本身 30 秒轮询一次，
        //   这个滞后对「最近上传」没有实际影响；换来的是轮询命中缓存（毫秒级）。
        return imageId;
    }

    /** 懒建 TransactionTemplate（避免字段注入顺序问题） */
    private TransactionTemplate txTemplate() {
        TransactionTemplate template = this.txTemplate;
        if (template == null) {
            synchronized (this) {
                if (this.txTemplate == null) {
                    this.txTemplate = new TransactionTemplate(transactionManager);
                }
                template = this.txTemplate;
            }
        }
        return template;
    }

    private Long insertImageFile(Long batchId, String cameraId, String cameraName,
                                 DefectImageUploadMetadataDTO.ImageMetadata imageMeta,
                                 SavedImage saved, LocalDateTime captureTime, LocalDateTime uploadTime,
                                 DefectCounts counts) {
        // DDD P3 批次⑤：INSERT 已下沉到 DefectImageRepository
        Long imageId = defectImageRepository.insertImageFile(batchId, cameraId, cameraName,
                imageMeta.getFileName(), saved.originalFileName, saved.absolutePath, saved.imageUrl,
                captureTime, uploadTime, saved.fileSize, saved.width, saved.height,
                counts.total, counts.high, counts.medium, counts.low);
        return imageId;
    }

    private void insertDefectBoxes(Long batchId, Long imageId, List<DefectImageUploadMetadataDTO.DefectMetadata> defects) {
        if (defects == null || defects.isEmpty()) return;
        for (DefectImageUploadMetadataDTO.DefectMetadata defect : defects) {
            String severity = normalizeSeverity(defect.getSeverity());
            defectImageRepository.insertDefectBox(imageId, batchId,
                    firstNotBlank(defect.getType(), "UNKNOWN"),
                    severity,
                    severityLevel(severity),
                    nvl(defect.getX()),
                    nvl(defect.getY()),
                    nvl(defect.getWidth()),
                    nvl(defect.getHeight()),
                    nvl(defect.getArea()));
        }
    }

    private void insertLegacyCameraImage(String cameraName, SavedImage saved, LocalDateTime captureTime) {
        try {
            CameraImage image = new CameraImage();
            image.setCameraName(cameraName);
            image.setImagePath(saved.absolutePath);
            image.setImageUrl(saved.imageUrl);
            image.setFileSize(saved.fileSize);
            image.setWidth(saved.width);
            image.setHeight(saved.height);
            image.setCaptureTime(captureTime);
            image.setExpireTime(captureTime.plusDays(30));
            image.setCreateTime(LocalDateTime.now());
            image.setUpdateTime(LocalDateTime.now());
            cameraImageMapper.insert(image);
        } catch (Exception e) {
            // 旧 camera_images 只作兼容缓存，失败不阻断新版缺陷图片主流程。
            log.warn("写入 camera_images 兼容表失败: {}", e.getMessage());
        }
    }

    private void updateBatchSummary(Long batchId, int successCount, int failCount, int defectCount,
                                    int highCount, int mediumCount, int lowCount, List<String> failureMessages) {
        String uploadStatus = failCount == 0 ? "SUCCESS" : (successCount > 0 ? "PARTIAL_FAILED" : "FAILED");
        String errorSummary = failureMessages == null || failureMessages.isEmpty()
                ? null
                : failureMessages.stream().limit(20).collect(Collectors.joining("; "));
        defectImageRepository.updateBatchSummary(batchId, successCount, failCount, defectCount,
                highCount, mediumCount, lowCount, uploadStatus, errorSummary);
    }

    private void updateCameraLatestImage(String cameraId, String cameraName, String deviceId, String latestImageUrl, LocalDateTime uploadTime) {
        if (!StringUtils.hasText(latestImageUrl)) return;
        try {
            // ★ 2026-11-04 修正（命中不确定性）：
            //   原实现是一条无优先级的 OR 链 + LIMIT 1：
            //     camera_name = ? OR camera_code = ? OR camera_code = ?
            //   MySQL 在多条件命中时返回哪一行**没有确定顺序**，
            //   而 camera_name 在现场存在重名（CV1_Cam1 等各 2 行），
            //   一旦同时命中多行，就会写到**随机的那一行** ——
            //   表现为某台相机的最新图片/上传时间被别的相机覆盖。
            //
            //   改为与心跳通道一致的口径：**camera_code 优先，名称仅兜底**。
            CameraStatus existing = null;

            String codeCandidate = firstNotBlank(cameraId, deviceId);
            if (StringUtils.hasText(codeCandidate)) {
                existing = cameraStatusMapper.selectOne(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CameraStatus>()
                                .eq(CameraStatus::getCameraCode, codeCandidate)
                                .last("LIMIT 1")
                );
            }

            if (existing == null && StringUtils.hasText(cameraName)) {
                // 名称兜底：只在名称唯一时使用，避免重名时写到错误的行
                List<CameraStatus> byName = cameraStatusMapper.selectList(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<CameraStatus>()
                                .eq(CameraStatus::getCameraName, cameraName)
                );
                if (byName.size() == 1) {
                    existing = byName.get(0);
                } else if (byName.size() > 1) {
                    log.warn("相机名称 {} 有 {} 条配置，跳过最新图片更新以避免串号。cameraCode={}",
                            cameraName, byName.size(), codeCandidate);
                }
            }

            if (existing != null) {
                LocalDateTime existingLastUploadAt = existing.getLastUploadAt();
                boolean shouldRefreshLatest = existingLastUploadAt == null
                        || uploadTime == null
                        || !uploadTime.isBefore(existingLastUploadAt);
                if (shouldRefreshLatest) {
                    existing.setLatestImagePath(latestImageUrl);
                    existing.setLastUploadAt(uploadTime);
                }
                existing.setUpdateTime(LocalDateTime.now());
                if (!StringUtils.hasText(existing.getCameraCode())) {
                    existing.setCameraCode(firstNotBlank(cameraId, deviceId));
                }
                cameraStatusMapper.updateById(existing);
            } else {
                // ★ 2026-11-19 评审 P0-2：与心跳路径同源的问题（未登记设备），
                //   同样每 5 秒一次 → 必须按 deviceId 节流，否则单这一条路径
                //   一天就能打出几万条 WARN。
                if (LogThrottle.allow("upload-unknown-camera:" + firstNotBlank(cameraId, deviceId),
                        UPLOAD_LOG_THROTTLE_MS)) {
                    log.warn("缺陷图片来自未配置相机，跳过写入相机配置表: cameraId={}, deviceId={}, cameraName={}",
                            cameraId, deviceId, cameraName);
                }
            }
        } catch (Exception e) {
            log.warn("更新相机最新图片失败: {}", e.getMessage());
        }
    }

    private String imageSelectSql() {
        return "SELECT f.image_id, f.batch_id, f.camera_id, f.camera_name, f.file_name, f.original_file_name, " +
                "f.image_path, f.image_url, f.capture_time, f.upload_time, f.create_time, f.file_size, f.width, f.height, " +
                "f.defect_count, f.high_count, f.medium_count, f.low_count, " +
                "cs.line_id, cs.workstation_id, cs.camera_code, ws.station_name, ws.station_code, " +
                "pl.line_name, pl.line_code, pl.factory_id ";
    }

    /**
     * 相机状态表的关联子句。
     *
     * <p><b>2026-11-04 性能修复</b>：原实现是<b>相关子查询</b>：
     * <pre>
     * LEFT JOIN camera_status cs ON cs.id = (
     *   SELECT cs2.id FROM camera_status cs2
     *   WHERE (cs2.camera_code = f.camera_id OR cs2.camera_name = f.camera_name)
     *   ORDER BY CASE WHEN cs2.camera_code = f.camera_id THEN 0 ELSE 1 END, cs2.id DESC LIMIT 1)
     * </pre>
     * MySQL 8 会把这种写法优化成 <b>DEPENDENT SUBQUERY</b>：
     * 对 {@code defect_image_file} 的<b>每一行</b>都重新执行一次
     * {@code camera_status} 的全表扫描 + 临时表 + filesort。
     *
     * <p>实测（服务器 2026-11-04，{@code defect_image_file} 7.4 万行）：
     * <pre>
     * # Rows_examined: 3020590   Query_time: 3.517   ← 现状
     * # Query_time: 0.156                                ← 修复后
     * </pre>
     * 扫描行数从 302 万降到 7.4 万（就是表本身行数），耗时降低 <b>22 倍</b>。
     * 慢查询日志里每分钟一次的 3 秒慢 SQL 就是这条。
     *
     * <p><b>最终方案</b>：直接按 {@code camera_code = f.camera_id} 关联。
     *
     * <p>依据（服务器 2026-11-04 实测）：
     * <ul>
     *   <li>{@code defect_image_file.camera_id} 存的是<b>设备编号</b>，
     *       与 {@code camera_status.camera_code} 一一对应
     *       （10/10 组匹配，0 组落空）；</li>
     *   <li>{@code camera_status.camera_code} 上有唯一索引
     *       {@code uk_camera_code} → JOIN 走 {@code eq_ref}，单次索引查找；</li>
     *   <li>原 {@code OR cs2.camera_name = f.camera_name} 分支实测
     *       <b>0 条命中</b>（图片里的 camera_name 是中文工位名，
     *       与 camera_status.camera_name 的「CV5-Cam1」式命名完全不相交），
     *       属于历史兼容残留，可以安全移除。</li>
     * </ul>
     *
     * <p>语义等价性已用服务器实跑 diff 验证：修复前后按相机分组的
     * {@code cs_id / line_id / workstation_id / image_count / defect_count}
     * <b>完全一致</b>。
     */
    private String cameraStatusJoinSql() {
        return "LEFT JOIN camera_status cs ON cs.camera_code = f.camera_id ";
    }

    /**
     * 追加图片筛选条件（<b>行级</b>部分）。
     *
     * <p>只包含可以直接作用在 {@code defect_image_file f} 上的条件。
     * 需要 JOIN 别名（{@code cs} / {@code ws} / {@code pl}）的条件
     * （工厂、产线、工位、以及 keyword 里的维度字段）由
     * {@link #appendDimensionFilters} 单独追加。
     *
     * <p><b>2026-11-04 拆分原因</b>：{@code listCameraSummaries} 改成两段式聚合后，
     * 聚合子查询里<b>没有</b> {@code cs/ws/pl} 这三个别名，
     * 若把维度过滤写在内层会直接报「Unknown column」。
     */
    private void appendImageFilters(StringBuilder sql, List<Object> params,
                                    String cameraId, String cameraName,
                                    Integer factoryId, Integer lineId, Integer stationId,
                                    String keyword, String severity, String defectType,
                                    LocalDateTime startTime, LocalDateTime endTime) {
        if (StringUtils.hasText(cameraId)) {
            sql.append("AND f.camera_id = ? ");
            params.add(cameraId);
        }
        if (StringUtils.hasText(cameraName)) {
            sql.append("AND f.camera_name = ? ");
            params.add(cameraName);
        }
        appendDimensionFilters(sql, params, factoryId, lineId, stationId, keyword);
        if (StringUtils.hasText(severity)) {
            sql.append("AND EXISTS (SELECT 1 FROM defect_image_box bs WHERE bs.image_id = f.image_id AND UPPER(bs.severity) = ?) ");
            params.add(severity.trim().toUpperCase(Locale.ROOT));
        }
        if (StringUtils.hasText(defectType)) {
            sql.append("AND EXISTS (SELECT 1 FROM defect_image_box bt WHERE bt.image_id = f.image_id AND bt.defect_type LIKE ?) ");
            params.add("%" + defectType.trim() + "%");
        }
        if (startTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) >= ? ");
            params.add(Timestamp.valueOf(startTime));
        }
        if (endTime != null) {
            sql.append("AND COALESCE(f.capture_time, f.upload_time, f.create_time) <= ? ");
            params.add(Timestamp.valueOf(endTime));
        }
    }

    /**
     * 追加维度筛选条件（需要 {@code cs / ws / pl} 别名）。
     *
     * <p>用于<b>单段查询</b>（JOIN 之后过滤）。
     */
    private void appendDimensionFilters(StringBuilder sql, List<Object> params,
                                        Integer factoryId, Integer lineId, Integer stationId,
                                        String keyword) {
        if (factoryId != null) {
            sql.append("AND pl.factory_id = ? ");
            params.add(factoryId);
        }
        if (lineId != null) {
            sql.append("AND cs.line_id = ? ");
            params.add(lineId);
        }
        if (stationId != null) {
            sql.append("AND cs.workstation_id = ? ");
            params.add(stationId);
        }
        appendKeywordFilter(sql, params, keyword);
    }

    /**
     * 追加 keyword 模糊搜索条件。
     *
     * <p>拆成两个版本：
     * <ul>
     *   <li>{@link #appendKeywordFilter} —— 需要 {@code cs/ws/pl} 别名的完整版；</li>
     *   <li>{@link #appendKeywordFilterRowLevel} —— 只用 {@code f} 表字段的精简版，
     *       用于两段式聚合的<b>内层</b>子查询（那里没有维度别名）。</li>
     * </ul>
     */
    private void appendKeywordFilter(StringBuilder sql, List<Object> params, String keyword) {
        if (!StringUtils.hasText(keyword)) {
            return;
        }
        String like = "%" + keyword.trim() + "%";
        sql.append("AND (f.camera_id LIKE ? OR f.camera_name LIKE ? OR f.file_name LIKE ? OR f.original_file_name LIKE ? ")
                .append("OR cs.camera_code LIKE ? OR ws.station_name LIKE ? OR ws.station_code LIKE ? OR pl.line_name LIKE ? ")
                .append("OR EXISTS (SELECT 1 FROM defect_image_box bkw WHERE bkw.image_id = f.image_id AND bkw.defect_type LIKE ?)) ");
        params.add(like); params.add(like); params.add(like); params.add(like);
        params.add(like); params.add(like); params.add(like); params.add(like); params.add(like);
    }

    /** keyword 的行级版本（只查 {@code f} 表字段 + 缺陷框）。 */
    private void appendKeywordFilterRowLevel(StringBuilder sql, List<Object> params, String keyword) {
        if (!StringUtils.hasText(keyword)) {
            return;
        }
        String like = "%" + keyword.trim() + "%";
        sql.append("AND (f.camera_id LIKE ? OR f.camera_name LIKE ? OR f.file_name LIKE ? OR f.original_file_name LIKE ? ")
                .append("OR EXISTS (SELECT 1 FROM defect_image_box bkw WHERE bkw.image_id = f.image_id AND bkw.defect_type LIKE ?)) ");
        params.add(like); params.add(like); params.add(like); params.add(like);
        params.add(like);
    }

    private Map<String, Object> mapImageRow(ResultSet rs) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        long imageId = rs.getLong("image_id");
        item.put("imageId", imageId);
        item.put("batchId", rs.getLong("batch_id"));
        item.put("cameraId", rs.getString("camera_id"));
        item.put("cameraName", rs.getString("camera_name"));
        item.put("cameraCode", rs.getString("camera_code"));
        item.put("factoryId", rs.getObject("factory_id"));
        item.put("lineId", rs.getObject("line_id"));
        item.put("lineName", rs.getString("line_name"));
        item.put("lineCode", rs.getString("line_code"));
        item.put("workstationId", rs.getObject("workstation_id"));
        item.put("stationCode", rs.getString("station_code"));
        item.put("stationName", rs.getString("station_name"));
        item.put("stationLabel", formatStationLabel(rs.getString("station_code"), rs.getString("station_name")));
        item.put("fileName", rs.getString("file_name"));
        item.put("originalFileName", rs.getString("original_file_name"));
        item.put("imagePath", rs.getString("image_path"));
        item.put("imageUrl", rs.getString("image_url"));
        item.put("captureTime", toLocalDateTime(rs.getTimestamp("capture_time")));
        item.put("uploadTime", toLocalDateTime(rs.getTimestamp("upload_time")));
        item.put("receiveTime", toLocalDateTime(rs.getTimestamp("create_time")));
        item.put("createTime", toLocalDateTime(rs.getTimestamp("create_time")));
        item.put("fileSize", rs.getLong("file_size"));
        item.put("width", rs.getObject("width"));
        item.put("height", rs.getObject("height"));
        item.put("defectCount", rs.getInt("defect_count"));
        item.put("highCount", rs.getInt("high_count"));
        item.put("mediumCount", rs.getInt("medium_count"));
        item.put("lowCount", rs.getInt("low_count"));
        item.put("defects", listDefects(imageId));
        return item;
    }

    private List<Map<String, Object>> listDefects(Long imageId) {
        // DDD P3 批次⑤：查询已下沉到 DefectImageRepository
        return defectImageRepository.listDefects(imageId);
    }

    private DefectCounts countDefects(List<DefectImageUploadMetadataDTO.DefectMetadata> defects) {
        DefectCounts counts = new DefectCounts();
        if (defects == null) return counts;
        counts.total = defects.size();
        for (DefectImageUploadMetadataDTO.DefectMetadata defect : defects) {
            String severity = normalizeSeverity(defect.getSeverity());
            if ("HIGH".equals(severity)) counts.high++;
            else if ("MEDIUM".equals(severity)) counts.medium++;
            else counts.low++;
        }
        return counts;
    }

    private String normalizeSeverity(String severity) {
        if (!StringUtils.hasText(severity)) return "LOW";
        String s = severity.trim().toUpperCase(Locale.ROOT);
        if ("HIGH".equals(s) || "严重".equals(s) || "高".equals(s)) return "HIGH";
        if ("MEDIUM".equals(s) || "MAJOR".equals(s) || "中".equals(s) || "重大".equals(s)) return "MEDIUM";
        return "LOW";
    }

    private int severityLevel(String severity) {
        if ("HIGH".equals(severity)) return 3;
        if ("MEDIUM".equals(severity)) return 2;
        return 1;
    }

    private LocalDateTime parseTime(String value, LocalDateTime fallback) {
        if (!StringUtils.hasText(value)) return fallback;
        String v = value.trim();
        try {
            if (v.contains("T")) {
                return LocalDateTime.parse(v.replace("Z", ""));
            }
            if (v.contains(".")) {
                return LocalDateTime.parse(v, MILLIS_FORMATTER);
            }
            return LocalDateTime.parse(v, SECOND_FORMATTER);
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }

    private String firstNotBlank(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (StringUtils.hasText(value)) return value.trim();
        }
        return null;
    }

    private String normalizeMetadataJson(String metadataJson) {
        String text = metadataJson == null ? "" : metadataJson.trim();
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1).trim();
        }
        return text;
    }

    private String formatStationLabel(String code, String name) {
        if (StringUtils.hasText(code) && StringUtils.hasText(name)) {
            String c = code.trim();
            String n = name.trim();
            String lowerCode = c.toLowerCase(Locale.ROOT);
            String lowerName = n.toLowerCase(Locale.ROOT);
            if (lowerName.equals(lowerCode)
                    || lowerName.startsWith(lowerCode)
                    || lowerName.startsWith(lowerCode + "-")
                    || lowerName.startsWith(lowerCode + "_")
                    || lowerName.startsWith(lowerCode + "/")) {
                return n;
            }
            return c + " " + n;
        }
        String label = firstNotBlank(name, code);
        return StringUtils.hasText(label) ? label : "未配置工位";
    }

    private String cleanOriginalFileName(String fileName) {
        if (!StringUtils.hasText(fileName)) return "unknown.jpg";
        String normalized = fileName.replace('\\', '/');
        int idx = normalized.lastIndexOf('/');
        return idx >= 0 ? normalized.substring(idx + 1) : normalized;
    }

    private String fileNameKey(String fileName) {
        return cleanOriginalFileName(fileName).trim().toLowerCase(Locale.ROOT);
    }

    private String extension(String fileName) {
        String clean = cleanOriginalFileName(fileName);
        int idx = clean.lastIndexOf('.');
        if (idx < 0 || idx == clean.length() - 1) return "jpg";
        return clean.substring(idx + 1).toLowerCase(Locale.ROOT);
    }

    private String contentTypeByExtension(String ext) {
        if ("png".equals(ext)) return "image/png";
        if ("jpg".equals(ext) || "jpeg".equals(ext)) return "image/jpeg";
        if ("bmp".equals(ext)) return "image/bmp";
        if ("gif".equals(ext)) return "image/gif";
        if ("webp".equals(ext)) return "image/webp";
        // SEC-01：svg 分支已删除——即使 probeContentType 探测出 svg，loadImage 也会走存量兜底（见 loadImage）
        return "application/octet-stream";
    }

    private String sanitizePathSegment(String input) {
        return input == null ? "unknown" : input.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private double nvl(Double value) {
        return value == null ? 0D : value;
    }

    /** 缓存键拼接用：null → 空串，其余 toString。仅用于构造 camera-summaries 缓存键。 */
    private static String nz(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private LocalDateTime toLocalDateTime(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    /**
     * 表结构自检。
     *
     * <p><b>2026-11-04 性能修复</b>：原实现在<b>每次</b>调用
     * {@code listRecent / listCameraSummaries / listHistoryPage / upload} 时都执行
     * <ul>
     *   <li>3 条 {@code CREATE TABLE IF NOT EXISTS}（DDL！）；</li>
     *   <li>5 条 {@code ensureColumn}（查 INFORMATION_SCHEMA）；</li>
     *   <li>6 条 {@code ensureIndex}（查 INFORMATION_SCHEMA）。</li>
     * </ul>
     * 每分钟被前端轮询触发若干次 → 每分钟几十条 DDL 与元数据查询。
     *
     * <p>DDL 会拿 InnoDB 的<b>元数据锁（MDL）</b>，与慢查询叠加时
     * 会把整个表的所有查询排队 —— 实测曾出现单条 7.4 秒的 DDL。
     *
     * <p>修复：改成<b>按需 + 限频</b>：
     * <ul>
     *   <li>应用启动时（{@code SchemaInitializer}，DDD P5 收敛）已完整执行过一次；</li>
     *   <li>运行期只做<b>只读</b>的存在性检查（INFORMATION_SCHEMA 查询，毫秒级），</li>
     *   <li>检查结果用时间戳缓存，默认 5 分钟内不重复检查。</li>
     * </ul>
     * 表被人为删除时，最多 5 分钟内自愈，且期间不会产生 DDL 风暴。
     */
    private void ensureSchema() {
        // 运行期只做限频的存在性检查；启动时（init()）走完整流程。
        if (schemaChecked && (System.currentTimeMillis() - lastSchemaCheckAt) < SCHEMA_CHECK_INTERVAL_MS) {
            return;
        }
        synchronized (this) {
            if (schemaChecked && (System.currentTimeMillis() - lastSchemaCheckAt) < SCHEMA_CHECK_INTERVAL_MS) {
                return;
            }
            try {
                defectImageRepository.ensureSchemaFull();
                schemaChecked = true;
                lastSchemaCheckAt = System.currentTimeMillis();
            } catch (Exception e) {
                schemaChecked = false;
                log.warn("表结构自检失败: {}", e.getMessage());
            }
        }
    }



    private static class SavedImage {
        String originalFileName;
        String fileName;
        String relativePath;
        String absolutePath;
        String imageUrl;
        Long fileSize;
        Integer width;
        Integer height;
    }

    private static class DefectCounts {
        int total;
        int high;
        int medium;
        int low;
    }

    private static class UploadFailure {
        final String code;
        final String reason;
        final String advice;

        UploadFailure(String code, String reason, String advice) {
            this.code = code;
            this.reason = reason;
            this.advice = advice;
        }
    }

    /**
     * 单张图的上报状态（2026-12-08）。
     *
     * <p>存在的唯一理由：{@code saveFile} 内部失败时已经上报过一条带隔离样本信息的
     * 异常事件，外层 catch 需要知道「这条已经报过了」，否则同一张图会产生两条事件
     * （一条有魔数结论、一条只有异常字符串），异常中心会被重复记录污染。
     */
    private static class UploadAttempt {
        /** saveFile 内部已上报的事件 ID（未上报为 null） */
        Long eventId;
        /** saveFile 内部是否已上报过异常事件 */
        boolean reported;
    }

    /**
     * 上传提交后决定是否让筛选候选缓存失效（2026-12-08 性能修复）。
     *
     * <p>原实现每入库一张图就在 insertImageFile / insertDefectBoxes 各失效一次，
     * 现场 1.2 万张/天（8–14 点每小时 880–3300 张）→ 5min TTL 几乎永远命中不了，
     * 页面首调 filter-options 实测 1.34–1.63s。下拉候选只是弱一致数据：
     * 只有真的出现缓存里没有的类型/分辨率才需要立刻重算，已知值靠 TTL 自然过期。
     *
     * <p>检查发生在事务提交之后；缓存未加载过时直接返回（下次加载本就是全量）。
     * 包级可见供测试直接验证失效条件。
     */
    void invalidateFilterOptionsIfNeeded(Integer width, Integer height,
                                          List<DefectImageUploadMetadataDTO.DefectMetadata> defects) {
        Map<String, Object> cached = filterOptionsCache.get(FILTER_OPTIONS_KEY);
        if (cached == null) return;

        if (width != null && height != null && width > 0 && height > 0) {
            String resolution = width + "x" + height;
            if (!cachedOptionValues(cached, "resolutions", "resolution").contains(resolution)) {
                filterOptionsCache.invalidate(FILTER_OPTIONS_KEY);
                return;
            }
        }
        if (defects != null) {
            Set<String> knownTypes = cachedOptionValues(cached, "defectTypes", "defectType");
            for (DefectImageUploadMetadataDTO.DefectMetadata defect : defects) {
                if (defect == null) continue;
                // 与 insertDefectBoxes 同一归一化口径，避免空类型反复触发无谓失效
                String type = firstNotBlank(defect.getType(), "UNKNOWN");
                if (!knownTypes.contains(type)) {
                    filterOptionsCache.invalidate(FILTER_OPTIONS_KEY);
                    return;
                }
            }
        }
    }

    /** 从缓存的候选列表里抽出某一字符串字段的值集合（缓存值只读） */
    private static Set<String> cachedOptionValues(Map<String, Object> cached, String listKey, String valueKey) {
        Set<String> values = new HashSet<>();
        Object raw = cached.get(listKey);
        if (!(raw instanceof List)) return values;
        for (Object item : (List<?>) raw) {
            if (item instanceof Map) {
                Object value = ((Map<?, ?>) item).get(valueKey);
                if (value != null) values.add(String.valueOf(value));
            }
        }
        return values;
    }

    @Override
    public Map<String, Object> listFilterOptions() {
        Map<String, Object> cached = filterOptionsCache.get(FILTER_OPTIONS_KEY);
        if (cached != null) return cached;
        synchronized (filterOptionsLoadLock) {
            // 双重检查：等锁期间可能已有线程填好缓存
            cached = filterOptionsCache.get(FILTER_OPTIONS_KEY);
            if (cached != null) return cached;
            Map<String, Object> options = new LinkedHashMap<>();
            options.put("defectTypes", defectImageRepository.listDefectTypeOptions());
            options.put("resolutions", defectImageRepository.listResolutionOptions());
            filterOptionsCache.put(FILTER_OPTIONS_KEY, options);
            return options;
        }
    }
}
