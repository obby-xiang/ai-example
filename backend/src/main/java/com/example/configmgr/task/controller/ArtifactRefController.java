package com.example.configmgr.task.controller;

import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.task.service.ArtifactRefResolver;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 会话业务产物引用的生产入口：注册已有 TaskFile 到会话，并按引用解析返回已校验产物。
 *
 * <p>注册与取回都经 {@link ArtifactRefResolver} 完成会话 owner、TaskFile→Task 业务 owner、
 * version、sha256 与 size 校验；引用/产物失效统一 404 {@code RESOURCE_NOT_FOUND}，会话过期/
 * 已销毁统一 410 {@code SESSION_EXPIRED}，会话清理中统一 409 {@code ILLEGAL_STATE}。
 */
@Slf4j
@RestController
@RequestMapping("/api/ai/conversations/{conversationId}/artifacts")
@RequiredArgsConstructor
public class ArtifactRefController {

    private static final String GONE_MESSAGE = "产物引用不存在或已失效，不可再取";

    private static final String NOT_FOUND_MESSAGE = "资源不存在";

    private final ArtifactRefResolver artifactRefResolver;

    private final ConversationFactStore conversationFactStore;

    /**
     * 将当前 owner 已有的 TaskFile 登记为会话产物引用。
     */
    @PostMapping
    public ResponseEntity<?> register(@PathVariable String conversationId,
                                      @RequestBody(required = false) RegisterArtifactRequest request) {
        if (StringUtils.isBlank(conversationId) || request == null || request.taskFileId() == null
                || request.taskFileId() <= 0L) {
            return badRequest("taskFileId must be positive");
        }
        if (request.expectedEpoch() != null && request.expectedEpoch() <= 0L) {
            return badRequest("expectedEpoch must be positive");
        }
        try {
            long epoch;
            if (request.expectedEpoch() != null) {
                ConversationFactStore.OwnerAccess access =
                        this.conversationFactStore.ownerAccess(conversationId);
                if (access != ConversationFactStore.OwnerAccess.OWNED) {
                    return accessFailure(access);
                }
                epoch = request.expectedEpoch();
            } else {
                epoch = this.conversationFactStore.currentEpochGuarded(conversationId);
            }
            ArtifactRef ref = this.artifactRefResolver.register(conversationId, request.taskFileId(), epoch);
            return ResponseEntity.ok(ApiResponse.ok(ref));
        } catch (ResourceNotFoundException ex) {
            log.warn("artifact registration rejected conversationId={} taskFileId={}",
                    conversationId, request.taskFileId(), ex);
            return error(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND, NOT_FOUND_MESSAGE);
        } catch (FactAccessException ex) {
            return factFailure(conversationId, ex);
        }
    }

    /**
     * 按会话引用取回产物字节；引用缺失、产物缺失、hash/version/size 不符均为正常失效。
     */
    @GetMapping("/{artifactId}")
    public ResponseEntity<?> retrieve(@PathVariable String conversationId,
                                      @PathVariable String artifactId,
                                      @RequestParam("version") long version) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(artifactId) || version <= 0L) {
            return badRequest("artifactId and positive version are required");
        }
        ArtifactRefResolver.Result result;
        try {
            result = this.artifactRefResolver.resolve(conversationId, artifactId, version);
        } catch (FactAccessException ex) {
            return factFailure(conversationId, ex);
        }
        if (result instanceof ArtifactRefResolver.Gone) {
            return error(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND, GONE_MESSAGE);
        }
        ArtifactRefResolver.Resolved resolved = (ArtifactRefResolver.Resolved) result;
        ArtifactRef ref = resolved.artifactRef();
        String encodedName = URLEncoder.encode(ref.name(), StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encodedName)
                .header("X-Artifact-Version", String.valueOf(ref.version()))
                .header("X-Artifact-Sha256", StringUtils.defaultString(ref.sha256()))
                .contentType(MediaType.parseMediaType(ref.mime()))
                .body(resolved.content());
    }

    private static ResponseEntity<ApiResponse<Object>> accessFailure(
            ConversationFactStore.OwnerAccess access) {
        return switch (access) {
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND, NOT_FOUND_MESSAGE);
            case EXPIRED -> error(HttpStatus.GONE, ErrorCodes.SESSION_EXPIRED, "本次对话已过期，产物引用不可再取");
            case PURGING -> error(HttpStatus.CONFLICT, ErrorCodes.ILLEGAL_STATE, "会话正在清理，请稍后重试");
            case OWNED -> throw new IllegalStateException("OWNED has no access failure");
        };
    }

    private ResponseEntity<ApiResponse<Object>> factFailure(String conversationId, FactAccessException ex) {
        log.warn("artifact request rejected by conversation facts conversationId={} reason={}",
                conversationId, ex.reason(), ex);
        return switch (ex.reason()) {
            case NOT_FOUND, UNAUTHORIZED ->
                    error(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND, NOT_FOUND_MESSAGE);
            case EXPIRED -> error(HttpStatus.GONE, ErrorCodes.SESSION_EXPIRED,
                    "本次对话已过期，产物引用不可再取");
            case PURGING -> error(HttpStatus.CONFLICT, ErrorCodes.ILLEGAL_STATE,
                    "会话正在清理，请稍后重试");
            case STALE_EPOCH, CONFLICT, VERSION_MISMATCH, STALE_CARD ->
                    error(HttpStatus.CONFLICT, ErrorCodes.ILLEGAL_STATE, "产物引用状态已变化，请刷新后重试");
            case SCHEMA_UNSUPPORTED -> error(HttpStatus.SERVICE_UNAVAILABLE,
                    ErrorCodes.AI_REDIS_UNAVAILABLE, "AI 服务暂不可用，请稍后重试。");
        };
    }

    private static ResponseEntity<ApiResponse<Object>> badRequest(String message) {
        return error(HttpStatus.BAD_REQUEST, ErrorCodes.BAD_REQUEST, message);
    }

    private static ResponseEntity<ApiResponse<Object>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiResponse.error(code, message));
    }

    /**
     * 注册请求体：{@code taskFileId} 必填；{@code expectedEpoch} 省略时先经 guard 感知的
     * ownerAccess 校验，OWNED 后再取会话当前 epoch，写路径仍由 Lua guard/epoch 校验。
     */
    public record RegisterArtifactRequest(@JsonProperty("taskFileId") Long taskFileId,
                                          @JsonProperty("expectedEpoch") Long expectedEpoch) {
    }
}
