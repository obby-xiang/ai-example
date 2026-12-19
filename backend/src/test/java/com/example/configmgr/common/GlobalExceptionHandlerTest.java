package com.example.configmgr.common;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.LocaleResolver;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * M3-2 / M3-3 / D5 / D7：错误响应形态与码。
 *
 * <p>
 * 证红证据（施工前）：{@code IllegalArgumentException} 走 {@code ApiResponse.error(message)} ⇒
 * 响应体 {@code code == null}；{@code Accept: application/problem+json} 仍是信封 ⇒ 本文件的
 * problem+json 与 en 断言都会红。
 */
class GlobalExceptionHandlerTest {

    private final ResourceBundleMessageSource messageSource = messageSource();

    private final GlobalExceptionHandler handler = handlerWithMessages();

    private GlobalExceptionHandler handlerWithMessages() {
        var factory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        factory.registerSingleton(org.springframework.context.MessageSource.class.getName(), messageSource);
        return new GlobalExceptionHandler(new ErrorBodyFactory(factory.getBeanProvider(
                org.springframework.context.MessageSource.class)));
    }

    private static ResourceBundleMessageSource messageSource() {
        ResourceBundleMessageSource source = new ResourceBundleMessageSource();
        source.setBasename("messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        return source;
    }

    private final Locale originalDefaultLocale = Locale.getDefault();

    @AfterEach
    void resetLocale() {
        LocaleContextHolder.resetLocaleContext();
        Locale.setDefault(originalDefaultLocale);
    }

    /**
     * CI 回归：Ubuntu 的 JVM 默认 locale 是 en-US，本机是 zh-CN（见 run 39613094682 的 5 红）。
     * 无 `Accept-Language` 头 = 默认 zh（S6 口径），不得因 JVM 默认 locale 漂成英文。
     */
    @Test
    void jvmDefaultLocaleDoesNotLeakIntoErrorMessages() {
        Locale.setDefault(Locale.ENGLISH);
        LocaleContextHolder.resetLocaleContext();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/x");
        assertNull(request.getHeader("Accept-Language"), "本用例的前提：无 Accept-Language 头");
        Locale resolved = new WebI18nConfig().localeResolver().resolveLocale(request);
        assertEquals(Locale.SIMPLIFIED_CHINESE, resolved, "无头请求由生产 resolver 固定解析为 zh-CN");
        LocaleContextHolder.setLocale(resolved);

        ResponseEntity<?> response = handlerWithMessages().handleIllegalArg(
                new IllegalArgumentException("字段编码不能为空"), request);
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals("请求参数不合法", body.getMessage(),
                "无 Accept-Language 时默认 zh，不得随 JVM 默认 locale 取 en");

        ResponseEntity<?> conflict = handlerWithMessages().handleConflict(
                new ConflictException(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态"), request);
        ApiResponse<?> conflictBody = assertInstanceOf(ApiResponse.class, conflict.getBody());
        assertEquals("任务 #7 已终态", conflictBody.getMessage());
    }

    @Test
    void plainIllegalArgumentStillCarriesStableCode() {
        ResponseEntity<?> response = handler.handleIllegalArg(new IllegalArgumentException("字段编码不能为空"), null);
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals(400, response.getStatusCode().value());
        assertEquals(ErrorCodes.ILLEGAL_ARGUMENT, body.getCode(), "无码异常必须落到类型缺省码");
        assertEquals("请求参数不合法", body.getMessage(), "无码异常只回通用安全中文");
    }

    @Test
    void plainIllegalStateCarriesStableCode() {
        ResponseEntity<?> response = handler.handleIllegalState(new IllegalStateException("状态不允许"), new MockHttpServletRequest());
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals(ErrorCodes.ILLEGAL_STATE, body.getCode());
        assertEquals("请求无法完成，请稍后重试。", body.getMessage());
    }

    @Test
    void codedExceptionKeepsItsOwnCodeAndType() {
        IllegalArgumentException error = new CodedIllegalArgumentException(
                ErrorCodes.STEP_NOT_IN_SEQUENCE, "目标步骤不在该任务类型的步骤序列内：PUBLISH");
        ResponseEntity<?> response = handler.handleIllegalArg(error, null);
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals(ErrorCodes.STEP_NOT_IN_SEQUENCE, body.getCode());
        assertEquals("目标步骤不在该任务类型的步骤序列内：PUBLISH", body.getMessage());
        // is-a 关系不变：既有按 IllegalArgumentException 分支的调用方零改动
        assertInstanceOf(IllegalArgumentException.class, error);
    }

    /**
     * 英文技术异常消息不得作为中文用户文案：带码异常的 fallback 改为按码取 messages_zh。
     */
    @Test
    void codedTechnicalMessagesAreNotExposedToChineseClients() {
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);

        ResponseEntity<?> argument = handlerWithMessages().handleIllegalArg(
                new CodedIllegalArgumentException(ErrorCodes.LEASE_KEY_INVALID,
                        "taskId must be > 0 (actual=-1)"),
                new MockHttpServletRequest("GET", "/api/x"));
        ApiResponse<?> argumentBody = assertInstanceOf(ApiResponse.class, argument.getBody());
        assertEquals(ErrorCodes.LEASE_KEY_INVALID, argumentBody.getCode());
        assertEquals("租约键参数非法", argumentBody.getMessage());

        ResponseEntity<?> conflict = handlerWithMessages().handleConflict(
                new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                        "Task #1 already has job #2 in flight"),
                new MockHttpServletRequest("POST", "/api/jobs"));
        ApiResponse<?> conflictBody = assertInstanceOf(ApiResponse.class, conflict.getBody());
        assertEquals(ErrorCodes.JOB_ALREADY_RUNNING, conflictBody.getCode());
        assertEquals("作业已在运行", conflictBody.getMessage());

        ResponseEntity<?> notFound = handlerWithMessages().handleNotFound(
                new ResourceNotFoundException("Task not found: 7"),
                new MockHttpServletRequest("GET", "/api/tasks/7"));
        ApiResponse<?> notFoundBody = assertInstanceOf(ApiResponse.class, notFound.getBody());
        assertEquals(ErrorCodes.RESOURCE_NOT_FOUND, notFoundBody.getCode());
        assertEquals("资源不存在", notFoundBody.getMessage());
    }

    /**
     * 响应体持有调用方参数的独立副本：构造后再改入参不得改变已返回的错误体。
     */
    @Test
    void envelopeCopiesArgsBeforeReturningTheBody() {
        var factory = new ErrorBodyFactory(new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(org.springframework.context.MessageSource.class));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("taskId", 7);

        ApiResponse<Object> body = factory.envelope(ErrorCodes.TASK_FINALIZED, "任务已终态", args,
                "ZH");

        args.put("taskId", 8);
        assertEquals(7, body.getArgs().get("taskId"));
    }

    /**
     * 第 3 步：错误体工厂只接受显式字符串语言；ZH/EN 归一后映射到 messages_zh / messages_en，
     * 不读取 LocaleContextHolder 或 JVM 默认语言。
     */
    @Test
    void errorBodyFactoryUsesExplicitStringLanguageAndIgnoresJvmLocale() {
        Locale.setDefault(Locale.ENGLISH);
        LocaleContextHolder.resetLocaleContext();
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton(org.springframework.context.MessageSource.class.getName(), this.messageSource);
        var factory = new ErrorBodyFactory(beans.getBeanProvider(org.springframework.context.MessageSource.class));

        assertEquals("任务 #7 已终态",
                factory.message(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态", "ZH"));
        assertEquals("任务 #7 已终态",
                factory.message(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态", "zh-CN"));
        assertEquals("The task is finalized and can no longer change",
                factory.message(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态", "EN"));
        assertEquals("The task is finalized and can no longer change",
                factory.message(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态", "en-US"));
        assertEquals("任务 #7 已终态",
                factory.message(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态", "de-DE"));

        ApiResponse<Object> envelope = factory.envelope(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态",
                Map.of(), "en-US");
        assertEquals("The task is finalized and can no longer change", envelope.getMessage());
        ProblemDetail problem = factory.problem(ErrorCodes.TASK_FINALIZED, HttpStatus.CONFLICT,
                "任务 #7 已终态", null, "/api/definitions", "ZH");
        assertEquals("任务 #7 已终态", problem.getDetail());
    }

    /**
     * 现行契约：普通信封不再有 traceId 字段；即使请求手工带上该属性也不得回填。
     *
     * <p>保留原有的 args 断言，并把"字段不存在"固定在序列化结果上，防止未来重新加回 traceId 而测试仍绿。
     */
    @Test
    void envelopeOmitsTraceIdEvenWhenRequestCarriesIt() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/x");
        request.addHeader("Accept", MediaType.APPLICATION_JSON_VALUE);
        request.setAttribute("traceId", "trace-1");

        ResponseEntity<?> response = handler.handleIllegalArg(new IllegalArgumentException("普通错误"), request);
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertNull(body.getArgs(), "没有参数时不得塞空键");
        assertEquals(400, response.getStatusCode().value());

        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(body));
        assertFalse(json.has("traceId"), "请求手工带 traceId 属性时，普通信封也不得出现该字段");
        assertEquals("请求参数不合法", json.path("message").asText());
        assertFalse(json.has("args"), "没有参数时序列化结果不得出现 args 键");
    }

    /**
     * problem+json 同样不得出现 traceId：即使请求手工带该属性，properties 与序列化结果都不得包含。
     */
    @Test
    void problemJsonNegotiationOnlyWhenAccepted() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/definitions");
        request.addHeader("Accept", MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        request.setAttribute("traceId", "trace-1");

        ResponseEntity<?> response = handlerWithMessages().handleConflict(
                new ConflictException(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态"), request);
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, response.getHeaders().getContentType());
        ProblemDetail problem = assertInstanceOf(ProblemDetail.class, response.getBody());
        assertEquals(409, problem.getStatus());
        assertEquals("urn:cfg:error:TASK_FINALIZED", problem.getType().toString());
        assertEquals("任务 #7 已终态", problem.getDetail());
        assertEquals(ErrorCodes.TASK_FINALIZED, problem.getProperties().get("code"));
        assertFalse(problem.getProperties().containsKey("traceId"), "problem properties 不得出现 traceId");

        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(problem));
        assertFalse(json.has("traceId"), "problem+json 序列化结果不得出现 traceId");
    }

    @Test
    void defaultShapeStaysEnvelope() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/definitions");
        request.addHeader("Accept", MediaType.APPLICATION_JSON_VALUE);
        ResponseEntity<?> response = handlerWithMessages().handleConflict(
                new ConflictException(ErrorCodes.TASK_FINALIZED, "任务 #7 已终态"), request);
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals(ErrorCodes.TASK_FINALIZED, body.getCode());
        assertEquals("任务 #7 已终态", body.getMessage());
    }

    @Test
    void englishLocaleTakesMessagesEn() {
        LocaleContextHolder.setLocale(Locale.US);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/x");
        ResponseEntity<?> response = handlerWithMessages().handleIllegalArg(
                new IllegalArgumentException("字段编码不能为空"), request);
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals(ErrorCodes.ILLEGAL_ARGUMENT, body.getCode());
        assertEquals("Invalid argument", body.getMessage(), "en 下取 messages_en，绝不回显裸 key");
    }

    @Test
    void chineseLocaleKeepsCodedOriginalTextEvenWhenMessagesHasKey() {
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        ResponseEntity<?> response = handlerWithMessages().handleIllegalArg(
                new CodedIllegalArgumentException(ErrorCodes.STEP_NOT_IN_SEQUENCE,
                        "目标步骤不在该任务类型的步骤序列内：PUBLISH"),
                new MockHttpServletRequest("GET", "/api/x"));
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals("目标步骤不在该任务类型的步骤序列内：PUBLISH", body.getMessage(),
                "zh 保留含中文的调用方安全动态文案（E2E 逐字不变）");
    }

    @Test
    void localeResolverDefaultsToChinese() {
        LocaleResolver resolver = new WebI18nConfig().localeResolver();
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertEquals(Locale.SIMPLIFIED_CHINESE, resolver.resolveLocale(request));

        MockHttpServletRequest english = new MockHttpServletRequest();
        english.addHeader("Accept-Language", "en-US");
        assertEquals(Locale.US, resolver.resolveLocale(english));

        MockHttpServletRequest traditional = new MockHttpServletRequest();
        traditional.addHeader("Accept-Language", "zh-TW");
        Locale resolved = resolver.resolveLocale(traditional);
        assertEquals("zh", resolved.getLanguage(), "zh-TW 应回落 messages_zh 链");
    }

    @Test
    void foreignKeyViolationMapsTo409BusinessConflict() {
        DataIntegrityViolationException error = new DataIntegrityViolationException(
                "could not execute statement",
                new SQLException("Referential integrity constraint violation", "23506", 23506));

        ResponseEntity<?> response = handlerWithMessages().handleDataIntegrity(
                error, new MockHttpServletRequest("POST", "/api/tasks/1/files/upload"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals(ErrorCodes.ILLEGAL_STATE, body.getCode());
        assertNotNull(body.getMessage());
    }

    @Test
    void nonForeignKeyIntegrityViolationStays500() {
        DataIntegrityViolationException error = new DataIntegrityViolationException(
                "could not execute statement",
                new SQLException("Unique index or primary key violation", "23505", 23505));

        ResponseEntity<?> response = handlerWithMessages().handleDataIntegrity(
                error, new MockHttpServletRequest("POST", "/api/tasks/1/files/upload"));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals(ErrorCodes.INTERNAL_ERROR, body.getCode());
    }

    @Test
    void unknownCodeFallsBackToCallerMessage() {
        LocaleContextHolder.setLocale(Locale.US);
        ResponseEntity<?> response = handlerWithMessages().handleConflict(
                new ConflictException("NOT_REGISTERED_CODE", "自定义冲突文案"), new MockHttpServletRequest("GET", "/api/x"));
        ApiResponse<?> body = assertInstanceOf(ApiResponse.class, response.getBody());
        assertEquals("自定义冲突文案", body.getMessage());
        assertNotNull(body.getCode());
        assertTrueNoBareKey(body.getMessage());
    }

    private static void assertTrueNoBareKey(String message) {
        if (message != null && message.startsWith("error.")) {
            throw new AssertionError("不得回显裸 key：" + message);
        }
    }

    /** 头畸形 / 空白 / 不支持的语言，一律 zh-CN——不得经 `request.getLocale()` 退到 JVM 默认 locale。 */
    @Test
    void localeResolverFallsBackToChineseWhenHeaderUnusable() {
        LocaleResolver resolver = new WebI18nConfig().localeResolver();

        MockHttpServletRequest malformed = new MockHttpServletRequest();
        malformed.addHeader("Accept-Language", "en_US;;q=x");
        assertEquals(Locale.SIMPLIFIED_CHINESE, resolver.resolveLocale(malformed), "畸形头回落 zh");

        MockHttpServletRequest blank = new MockHttpServletRequest();
        blank.addHeader("Accept-Language", " ");
        assertEquals(Locale.SIMPLIFIED_CHINESE, resolver.resolveLocale(blank), "空白头回落 zh");

        MockHttpServletRequest unsupported = new MockHttpServletRequest();
        unsupported.addHeader("Accept-Language", "de-DE");
        assertEquals(Locale.SIMPLIFIED_CHINESE, resolver.resolveLocale(unsupported), "不支持的语言回落 zh");
    }

    @Test
    void allCodesHaveChineseAndEnglishText() {
        for (String code : ErrorCodes.ALL) {
            String zh = messageSource.getMessage(ErrorBodyFactory.KEY_PREFIX + code, null, Locale.SIMPLIFIED_CHINESE);
            String en = messageSource.getMessage(ErrorBodyFactory.KEY_PREFIX + code, null, Locale.US);
            assertNotNull(zh, "缺 zh 文案：" + code);
            assertNotNull(en, "缺 en 文案：" + code);
            if (List.of(zh, en).isEmpty()) {
                throw new AssertionError("空文案：" + code);
            }
        }
    }
}
