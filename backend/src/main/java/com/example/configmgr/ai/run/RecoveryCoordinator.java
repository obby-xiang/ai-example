package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * B3a 只读恢复协调器：{@code resume} 只读重建消息、现场与待决卡，并按命令做版本/陈旧卡校验；
 * 永不 touch、claim、写事实、创建 run/作业或调用工具。副作用入口（execute/stop/expire）不在本批。
 */
@Slf4j
public class RecoveryCoordinator {

    static final String CODE_SCENE_CHANGED = "SCENE_CHANGED";

    static final String CODE_CARD_REASK_REQUIRED = "CARD_REASK_REQUIRED";

    private final ConversationFactStore facts;

    private final RunStore runs;

    private final RecoveryViewMapper mapper;

    public RecoveryCoordinator(ConversationFactStore facts, RunStore runs, RecoveryViewMapper mapper) {
        this.facts = facts;
        this.runs = runs;
        this.mapper = mapper;
    }

    /**
     * 只读恢复：{@code cmd == null} 为纯展示；非 null 只校验版本与陈旧卡，不执行。
     */
    public RecoveryView resume(String conversationId, String runId, @Nullable ResumeCommand cmd) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(runId)) {
            return notFound(conversationId, runId);
        }
        ConversationSnapshot factsSnapshot;
        try {
            factsSnapshot = this.facts.load(conversationId);
        } catch (FactAccessException ex) {
            return accessFailure(conversationId, runId, ex);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            return unavailableAndWarn(conversationId, runId, "load", ex);
        }
        if (!factsSnapshot.exists()) {
            return notFound(conversationId, runId);
        }
        RunSnapshot run;
        try {
            run = this.runs.get(runId);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            return unavailableAndWarn(conversationId, runId, "run", ex);
        }
        if (run == null || !Objects.equals(conversationId, run.getSessionId()) || !isOwnedByCurrentIdentity(run)) {
            return notFound(conversationId, runId);
        }
        List<PendingCardFact> cardFacts;
        try {
            cardFacts = this.facts.listPendingFacts(conversationId);
        } catch (FactAccessException ex) {
            return accessFailure(conversationId, runId, ex);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            return unavailableAndWarn(conversationId, runId, "listPendingFacts", ex);
        }
        return render(conversationId, runId, cmd, factsSnapshot, run, cardFacts);
    }

    private RecoveryView render(String conversationId, String runId, @Nullable ResumeCommand cmd,
                                ConversationSnapshot factsSnapshot, RunSnapshot run,
                                List<PendingCardFact> cardFacts) {
        List<RecoveryCardView> cards = cardFacts.stream()
                .map(fact -> new RecoveryCardView(fact.cardId(), fact.type(), fact.status(),
                        fact.runId(), fact.version()))
                .toList();
        List<Map<String, Object>> messages = this.mapper.mapTurns(factsSnapshot.turns());
        Map<String, Object> scene = run.asMap();
        long epoch = factsSnapshot.epoch();
        if (cmd == null) {
            return new RecoveryView(RecoveryOutcome.READY, null, conversationId, runId, epoch,
                    messages, scene, cards);
        }
        PendingCardFact card = cardFacts.stream()
                .filter(fact -> Objects.equals(cmd.cardId(), fact.cardId()))
                .findFirst()
                .orElse(null);
        if (card == null || card.status() != PendingStatus.PENDING
                || !Objects.equals(runId, card.runId())) {
            return new RecoveryView(RecoveryOutcome.STALE_CARD, CODE_CARD_REASK_REQUIRED,
                    conversationId, runId, epoch, messages, scene, cards);
        }
        if (card.version() != cmd.expectedVersion()) {
            return new RecoveryView(RecoveryOutcome.VERSION_MISMATCH, CODE_SCENE_CHANGED,
                    conversationId, runId, epoch, messages, scene, cards);
        }
        return new RecoveryView(RecoveryOutcome.READY, null, conversationId, runId, epoch,
                messages, scene, cards);
    }

    private static boolean isOwnedByCurrentIdentity(RunSnapshot run) {
        TenantUser current = RequestContextUtils.currentOrNull();
        return current != null && current.tenantId() == run.getTenantId()
                && current.userId() == run.getUserId();
    }

    private static RecoveryView accessFailure(String conversationId, String runId, FactAccessException ex) {
        return switch (ex.reason()) {
            case NOT_FOUND, UNAUTHORIZED -> notFound(conversationId, runId);
            case EXPIRED -> new RecoveryView(RecoveryOutcome.EXPIRED, null, conversationId, runId, 0L,
                    List.of(), Map.of(), List.of());
            case PURGING -> new RecoveryView(RecoveryOutcome.PURGING, null, conversationId, runId, 0L,
                    List.of(), Map.of(), List.of());
            case SCHEMA_UNSUPPORTED, STALE_EPOCH, CONFLICT, VERSION_MISMATCH, STALE_CARD -> {
                log.warn("recovery fact access failed conversationId={} runId={} reason={}",
                        conversationId, runId, ex.reason(), ex);
                yield unavailable(conversationId, runId);
            }
        };
    }

    private static RecoveryView unavailableAndWarn(String conversationId, String runId, String operation,
                                                   RuntimeException ex) {
        log.warn("recovery read failed conversationId={} runId={} operation={}",
                conversationId, runId, operation, ex);
        return unavailable(conversationId, runId);
    }

    private static RecoveryView unavailable(String conversationId, String runId) {
        return new RecoveryView(RecoveryOutcome.UNAVAILABLE, null, conversationId, runId, 0L,
                List.of(), Map.of(), List.of());
    }

    private static RecoveryView notFound(String conversationId, String runId) {
        return new RecoveryView(RecoveryOutcome.NOT_FOUND, null, conversationId, runId, 0L,
                List.of(), Map.of(), List.of());
    }
}
