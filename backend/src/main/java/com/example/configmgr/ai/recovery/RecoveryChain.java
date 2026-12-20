package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.commons.lang3.StringUtils;

/**
 * per-run 聚合 work 中的单条逻辑链（封闭类型；显式字段，不承载无界状态）。
 */
public record RecoveryChain(
        @JsonProperty("type") RecoveryChainType type,
        @JsonProperty("chainKey") String chainKey,
        @JsonProperty("dueAtMs") long dueAtMs,
        @JsonProperty("attempt") int attempt,
        @JsonProperty("businessGeneration") long businessGeneration,
        @JsonProperty("confirm") ConfirmRetryState confirm,
        @JsonProperty("park") ParkExpiryState park,
        @JsonProperty("startup") StartupFollowUpState startup,
        @JsonProperty("notifyState") NotifyVerifyState notifyState,
        @JsonIgnore long payloadRevision) {

    public static final String CONFIRM_CHAIN_KEY = "confirm";

    public static final String STARTUP_CHAIN_KEY = "startup";

    public static final String PARK_CHAIN_PREFIX = "park:";

    public static final String NOTIFY_CHAIN_PREFIX = "notify:";

    public static final long STATIC_GENERATION = 1L;

    public RecoveryChain {
        if (type == null) {
            throw new IllegalArgumentException("recovery chain type is required");
        }
        if (StringUtils.isBlank(chainKey)) {
            throw new IllegalArgumentException("recovery chain key is required");
        }
        if (dueAtMs <= 0L) {
            throw new IllegalArgumentException("recovery chain dueAtMs must be positive");
        }
        if (attempt < 0) {
            throw new IllegalArgumentException("recovery chain attempt must not be negative");
        }
        if (payloadRevision < 0L) {
            throw new IllegalArgumentException("recovery chain payloadRevision must not be negative");
        }
    }

    public static RecoveryChain confirmRetry(long dueAtMs, int attempt, ConfirmRetryState state) {
        if (state == null) {
            throw new IllegalArgumentException("confirm retry state is required");
        }
        return new RecoveryChain(RecoveryChainType.CONFIRM_RETRY, CONFIRM_CHAIN_KEY, dueAtMs, attempt,
                state.generation(), state, null, null, null, 0L);
    }

    public static RecoveryChain parkExpiry(String toolCallId, String toolName, int timeoutSeconds, long dueAtMs,
                                           int attempt, int retryAttempt) {
        if (StringUtils.isBlank(toolCallId)) {
            throw new IllegalArgumentException("park expiry requires toolCallId");
        }
        ParkExpiryState state = new ParkExpiryState(toolCallId, toolName, timeoutSeconds, retryAttempt);
        return new RecoveryChain(RecoveryChainType.PARK_EXPIRY, PARK_CHAIN_PREFIX + toolCallId, dueAtMs, attempt,
                STATIC_GENERATION, null, state, null, null, 0L);
    }

    public static RecoveryChain startupFollowUp(long dueAtMs, int attempt, boolean forceTakeover) {
        StartupFollowUpState state = new StartupFollowUpState(forceTakeover);
        return new RecoveryChain(RecoveryChainType.STARTUP_FOLLOW_UP, STARTUP_CHAIN_KEY, dueAtMs, attempt,
                STATIC_GENERATION, null, null, state, null, 0L);
    }

    public static RecoveryChain notifyVerify(long tenantId, long userId, String runId, String owner, long epoch,
                                             long dueAtMs, int attempt, int failureCount, boolean triggerResume) {
        if (StringUtils.isBlank(runId) || StringUtils.isBlank(owner) || epoch <= 0L) {
            throw new IllegalArgumentException("notify verify requires runId/owner/epoch");
        }
        NotifyVerifyState state = new NotifyVerifyState(tenantId, userId, runId, owner, epoch, failureCount,
                triggerResume);
        return new RecoveryChain(RecoveryChainType.NOTIFY_VERIFY, notifyChainKey(owner, epoch), dueAtMs, attempt,
                epoch, null, null, null, state, 0L);
    }

    public static String notifyChainKey(String owner, long epoch) {
        return NOTIFY_CHAIN_PREFIX + owner + ":" + epoch;
    }

    public RecoveryChain withDueAt(long newDueAtMs, int newAttempt) {
        return new RecoveryChain(type, chainKey, newDueAtMs, newAttempt, businessGeneration, confirm, park, startup,
                notifyState, payloadRevision);
    }

    public RecoveryChain withPayloadRevision(long newRevision) {
        return new RecoveryChain(type, chainKey, dueAtMs, attempt, businessGeneration, confirm, park, startup,
                notifyState, newRevision);
    }

    public RecoveryChain withConfirmState(long newDueAtMs, int newAttempt, ConfirmRetryState state) {
        return new RecoveryChain(type, chainKey, newDueAtMs, newAttempt, state.generation(), state, park, startup,
                notifyState, payloadRevision);
    }

    public RecoveryChain withParkState(long newDueAtMs, int newAttempt, ParkExpiryState state) {
        return new RecoveryChain(type, chainKey, newDueAtMs, newAttempt, businessGeneration, confirm, state, startup,
                notifyState, payloadRevision);
    }

    public RecoveryChain withNotifyState(long newDueAtMs, int newAttempt, NotifyVerifyState state) {
        return new RecoveryChain(type, chainKey, newDueAtMs, newAttempt, state.epoch(), confirm, park, startup,
                state, payloadRevision);
    }

    @JsonIgnore
    public boolean isValid() {
        return switch (type) {
            case CONFIRM_RETRY -> isValidConfirm();
            case PARK_EXPIRY -> isValidPark();
            case STARTUP_FOLLOW_UP -> isValidStartup();
            case NOTIFY_VERIFY -> isValidNotify();
        };
    }

    private boolean isValidConfirm() {
        return confirm != null && park == null && startup == null && notifyState == null
                && CONFIRM_CHAIN_KEY.equals(chainKey);
    }

    private boolean isValidPark() {
        return park != null && confirm == null && startup == null && notifyState == null
                && StringUtils.isNotBlank(park.toolCallId())
                && chainKey.equals(PARK_CHAIN_PREFIX + park.toolCallId());
    }

    private boolean isValidStartup() {
        return startup != null && confirm == null && park == null && notifyState == null
                && STARTUP_CHAIN_KEY.equals(chainKey);
    }

    private boolean isValidNotify() {
        return notifyState != null && confirm == null && park == null && startup == null
                && chainKey.equals(notifyChainKey(notifyState.owner(), notifyState.epoch()));
    }

    public String toJson() throws JsonProcessingException {
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(this);
    }

    public static RecoveryChain fromJson(String json) throws JsonProcessingException {
        return AiJsonUtils.OBJECT_MAPPER.readValue(json, RecoveryChain.class);
    }

    public record ConfirmRetryState(
            @JsonProperty("cycleId") String cycleId,
            @JsonProperty("generation") long generation,
            @JsonProperty("owner") String owner,
            @JsonProperty("dispatchAttempts") int dispatchAttempts,
            @JsonProperty("leaseAttempts") int leaseAttempts,
            @JsonProperty("lastOutcome") String lastOutcome,
            @JsonProperty("lastStatus") String lastStatus,
            @JsonProperty("exhausted") boolean exhausted,
            @JsonProperty("ending") boolean ending) {
    }

    public record ParkExpiryState(
            @JsonProperty("toolCallId") String toolCallId,
            @JsonProperty("toolName") String toolName,
            @JsonProperty("timeoutSeconds") int timeoutSeconds,
            @JsonProperty("retryAttempt") int retryAttempt) {
    }

    public record StartupFollowUpState(@JsonProperty("forceTakeover") boolean forceTakeover) {
    }

    public record NotifyVerifyState(
            @JsonProperty("tenantId") Long tenantId,
            @JsonProperty("userId") Long userId,
            @JsonProperty("runId") String runId,
            @JsonProperty("owner") String owner,
            @JsonProperty("epoch") long epoch,
            @JsonProperty("failureCount") int failureCount,
            @JsonProperty("triggerResume") boolean triggerResume) {

        public NotifyVerifyState {
            if (tenantId == null || userId == null) {
                throw new IllegalArgumentException("notify verify state requires non-null tenantId and userId");
            }
        }

    }

}
