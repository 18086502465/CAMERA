package com.wms.defect.app.listener;

import com.wms.defect.infra.repository.UploadLogRepository;
import com.wms.shared.common.event.UploadFailedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * multipart 解析失败 → 补记上传流水（2026-12-09）。
 *
 * <p><b>★ 补的是哪个洞</b>：{@code defect_image_upload_log} 只在
 * {@code DefectImageServiceImpl} 里记 —— 那里是<b>业务层</b>。
 * 而 multipart 解析失败发生在 <b>Spring 参数绑定阶段</b>，请求根本没进 Controller，
 * 业务层代码一行都没跑 → <b>流水表里没有这一行</b>。
 *
 * <p>后果是上传失败率（{@code SUM(status='FAILED')/COUNT(*)}）从源头上少了一整类失败。
 * 现场实证：相机 {@code DA9299030} 两天持续 multipart 失败
 * （12-07 719 次、12-08 170 次，EOF/ClientAbort/SocketTimeout），
 * 失败率看板与 {@code UploadFailureRateTask} 全程无告警 —— 数据丢了都没人知道。
 *
 * <p><b>为什么在这里而不在 GlobalExceptionHandler 里直接写库</b>：
 * 那个类在 {@code shared/web}，{@code UploadLogRepository} 在 {@code defect/infra}。
 * 直接依赖会撞 ArchUnit 铁律②（共享内核不得反向依赖业务域）。
 * 所以沿用既有做法：shared 发 {@link UploadFailedEvent}，由业务域监听落库。
 *
 * <p><b>为什么跳过 {@code ClientAbortException}</b>：客户端断连多半发生在
 * <b>写响应阶段</b> —— 此时图可能已经成功入库（流水已有 SUCCESS 行），
 * 再补一条 FAILED 会把成功当失败，failure rate 直接失真。
 * 而 {@code MultipartException} 及其子类（大小超限、边界错位、流中断）
 * 一律发生在<b>解析阶段</b>，必然没入库，补记才是准的。
 *
 * <p><b>字段口径</b>：
 * <ul>
 *   <li>{@code camera_id} 取 {@code X-Device-Id}；解析失败时该头可能没到，
 *       记 {@code UNKNOWN}（表字段 NOT NULL），页面按相机分组时单列一看便知；</li>
 *   <li>{@code file_name} 解析阶段拿不到文件名，记 {@code (multipart-unparsed)}；</li>
 *   <li>{@code error_code} 用 {@code MULTIPART_PARSE_FAILED}，与业务层
 *       {@code UploadFailure.code} 同一命名风格，便于按码聚合；</li>
 *   <li>{@code event_id} 为空 —— 解析阶段还没有异常事件可关联。</li>
 * </ul>
 */
@Component
public class UploadFailureLogListener {

    private static final Logger log = LoggerFactory.getLogger(UploadFailureLogListener.class);

    /** 客户端断连的 errorType 标识（GlobalExceptionHandler 里固定用这个简名） */
    private static final String CLIENT_ABORT = "ClientAbortException";
    /** 解析阶段拿不到相机号的占位（表字段 NOT NULL） */
    static final String UNKNOWN_CAMERA = "UNKNOWN";
    /** 解析阶段拿不到文件名的占位（表字段 NOT NULL） */
    static final String UNPARSED_FILE_NAME = "(multipart-unparsed)";
    /** 失败分类码 */
    static final String ERROR_CODE = "MULTIPART_PARSE_FAILED";

    @Autowired(required = false)
    private UploadLogRepository uploadLogRepository;

    @EventListener
    public void onUploadFailed(UploadFailedEvent event) {
        if (uploadLogRepository == null || event == null) {
            return;
        }
        String errorType = event.getErrorType() == null ? "" : event.getErrorType();
        // 写响应阶段的断连不算上传失败（图可能已入库），补记会污染失败率
        if (CLIENT_ABORT.equals(errorType)) {
            return;
        }
        String cameraId = event.getDeviceId() == null || event.getDeviceId().trim().isEmpty()
                ? UNKNOWN_CAMERA
                : event.getDeviceId().trim();
        try {
            uploadLogRepository.log(cameraId, UNPARSED_FILE_NAME, LocalDateTime.now(),
                    false, ERROR_CODE, null, null, null);
        } catch (Exception e) {
            // 旁路记账失败绝不影响告警主流程（仓储本身已吞 DataAccessException，这里兜底其它异常）
            log.warn("补记 multipart 解析失败流水异常（不影响告警）: camera={} err={}",
                    cameraId, e.getMessage());
        }
    }
}
