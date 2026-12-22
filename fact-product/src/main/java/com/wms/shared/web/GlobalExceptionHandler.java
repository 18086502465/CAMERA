package com.wms.shared.web;

import com.wms.shared.common.ResultVO;
import com.wms.shared.util.LogThrottle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常处理器（QUAL-01，2026-11-06）。
 *
 * <p>此前全仓没有任何 {@code @ControllerAdvice}：未捕获异常一律走 Spring 默认
 * {@code /error}，返回 {@code {timestamp,status,error,path}} —— 前端读
 * {@code res.data.code} 得到 undefined，页面只能显示“操作失败”，排查全靠翻日志
 * （BUG-01 的 SQL 1054 就是这样以“未知错误”呈现的）。
 *
 * <p>本类把所有未捕获异常统一成 {@link ResultVO} 契约，同时：
 * <ul>
 *   <li><b>不吞安全异常</b>：{@link AccessDeniedException} / {@link AuthenticationException}
 *       原样重抛，交回 {@code ExceptionTranslationFilter} —— 401/403 分派链路
 *       （2026-10 改造，勿回退）依赖它返回 AUTHENTICATION_REQUIRED / ACCESS_DENIED，
 *       在这里接住会把 403 变成 500，毁掉整套前端跳转逻辑；</li>
 *   <li>HTTP 状态与错误类别对齐：参数类 400、数据访问 500、其余 500。</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 客户端断连日志的节流间隔（毫秒）。
     *
     * <p>★ 2026-11-19 评审 P1-2：客户端断连是设备端网络抖动的常态，
     * 不节流会持续污染日志（现场近 24h 就有 10 条，且伴随大量 multipart 重试）。
     */
    private static final long CLIENT_ABORT_LOG_THROTTLE_MS = 10 * 60 * 1000L;

    /** 事件发布器（上传失败告警用；可为空 → 跳过发事件，不影响上传响应） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    /** 参数/状态不合法（业务代码大量使用 IllegalArgumentException 表达入参错误） */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ResultVO<Void>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ResultVO.fail("参数错误: " + e.getMessage()));
    }

    /** 请求体不可解析（JSON 格式错、类型不匹配等） */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<ResultVO<Void>> handleUnreadable(org.springframework.http.converter.HttpMessageNotReadableException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ResultVO.fail("请求体格式错误"));
    }

    /**
     * 查询参数类型不匹配（2026-11-19 统计模块全面测试发现）。
     *
     * <p><b>现象</b>：数字型查询参数（{@code cameraId} / {@code workstationId} /
     * {@code productId} / {@code shiftId} / {@code defectTypeId}）传了非数字值
     * → Spring 抛 {@code MethodArgumentTypeMismatchException}
     * → 落进兜底 {@link #handleException} → <b>HTTP 500「系统异常」</b>。
     *
     * <p><b>为什么错</b>：这是<b>调用方的参数错误</b>（400），不是服务端故障（500）。
     * 返回 500 会让前端把「参数写错了」显示成「系统异常，请稍后重试」——
     * 用户反复重试也永远不会好，而真实原因（传了非数字）被掩盖。
     *
     * <p>参考：{@code LineAnalyticsController.parseIds} 对逗号串里的非法 token 是
     * 「忽略而不是 500」，本 handler 是同一原则在框架层的落地。
     */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ResultVO<Void>> handleTypeMismatch(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException e) {
        String name = e.getName();
        String expected = e.getRequiredType() == null ? "合法值" : e.getRequiredType().getSimpleName();
        log.warn("查询参数类型不匹配: {}={}（期望 {}）", name, e.getValue(), expected);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ResultVO.fail("参数 " + name + " 类型不正确，期望 " + expected + "，收到: " + e.getValue()));
    }

    /** 必填参数缺失 / 类型错误 */
    @ExceptionHandler(org.springframework.web.bind.MissingServletRequestParameterException.class)
    public ResponseEntity<ResultVO<Void>> handleMissingParam(org.springframework.web.bind.MissingServletRequestParameterException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ResultVO.fail("缺少必要参数: " + e.getParameterName()));
    }

    /** 数据库访问异常：统一 500 + 脱敏文案，详情只进日志 */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ResultVO<Void>> handleDataAccess(DataAccessException e) {
        log.error("数据库访问异常: {}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ResultVO.fail("数据访问异常，请稍后重试或联系管理员"));
    }

    /**
     * 设备上传失败（multipart 解析异常 / 客户端断流）。
     *
     * <p>★ 2026-11-18 评审 M-04：这类失败<b>只进 journald，现场完全无感知</b> ——
     * 失败的那张图既没入库也没告警，设备端若不重试就永久丢失。
     * 现场近 24h 实测 39 条 multipart 解析失败 + 19 条 Broken pipe。
     *
     * <p>为什么在这里而不是 Controller：multipart 解析发生在 <b>Spring 参数绑定阶段</b>，
     * 请求还没进 Controller 方法体，Controller 的 try/catch 捕获不到。
     *
     * <p>事件类型定义在 shared（共享内核不得依赖业务域，ArchUnit 铁律②），
     * 由 analytics 域的监听器落 {@code fact_anomaly_alert}。
     */
    @ExceptionHandler(org.springframework.web.multipart.MultipartException.class)
    public ResponseEntity<ResultVO<Void>> handleMultipart(org.springframework.web.multipart.MultipartException e,
                                                          javax.servlet.http.HttpServletRequest request) {
        String deviceId = request == null ? null : request.getHeader("X-Device-Id");
        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        // ★ 2026-12-22：设备端上传中途断开（EOFException / SocketTimeout / 连接重置）在解析阶段
        //   表现为 MultipartException。现场 DA9299030 每 20 秒一次、单日 384 次，每次都带全堆栈
        //   打 ERROR，把 journald 刷满、ERROR 统计里淹没真正故障。这类断流属于客户端侧行为，
        //   降级为 WARN + 按 deviceId 节流（60s）；非断流类解析失败（超限/格式错）仍记 ERROR。
        //   上传失败事件照发（→ 上传流水照记、失败率口径不变），返回码不变。
        boolean clientAbort = isClientSideAbort(e);
        if (LogThrottle.allow("multipart-fail:" + deviceId, 60_000L)) {
            if (clientAbort) {
                log.warn("设备上传中断（multipart 读取提前结束，客户端断开）deviceId={} reason={}", deviceId, reason);
            } else {
                log.error("设备上传失败（multipart 解析异常）deviceId={} reason={}", deviceId, reason, e);
            }
        }
        publishUploadFailed(deviceId, reason, e.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ResultVO.fail("上传失败，请重试该批次"));
    }

    /**
     * multipart 解析异常是否由「客户端中途断开 / 读超时」引起（2026-12-22）。
     *
     * <p>异常链里出现 EOF / SocketTimeout / ClientAbort / SocketException，或消息里带
     * EOF / Broken pipe / Connection reset / SocketTimeout，都归为客户端断流。
     */
    private boolean isClientSideAbort(Throwable e) {
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth < 10) {
            if (cur instanceof java.io.EOFException
                    || cur instanceof java.net.SocketTimeoutException
                    || cur instanceof java.net.SocketException
                    || cur instanceof org.apache.catalina.connector.ClientAbortException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String m = msg.toLowerCase(java.util.Locale.ROOT);
                if (m.contains("eof") || m.contains("broken pipe") || m.contains("connection reset")
                        || m.contains("socket timeout") || m.contains("unexpected end")) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 客户端断连（{@code ClientAbortException: Broken pipe}）。
     *
     * <p>★ 2026-11-19 评审 P1-2：此前这条路径<b>完全没有告警</b> ——
     * 客户端断连的异常走的是兜底 {@link #handleException}，而那里<b>只 log.error、没有发布事件</b>。
     * 现场实测：近 24h 有 10 条 Broken pipe，而 {@code UPLOAD_FAILED} 告警只有 1 条
     * （那 1 条来自 multipart 解析失败）—— 断连场景的告警**全丢**。
     *
     * <p><b>为什么不能像其它分支那样写响应</b>：客户端已经断开，
     * 往 socket 写任何字节都必然再次抛 {@code Broken pipe}。
     * 现场日志里那条 {@code Failure in @ExceptionHandler ... Broken pipe} 就是这么来的 ——
     * 它有三重坏处：① <b>掩盖原始异常</b>（真正的原因被二次异常盖住）；
     * ② 处理器返回值序列化再次失败，堆栈噪音；③ 打断处理链。
     * 所以本方法<b>返回 void</b>（Spring 视作已处理，不再写 body）。
     *
     * <p><b>日志级别用 WARN 而非 ERROR</b>：客户端断连是设备端网络抖动的常态，
     * 不是系统故障 —— 记 ERROR 会污染错误日志（现场 7 天 1560 条 ERROR 里它占相当比例）。
     * 且按 deviceId 节流。
     */
    @ExceptionHandler(org.apache.catalina.connector.ClientAbortException.class)
    public void handleClientAbort(org.apache.catalina.connector.ClientAbortException e,
                                  javax.servlet.http.HttpServletRequest request) {
        String deviceId = request == null ? null : request.getHeader("X-Device-Id");
        if (LogThrottle.allow("client-abort:" + deviceId, CLIENT_ABORT_LOG_THROTTLE_MS)) {
            log.warn("客户端断开连接（响应未能送达）: deviceId={} reason={}", deviceId, e.getMessage());
        }
        // ★ 发布事件 → 落 UPLOAD_FAILED 告警（此前这条路径没有告警）
        publishUploadFailed(deviceId, "客户端断开连接: " + e.getMessage(), "ClientAbortException");
        // ★ 不写响应：客户端已断连，写了也必然失败（见方法注释）
    }

    /** 发布上传失败事件（发布失败不影响主流程 —— 原始异常已在 log.error 落盘） */
    private void publishUploadFailed(String deviceId, String reason, String errorType) {
        if (eventPublisher == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new com.wms.shared.common.event.UploadFailedEvent(deviceId, reason, errorType));
        } catch (Exception ex) {
            log.warn("发布上传失败告警事件异常（不影响上传响应）: {}", ex.getMessage());
        }
    }

    /**
     * 兜底：所有未捕获异常统一 ResultVO。
     * 安全异常必须原样重抛（见类注释），绝不能在这里落成 500。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ResultVO<Void>> handleException(Exception e) throws Exception {
        if (e instanceof AccessDeniedException || e instanceof AuthenticationException) {
            throw e; // 交回 ExceptionTranslationFilter → 401/403 语义
        }
        // ★ 2026-11-19 评审 P1-2：客户端断连可能被**包装**在别的异常里
        //   （例如 IOException 套着 ClientAbortException），
        //   此时上面的专用分支匹配不到 → 这里按 cause 链再判一次，
        //   走同样的"记 WARN + 发告警事件 + 不写响应"路径。
        if (isClientAbort(e)) {
            handleClientAbort(asClientAbort(e), null);
            return null;
        }
        log.error("未处理异常: {}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ResultVO.fail("系统异常，请稍后重试或联系管理员"));
    }

    /** 判断异常链里是否有客户端断连 */
    private boolean isClientAbort(Throwable e) {
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth < 10) {
            if (cur instanceof org.apache.catalina.connector.ClientAbortException) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    /** 从异常链里取出 ClientAbortException（isClientAbort 为 true 时必有） */
    private org.apache.catalina.connector.ClientAbortException asClientAbort(Throwable e) {
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth < 10) {
            if (cur instanceof org.apache.catalina.connector.ClientAbortException) {
                return (org.apache.catalina.connector.ClientAbortException) cur;
            }
            cur = cur.getCause();
            depth++;
        }
        return new org.apache.catalina.connector.ClientAbortException("客户端断开连接");
    }
}
