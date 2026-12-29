package com.example.configmgr.ai.memory;

import com.example.configmgr.ai.run.StartupResumeRunner;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.UpstreamErrorClassifier;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 包装对象参与值比较不得使用隐式拆箱的 ==/!=；CAS/哨兵比较必须保留 ==。
 * 逐操作精确计数 + 缓存区间外值的动态语义 + CAS 正向/代次失效路径。
 */
class WrapperValueComparisonStyleTest {

    private static final Path AI_MAIN = Path.of("src/main/java/com/example/configmgr/ai");

    private record ReplacedOperation(String file, String oldSnippet, String newSnippet, int newCount) {
    }

    private static final List<ReplacedOperation> REPLACED_OPERATIONS = List.of(
            new ReplacedOperation("form/DefinitionSelectionForm.java",
                    "createdTaskId != createdInBatch", "ObjectUtils.notEqual(createdTaskId, createdInBatch)", 1),
            new ReplacedOperation("form/DefinitionSelectionForm.java",
                    "idTask != taskId", "ObjectUtils.notEqual(idTask, taskId)", 1),
            new ReplacedOperation("form/DefinitionSelectionForm.java",
                    "argTask != taskId", "ObjectUtils.notEqual(argTask, taskId)", 1),
            new ReplacedOperation("gate/RunContextRefresher.java",
                    "continuationTaskId == taskId", "Objects.equals(continuationTaskId, taskId)", 1),
            new ReplacedOperation("gate/ToolTargetResolver.java",
                    "context.getTaskId() != taskId", "ObjectUtils.notEqual(context.getTaskId(), taskId)", 1),
            new ReplacedOperation("gate/SpToolCallingManager.java",
                    "frozenInput.taskId() == job.getTaskId()", "Objects.equals(frozenInput.taskId(), job.getTaskId())", 1),
            new ReplacedOperation("gate/ConfirmGate.java",
                    "current.tenantId() != snapshot.getTenantId()",
                    "ObjectUtils.notEqual(current.tenantId(), snapshot.getTenantId())", 1),
            new ReplacedOperation("gate/ConfirmGate.java",
                    "current.userId() != snapshot.getUserId()",
                    "ObjectUtils.notEqual(current.userId(), snapshot.getUserId())", 1),
            new ReplacedOperation("gate/ConfirmGate.java",
                    "pendingInput.taskId() != taskId", "ObjectUtils.notEqual(pendingInput.taskId(), taskId)", 1),
            new ReplacedOperation("gate/ConfirmGate.java",
                    "input.taskId() != taskId", "ObjectUtils.notEqual(input.taskId(), taskId)", 1),
            new ReplacedOperation("gate/HostLaunchFinalFactFactory.java",
                    "job.getTaskId() != frozenInput.taskId()",
                    "ObjectUtils.notEqual(job.getTaskId(), frozenInput.taskId())", 1),
            new ReplacedOperation("tools/AiTools.java",
                    "current.tenantId() != envelope.tenantId()",
                    "ObjectUtils.notEqual(current.tenantId(), envelope.tenantId())", 1),
            new ReplacedOperation("tools/AiTools.java",
                    "current.userId() != envelope.userId()",
                    "ObjectUtils.notEqual(current.userId(), envelope.userId())", 1),
            new ReplacedOperation("session/SessionPurgePendingStore.java",
                    "pending.executionEpoch() != execution.epoch()",
                    "ObjectUtils.notEqual(pending.executionEpoch(), execution.epoch())", 1),
            new ReplacedOperation("run/StartupResumeRunner.java",
                    "identity.tenantId() == tenantId", "Objects.equals(identity.tenantId(), tenantId)", 1),
            new ReplacedOperation("run/StartupResumeRunner.java",
                    "identity.userId() == userId", "Objects.equals(identity.userId(), userId)", 1),
            new ReplacedOperation("config/AiConfigService.java",
                    "dbVersion != snap.version()", "ObjectUtils.notEqual(dbVersion, snap.version())", 1),
            new ReplacedOperation("config/AiConfigService.java",
                    "loaded.version() == after", "Objects.equals(loaded.version(), after)", 1),
            new ReplacedOperation("run/SseChatEmitter.java",
                    "value != rawSeq", "ObjectUtils.notEqual(value, rawSeq)", 1),
            new ReplacedOperation("session/SessionGate.java",
                    "renewed != 1L", "ObjectUtils.notEqual(renewed, 1L)", 1),
            new ReplacedOperation("session/SessionGate.java",
                    "result == 1L", "Objects.equals(result, 1L)", 1),
            new ReplacedOperation("run/CreateTaskDraftStore.java",
                    "applied == 1L", "Objects.equals(applied, 1L)", 1),
            new ReplacedOperation("observe/SettlementObservationStore.java",
                    "claimed != 0L", "ObjectUtils.notEqual(claimed, 0L)", 1),
            new ReplacedOperation("run/AiTaskCreationStore.java",
                    "result == 1L", "Objects.equals(result, 1L)", 4),
            new ReplacedOperation("run/SessionActivityRenewal.java",
                    "total == 0L", "Objects.equals(total, 0L)", 1),
            new ReplacedOperation("context/ContextBreakdownService.java",
                    "MapUtils.getInteger(categories, ContextBreakdown.INPUT, 0) == 0",
                    "Objects.equals(MapUtils.getInteger(categories, ContextBreakdown.INPUT, 0), 0)", 1),
            new ReplacedOperation("run/ResilientChatService.java",
                    "unresolved.get(end) == unresolved.get(end - 1) + 1",
                    "Objects.equals(unresolved.get(end), unresolved.get(end - 1).intValue() + 1)", 1),
            new ReplacedOperation("run/UpstreamErrorClassifier.java",
                    "status == 400", "Objects.equals(status, 400)", 1),
            new ReplacedOperation("run/RunStore.java",
                    "score != tieScore", "Double.valueOf(score).compareTo(tieScore) != 0", 1)
    );

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void bindIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void releaseIdentity() {
        if (this.identity != null) {
            this.identity.close();
            this.identity = null;
        }
    }

