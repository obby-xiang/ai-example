package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.recovery.RecoveryWorkStore.ReadyReserveResult;
import com.example.configmgr.ai.recovery.RecoveryWorkStore.TransitionStatus;
import com.example.configmgr.ai.recovery.RecoveryWorkStore.TransitionStoreResult;
import com.example.configmgr.ai.recovery.RecoveryWorkStore.WorkReadResult;
import com.example.configmgr.ai.recovery.RecoveryWorkStore.WorkReadStatus;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryResultJsonProjectionTest {

    @Test
    void recoveryOfferResultProjectsRecordComponentsWithoutAcceptedProperty() throws Exception {
        JsonNode json = serialize(new RecoveryOfferResult(RecoveryOfferResult.Status.OFFERED, "detail-1"));

        assertProjectedFields(json, "status", "detail");
        assertThat(json.get("status").textValue()).isEqualTo("OFFERED");
        assertThat(json.get("detail").textValue()).isEqualTo("detail-1");
        assertThat(json.has("accepted")).isFalse();
    }

    @Test
    void readyReserveResultProjectsOnlyStatusComponent() throws Exception {
        for (ReadyReserveResult result : List.of(ReadyReserveResult.existing(), ReadyReserveResult.reservedNew())) {
            JsonNode json = serialize(result);

            assertProjectedFields(json, "status");
            assertThat(json.get("status").textValue()).isEqualTo(result.status().name());
            assertThat(json.has("accepted")).isFalse();
            assertThat(json.has("reservedNewMember")).isFalse();
        }
    }

    @Test
    void transitionStoreResultProjectsRecordComponentsWithoutAppliedProperty() throws Exception {
        JsonNode json = serialize(new TransitionStoreResult(TransitionStatus.APPLIED, true, 1000L, 2000L, 3, "OK"));

        assertProjectedFields(json, "status", "lastRemoved", "minDueMs", "claimUntilMs", "remaining", "reason");
        assertThat(json.get("status").textValue()).isEqualTo("APPLIED");
        assertThat(json.get("lastRemoved").booleanValue()).isTrue();
        assertThat(json.get("minDueMs").asText()).isEqualTo("1000");
        assertThat(json.get("claimUntilMs").asText()).isEqualTo("2000");
        assertThat(json.get("remaining").intValue()).isEqualTo(3);
        assertThat(json.get("reason").textValue()).isEqualTo("OK");
        assertThat(json.has("applied")).isFalse();
    }

    @Test
    void workReadResultProjectsRecordComponentsWithoutExistsOrFailedProperties() throws Exception {
        JsonNode json = serialize(new WorkReadResult(WorkReadStatus.EXISTS, 1500L, 2500L, 4));

        assertProjectedFields(json, "status", "minDueMs", "claimUntilMs", "chains");
        assertThat(json.get("status").textValue()).isEqualTo("EXISTS");
        assertThat(json.get("minDueMs").asText()).isEqualTo("1500");
        assertThat(json.get("claimUntilMs").asText()).isEqualTo("2500");
        assertThat(json.get("chains").intValue()).isEqualTo(4);
        assertThat(json.has("exists")).isFalse();
        assertThat(json.has("failed")).isFalse();
        assertThat(json.has("existingWork")).isFalse();
    }

    @Test
    void runClaimResultProjectsRecordComponentsWithoutClaimedProperty() throws Exception {
        ClaimToken token = new ClaimToken(new TenantUser(7L, 71L), "run-1", "owner-1", 2L, 1234L);
        JsonNode json = serialize(new RunClaimResult(RunClaimResult.Status.CLAIMED, token,
                List.of(RecoveryChain.startupFollowUp(1000L, 0, false)), 5000L));

        assertProjectedFields(json, "status", "token", "chains", "nextDueMs");
        assertThat(json.get("status").textValue()).isEqualTo("CLAIMED");
        assertThat(json.get("token").get("runId").textValue()).isEqualTo("run-1");
        assertThat(json.get("token").get("owner").textValue()).isEqualTo("owner-1");
        assertThat(json.get("token").get("epoch").asText()).isEqualTo("2");
        assertThat(json.get("chains")).hasSize(1);
        assertThat(json.get("nextDueMs").asText()).isEqualTo("5000");
        assertThat(json.has("claimed")).isFalse();
    }

    private static JsonNode serialize(Object value) throws JsonProcessingException {
        return AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value));
    }

    private static void assertProjectedFields(JsonNode json, String... expected) {
        List<String> actual = new ArrayList<>();
        json.fieldNames().forEachRemaining(actual::add);
        assertThat(actual).containsExactly(expected);
    }
}
