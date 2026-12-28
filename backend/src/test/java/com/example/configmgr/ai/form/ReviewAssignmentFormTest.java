package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.task.entity.ReviewStatus;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ReviewAssignmentFormTest {

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void reviewerOptionsExcludeCurrentUserInvalidAndDuplicateIdsWithSafeLabels() {
        List<Map<String, Object>> options = ReviewAssignmentForm.reviewerOptions(List.of(
                reviewer("101", "当前用户"), reviewer("102", "复核人02"), reviewer("103", ""),
                reviewer("102", "重复复核人"), reviewer("abc", "非法"), reviewer("0", "零"), reviewer("104", null)),
                101L);

        assertThat(options).hasSize(3);
        assertThat(options.get(0)).containsEntry("value", "102").containsEntry("label", "复核人02");
        assertThat(options.get(1)).containsEntry("value", "103").containsEntry("label", "103");
        assertThat(options.get(2)).containsEntry("value", "104").containsEntry("label", "104");
        assertThat(options.toString()).doesNotContain("101");
    }

    @Test
    void reviewerOptionsAreEmptyForNullOrSelfOnlyCandidates() {
        assertThat(ReviewAssignmentForm.reviewerOptions(null, 101L)).isEmpty();
        assertThat(ReviewAssignmentForm.reviewerOptions(List.of(reviewer("101", "当前用户")), 101L)).isEmpty();
    }

    @Test
    void parseReviewerIdAcceptsOnlyPositiveDecimalStrings() {
        assertThat(ReviewAssignmentForm.parseReviewerId("102")).isEqualTo(102L);
        for (String invalid : new String[]{null, "", " ", " 102", "+102", "102.0", "abc", "0", "-1",
                "999999999999999999999"}) {
            assertThat(ReviewAssignmentForm.parseReviewerId(invalid)).as("invalid=%s", invalid).isNull();
        }
    }

    @Test
    void canonicalArgumentsContainOnlyReviewerId() throws Exception {
        JsonNode args = AiJsonUtils.OBJECT_MAPPER.readTree(ReviewAssignmentForm.canonicalArguments(102L));

        assertThat(args.size()).isEqualTo(1);
        assertThat(args.path("reviewerId").asText()).isEqualTo("102");
    }

    @Test
    void successResultJsonCarriesOnlyAuthoritativeTaskFields() throws Exception {
        Task task = new Task();
        task.setId(61L);
        task.setReviewerId(102L);
        task.setReviewerName("复核人02");
        task.setCurrentStep("REVIEW");
        task.setReviewStatus(ReviewStatus.PENDING_REVIEW);
        task.setReviewPrecheckJobId(88L);

        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(ReviewAssignmentForm.successResultJson(task));

        assertThat(json.path("taskId").asText()).isEqualTo("61");
        assertThat(json.path("reviewerId").asText()).isEqualTo("102");
        assertThat(json.path("reviewerName").asText()).isEqualTo("复核人02");
        assertThat(json.path("reviewStatus").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(json.path("currentStep").asText()).isEqualTo("REVIEW");
        assertThat(json.path("reviewPrecheckJobId").asText()).isEqualTo("88");
    }

    @Test
    void reviewAssignmentFormNoLongerProvidesHostParkingSurface() {
        assertThat(HostForm.class.isAssignableFrom(ReviewAssignmentForm.class)).isFalse();
    }

    private static Reviewer reviewer(String id, String name) {
        Reviewer reviewer = new Reviewer();
        reviewer.setId(id);
        reviewer.setName(name);
        return reviewer;
    }
}