    @Test
    void replacedWrapperComparisonsUseExactPerOperationCounts() throws Exception {
        Map<String, String> sources = new HashMap<>();
        List<String> failures = new ArrayList<>();
        for (ReplacedOperation operation : REPLACED_OPERATIONS) {
            String source = sources.computeIfAbsent(operation.file(),
                    file -> readUnchecked(AI_MAIN.resolve(file)));
            if (countOccurrences(source, operation.oldSnippet()) != 0) {
                failures.add(operation.file() + " still contains old: " + operation.oldSnippet());
            }
            int actual = countOccurrences(source, operation.newSnippet());
            if (actual != operation.newCount()) {
                failures.add(operation.file() + " expected " + operation.newCount() + " x "
                        + operation.newSnippet() + " but found " + actual);
            }
        }
        assertThat(failures).as("32 个包装比较操作必须按精确次数替换（含 AiTaskCreationStore 4 次）").isEmpty();
    }

    @Test
    void casSentinelComparisonsMustRemainIdentityEquality() throws Exception {
        String redis = Files.readString(AI_MAIN.resolve("memory/RedisChatMemoryRepository.java"), StandardCharsets.UTF_8);
        assertThat(countOccurrences(redis, "applied != null && applied == CAS_SUPERSEDED"))
                .as("两处 CAS_SUPERSEDED 哨兵比较必须保留 ==").isEqualTo(2);
        assertThat(countOccurrences(redis, "Objects.equals(applied, CAS_SUPERSEDED)"))
                .as("禁止把 CAS_SUPERSEDED 哨兵改成 Objects.equals").isZero();
        assertThat(countOccurrences(redis, "ObjectUtils.notEqual(applied, CAS_SUPERSEDED)"))
                .as("禁止把 CAS_SUPERSEDED 哨兵改成 ObjectUtils.notEqual").isZero();
    }

