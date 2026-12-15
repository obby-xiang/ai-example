package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Batch2A 终态出口到新 TerminalCommit 的桥接：不可读、异常或结局未知统一失败关闭为
 * UNAVAILABLE 并保留 FINALIZING/可恢复事实，禁止回退旧终态链。
 */
@Slf4j
public class ConversationTerminalKernel {

    private final TerminalCommit terminalCommit;

    private final ConversationFactStore facts;

    private final ConversationEventStore events;

    private final ConversationSnapshotProjector projector;

    private final RecoveryViewMapper mapper;

    private final RecoveryViewMapper.ResultViewResolver resultViewResolver;

    public ConversationTerminalKernel(TerminalCommit terminalCommit, ConversationFactStore facts,
                                      ConversationEventStore events, ConversationSnapshotProjector projector,
                                      RecoveryViewMapper mapper) {
        this(terminalCommit, facts, events, projector, mapper, RecoveryViewMapper.NO_RESULT_VIEW);
    }

    public ConversationTerminalKernel(TerminalCommit terminalCommit, ConversationFactStore facts,
                                      ConversationEventStore events, ConversationSnapshotProjector projector,
                                      RecoveryViewMapper mapper,
                                      RecoveryViewMapper.ResultViewResolver resultViewResolver) {
        this.terminalCommit = terminalCommit;
        this.facts = facts;
        this.events = events;
        this.projector = projector;
        this.mapper = mapper == null ? new RecoveryViewMapper() : mapper;
        this.resultViewResolver = resultViewResolver == null
                ? RecoveryViewMapper.NO_RESULT_VIEW : resultViewResolver;
    }

    /**
     * 通过新 TerminalCommit 提交终态；失败/未知一律返回 UNAVAILABLE，由调用方保持终态未确认。
     */
    public Result tryCommit(RunSnapshot run, ClaimToken claim, String status, TurnFact finalTurn,
                            String runLeaseOwner) {
        return tryCommit(run, claim, status, finalTurn, runLeaseOwner, Map.of());
    }

