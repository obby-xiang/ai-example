package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.SummaryView;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.projection.ProjectionInput;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.projection.ProjectionMessages;
import com.example.configmgr.ai.projection.ProjectionSummary;
import com.example.configmgr.ai.projection.ToolResultView;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.StreamViolationException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * B7-C 统一模型调用前编排：全量 B1 读取（含 meta version 校验与 ACTIVE 摘要）→ 预算组装 →
 * 步骤 1/候选 dry-run/真实成本 worth → 取压缩租约（60s/20s）→ 消费持久次数 → 摘要调用（60s 超时）
 * → publishSummary → 重读投影 → 重算 P' → finally 释放租约。租约覆盖摘要与 publish，释放后才由
 * 调用方发起主模型调用。
 */
@Component
public class ModelCallPreparer {

    public static final String TOOL_CONTEXT_PREPARE_HOOK = "modelCallPrepareHook";

    private static final Logger log = LoggerFactory.getLogger(ModelCallPreparer.class);
    private static final String LEVEL_NONE = "none";
    private static final String LEVEL_AUTO = "AUTO";
    private static final String LEVEL_OVERFLOW = "OVERFLOW";

    private final ConversationFactStore factStore;
    private final ProjectionBuilder projectionBuilder;
    private final ContextBuilder contextBuilder;
    private final ContextLimitResolver limitResolver;
    private final ContextSummaryClient summaryClient;
    private final LeaseService leaseService;
    private final RunStore runStore;
    private final BudgetPolicy budgetPolicy;
    private final AiProperties properties;
    private final CompactionPlanner planner = new CompactionPlanner();

    public ModelCallPreparer(ConversationFactStore factStore, ProjectionBuilder projectionBuilder,
                             ContextBuilder contextBuilder, ContextLimitResolver limitResolver,
                             ContextSummaryClient summaryClient, LeaseService leaseService, RunStore runStore,
                             BudgetPolicy budgetPolicy, AiProperties properties) {
        this.factStore = factStore;
        this.projectionBuilder = projectionBuilder;
        this.contextBuilder = contextBuilder;
        this.limitResolver = limitResolver;
        this.summaryClient = summaryClient;
        this.leaseService = leaseService;
        this.runStore = runStore;
        this.budgetPolicy = budgetPolicy;
        this.properties = properties;
    }

    public record PrepareRequest(String runId, String sessionId, String systemRules, AiContext context,
                                 ProviderRuntime runtime, List<ToolCallback> toolCallbacks,
                                 OpenAiChatOptions requestOptions, String currentUserMessage,
                                 int promptDeltaTokens, BudgetPolicy.UsageAnchor anchor,
                                 ClaimToken executionClaim, boolean overflow) {

        public PrepareRequest {
            toolCallbacks = toolCallbacks == null ? List.of() : List.copyOf(toolCallbacks);
        }
    }

    public record PreparedModelCall(ModelProjection projection, List<Message> messages, int limitTokens,
                                    int estimatedPromptTokens, BudgetPolicy.BudgetDecision decision,
                                    String reason, boolean compacted, String compactionLevel,
                                    SummaryResult summaryResult) {
    }

    @FunctionalInterface
    public interface PrepareHook {
        PreparedModelCall prepare(boolean overflow, BudgetPolicy.UsageAnchor anchor, int promptDeltaTokens);
    }

    private record BudgetView(ConversationSnapshot snapshot, List<PendingCard> pending,
                              ContextBuilder.BoundedBusiness bounded, ToolSchemaSnapshot toolSnapshot,
                              ProjectionInput raw, int windowTokens, int outputReserve,
                              int systemTokens, int toolsTokens, int businessTokens, int reasoningTokens,
                              int rawPromptTokens) {
    }