    @Test
    void upstreamClassifierIntegerStatusValueSemanticsPreserved() {
        assertThat(Integer.valueOf(400)).isNotSameAs(Integer.valueOf(400));
        WebClientResponseException overflow = WebClientResponseException.create(400, "Bad Request", HttpHeaders.EMPTY,
                "maximum context length exceeded".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertThat(UpstreamErrorClassifier.classify(overflow).code()).isEqualTo(ErrorCodes.CONTEXT_OVERFLOW);

        WebClientResponseException unauthorized = WebClientResponseException.create(401, "Unauthorized",
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
        assertThat(UpstreamErrorClassifier.classify(unauthorized).code()).isEqualTo(ErrorCodes.UPSTREAM_AUTH_FAILED);

        WebClientResponseException serverError = WebClientResponseException.create(503, "Unavailable",
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
        assertThat(UpstreamErrorClassifier.classify(serverError).code()).isEqualTo(ErrorCodes.UPSTREAM_UNAVAILABLE);
    }

    @Test
    void transcriptRawSeqLongValueSemanticsPreserved() throws Exception {
        assertThat(Long.valueOf(200L)).isNotSameAs(Long.valueOf(200L));
        Method method = SseChatEmitter.class.getDeclaredMethod("transcriptRawSeq", JsonNode.class, long.class);
        method.setAccessible(true);
        JsonNode node = JsonNodeFactory.instance.numberNode(200L);

        assertThat((Long) invoke(method, null, node, 200L)).isEqualTo(200L);
        assertThat((Long) invoke(method, null, node, 201L)).isNull();
        assertThat((Long) invoke(method, null, null, 200L)).isNull();
    }

    @Test
    void startupIdentityLongValueSemanticsPreserved() throws Exception {
        assertThat(Long.valueOf(1000L)).isNotSameAs(Long.valueOf(1000L));
        Method method = StartupResumeRunner.class.getDeclaredMethod("isSameIdentity",
                TenantUser.class, Long.class, Long.class);
        method.setAccessible(true);
        TenantUser identity = new TenantUser(1000L, 2000L);

        assertThat((Boolean) invoke(method, null, identity, 1000L, 2000L)).isTrue();
        assertThat((Boolean) invoke(method, null, identity, 1000L, 2001L)).isFalse();
        assertThat((Boolean) invoke(method, null, identity, null, 2000L)).isFalse();
        assertThat((Boolean) invoke(method, null, null, 1000L, 2000L)).isFalse();
    }

    @Test
    void redisCasPositiveAndSupersededPathsPreserveSentinelEquality() {
        FakeMemoryRedis fake = new FakeMemoryRedis();
        MessageJsonCodec codec = new MessageJsonCodec();
        RedisChatMemoryRepository repository = new RedisChatMemoryRepository(fake.redis, codec, Duration.ofHours(6));
        String cid = "cas-sentinel";
        List<Message> initial = List.of(new UserMessage("q-initial-200"), AssistantMessage.builder().content("a-initial-200").build());

        assertThat(repository.isRunUpserted(cid, new MemoryTurn("run-1", 1000L), initial, 40, true))
                .as("CAS 正向：首次合并写必须成功").isTrue();
        assertThat(repository.findByConversationId(cid)).extracting(Message::getText)
                .containsExactly("q-initial-200", "a-initial-200");

        MemoryWindowSnapshot baseline = repository.readWindow(cid);
        List<Message> replaced = List.of(new UserMessage("q-replaced-200"),
                AssistantMessage.builder().content("a-replaced-200").build());
        assertThat(repository.isWindowReplaced(cid, baseline, replaced))
                .as("CAS 正向：整窗替换必须成功").isTrue();
        assertThat(repository.findByConversationId(cid)).extracting(Message::getText)
                .containsExactly("q-replaced-200", "a-replaced-200");

        String generationKey = repository.keyFor(cid) + RedisChatMemoryRepository.GENERATION_SUFFIX;
        MemoryWindowSnapshot staleBaseline = repository.readWindow(cid);
        fake.values.put(generationKey, "1");
        List<String> beforeSuperseded = repository.findByConversationId(cid).stream().map(Message::getText).toList();
        assertThat(repository.isWindowReplaced(cid, staleBaseline, List.of(new UserMessage("must-not-write"))))
                .as("CAS_SUPERSEDED 哨兵：代次变化必须放弃整窗写回").isFalse();
        assertThat(repository.findByConversationId(cid)).extracting(Message::getText)
                .containsExactlyElementsOf(beforeSuperseded);

        FakeMemoryRedis runFake = new FakeMemoryRedis();
        RedisChatMemoryRepository runRepository = new RedisChatMemoryRepository(runFake.redis, codec,
                Duration.ofHours(6));
        assertThat(runRepository.isRunUpserted(cid, new MemoryTurn("run-2", 2000L), initial, 40, true))
                .as("CAS 正向：第二次合并写必须成功").isTrue();
        String runGenerationKey = runRepository.keyFor(cid) + RedisChatMemoryRepository.GENERATION_SUFFIX;
        runFake.beforeScript = () -> runFake.values.put(runGenerationKey, "1");
        assertThat(runRepository.isRunUpserted(cid, new MemoryTurn("run-3", 3000L),
                List.of(new UserMessage("must-not-merge")), 40, true))
                .as("CAS_SUPERSEDED 哨兵：合并写阶段代次变化必须放弃").isFalse();
        assertThat(runRepository.findByConversationId(cid)).extracting(Message::getText)
                .doesNotContain("must-not-merge");
    }

    private static String readUnchecked(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to read " + path, ex);
        }
    }

    private static int countOccurrences(String source, String snippet) {
        int count = 0;
        for (int index = source.indexOf(snippet); index >= 0; index = source.indexOf(snippet, index + snippet.length())) {
            count++;
        }
        return count;
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw ex;
        }
    }
}
