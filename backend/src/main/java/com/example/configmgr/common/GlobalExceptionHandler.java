package com.example.configmgr.common;

import com.example.configmgr.ai.form.FormOptionSourceUnavailableException;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.dao.DataIntegrityViolationException;

import java.nio.file.NoSuchFileException;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 全局异常出口。
 *
 * <p>
 * 两个契约（见 {@code ErrorCodes} / {@code ErrorBodyFactory}）：
 * <ol>
 * <li><b>错误响应必带 {@code code}</b>：带码异常用自己的码；无码的
 * {@code IllegalArgumentException/IllegalStateException} 按类型给稳定缺省码
 * （{@code ILLEGAL_ARGUMENT} / {@code ILLEGAL_STATE}），不再出现"只有中文 message、前端只能猜"的形态。</li>
 * <li><b>形状与语义不变</b>：只有请求 {@code Accept} 含 {@code application/problem+json} 时才回
 * RFC 9457；其余一律业务信封。字段形状不变（仅 {@code args} 是 NON_NULL），
 * 中文安全动态业务文案保留任务号、定义编码、字段编码等标识，独立 HTTP 状态文案不被错误码覆盖。</li>
 * </ol>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    private final ErrorBodyFactory bodyFactory;

    public GlobalExceptionHandler(ErrorBodyFactory bodyFactory) {
        this.bodyFactory = bodyFactory;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> handleIllegalArg(IllegalArgumentException e, HttpServletRequest request) {
        String message = e instanceof CodedException ? e.getMessage() : "请求参数不合法";
        return respond(HttpStatus.BAD_REQUEST, ErrorBodyFactory.codeOf(e, ErrorCodes.ILLEGAL_ARGUMENT),
                message, null, request);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<?> handleIllegalState(IllegalStateException e, HttpServletRequest request) {
        String message = e instanceof CodedException ? e.getMessage() : "请求无法完成，请稍后重试。";
        return respond(HttpStatus.BAD_REQUEST, ErrorBodyFactory.codeOf(e, ErrorCodes.ILLEGAL_STATE),
                message, null, request);
    }

    /**
     * AI 运行时基础设施不可用 ⇒ <b>503 + AI_REDIS_UNAVAILABLE</b>（I-2）。
     *
     * <p>必须排在 {@link #handleIllegalState} 之前由 Spring 按最具体类型选中；否则
     * {@link AiStateUnavailableException} 会被当成普通状态错误回 400，把 Redis 故障报成客户端错。
     * 用户面文案固定为可重试短句，原始异常只进日志。
     */
    @ExceptionHandler(AiStateUnavailableException.class)
    public ResponseEntity<?> handleAiStateUnavailable(AiStateUnavailableException e, HttpServletRequest request) {
        log.warn("AI runtime dependency unavailable uri={}",
                request == null ? null : request.getRequestURI(), e);
        return respond(HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_REDIS_UNAVAILABLE,
                "AI 服务暂不可用，请稍后重试。", null, request);
    }

    /**
     * 选项源已在读取边界记录安全日志；这里只映射稳定的 503 响应，不透出技术异常。
     */
    @ExceptionHandler(FormOptionSourceUnavailableException.class)
    public ResponseEntity<?> handleFormOptionSourceUnavailable(FormOptionSourceUnavailableException e,
                                                               HttpServletRequest request) {
        return respond(HttpStatus.SERVICE_UNAVAILABLE, e.getCode(), "选项暂不可用，请稍后重试。", null, request);
    }

    /**
     * 会话主版本错误：409（合法非当前版本）/ 503（锚点版本缺失、非整数或不可解析）。
     */
    @ExceptionHandler(AiConversationVersionException.class)
    public ResponseEntity<?> handleAiConversationVersion(AiConversationVersionException e, HttpServletRequest request) {
        return respond(e.httpStatus(), e.getCode(), e.getMessage(), null, request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<?> handleValidation(MethodArgumentNotValidException e, HttpServletRequest request) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .findFirst().orElse("参数校验失败");
        return respond(HttpStatus.BAD_REQUEST, ErrorCodes.VALIDATION_FAILED, msg, null, request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<?> handleConstraint(ConstraintViolationException e, HttpServletRequest request) {
        String msg = e.getConstraintViolations().stream()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .findFirst().orElse("参数校验失败");
        return respond(HttpStatus.BAD_REQUEST, ErrorCodes.VALIDATION_FAILED, msg, null, request);
    }

    /**
     * 请求体读不出来（畸形 JSON / 类型不匹配 / 空体）⇒ <b>400</b>。
     *
     * <p>
     * 没有专门 handler 时，它会被 {@link #handleGeneral} 兜成 {@code 500 INTERNAL_ERROR} —— 客户端把
     * "请求体写错了"读成"服务端炸了"（重试 / 告警 / 上报全指错方向）。口径与其它 400 一致：
     * 业务信封 {@code code+message}（{@code Accept} 含 {@code application/problem+json} 时切
     * RFC 9457）；码复用既有 {@link ErrorCodes#BAD_REQUEST}（不新增码 ⇒ 前端镜像与 messages 键集不动）；
     * zh 保留本条安全原文，en 走 {@code messages_en} 的 {@code error.BAD_REQUEST} 兜底。
     *
     * <p>
     * 不回显 Jackson 的解析细节：那是英文技术栈文本，对终端用户无意义（需要细节时看 DEBUG 日志）。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> handleUnreadableBody(HttpMessageNotReadableException e, HttpServletRequest request) {
        if (log.isDebugEnabled()) {
            log.debug("Unreadable request body (malformed JSON, type mismatch, or empty) uri={}",
                    request == null ? null : request.getRequestURI(), e);
        }
        return respond(HttpStatus.BAD_REQUEST, ErrorCodes.BAD_REQUEST, "请求体格式不合法", null, request);
    }

    /**
     * 异常族的一条映射：HTTP 状态 + 稳定码 + 中文安全原文（en 由 {@code messages_en} 按码兜底）。
     */
    private record WebFamily(HttpStatus status, String code, String zhMessage) {
    }

    /**
     * 异常族映射表（<b>唯一事实源</b>）：运行时按"最具体的父类"命中，故只需登记族根，
     * 子类自动归族（例：{@code MethodArgumentTypeMismatchException} → {@code TypeMismatchException} 族）。
     *
     * <p>
     * 码值口径：<b>不新增码</b> —— 新增码要三方对账（{@code ErrorCodes} + {@code messages_zh/en} +
     * 前端 {@code types/api.ts} 镜像）。故 4xx 复用 {@link ErrorCodes#BAD_REQUEST}，
     * 404 复用 {@link ErrorCodes#RESOURCE_NOT_FOUND}；<b>状态码本身</b>才是客户端分流依据。
     */
    private static final Map<Class<? extends Throwable>, WebFamily> WEB_FAMILIES = webFamilies();

    /**
     * {@link ResponseStatusException} 的独立 HTTP 状态文案，不被业务错误码覆盖，也不透出原始 reason。
     */
    private record StatusMessage(String zh, String en) {
    }

    private static final Map<HttpStatus, StatusMessage> STATUS_MESSAGES = Map.of(
            HttpStatus.BAD_REQUEST, new StatusMessage("请求无法完成", "The request could not be completed"),
            HttpStatus.NOT_FOUND, new StatusMessage("请求的资源不存在", "The requested resource was not found"),
            HttpStatus.CONFLICT, new StatusMessage("请求与当前状态冲突", "The request conflicts with the current state"),
            HttpStatus.TOO_MANY_REQUESTS,
            new StatusMessage("请求过于频繁，请稍后再试", "Too many requests; please retry later"),
            HttpStatus.SERVICE_UNAVAILABLE,
            new StatusMessage("服务暂不可用，请稍后重试", "Service is temporarily unavailable; please retry later"));

    private static String statusMessage(HttpStatus status, String language) {
        StatusMessage message = STATUS_MESSAGES.get(status);
        if (message == null) {
            return ErrorBodyFactory.isChinese(language)
                    ? "请求无法完成" : "The request could not be completed";
        }
        return ErrorBodyFactory.isChinese(language) ? message.zh() : message.en();
    }

    private static Map<Class<? extends Throwable>, WebFamily> webFamilies() {
        Map<Class<? extends Throwable>, WebFamily> families = new LinkedHashMap<>();
        // 400 族：请求形状不对（不是服务端故障）
        families.put(ServletRequestBindingException.class,
                new WebFamily(HttpStatus.BAD_REQUEST, ErrorCodes.BAD_REQUEST, "缺少必需的请求参数"));
        families.put(MissingServletRequestPartException.class,
                new WebFamily(HttpStatus.BAD_REQUEST, ErrorCodes.BAD_REQUEST, "缺少必需的上传文件"));
        families.put(TypeMismatchException.class,
                new WebFamily(HttpStatus.BAD_REQUEST, ErrorCodes.BAD_REQUEST, "请求参数类型不匹配"));
        families.put(MultipartException.class,
                new WebFamily(HttpStatus.BAD_REQUEST, ErrorCodes.BAD_REQUEST, "上传请求格式不合法"));
        families.put(MaxUploadSizeExceededException.class,
                new WebFamily(HttpStatus.PAYLOAD_TOO_LARGE, ErrorCodes.BAD_REQUEST, "上传文件超出大小上限"));
        // 404 族
        families.put(NoResourceFoundException.class,
                new WebFamily(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND, "请求的资源不存在"));
        families.put(NoHandlerFoundException.class,
                new WebFamily(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND, "请求的资源不存在"));
        // 405 / 415 / 406 族
        families.put(HttpRequestMethodNotSupportedException.class,
                new WebFamily(HttpStatus.METHOD_NOT_ALLOWED, ErrorCodes.BAD_REQUEST, "该接口不支持此请求方法"));
        families.put(HttpMediaTypeNotSupportedException.class,
                new WebFamily(HttpStatus.UNSUPPORTED_MEDIA_TYPE, ErrorCodes.BAD_REQUEST, "请求内容类型不受支持"));
        families.put(HttpMediaTypeNotAcceptableException.class,
                new WebFamily(HttpStatus.NOT_ACCEPTABLE, ErrorCodes.BAD_REQUEST, "无法生成客户端可接受的响应格式"));
        // 显式覆盖父族：@PathVariable 名字写错是服务端映射缺陷（500），不是客户端 400
        families.put(MissingPathVariableException.class,
                new WebFamily(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL_ERROR, "服务器内部错误"));
        // 显式覆盖父族：bean 属性没有可用的转换器 = 服务端配置缺陷（500），不是客户端参数错
        families.put(ConversionNotSupportedException.class,
                new WebFamily(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL_ERROR, "服务器内部错误"));
        // 显式状态异常：状态由异常自带，响应文案统一按状态安全映射
        families.put(ResponseStatusException.class,
                new WebFamily(HttpStatus.BAD_REQUEST, ErrorCodes.BAD_REQUEST, "请求无法完成"));
        return Collections.unmodifiableMap(families);
    }

    /**
     * Spring MVC 内建异常族按族收口（400 / 404 / 405 / 406 / 413 / 415）。
     *
     * <p>
     * 这些异常没有专门 handler 时会全部落 {@link #handleGeneral} 变成 {@code 500 INTERNAL_ERROR}
     * —— 同一族（"状态码被吃掉"）：客户端把"参数发错了 / 方法用错了"读成"服务端炸了"。
     *
     * <p>
     * 修法：一条 handler + 一张映射表（见 {@link #WEB_FAMILIES}），按运行时类型向上找最近的族，
     * 不按异常逐个补 handler；未知异常仍由 {@link #handleGeneral} 兜 500（表不得吞未知异常）。
     *
     * <p>
     * 两个边界：<b>①</b> 406 只回状态不回体 —— 客户端已声明不接受该响应形态，再写 JSON 体会二次触发协商失败；
     * <b>②</b> 已开流的响应（SSE）不写体，与 {@link #handleGeneral} 同口径。
     */
    @ExceptionHandler({
            ServletRequestBindingException.class,
            MissingServletRequestPartException.class,
            TypeMismatchException.class,
            MultipartException.class,
            NoHandlerFoundException.class,
            NoResourceFoundException.class,
            HttpRequestMethodNotSupportedException.class,
            HttpMediaTypeNotSupportedException.class,
            HttpMediaTypeNotAcceptableException.class,
            ResponseStatusException.class
    })
    public ResponseEntity<?> handleWebFamily(Exception e, HttpServletRequest request, HttpServletResponse response) {
        try (RequestContextUtils.SafeCloseable ignored = RequestLocaleAdapter.openLocaleContext()) {
            if (isStreamingResponse(response)) {
                log.warn("Web exception on SSE response, JSON body skipped uri={}",
                        request == null ? null : request.getRequestURI(), e);
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
            }
            WebFamily family = familyOf(e);
            if (family == null) {
                return handleGeneral(e, request, response);
            }
            HttpStatus status = family.status();
            String code = family.code();
            String message = family.zhMessage();
            boolean localizeByCode = true;
            if (e instanceof ResponseStatusException statusException) {
                HttpStatus resolved = HttpStatus.resolve(statusException.getStatusCode().value());
                status = ObjectUtils.getIfNull(resolved, HttpStatus.INTERNAL_SERVER_ERROR);
                code = codeOfStatus(status);
                message = statusMessage(status, RequestContextUtils.currentLocale());
                localizeByCode = false;
            }
            HttpHeaders headers = headersOf(e);
            if (log.isDebugEnabled()) {
                log.debug("Web exception mapped uri={} type={} status={} code={}",
                        request == null ? null : request.getRequestURI(), e.getClass().getSimpleName(),
                        status.value(), code, e);
            }
            if (status == HttpStatus.NOT_ACCEPTABLE) {
                // 不能再写 JSON 体（客户端不接受），否则二次协商失败
                return ResponseEntity.status(status).headers(headers).build();
            }
            return respondInLocale(status, code, message, null, request, headers, localizeByCode);
        }
    }

    /**
     * 按运行时类型向上找最近的族；表外异常返回 {@code null}（交回兜底 500）。
     */
    private static WebFamily familyOf(Throwable error) {
        for (Class<?> type = error.getClass(); type != null && Throwable.class.isAssignableFrom(type);
             type = type.getSuperclass()) {
            WebFamily family = WEB_FAMILIES.get(type);
            if (family != null) {
                return family;
            }
        }
        return null;
    }

    /**
     * {@link ResponseStatusException} 的状态 → 稳定码（只认已登记的码，不新增）。
     */
    private static String codeOfStatus(HttpStatus status) {
        if (status == HttpStatus.NOT_FOUND) {
            return ErrorCodes.RESOURCE_NOT_FOUND;
        }
        if (status == HttpStatus.TOO_MANY_REQUESTS) {
            return ErrorCodes.RATE_LIMITED;
        }
        return status.is4xxClientError() ? ErrorCodes.BAD_REQUEST : ErrorCodes.INTERNAL_ERROR;
    }

    /**
     * Spring 的 {@link ErrorResponse} 自带响应头（405 的 {@code Allow}、415 的 {@code Accept}），照搬。
     */
    private static HttpHeaders headersOf(Exception error) {
        if (error instanceof ErrorResponse response && response.getHeaders() != null) {
            return response.getHeaders();
        }
        return HttpHeaders.EMPTY;
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<?> handleNotFound(ResourceNotFoundException e, HttpServletRequest request) {
        return respond(HttpStatus.NOT_FOUND, e.getCode(), e.getMessage(), null, request);
    }

    /**
     * 物理文件缺失按资源不存在返回，不暴露物理路径或异常原文。
     */
    @ExceptionHandler(NoSuchFileException.class)
    public ResponseEntity<?> handleNoSuchFile(NoSuchFileException e, HttpServletRequest request) {
        return respond(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND, "请求的资源不存在", null, request);
    }

    /**
     * 业务冲突 → 409 + 机器可读错误码（ADR-8 W1 边界：取消已终态作业返回 409 JOB_ALREADY_FINAL）。
     */
    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<?> handleConflict(ConflictException e, HttpServletRequest request) {
        return respond(HttpStatus.CONFLICT, e.getCode(), e.getMessage(), null, request);
    }

    /**
     * 子表 FK 冲突（典型：任务/作业被并发删除后插入子行）从 500 收敛为 409 业务冲突。
     *
     * <p>只识别外键约束违反（H2 SQLState 23506 / MySQL 1452）；唯一键、非空等其它完整性异常
     * 仍按 500 处理，避免把“代码写错”误报成“资源被删”。
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> handleDataIntegrity(DataIntegrityViolationException e, HttpServletRequest request) {
        if (isForeignKeyViolation(e)) {
            log.warn("Foreign-key integrity violation mapped to 409 uri={}",
                    request == null ? null : request.getRequestURI(), e);
            return respond(HttpStatus.CONFLICT, ErrorCodes.ILLEGAL_STATE,
                    "关联的任务或作业已被删除/正在变更，请刷新后重试", null, request);
        }
        log.error("Unclassified data integrity violation", e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL_ERROR,
                "服务器内部错误", null, request);
    }

    private static boolean isForeignKeyViolation(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                int code = sql.getErrorCode();
                String message = StringUtils.lowerCase(StringUtils.defaultString(sql.getMessage()), Locale.ROOT);
                if (Strings.CS.equals("23506", state) || code == 1452
                        || Strings.CS.contains(message, "referential integrity")
                        || Strings.CS.contains(message, "foreign key")) {
                    return true;
                }
            }
        }
        return false;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handleGeneral(Exception e, HttpServletRequest request,
                                           HttpServletResponse response) {
        // Q8②：SSE 响应的内容类型在开流时已被固定为 text/event-stream（帧正在写）。这类请求上
        // 冒出来的异常（典型：客户端断开后写帧）若再以 ApiResponse(JSON) 写回，必然会抛
        // HttpMessageNotWritableException: No converter for [... ApiResponse] with preset
        // Content-Type 'text/event-stream' —— 除了把日志刷成噪音，什么也送达不了客户端
        // （连接已断）。故识别出来只记日志、不写体。
        if (isStreamingResponse(response)) {
            log.warn("Unhandled exception on SSE response, JSON body skipped uri={}",
                    request == null ? null : request.getRequestURI(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
        // 用户 message 固定短句；异常原文只进日志。
        log.error("Unhandled exception", e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL_ERROR,
                "服务器内部错误，请稍后重试。", null, request);
    }

    /**
     * 统一出口：内容协商（problem+json vs 信封）+ locale（请求线程锁定，**不在池线程读**）。
     */
    private ResponseEntity<?> respond(HttpStatus status, String code, String message,
                                      Map<String, Object> args, HttpServletRequest request) {
        return respond(status, code, message, args, request, HttpHeaders.EMPTY);
    }

    /**
     * 同上，额外带上响应头（405 的 {@code Allow}、415 的 {@code Accept} 等协议头照搬）。
     */
    private ResponseEntity<?> respond(HttpStatus status, String code, String message,
                                      Map<String, Object> args, HttpServletRequest request, HttpHeaders headers) {
        return respond(status, code, message, args, request, headers, true);
    }

    /**
     * 同上；独立状态文案可绕过码级本地化，但状态、错误码、响应头和响应形状保持原路径。
     */
    private ResponseEntity<?> respond(HttpStatus status, String code, String message,
                                      Map<String, Object> args, HttpServletRequest request, HttpHeaders headers, boolean localizeByCode) {
        try (RequestContextUtils.SafeCloseable ignored = RequestLocaleAdapter.openLocaleContext()) {
            return respondInLocale(status, code, message, args, request, headers, localizeByCode);
        }
    }

    private ResponseEntity<?> respondInLocale(HttpStatus status, String code, String message,
                                              Map<String, Object> args, HttpServletRequest request, HttpHeaders headers,
                                              boolean localizeByCode) {
        String language = RequestContextUtils.currentLocale();
        if (isProblemJsonWanted(request)) {
            ProblemDetail problem = bodyFactory.problem(code, status, message, args,
                    request == null ? null : request.getRequestURI(), language, localizeByCode);
            return ResponseEntity.status(status)
                    .headers(headers)
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem);
        }
        ApiResponse<Object> body = bodyFactory.envelope(code, message, args, language, localizeByCode);
        return ResponseEntity.status(status).headers(headers).body(body);
    }

    /**
     * `Accept` 含 `application/problem+json` 才切 RFC 9457 形态（默认形态零变化）。
     */
    private static boolean isProblemJsonWanted(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String accept = request.getHeader("Accept");
        return accept != null && Strings.CS.contains(StringUtils.lowerCase(accept, Locale.ROOT),
                MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    }

    /**
     * 该响应是否已经"只能写流、不能再写 JSON 体"（内容类型已固定为 text/event-stream 或已提交）。
     */
    private static boolean isStreamingResponse(HttpServletResponse response) {
        if (response == null) {
            return false;
        }
        String contentType = response.getContentType();
        return response.isCommitted()
                || (contentType != null && Strings.CS.startsWith(contentType, MediaType.TEXT_EVENT_STREAM_VALUE));
    }
}
