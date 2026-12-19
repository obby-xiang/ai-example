package com.example.configmgr.task.controller;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.ReviewService;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ReviewController {

    private final ReviewService reviewService;
    private final ErrorBodyFactory bodyFactory;

    @GetMapping("/reviewers")
    public ApiResponse<List<Reviewer>> reviewers() {
        return ApiResponse.ok(reviewService.listReviewers());
    }

    @PostMapping("/tasks/{id}/reviewer")
    public ApiResponse<Task> assignReviewer(@PathVariable Long id,
                                            @RequestBody(required = false) Map<String, Object> body) {
        Long reviewerId = parseReviewerId(body);
        return ApiResponse.ok(reviewService.assignReviewer(id, reviewerId));
    }

    @PostMapping("/tasks/{id}/review/reject")
    public ResponseEntity<ApiResponse<Task>> reject(@PathVariable Long id,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        ReviewService.ReviewDecision<Task> decision = reviewService.reject(id, parseReason(body));
        if (!decision.allowed()) {
            return forbidden(id);
        }
        return ResponseEntity.ok(ApiResponse.ok(decision.value()));
    }

    @PostMapping("/tasks/{id}/review/approve")
    public ResponseEntity<ApiResponse<Job>> approve(@PathVariable Long id) {
        ReviewService.ReviewDecision<Job> decision = reviewService.approve(id);
        if (!decision.allowed()) {
            return forbidden(id);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(decision.value()));
    }

    private static Long parseReviewerId(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("reviewerId");
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text) {
            Long parsed = NumberUtils.createLong(StringUtils.trim(text));
            if (parsed != null) {
                return parsed;
            }
        }
        throw new CodedIllegalArgumentException(ErrorCodes.REVIEWER_INVALID,
                "reviewerId must be a configured reviewer id");
    }

    private static String parseReason(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("reason");
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String text)) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "reason must be a string");
        }
        return text;
    }

    private <T> ResponseEntity<ApiResponse<T>> forbidden(Long taskId) {
        ApiResponse<Object> body = bodyFactory.envelope(ErrorCodes.REVIEWER_FORBIDDEN,
                "Only the designated reviewer can decide task #" + taskId, null,
                RequestContextUtils.currentLocale());
        @SuppressWarnings("unchecked")
        ApiResponse<T> typed = (ApiResponse<T>) (ApiResponse<?>) body;
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(typed);
    }
}