    /**
     * 显式卡结算覆盖的终态提交：未覆盖的 PENDING 卡按终态推导，覆盖项用于把卡收口为用户决策结局。
     */
    public Result tryCommit(RunSnapshot run, ClaimToken claim, String status, TurnFact finalTurn,
                            String runLeaseOwner, Map<String, PendingStatus> cardOverrides) {
        if (this.terminalCommit == null || this.facts == null || this.events == null || this.projector == null) {
            return Result.unavailable();
        }
        if (run == null || finalTurn == null || StringUtils.isBlank(status)) {
            return Result.unavailable();
        }
        if (!Set.of(RunSnapshot.DONE, RunSnapshot.FAILED, RunSnapshot.CANCELLED, RunSnapshot.EXPIRED)
                .contains(status)) {
            throw new IllegalArgumentException("unsupported terminal outcome: " + status);
        }
        String cid = run.getSessionId();
        String runId = run.getRunId();
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(run.getTenantId(), run.getUserId())) {
            try {
                TerminalCommit.Receipt receipt = this.terminalCommit.receipt(cid, runId);
                if (receipt != null) {
                    return reconcileReceipt(receipt, run, status, finalTurn);
                }
                if (claim == null || StringUtils.isBlank(claim.ownerToken())
                        || StringUtils.isBlank(runLeaseOwner)) {
                    return Result.unavailable();
                }
                KernelState state = loadState(cid, runId);
                if (state == null) {
                    return Result.unavailable();
                }
                return commitState(state, run, claim, status, finalTurn, runLeaseOwner, cardOverrides);
            } catch (RuntimeException ex) {
                log.warn("terminal kernel state unreadable conversationId={} runId={} status={}",
                        cid, runId, status, ex);
                return Result.unavailable();
            }
        }
    }

    private Result reconcileReceipt(TerminalCommit.Receipt receipt, RunSnapshot run, String status,
                                    TurnFact finalTurn) {
        String cid = run.getSessionId();
        String runId = run.getRunId();
        String eventId = terminalEventId(runId, status);
        if (!Objects.equals(status, receipt.terminalOutcome())) {
            return Result.alreadyTerminal(receipt.toResult(true));
        }
        if (!Objects.equals(eventId, receipt.terminalEventId())) {
            log.warn("terminal kernel receipt eventId conflict conversationId={} runId={} status={} receiptEventId={}",
                    cid, runId, status, receipt.terminalEventId());
            return Result.conflict();
        }
        try {
            TerminalCommitResult result = this.terminalCommit.replay(receipt, status, finalTurn);
            if (!result.duplicate()) {
                return Result.unavailable();
            }
            return Result.success(result);
        } catch (FactAccessException ex) {
            if (ex.reason() == FactAccessException.Reason.CONFLICT) {
                log.warn("terminal kernel receipt content conflict conversationId={} runId={} status={}",
                        cid, runId, status, ex);
                return Result.conflict();
            }
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("terminal kernel replay failed conversationId={} runId={} status={}",
                    cid, runId, status, ex);
            return Result.unavailable();
        }
    }

    private static String terminalEventId(String runId, String status) {
        return "terminal:" + runId + ":" + status;
    }

    private Result commitState(KernelState state, RunSnapshot run, ClaimToken claim, String status,
                               TurnFact finalTurn, String runLeaseOwner,
                               Map<String, PendingStatus> cardOverrides) {
        String cid = run.getSessionId();
        String runId = run.getRunId();
        List<TerminalCommitCommand.CardSettlement> settlements;
        ConversationViewSnapshot terminalSnapshot;
        try {
            settlements = settlements(cid, runId, status, cardOverrides);
            String runTurnId = StringUtils.defaultIfBlank(run.getTurnId(), runId);
            terminalSnapshot = terminalSnapshot(cid, runTurnId, state.current(), finalTurn, settlements,
                    !state.finalizing());
        } catch (RuntimeException ex) {
            log.warn("terminal kernel canonical snapshot failed conversationId={} runId={} status={}",
                    cid, runId, status, ex);
            return Result.unavailable();
        }
        String eventId = terminalEventId(runId, status);
        try {
            this.terminalCommit.beginFinalizing(cid, runId, run.getRunEpoch(), claim.fence(),
                    claim.ownerToken(), runLeaseOwner, eventId, status, state.head().version());
            TerminalCommitCommand command = new TerminalCommitCommand(cid, runId, run.getRunEpoch(),
                    claim.fence(), claim.ownerToken(), runLeaseOwner, status, eventId,
                    state.head().version(), state.expectedEpoch(),
                    state.expectedVersion(), state.current().coveredSeq(), finalTurn, settlements,
                    terminalSnapshot, Map.of("outcome", status));
            TerminalCommitResult committed = this.terminalCommit.commit(command);
            return Result.success(committed);
        } catch (RuntimeException ex) {
            log.warn("terminal kernel commit failed conversationId={} runId={} status={} "
                            + "(FINALIZING preserved for same-eventId retry)",
                    run.getSessionId(), run.getRunId(), status, ex);
            return Result.unavailable();
        }
    }

    private KernelState loadState(String cid, String runId) {
        ConversationEventStore.ConversationHead head;
        ConversationViewSnapshot current;
        boolean finalizing = false;
        try {
            head = this.events.head(cid);
            if (head.version() <= 0L || !Objects.equals(runId, head.activeRunId())) {
                return null;
            }
            current = this.events.snapshot(cid);
        } catch (ConversationFinalizingException ex) {
            if (!(this.events instanceof RedisConversationEventStore redisStore)) {
                throw ex;
            }
            head = redisStore.terminalHead(cid);
            if (head.version() <= 0L || !Objects.equals(runId, head.activeRunId())) {
                return null;
            }
            current = redisStore.terminalCurrentSnapshot(cid);
            if (current == null) {
                return null;
            }
            finalizing = true;
        }
        return new KernelState(head, current, this.facts.currentEpoch(cid), this.facts.currentFactVersion(cid),
                finalizing);
    }

    private record KernelState(ConversationEventStore.ConversationHead head, ConversationViewSnapshot current,
                               long expectedEpoch, long expectedVersion, boolean finalizing) {
    }

    private List<TerminalCommitCommand.CardSettlement> settlements(String cid, String runId, String status,
                                                                   Map<String, PendingStatus> cardOverrides) {
        String pendingStatus = terminalCardStatus(status);
        List<TerminalCommitCommand.CardSettlement> out = new ArrayList<>();
        for (PendingCardFact card : this.facts.listPendingFacts(cid)) {
            if (!Objects.equals(runId, card.runId())) {
                continue;
            }
            boolean pending = card.status() == PendingStatus.PENDING;
            PendingStatus override = cardOverrides == null ? null : cardOverrides.get(card.cardId());
            String targetStatus = pending && override != null ? override.name() : pendingStatus;
            String settlementStatus = pending ? targetStatus : card.status().name();
            String decision = pending
                    ? targetStatus
                    : StringUtils.defaultIfBlank(card.decision(), settlementStatus);
            out.add(new TerminalCommitCommand.CardSettlement(card.cardId(), card.version(), settlementStatus,
                    decision));
        }
        return out;
    }

    private static String terminalCardStatus(String status) {
        return switch (status) {
            case RunSnapshot.CANCELLED -> PendingStatus.CANCELLED.name();
            case RunSnapshot.DONE -> PendingStatus.APPROVED.name();
            case RunSnapshot.EXPIRED -> PendingStatus.EXPIRED.name();
            default -> PendingStatus.CANCELLED.name();
        };
    }

    private ConversationViewSnapshot terminalSnapshot(String cid, String runTurnId,
                                                      ConversationViewSnapshot current,
                                                      TurnFact finalTurn,
                                                      List<TerminalCommitCommand.CardSettlement> settlements,
                                                      boolean includeProjected) {
        ConversationSnapshot factSnapshot = this.facts.load(cid);
        List<PendingCardFact> pendingFacts = this.facts.listPendingFacts(cid);
        List<ConversationViewSnapshot.ViewMessage> messages = new ArrayList<>();
        Set<String> b1MessageIds = new HashSet<>();
        for (TurnFact turn : factSnapshot.turns()) {
            for (MessageFact message : turn.messages()) {
                b1MessageIds.add(message.messageId());
            }
            if (!Objects.equals(turn.turnId(), finalTurn.turnId())) {
                messages.addAll(mappedMessages(cid, turn));
            }
        }
        Set<String> finalMessageIds = new HashSet<>();
        for (MessageFact message : finalTurn.messages()) {
            finalMessageIds.add(message.messageId());
        }
        List<ConversationViewSnapshot.ViewMessage> finalMapped = mappedMessages(cid, finalTurn);
        messages.addAll(finalMapped);
        Set<String> seen = new HashSet<>();
        Map<String, Integer> indexById = new LinkedHashMap<>();
        for (int index = 0; index < messages.size(); index++) {
            ConversationViewSnapshot.ViewMessage message = messages.get(index);
            seen.add(message.messageId());
            indexById.putIfAbsent(message.messageId(), index);
        }
        boolean finalTurnCoversActive = Objects.equals(finalTurn.turnId(), runTurnId)
                && !finalMessageIds.isEmpty()
                && !current.messages().isEmpty()
                && finalTurnCoversCurrent(finalMapped, current.messages());
        if (!finalTurnCoversActive && includeProjected) {
            mergeActiveMessages(messages, seen, indexById, b1MessageIds, finalMessageIds,
                    this.projector.project(cid).messages());
        }
        if (!finalTurnCoversActive) {
            mergeActiveMessages(messages, seen, indexById, b1MessageIds, finalMessageIds, current.messages());
        }
        List<ConversationViewSnapshot.ViewPendingCard> cards = pendingCards(pendingFacts, settlements);
        return new ConversationViewSnapshot(cid, current.version(), current.coveredSeq(), null, "IDLE",
                messages, cards, current.degraded() || factSnapshot.degraded());
    }

    private boolean finalTurnCoversCurrent(List<ConversationViewSnapshot.ViewMessage> finalMapped,
                                           List<ConversationViewSnapshot.ViewMessage> currentMessages) {
        Map<String, ConversationViewSnapshot.ViewMessage> finalById = new LinkedHashMap<>();
        for (ConversationViewSnapshot.ViewMessage message : finalMapped) {
            finalById.putIfAbsent(message.messageId(), message);
        }
        for (ConversationViewSnapshot.ViewMessage current : currentMessages) {
            ConversationViewSnapshot.ViewMessage covered = finalById.get(current.messageId());
            if (covered == null) {
                return false;
            }
            Set<String> coveredPartIds = new HashSet<>();
            for (ConversationViewSnapshot.ViewPart part : covered.parts()) {
                coveredPartIds.add(part.partId());
            }
            for (ConversationViewSnapshot.ViewPart part : current.parts()) {
                if (!coveredPartIds.contains(part.partId())) {
                    return false;
                }
            }
        }
        return true;
    }

    private void mergeActiveMessages(List<ConversationViewSnapshot.ViewMessage> messages, Set<String> seen,
                                     Map<String, Integer> indexById, Set<String> b1MessageIds,
                                     Set<String> finalMessageIds,
                                     List<ConversationViewSnapshot.ViewMessage> candidates) {
        for (ConversationViewSnapshot.ViewMessage message : candidates) {
            String messageId = message.messageId();
            Integer existingIndex = indexById.get(messageId);
            if (existingIndex != null) {
                mergeMissingParts(messages, existingIndex, message);
                continue;
            }
            if (!seen.contains(messageId) && !b1MessageIds.contains(messageId)
                    && !finalMessageIds.contains(messageId)) {
                indexById.put(messageId, messages.size());
                messages.add(message);
                seen.add(messageId);
            }
        }
    }

    private static void mergeMissingParts(List<ConversationViewSnapshot.ViewMessage> messages, int index,
                                          ConversationViewSnapshot.ViewMessage candidate) {
        ConversationViewSnapshot.ViewMessage existing = messages.get(index);
        Set<String> existingPartIds = new HashSet<>();
        for (ConversationViewSnapshot.ViewPart part : existing.parts()) {
            existingPartIds.add(part.partId());
        }
        List<ConversationViewSnapshot.ViewPart> merged = new ArrayList<>(existing.parts());
        boolean changed = false;
        for (ConversationViewSnapshot.ViewPart part : candidate.parts()) {
            if (existingPartIds.add(part.partId())) {
                merged.add(part);
                changed = true;
            }
        }
        if (changed) {
            messages.set(index, existing.withParts(merged));
        }
    }

    private List<ConversationViewSnapshot.ViewMessage> mappedMessages(String conversationId, TurnFact turn) {
        return ConversationSnapshotProjector.mapTurnMessages(conversationId, List.of(turn), this.facts,
                this.mapper, this.resultViewResolver, ConversationTerminalKernel::displayJson);
    }

    private static String displayJson(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new AiStateUnavailableException("failed to serialize terminal snapshot display value", ex);
        }
    }

    private List<ConversationViewSnapshot.ViewPendingCard> pendingCards(
            List<PendingCardFact> pendingFacts, List<TerminalCommitCommand.CardSettlement> settlements) {
        Map<String, TerminalCommitCommand.CardSettlement> byId = new LinkedHashMap<>();
        for (TerminalCommitCommand.CardSettlement settlement : settlements) {
            byId.put(settlement.cardId(), settlement);
        }
        List<ConversationViewSnapshot.ViewPendingCard> cards = new ArrayList<>();
        for (PendingCardFact fact : pendingFacts) {
            String status = fact.status().name();
            String decision = fact.decision();
            TerminalCommitCommand.CardSettlement settlement = byId.get(fact.cardId());
            if (settlement != null) {
                status = settlement.status();
                decision = StringUtils.defaultIfBlank(settlement.decision(), settlement.status());
            }
            cards.add(new ConversationViewSnapshot.ViewPendingCard(fact.cardId(), fact.type(), fact.runId(),
                    fact.turnId(), fact.schemaVersion(), fact.version(), status, decision, fact.toolCallId(),
                    fact.createdAtMs()));
        }
        return cards;
    }

    /**
     * 终态桥接结果。
     */
    public record Result(boolean attempted, boolean committed, String reason, TerminalCommitResult commitResult) {

        public Result(boolean attempted, boolean committed, String reason) {
            this(attempted, committed, reason, null);
        }

        public static Result success() {
            return new Result(true, true, "COMMITTED", null);
        }

        public static Result success(TerminalCommitResult result) {
            return new Result(true, true, "COMMITTED", result);
        }

        public static Result unavailable() {
            return new Result(true, false, "UNAVAILABLE", null);
        }

        public static Result conflict() {
            return new Result(true, false, "CONFLICT", null);
        }

        public static Result alreadyTerminal(TerminalCommitResult result) {
            return new Result(true, false, "ALREADY_TERMINAL", result);
        }
    }
}