    public PreparedModelCall prepareModelCall(PrepareRequest request) {
        ConversationSnapshot snapshot = loadSnapshot(request.sessionId());
        List<PendingCard> pending = factStore.listPending(request.sessionId());
        ContextBuilder.BoundedBusiness bounded = contextBuilder.buildBoundedBusiness(request.context(), pending);
        ToolSchemaSnapshot toolSnapshot = ToolSchemaSnapshot.of(request.toolCallbacks(), request.requestOptions());
        ProjectionInput raw = buildInput(request, snapshot, pending, bounded, toolSnapshot);
        int window = limitResolver.resolveDetailed(request.runtime().providerId(),
                request.runtime().modelId()).limitTokens();
        if (window <= 0) {
            ProjectionInput adjusted = planner.shrinkToolResults(raw).input();
            int estimated = estimatePrompt(request, adjusted);
            return render(request, adjusted, 0, estimated, null, "LIMIT_UNKNOWN", false, LEVEL_NONE, null);
        }
        int rawPromptTokens = estimatePrompt(request, raw);
        int reasoningTokens = estimateReasoningTokens(snapshot.turns());
        BudgetView view = new BudgetView(snapshot, pending, bounded, toolSnapshot, raw, window,
                resolveOutputReserve(request), estimateTokens(request.systemRules()),
                toolSnapshot.estimatedTokens(), bounded.estimatedTokens(), reasoningTokens, rawPromptTokens);
        CompactionPlanner.DryRun dry = planner.dryRun(raw, window, view.outputReserve(), request.overflow());
        int step1Estimated = estimatePrompt(request, dry.step1().input());
        int step1Delta = adjustedDelta(request.promptDeltaTokens(), rawPromptTokens, step1Estimated);
        BudgetPolicy.BudgetConfig template = assembledConfig(request, view, step1Delta);
        BudgetPolicy.BudgetDecision decision = evaluateDecision(request, template, dry);
        CompactionPlanner.PlanAttempt attempt = planner.attemptPlan(request.anchor(), template,
                raw, window, view.outputReserve(), request.overflow());
        if (attempt.plan().isEmpty()) {
            return finishWithoutSummary(request, view, dry, attempt.reason(), decision);
        }
        return summarizeWithLease(request, view, dry, attempt.plan().orElseThrow(), decision);
    }

    private BudgetPolicy.BudgetDecision evaluateDecision(PrepareRequest request, BudgetPolicy.BudgetConfig template,
                                                         CompactionPlanner.DryRun dry) {
        BudgetPolicy.BudgetConfig config = BudgetConfigFactory.withDryRunCost(template, dry);
        try {
            return budgetPolicy.evaluate(request.anchor(), config);
        } catch (IllegalArgumentException ex) {
            if (StringUtils.contains(ex.getMessage(), "available budget must be positive")) {
                throw tooLong(ex.getMessage());
            }
            throw ex;
        }
    }

    private BudgetPolicy.BudgetConfig assembledConfig(PrepareRequest request, BudgetView view,
                                                      int promptDeltaTokens) {
        ContextLimitResolver.ResolveResult resolved = limitResolver.resolveDetailed(
                request.runtime().providerId(), request.runtime().modelId());
        BudgetConfigFactory.Assembled assembled = BudgetConfigFactory.assemble(properties.getContext(), resolved,
                view.outputReserve(), view.systemTokens(), view.toolsTokens(), view.businessTokens(),
                view.reasoningTokens(), promptDeltaTokens);
        return assembled.config();
    }

