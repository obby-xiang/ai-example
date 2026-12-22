package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实 Redis RunStore 两段预检持久化整链：准备卡挂起写入 preparationHash，批准时 launch 复核通过后
 * 同一 pending.preflight 的 reportHash 通过真实 RunStore Lua 持久化更新，并可从 Redis 原始 HASH 读回。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:import-precheck-redis-runstore;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0"
})
class ImportPrecheckRedisPersistenceIntegrationTest {

    private static final Path STORAGE_ROOT = createStorageRoot();

    @DynamicPropertySource
    static void storagePath(DynamicPropertyRegistry registry) {
        registry.add("app.file.storage-path", STORAGE_ROOT::toString);
    }

    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private TaskService taskService;
    @Autowired
    private JobService jobService;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private FileStorageService fileStorage;
    @Autowired
    private ToolPreflightService preflight;

    private AiProperties properties;
    private MessageJsonCodec codec;
    private RunStore store;
    private String runId;
    private String sessionId;
    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties = new AiProperties();
        this.properties.getPark().setEnabled(true);
        this.codec = new MessageJsonCodec();
        this.store = new RunStore(this.redis, this.properties);
        this.runId = "run-import-redis-" + UUID.randomUUID();
        this.sessionId = "s-import-redis-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        try {
            if (this.store != null && this.runId != null) {
                this.store.deleteRun(this.runId);
            }
        } catch (RuntimeException ignored) {
            // best-effort test cleanup
        } finally {
            if (this.identity != null) {
                this.identity.close();
            }
        }
    }

    @Test
    void approvalPersistsLaunchPreflightOnRealRedisRunStorePending() throws Exception {
        String code = defineCode();
        Task task = this.taskService.create(Task.TaskType.IMPORT, "Redis预检-" + UUID.randomUUID());
        task = this.taskService.selectDefs(task.getId(), List.of(code));
        AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", task.getId(), "ACTIVE",
                new LinkedHashMap<>());
        this.store.create(this.runId, this.sessionId, context,
                List.of(new SystemMessage("你是配置助手"), new UserMessage("开始导入")), this.codec, 1L,
                "test-model", new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + this.runId,
                "开始导入", System.currentTimeMillis());
        GateBundle gate = gateBundle();
        ImportPrepareForm prepareForm = new ImportPrepareForm(this.store, gate.registry(), gate.gate(),
                this.codec, this.properties, this.taskService, this.jobService, this.preflight);

        ImportPrepareForm.ParkResult parked = prepareForm.parkIfDueAtUpload(this.runId, context,
                List.of(new UserMessage("start")));
        assertThat(parked).isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String toolCallId = ImportPrepareForm.toolCallId(this.runId, task.getId());
        PendingToolCall before = this.store.pending(this.runId, toolCallId);
        assertThat(before).isNotNull();
        String preparedHash = String.valueOf(before.getPreflight().get("reportHash"));
        upload(task.getId(), code, "A-v1");
        List<TaskFile> uploadRows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        TaskFile uploaded = uploadRows.getFirst();
        ImportPrepareSubmission candidate = new ImportPrepareSubmission("EXCEL", List.of(code),
                List.of(new ImportPrepareSubmission.File(uploaded.getOriginalPath(), uploaded.getFileName(), null,
                        "xlsx", List.of(code))),
                List.of(new ImportPrepareSubmission.ServerFile(code, uploaded.getFileName(), "UPLOAD",
                        uploaded.getStoragePath())));

        ConfirmGate.Submission submission = gate.gate().submitDecision(this.runId, toolCallId, true, null, null,
                candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        Task reloaded = this.taskService.findById(task.getId());
        List<TaskFile> uploads = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String launchHash = ImportPrecheckFacts.launchFactsHash(ImportPrecheckFacts.launch(task.getId(),
                ImportPrecheckFacts.sortedSelection(reloaded), uploads, this.fileStorage));
        assertThat(launchHash).isNotEqualTo(preparedHash);
        PendingToolCall persisted = this.store.pending(this.runId, toolCallId);
        assertThat(persisted.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(persisted.getPreflight()).containsEntry("reportHash", launchHash);
        assertThat(persisted.getPreflight()).containsKey("submission");
        Object raw = this.redis.opsForHash().get(this.store.pendingKey(this.runId), toolCallId);
        assertThat(raw).isNotNull();
        JsonNode rawJson = AiJsonUtils.OBJECT_MAPPER.readTree(String.valueOf(raw));
        assertThat(rawJson.path("status").asText()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(rawJson.path("preflight").path("reportHash").asText()).isEqualTo(launchHash);
        assertThat(rawJson.path("preflight").path("submission").path("mode").asText()).isEqualTo("EXCEL");
    }

    private GateBundle gateBundle() {
        RunRegistry registry = mock(RunRegistry.class);
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        when(registry.of(this.runId)).thenReturn(emitter);
        when(emitter.transcriptFullText()).thenReturn("");
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.resume(this.runId)).thenReturn(new ResumeService.ResumeResult(
                ResumeService.Outcome.ACCEPTED, Map.of("resumed", true)));
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        ConfirmGate gate = new ConfirmGate(this.store, registry, this.properties, cancellations,
                mock(ToolActivityBeacon.class), List.of(), provider, Runnable::run);
        gate.setPreflight(this.preflight);
        return new GateBundle(gate, registry);
    }

    private void upload(long taskId, String defCode, String content) throws IOException {
        var stored = this.fileStorage.store(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                defCode + ".xlsx");
        TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(defCode);
        file.setFileType("UPLOAD");
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(defCode + ".xlsx");
        this.taskFileRepository.saveAndFlush(file);
    }

    private String defineCode() {
        String code = "IPR" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName("Redis预检-" + code);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setSortOrder(99);
        this.definitionService.save(definition);
        return code;
    }

    private record GateBundle(ConfirmGate gate, RunRegistry registry) {
    }

    private static Path createStorageRoot() {
        try {
            return Files.createTempDirectory("import-precheck-redis-");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