    private static int adjustedDelta(int promptDeltaTokens, int baseEstimate, int newEstimate) {
        long delta = (long) promptDeltaTokens + (long) newEstimate - baseEstimate;
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, delta));
    }

    private PreparedModelCall summarizeWithLease(PrepareRequest request, BudgetView view,
                                                 CompactionPlanner.DryRun dry, CompactionPlan plan,
                                                 BudgetPolicy.BudgetDecision decision) {
        LeaseService.Lease lease = acquireCompactionLease(request);
        if (lease == null) {
            log.info("summary_skip reasonCode=LEASE_NOT_ACQUIRED sessionId={} runId={} q={} h={} m={}",
                    request.sessionId(), request.runId(), properties.getContext().getQ(),
                    properties.getContext().getH(), properties.getContext().getM());
            return finishWithoutSummary(request, view, dry, "LEASE_NOT_ACQUIRED", decision);
        }
        try {
            startLeaseRenewal(lease);
            if (request.executionClaim() == null) {
                log.info("summary_skip reasonCode=CLAIM_UNAVAILABLE sessionId={} runId={}",
                        request.sessionId(), request.runId());
                return finishWithoutSummary(request, view, dry, "CLAIM_UNAVAILABLE", decision);
            }
            if (!consumeAttempt(request)) {
                log.info("summary_skip reasonCode=ATTEMPT_EXHAUSTED sessionId={} runId={} overflow={}",
                        request.sessionId(), request.runId(), request.overflow());
                return finishWithoutSummary(request, view, dry, "ATTEMPT_EXHAUSTED", decision);
            }
            return callSummaryAndPublish(request, view, dry, plan, decision, lease);
        } finally {
            leaseService.stopDriving(lease.key(), lease.owner());
            leaseService.release(lease);
        }
    }

    private PreparedModelCall callSummaryAndPublish(PrepareRequest request, BudgetView view,
                                                    CompactionPlanner.DryRun dry, CompactionPlan plan,
                                                    BudgetPolicy.BudgetDecision decision, LeaseService.Lease lease) {
        SummaryResult result;
        try {
            result = summaryClient.summarize(plan.summaryRequest(), request.runtime());
        } catch (RuntimeException ex) {
            log.warn("summary_call outcome=FAILED reasonCode={} sessionId={} runId={} q={} h={} m={} originallyCached={}",
                    reasonCode(ex), request.sessionId(), request.runId(), properties.getContext().getQ(),
                    properties.getContext().getH(), properties.getContext().getM(),
                    request.anchor() != null && request.anchor().originallyCached());
            return finishWithoutSummary(request, view, dry, "SUMMARY_FAILED", decision);
        }
        if (leaseService.authority(lease.key(), lease.owner()) != LeaseService.LeaseAuthority.HELD) {
            log.warn("summary_call outcome=FAILED reasonCode=LEASE_LOST sessionId={} runId={}",
                    request.sessionId(), request.runId());
            return finishWithoutSummary(request, view, dry, "LEASE_LOST", decision);
        }
        try {
            publishSummary(request, view, plan, result, lease);
        } catch (RuntimeException ex) {
            log.warn("summary_publish outcome=FAILED reasonCode={} sessionId={} runId={}",
                    reasonCode(ex), request.sessionId(), request.runId());
            return finishWithoutSummary(request, view, dry, "PUBLISH_FAILED", decision);
        }
        auditSummary(request, plan, result);
        return renderAfterPublish(request, view, result);
    }

    private PreparedModelCall renderAfterPublish(PrepareRequest request, BudgetView view, SummaryResult result) {
        ConversationSnapshot reloaded = loadSnapshot(request.sessionId());
        List<PendingCard> pending = factStore.listPending(request.sessionId());
        ContextBuilder.BoundedBusiness bounded = contextBuilder.buildBoundedBusiness(request.context(), pending);
        ToolSchemaSnapshot toolSnapshot = ToolSchemaSnapshot.of(request.toolCallbacks(), request.requestOptions());
        ProjectionInput reloadedRaw = buildInput(request, reloaded, pending, bounded, toolSnapshot);
        ProjectionInput adjusted = planner.shrinkToolResults(reloadedRaw).input();
        int estimated = estimatePrompt(request, adjusted);
        BudgetPolicy.BudgetDecision observed = evaluateFinalBudget(request, view, reloaded, bounded,
                toolSnapshot, estimated);
        if (observed.P() > observed.T()) {
            return overflowSecondPhase(request, view, reloaded, pending, bounded, toolSnapshot, result);
        }
        enforceFinalLimits(view, observed);
        PreparedModelCall prepared = render(request, adjusted, view.windowTokens(), estimated, observed,
                CompactionPlanner.REASON_PLANNED, true, request.overflow() ? LEVEL_OVERFLOW : LEVEL_AUTO, result);
        checkWindow(estimated, view.windowTokens(), view.outputReserve());
        return prepared;
    }

    private BudgetPolicy.BudgetDecision evaluateFinalBudget(PrepareRequest request, BudgetView view,
                                                            ConversationSnapshot snapshot,
                                                            ContextBuilder.BoundedBusiness bounded,
                                                            ToolSchemaSnapshot toolSnapshot, int estimated) {
        int finalDelta = adjustedDelta(request.promptDeltaTokens(), view.rawPromptTokens(), estimated);
        BudgetPolicy.BudgetConfig config = BudgetConfigFactory.assemble(properties.getContext(),
                limitResolver.resolveDetailed(request.runtime().providerId(), request.runtime().modelId()),
                view.outputReserve(), view.systemTokens(), toolSnapshot.estimatedTokens(),
                bounded.estimatedTokens(), estimateReasoningTokens(snapshot.turns()), finalDelta).config();
        try {
            return budgetPolicy.evaluate(request.anchor(), config);
        } catch (IllegalArgumentException ex) {
            if (StringUtils.contains(ex.getMessage(), "available budget must be positive")
                    || StringUtils.contains(ex.getMessage(), "threshold must be at least")) {
                throw tooLong(ex.getMessage());
            }
            throw ex;
        }
    }

    private void enforceFinalLimits(BudgetView view, BudgetPolicy.BudgetDecision decision) {
        if (decision.B() <= 0) {
            throw tooLong("final budget B " + decision.B() + " <= 0");
        }
        if (view.windowTokens() > 0 && decision.P() > view.windowTokens() - view.outputReserve()) {
            throw tooLong("final prompt " + decision.P() + " exceeds window-outputReserve "
                    + (view.windowTokens() - view.outputReserve()));
        }
    }

    private PreparedModelCall finishWithoutSummary(PrepareRequest request, BudgetView view,
                                                   CompactionPlanner.DryRun dry, String reason,
                                                   BudgetPolicy.BudgetDecision decision) {
        ProjectionInput adjusted = dry.step1().input();
        int estimated = estimatePrompt(request, adjusted);
        if (request.overflow() && exceedsWindow(estimated, view.windowTokens(), view.outputReserve())) {
            return overflowSecondPhase(request, view, view.snapshot(), view.pending(), view.bounded(),
                    view.toolSnapshot(), null);
        }
        PreparedModelCall prepared = render(request, adjusted, view.windowTokens(), estimated, decision, reason,
                false, LEVEL_NONE, null);
        checkWindow(estimated, view.windowTokens(), view.outputReserve());
        return prepared;
    }

    private PreparedModelCall overflowSecondPhase(PrepareRequest request, BudgetView view,
                                                  ConversationSnapshot snapshot, List<PendingCard> pending,
                                                  ContextBuilder.BoundedBusiness bounded,
                                                  ToolSchemaSnapshot toolSnapshot, SummaryResult publishedResult) {
        SummaryView summaryView = snapshot.summaryView();
        long coveredSeq = summaryView == null ? 0L : summaryView.summaryCoveredSeq();
        Set<String> pendingIds = pendingTurnIds(pending);
        List<TurnFact> minimalTurns = minimizeNonReasoning(snapshot.turns(), pendingIds, coveredSeq);
        List<ToolResultView> minimalViews = toolResultViews(request.sessionId(), minimalTurns);
        ProjectionInput minimal = new ProjectionInput(request.systemRules(), bounded.text(), List.of(),
                minimalTurns, minimalViews, pendingIds, toolSnapshot, toProjectionSummary(summaryView),
                minimalTurns);
        int finalEstimated = estimatePrompt(request, minimal);
        BudgetPolicy.BudgetDecision finalDecision = evaluateFinalBudget(request, view, snapshot, bounded,
                toolSnapshot, finalEstimated);
        enforceFinalLimits(view, finalDecision);
        PreparedModelCall prepared = render(request, minimal, view.windowTokens(), finalEstimated, finalDecision,
                "OVERFLOW_MINIMIZED", true, LEVEL_OVERFLOW, publishedResult);
        checkWindow(finalEstimated, view.windowTokens(), view.outputReserve());
        return prepared;
    }

    private List<TurnFact> minimizeNonReasoning(List<TurnFact> turns, Set<String> pendingIds, long coveredSeq) {
        if (CollectionUtils.isEmpty(turns)) {
            return List.of();
        }
        long pendingBoundary = turns.stream().filter(turn -> pendingIds.contains(turn.turnId()))
                .mapToLong(TurnFact::turnSeq).min().orElse(Long.MAX_VALUE);
        long latestClosed = turns.stream().filter(turn -> turn.turnSeq() < pendingBoundary)
                .mapToLong(TurnFact::turnSeq).max().orElse(Long.MIN_VALUE);
        List<TurnFact> out = new ArrayList<>();
        for (TurnFact turn : turns) {
            if (turn.turnSeq() >= pendingBoundary) {
                out.add(turn);
            } else if (turn.turnSeq() == latestClosed) {
                out.add(minimizedLatestClosedTurn(turn));
            } else if (turn.turnSeq() <= coveredSeq) {
                out.add(turn);
            } else {
                out.add(minimizedTurn(turn));
            }
        }
        return out;
    }

    private TurnFact minimizedLatestClosedTurn(TurnFact turn) {
        List<MessageFact> messages = new ArrayList<>();
        for (MessageFact message : turn.messages()) {
            List<PartFact> parts = new ArrayList<>();
            for (PartFact part : message.parts()) {
                if ("tool_result".equals(part.kind())) {
                    parts.add(new PartFact(part.partId(), part.partSeq(), part.kind(), "[summary-covered]"));
                } else {
                    parts.add(part);
                }
            }
            messages.add(new MessageFact(message.messageId(), message.messageSeq(), message.role(),
                    message.status(), parts, message.metadata()));
        }
        return new TurnFact(turn.turnId(), turn.turnSeq(), turn.epoch(), turn.clientRequestId(),
                turn.startedAt(), turn.status(), messages);
    }

    private TurnFact minimizedTurn(TurnFact turn) {
        List<MessageFact> messages = new ArrayList<>();
        for (MessageFact message : turn.messages()) {
            List<PartFact> parts = new ArrayList<>();
            for (PartFact part : message.parts()) {
                if ("text".equals(part.kind()) || "tool_result".equals(part.kind())) {
                    parts.add(new PartFact(part.partId(), part.partSeq(), part.kind(), "[summary-covered]"));
                } else {
                    parts.add(part);
                }
            }
            messages.add(new MessageFact(message.messageId(), message.messageSeq(), message.role(),
                    message.status(), parts, message.metadata()));
        }
        return new TurnFact(turn.turnId(), turn.turnSeq(), turn.epoch(), turn.clientRequestId(),
                turn.startedAt(), turn.status(), messages);
    }

    private void publishSummary(PrepareRequest request, BudgetView view, CompactionPlan plan,
                                SummaryResult result, LeaseService.Lease lease) {
        SummaryView old = view.snapshot().summaryView();
        long expectedVersion = old == null ? 0L : old.version();
        String hash = CompactionPlanner.coveredHash(view.raw(), plan.summaryCoveredSeq());
        String model = StringUtils.defaultIfBlank(result.model(), request.runtime().modelId());
        SummaryView summary = new SummaryView(UUID.randomUUID().toString(), expectedVersion + 1L,
                plan.summaryCoveredSeq(), hash, model, "v1", SummaryView.ACTIVE,
                result.inputTokens(), result.outputTokens(), Instant.now(),
                request.overflow() ? "OVERFLOW" : "AUTO", result.content());
        ClaimToken leaseToken = new ClaimToken(lease.owner(), lease.epoch(),
                Instant.now().plus(ConversationFactStore.COMPACTION_LEASE_TTL));
        factStore.publishSummary(request.sessionId(), summary, expectedVersion, view.snapshot().epoch(), leaseToken);
    }

    private void auditSummary(PrepareRequest request, CompactionPlan plan, SummaryResult result) {
        log.info("summary_call outcome=SUCCESS reasonCode={} model={} inputTokens={} outputTokens={} cachedTokens={} "
                        + "cacheHit={} q={} h={} m={} originallyCached={} fromSeq={} toSeq={} overflow={}",
                result.reasonCode(), result.model(), result.inputTokens(), result.outputTokens(),
                result.cachedTokens(), result.cacheHit(), properties.getContext().getQ(),
                properties.getContext().getH(), properties.getContext().getM(),
                request.anchor() != null && request.anchor().originallyCached(), plan.fromSeq(), plan.toSeq(),
                plan.overflowEligible());
    }

    private PreparedModelCall render(PrepareRequest request, ProjectionInput input, int window, int estimated,
                                     BudgetPolicy.BudgetDecision decision, String reason, boolean compacted,
                                     String level, SummaryResult result) {
        ModelProjection projection = projectionBuilder.build(input);
        List<ProjectionMessage> messages = new ArrayList<>(projection.messages());
        if (StringUtils.isNotBlank(request.currentUserMessage())) {
            messages.add(new ProjectionMessage("user", request.currentUserMessage()));
        }
        ModelProjection withInput = new ModelProjection(projection.system(), messages, projection.tools());
        return new PreparedModelCall(withInput, ProjectionMessages.toSpringMessages(messages), window, estimated,
                decision, reason, compacted, level, result);
    }

    private ProjectionInput buildInput(PrepareRequest request, ConversationSnapshot snapshot,
                                       List<PendingCard> pending, ContextBuilder.BoundedBusiness bounded,
                                       ToolSchemaSnapshot toolSnapshot) {
        List<TurnFact> turns = snapshot.turns();
        List<ToolResultView> views = toolResultViews(request.sessionId(), turns);
        return new ProjectionInput(request.systemRules(), bounded.text(), List.of(), turns, views,
                pendingTurnIds(pending), toolSnapshot, toProjectionSummary(snapshot.summaryView()), turns);
    }

    private static ProjectionSummary toProjectionSummary(SummaryView view) {
        if (view == null) {
            return null;
        }
        return new ProjectionSummary(view.summaryId(), view.version(), view.summaryCoveredSeq(), view.coveredHash(),
                view.promptVersion(), view.status(), view.content());
    }

    private List<ToolResultView> toolResultViews(String conversationId, List<TurnFact> turns) {
        Map<String, String> pointerFields = new LinkedHashMap<>();
        Set<String> requestedFields = new LinkedHashSet<>();
        collectArtifactPointerFields(turns, pointerFields, requestedFields);
        Map<String, ArtifactRef> refs = requestedFields.isEmpty() ? Map.of()
                : factStore.findArtifactRefs(conversationId, requestedFields);
        List<ToolResultView> views = new ArrayList<>();
        appendToolResultViews(turns, pointerFields, refs, views);
        return views;
    }

    private static void collectArtifactPointerFields(List<TurnFact> turns, Map<String, String> pointerFields,
                                                     Set<String> requestedFields) {
        for (TurnFact turn : turns) {
            for (MessageFact message : turn.messages()) {
                for (PartFact part : message.parts()) {
                    if ("artifact_ref".equals(part.kind())) {
                        String field = ArtifactRef.pointerField(part.payload());
                        pointerFields.put(partKey(turn.turnId(), part.partId()), field);
                        requestedFields.add(field);
                    }
                }
            }
        }
    }

    private static void appendToolResultViews(List<TurnFact> turns, Map<String, String> pointerFields,
                                              Map<String, ArtifactRef> refs, List<ToolResultView> views) {
        for (TurnFact turn : turns) {
            for (MessageFact message : turn.messages()) {
                for (PartFact part : message.parts()) {
                    appendToolResultView(turn.turnId(), part, pointerFields, refs, views);
                }
            }
        }
    }

    private static void appendToolResultView(String turnId, PartFact part, Map<String, String> pointerFields,
                                             Map<String, ArtifactRef> refs, List<ToolResultView> views) {
        if ("tool_result".equals(part.kind())) {
            views.add(new ToolResultView(turnId, part.partId(), part.payload(), null));
            return;
        }
        if (!"artifact_ref".equals(part.kind())) {
            return;
        }
        ArtifactRef ref = refs.get(pointerFields.get(partKey(turnId, part.partId())));
        if (ref == null) {
            throw new IllegalStateException("artifact reference missing: " + part.partId());
        }
        views.add(new ToolResultView(turnId, part.partId(), null, null, ref));
    }

    private ConversationSnapshot loadSnapshot(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            throw new IllegalArgumentException("sessionId is required");
        }
        return factStore.load(sessionId);
    }

    private LeaseService.Lease acquireCompactionLease(PrepareRequest request) {
        String key = ConversationFactStore.compactionLeaseKey(request.sessionId());
        String fenceKey = ConversationFactStore.compactionLeaseFenceKey(request.sessionId());
        String owner = StringUtils.defaultIfBlank(request.runId(), "compaction") + "-" + UUID.randomUUID();
        LeaseService.AcquireResult result = leaseService.acquireFenced(key, fenceKey,
                ConversationFactStore.COMPACTION_LEASE_TTL, owner);
        if (result.outcome() != LeaseService.AcquireOutcome.ACQUIRED || !result.created()) {
            return null;
        }
        return result.lease();
    }

    private void startLeaseRenewal(LeaseService.Lease lease) {
        TenantUser identity = RequestContextUtils.currentOrNull();
        leaseService.markDriving(lease, () -> true, identity, ConversationFactStore.COMPACTION_LEASE_TTL,
                ConversationFactStore.COMPACTION_LEASE_RENEW_INTERVAL);
    }

    private boolean consumeAttempt(PrepareRequest request) {
        return request.overflow() ? runStore.tryConsumeOverflowCompactionAttempt(request.runId(),
                request.executionClaim()) : runStore.tryConsumeAutoCompactionAttempt(request.runId(),
                request.executionClaim());
    }

    private static int resolveOutputReserve(PrepareRequest request) {
        Integer maxTokens = request.requestOptions() == null ? null : request.requestOptions().getMaxTokens();
        return maxTokens != null ? maxTokens : BudgetConfigFactory.FROZEN_OUTPUT_RESERVE;
    }

    private int estimatePrompt(PrepareRequest request, ProjectionInput input) {
        ModelProjection projection = projectionBuilder.build(input);
        List<ProjectionMessage> messages = new ArrayList<>(projection.messages());
        if (StringUtils.isNotBlank(request.currentUserMessage())) {
            messages.add(new ProjectionMessage("user", request.currentUserMessage()));
        }
        int total = request.toolCallbacks().stream()
                .mapToInt(callback -> ContextEstimator.estimate(callback.getToolDefinition().name())
                        + ContextEstimator.estimate(callback.getToolDefinition().description())
                        + ContextEstimator.estimate(callback.getToolDefinition().inputSchema()))
                .sum();
        if (request.requestOptions() != null) {
            total += 0;
        }
        for (Message message : ProjectionMessages.toSpringMessages(messages)) {
            total += ContextEstimator.estimateMessage(message);
        }
        return Math.max(0, total);
    }

    private static int estimateReasoningTokens(List<TurnFact> turns) {
        int total = 0;
        for (TurnFact turn : turns) {
            for (MessageFact message : turn.messages()) {
                Object reasoning = message.metadata() == null ? null : message.metadata().get("reasoningContent");
                if (reasoning instanceof String text) {
                    total += ContextEstimator.estimate(text);
                }
                for (PartFact part : message.parts()) {
                    if ("reasoning".equals(part.kind())) {
                        total += ContextEstimator.estimate(part.payload());
                    }
                }
            }
        }
        return total;
    }

    private static int estimateTokens(String text) {
        return ContextEstimator.estimate(text);
    }

    private boolean exceedsWindow(int estimated, int window, int outputReserve) {
        return window > 0 && estimated > window - outputReserve;
    }

    private void checkWindow(int estimated, int window, int outputReserve) {
        if (window > 0 && estimated > window - outputReserve) {
            throw tooLong("prompt estimate " + estimated + " exceeds window-outputReserve "
                    + (window - outputReserve));
        }
    }

    private static StreamViolationException tooLong(String detail) {
        return new StreamViolationException(ErrorCodes.CONTEXT_OVERFLOW, "conversation too long: " + detail);
    }

    private static Set<String> pendingTurnIds(List<PendingCard> pending) {
        Set<String> ids = new LinkedHashSet<>();
        for (PendingCard card : pending) {
            if (StringUtils.isNotBlank(card.turnId())) {
                ids.add(card.turnId());
            }
        }
        return ids;
    }

    private static String reasonCode(RuntimeException ex) {
        if (ex instanceof CodedIllegalStateException coded) {
            return StringUtils.defaultIfBlank(coded.getCode(), "SUMMARY_FAILED");
        }
        return "SUMMARY_FAILED";
    }

    private static String partKey(String turnId, String partId) {
        return turnId + "\u0000" + partId;
    }
}
