package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.service.AsyncJobExecutor;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * start_precheck 两段事实校验整链（真实 ToolPreflightService + ConfirmGate + SpToolCallingManager +
 * JobService + H2 + 真实文件存储；仅 RunStore/帧出口/异步执行器为测试替身）。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:import-precheck-two-stage;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0"
})
class ImportPrecheckTwoStageIntegrationTest {

    private static final Path STORAGE_ROOT = createStorageRoot();

    @DynamicPropertySource
    static void storagePath(DynamicPropertyRegistry registry) {
        registry.add("app.file.storage-path", STORAGE_ROOT::toString);
    }

    @Autowired
    private TaskService taskService;
    @MockitoSpyBean
    private JobService jobService;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private JobRepository jobRepository;
    @MockitoSpyBean
    private FileStorageService fileStorage;
    @Autowired
    private ToolPreflightService preflight;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private AsyncJobExecutor asyncJobExecutor;

    private final AtomicReference<Runnable> onResume = new AtomicReference<>(() -> {
    });
    private final AtomicReference<Long> createdJobHolder = new AtomicReference<>();
    private boolean autoExecuteOnResume = true;

    private TestRunStore store;
    private String runId;
    private String sessionId;
    private ImportPrepareForm prepareForm;
    private ConfirmGate gate;
    private SpToolCallingManager manager;
    private ExecutorService timeoutExecutor;
    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.runId = "run-import-two-stage-" + UUID.randomUUID();
        this.sessionId = "s-import-two-stage-" + UUID.randomUUID();
        this.store = new TestRunStore();
        RunRegistry registry = mock(RunRegistry.class);
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        when(registry.of(this.runId)).thenReturn(emitter);
        when(emitter.transcriptFullText()).thenReturn("");
        AiProperties properties = new AiProperties();
        properties.getPark().setEnabled(true);
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
        this.onResume.set(() -> {
            if (this.autoExecuteOnResume) {
                PendingToolCall pending = this.store.pending(this.runId, pendingToolCallId());
                this.manager.resolvePending(this.runId, prompt(), pending);
            }
        });
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.resume(this.runId)).thenAnswer(invocation -> {
            this.onResume.get().run();
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("resumed", true));
        });
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        this.gate = new ConfirmGate(this.store, registry, properties, cancellations, beacon, List.of(),
                provider, Runnable::run);
        this.gate.setPreflight(this.preflight);
        this.prepareForm = new ImportPrepareForm(this.store, registry, gate, new MessageJsonCodec(), properties,
                this.taskService, this.jobService, this.preflight);
        this.timeoutExecutor = Executors.newFixedThreadPool(2);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(toolRegistry);
        this.manager = new SpToolCallingManager(this.store, registry, gate, toolRegistry,
                new MessageJsonCodec(), beacon, cancellations, new ToolResultLimiter(properties), List.of(),
                this.preflight, null, null, null, properties, this.timeoutExecutor);
        this.manager.setJobService(this.jobService);
    }

    @AfterEach
    void tearDown() {
        this.timeoutExecutor.shutdownNow();
        this.identity.close();
    }

    @AfterAll
    static void removeStorage() throws IOException {
        if (!Files.exists(STORAGE_ROOT)) {
            return;
        }
        try (var walk = Files.walk(STORAGE_ROOT)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void parkAfterSubmittedSelectionWithRealPreflightParksWithoutUpload() {
        String codeA = defineCode();
        String codeB = defineCode();
        Task task = this.taskService.create(Task.TaskType.IMPORT, "两段事实-提交-" + UUID.randomUUID());
        AiContext context = importContext(task.getId());
        seedRun(context);

        ImportPrepareForm.ParkResult result = this.prepareForm.parkAfterSubmittedSelection(this.runId, context,
                List.of(codeA, codeB), List.of(new UserMessage("submit")));

        assertThat(result).isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        PendingToolCall parked = this.store.pending(this.runId, pendingToolCallId());
        assertThat(parked).isNotNull();
        assertThat(parked.getName()).isEqualTo("start_precheck");
        assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(parked.isHostIssued()).isTrue();
        Task reloaded = this.taskService.findById(task.getId());
        assertThat(reloaded.getCurrentStep()).isEqualTo("UPLOAD");
        assertThat(reloaded.getItems()).extracting(item -> item.getDefCode())
                .containsExactlyInAnyOrder(codeA, codeB);
        String expected = ImportPrecheckFacts.preparationHash(ImportPrecheckFacts.preparation(task.getId(),
                reloaded, false, false, false));
        assertThat(parked.getPreflight()).containsEntry("reportHash", expected);
    }

    @Test
    void firstSelectionWithoutUploadCanParkPrepareCardWithPreparationHash() {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);

        ImportPrepareForm.ParkResult result = this.prepareForm.parkIfDueAtUpload(this.runId, context,
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        PendingToolCall parked = this.store.pending(this.runId, pendingToolCallId());
        assertThat(parked).isNotNull();
        assertThat(parked.getName()).isEqualTo("start_precheck");
        assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        Task reloaded = this.taskService.findById(task.getId());
        String expected = ImportPrecheckFacts.preparationHash(ImportPrecheckFacts.preparation(task.getId(),
                reloaded, false, false, false));
        assertThat(parked.getPreflight()).containsEntry("reportHash", expected);
    }

    @Test
    void inCardUploadAfterParkingAllowsApprovalAndCreatesPrecheckJob() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-data-v1");
        upload(task.getId(), "B", "B-data-v1");

        assertThat(this.gateSubmitApproved()).isTrue();

        PendingToolCall settled = this.store.pending(this.runId, pendingToolCallId());
        assertThat(settled.isExecuted()).isTrue();
        assertThat(settled.effectiveOutcome().name()).isEqualTo("OK");
        assertThat(settled.getCreatedJobId()).isNotNull();
        Job job = this.jobRepository.findById(settled.getCreatedJobId()).orElseThrow();
        assertThat(job.getTaskId()).isEqualTo(task.getId());
        assertThat(job.getJobType()).isEqualTo(Job.JobType.PRECHECK);
        assertThat(this.taskService.findById(task.getId()).getCurrentStep()).isEqualTo("PRECHECK");
        assertThat(settled.getPreflight()).containsEntry("reportHash", currentLaunchFactsHash(task.getId()));
        Map<String, Object> stored = storedSubmission(settled);
        assertThat(stored.keySet()).as("批准成功必须带完整 submission（mode/defCodes/files/serverFiles）")
                .containsExactly("mode", "defCodes", "files", "serverFiles");
        assertThat(submissionFiles(stored)).hasSize(2);
        assertThat(submissionServerFiles(stored)).hasSize(2);
    }

    @Test
    void sameCountSelectionChangeIsRejectedAtApproval() {
        String codeA = defineCode();
        String codeB = defineCode();
        String codeC = defineCode();
        Task task = importTask(codeA, codeB);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        Task updated = this.taskService.selectDefs(task.getId(), List.of(codeA, codeC));
        assertThat(updated.getItems()).hasSize(2);

        assertThatThrownBy(this::gateSubmitApproved).isInstanceOf(IllegalArgumentException.class);

        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
        assertThat(this.taskService.findById(task.getId()).getCurrentStep()).isEqualTo("UPLOAD");
    }

    @Test
    void replaceBeforeApprovalIsAllowedUsingLatestLaunchFacts() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-v1");
        upload(task.getId(), "A", "A-v2");

        assertThat(this.gateSubmitApproved()).isTrue();

        PendingToolCall settled = this.store.pending(this.runId, pendingToolCallId());
        assertThat(settled.getPreflight()).containsEntry("reportHash", currentLaunchFactsHash(task.getId()));
        assertThat(settled.getCreatedJobId()).isNotNull();
        assertThat(this.jobRepository.findByTaskId(task.getId())).hasSize(1);
    }

    @Test
    void approvalBaselineAndExecutionStagesEachDigestCurrentFilesOnce() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-data-v1");
        upload(task.getId(), "B", "B-data-v1");
        List<TaskFile> uploaded = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        List<String> keys = uploaded.stream().map(TaskFile::getStoragePath).toList();
        this.autoExecuteOnResume = false;
        clearInvocations(this.fileStorage);

        assertThat(this.gateSubmitApproved()).isTrue();

        for (String key : keys) {
            verify(this.fileStorage, times(1)).digest(key);
        }
        String approvedHash = String.valueOf(this.store.pending(this.runId, pendingToolCallId())
                .getPreflight().get("reportHash"));
        clearInvocations(this.fileStorage);
        List<List<Long>> digestCountsInsideLock = new ArrayList<>();
        doAnswer(invocation -> {
            digestCountsInsideLock.add(keys.stream().map(this::digestCalls).toList());
            return invocation.callRealMethod();
        }).when(this.jobService).createAndStartPrecheck(eq(task.getId()), eq(approvedHash), any());

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, pendingToolCallId()));

        assertThat(text).contains("预检作业已创建");
        assertThat(digestCountsInsideLock).containsExactly(List.of(1L, 1L));
        for (String key : keys) {
            verify(this.fileStorage, times(2)).digest(key);
        }
    }

    @Test
    void sameStorageKeyContentReplacementAfterApprovalFailsClosedBeforeAndInsideLock() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(this.gateSubmitApproved()).isTrue();
        TaskFile file = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD").getFirst();
        Files.write(this.fileStorage.resolve(file.getStoragePath()), "A-v2".getBytes(StandardCharsets.UTF_8));

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.store.pending(this.runId, pendingToolCallId()).effectiveCode())
                .isEqualTo("PRECHECK_STALE");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void sameStorageKeyContentReplacementDuringLockFailsClosed() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(this.gateSubmitApproved()).isTrue();
        doAnswer(invocation -> {
            TaskFile file = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD").getFirst();
            Files.write(this.fileStorage.resolve(file.getStoragePath()),
                    "A-v2".getBytes(StandardCharsets.UTF_8));
            return invocation.callRealMethod();
        }).when(this.jobService).createAndStartPrecheck(eq(task.getId()), anyString(), any());

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.store.pending(this.runId, pendingToolCallId()).effectiveCode())
                .isEqualTo("PRECHECK_STALE");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void freshPreflightInstanceRecomputesPersistedApprovedHashAndFailsClosed() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(this.gateSubmitApproved()).isTrue();
        String approvedHash = String.valueOf(this.store.pending(this.runId, pendingToolCallId())
                .getPreflight().get("reportHash"));
        TaskFile file = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD").getFirst();
        Files.write(this.fileStorage.resolve(file.getStoragePath()), "A-v2".getBytes(StandardCharsets.UTF_8));
        ToolPreflightService freshPreflight = new ToolPreflightService(this.jobService, this.taskFileRepository,
                this.definitionService);
        @SuppressWarnings("unchecked")
        ObjectProvider<FileStorageService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(this.fileStorage);
        freshPreflight.setFileStorageProvider(provider);
        ToolPreflightService.PreflightReport freshLaunch = freshPreflight.inspectStartPrecheckLaunch(
                "{\"taskId\":" + task.getId() + "}", context);
        assertThat(freshLaunch.reportHash()).isNotEqualTo(approvedHash);
        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(task.getId(), approvedHash, null))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("PRECHECK_STALE"));
        ReflectionTestUtils.setField(this.manager, "preflight", freshPreflight);
        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, pendingToolCallId()));
        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void uploadDriftAfterManagerVerificationFailsInsideJobServiceLock() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-v1");
        String defCode = this.taskService.findById(task.getId()).getItems().getFirst().getDefCode();
        this.autoExecuteOnResume = false;
        assertThat(this.gateSubmitApproved()).isTrue();
        doAnswer(invocation -> {
            driftUploadInNewTransaction(task.getId(), defCode, "A-v2");
            return invocation.callRealMethod();
        }).when(this.jobService).createAndStartPrecheck(anyLong(), anyString(), any());

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        PendingToolCall settled = this.store.pending(this.runId, pendingToolCallId());
        assertThat(settled.effectiveOutcome().name()).isEqualTo("FAILED");
        assertThat(settled.effectiveCode()).isEqualTo("PRECHECK_STALE");
        verify(this.jobService).createAndStartPrecheck(eq(task.getId()), anyString(), any());
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
        assertThat(this.taskService.findById(task.getId()).getCurrentStep()).isEqualTo("UPLOAD");
    }

    @Test
    void replaceAfterApprovalFailsClosedWithoutCreatingJob() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(this.gateSubmitApproved()).isTrue();
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.APPROVED);
        upload(task.getId(), "A", "A-v2");

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        PendingToolCall settled = this.store.pending(this.runId, pendingToolCallId());
        assertThat(settled.effectiveOutcome().name()).isEqualTo("BLOCKED");
        assertThat(settled.effectiveCode()).isEqualTo("PRECHECK_STALE");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
        assertThat(this.taskService.findById(task.getId()).getCurrentStep()).isEqualTo("UPLOAD");
    }

    @Test
    void deleteAfterApprovalFailsClosedWithoutCreatingJob() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(this.gateSubmitApproved()).isTrue();
        String defCode = this.taskService.findById(task.getId()).getItems().getFirst().getDefCode();
        TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), defCode, "UPLOAD")
                .orElseThrow();
        this.taskFileRepository.delete(file);
        this.taskFileRepository.flush();

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.store.pending(this.runId, pendingToolCallId()).effectiveOutcome().name())
                .isEqualTo("BLOCKED");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void invalidUploadMetadataAndConflictFailClosed() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        TaskFile broken = new TaskFile();
        broken.setTaskId(task.getId());
        broken.setDefCode("A");
        broken.setFileType("UPLOAD");
        broken.setStoragePath("missing-" + UUID.randomUUID() + ".xlsx");
        broken.setOriginalPath(broken.getStoragePath());
        broken.setFileName("A.xlsx");
        this.taskFileRepository.saveAndFlush(broken);

        assertThatThrownBy(this::gateSubmitApproved).isInstanceOf(IllegalArgumentException.class);
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void inFlightPrecheckConflictPreventsParkingPrepareCard() {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        Job inFlight = new Job();
        inFlight.setTaskId(task.getId());
        inFlight.setJobType(Job.JobType.PRECHECK);
        inFlight.setStatus(Job.JobStatus.PENDING);
        this.jobRepository.save(inFlight);
        seedRun(context);

        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.NOT_DUE);
    }

    @Test
    void excelSubmissionIsValidatedAndNormalizedFromAuthoritativeRows() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-data-v1");
        upload(task.getId(), "B", "B-data-v2");
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String candidateJson = excelSubmissionJson(rows, true);
        ImportPrepareSubmission candidate = AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson,
                ImportPrepareSubmission.class);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall settled = this.store.pending(this.runId, pendingToolCallId());
        assertThat(settled.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(settled.getPreflight()).containsEntry("reportHash", currentLaunchFactsHash(task.getId()));
        Map<String, Object> stored = storedSubmission(settled);
        assertThat(stored).containsEntry("mode", "EXCEL");
        assertThat(stored.keySet()).containsExactly("mode", "defCodes", "files", "serverFiles");
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(2);
        Map<String, Object> fileA = files.stream().filter(item -> ((List<?>) item.get("coveredDefCodes"))
                .contains(rows.getFirst().getDefCode())).findFirst().orElseThrow();
        TaskFile rowA = rows.stream().filter(row -> row.getDefCode().equals(rowA(fileA)))
                .findFirst().orElseThrow();
        assertThat(fileA).containsEntry("uploadFileId", rowA.getOriginalPath())
                .containsEntry("fileName", rowA.getFileName())
                .containsEntry("type", "xlsx");
        assertThat(fileA.get("size")).as("服务端能提供大小：以权威摘要大小为准（客户端展示值被替换）")
                .isEqualTo((int) Files.size(this.fileStorage.resolve(rowA.getStoragePath())));
        List<Map<String, Object>> serverFiles = submissionServerFiles(stored);
        assertThat(serverFiles).hasSize(2);
        for (TaskFile row : rows) {
            Map<String, Object> matched = serverFiles.stream()
                    .filter(item -> row.getDefCode().equals(item.get("defCode"))).findFirst().orElseThrow();
            assertThat(matched).containsEntry("fileName", row.getFileName())
                    .containsEntry("fileType", "UPLOAD")
                    .containsEntry("storageKey", row.getStoragePath());
        }
    }

    @Test
    void excelExistingRowsWithoutClientSizeAcceptAndFillAuthoritativeSize() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-data-v1");
        upload(task.getId(), "B", "B-data-v2");
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String candidateJson = excelSubmissionJson(rows, true);
        ImportPrepareSubmission candidate = AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson,
                ImportPrepareSubmission.class);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).as("已有 UPLOAD 行候选缺省 size 不得导致拒绝")
                .isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertAuthoritativeExcelSizes(storedSubmission(this.store.pending(this.runId, pendingToolCallId())), rows);
    }

    @Test
    void excelMixedClientSizeAndOmittedRowsNormalizeToAuthoritativeSize() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-data-v1");
        upload(task.getId(), "B", "B-data-v2");
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String candidateJson = excelSubmissionJson(rows, true, 999L);
        ImportPrepareSubmission candidate = AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson,
                ImportPrepareSubmission.class);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).as("混合行（一行带展示 size、一行缺省）均可批准")
                .isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        Map<String, Object> stored = storedSubmission(this.store.pending(this.runId, pendingToolCallId()));
        assertThat(submissionFiles(stored)).extracting(file -> file.get("size"))
                .as("客户端展示 size（999）不得保留：两行都以 launch facts 权威 size 为准")
                .doesNotContain(999);
        assertAuthoritativeExcelSizes(stored, rows);
    }

    private void assertAuthoritativeExcelSizes(Map<String, Object> stored, List<TaskFile> rows) throws Exception {
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(rows.size());
        for (TaskFile row : rows) {
            Map<String, Object> matched = files.stream()
                    .filter(item -> ((List<?>) item.get("coveredDefCodes")).contains(row.getDefCode()))
                    .findFirst().orElseThrow();
            assertThat(matched.get("size")).as("以同一 launch facts 的服务端权威 size 填充 defCode=%s",
                            row.getDefCode())
                    .isEqualTo((int) Files.size(this.fileStorage.resolve(row.getStoragePath())));
        }
    }

    @Test
    void zipSubmissionRequiresSingleAuthorityGroupCoveringAllSelectedDefCodes() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        uploadZipGroup(task.getId(), "zip-upload-1", Map.of("A", "A-zip-data", "B", "B-zip-data"));
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String candidateJson = zipSubmissionJson(rows, "zip-upload-1", "bundle.zip", allCodes(rows), 512);
        ImportPrepareSubmission candidate = AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson,
                ImportPrepareSubmission.class);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        Map<String, Object> stored = storedSubmission(this.store.pending(this.runId, pendingToolCallId()));
        assertThat(stored).containsEntry("mode", "ZIP");
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(1);
        assertThat(files.getFirst()).containsEntry("uploadFileId", "zip-upload-1")
                .containsEntry("fileName", "bundle.zip")
                .containsEntry("type", "zip")
                .containsEntry("size", 512);
        assertThat(files.getFirst().get("coveredDefCodes")).isEqualTo(allCodes(rows));
        assertThat(submissionServerFiles(stored)).hasSize(2);
    }

    @Test
    void zipExistingRowsWithoutClientSizeKeepNullSizeWithoutFabricatingZero() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        uploadZipGroup(task.getId(), "zip-upload-1", Map.of("A", "A-zip-data", "B", "B-zip-data"));
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String candidateJson = zipSubmissionJson(rows, "zip-upload-1", "bundle.zip", allCodes(rows), null);
        ImportPrepareSubmission candidate = AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson,
                ImportPrepareSubmission.class);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).as("客户端缺省 size 不得导致拒绝").isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        Map<String, Object> stored = storedSubmission(this.store.pending(this.runId, pendingToolCallId()));
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(1);
        assertThat(files.getFirst()).as("ZIP 无服务端权威 size 事实且客户端缺省：不输出、不伪造 0")
                .doesNotContainKey("size").doesNotContainValue(0)
                .containsEntry("uploadFileId", "zip-upload-1");
    }

    @Test
    void zipServerOnlyCandidateUsingUploadIdAsDisplayNameIsAccepted() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        uploadZipGroup(task.getId(), "zip-upload-1", Map.of("A", "A-zip-data", "B", "B-zip-data"));
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String candidateJson = zipSubmissionJson(rows, "zip-upload-1", "zip-upload-1", allCodes(rows), null);
        ImportPrepareSubmission candidate = AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson,
                ImportPrepareSubmission.class);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        Map<String, Object> stored = storedSubmission(this.store.pending(this.runId, pendingToolCallId()));
        assertThat(stored).containsEntry("mode", "ZIP");
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(1);
        assertThat(files.getFirst()).containsEntry("uploadFileId", "zip-upload-1")
                .containsEntry("fileName", "zip-upload-1")
                .containsEntry("type", "zip")
                .doesNotContainKey("size");
        assertThat(files.getFirst().get("coveredDefCodes")).isEqualTo(allCodes(rows));
        assertThat(submissionServerFiles(stored)).hasSize(2);
        assertThat(this.jobRepository.findByTaskId(task.getId())).hasSize(1);
    }

    @Test
    void zipSubmissionRejectsMixedUploadFileIdsAndPartialCoverage() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-data-v1");
        upload(task.getId(), "B", "B-data-v2");
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String mixedZip = zipSubmissionJson(rows, rows.getFirst().getOriginalPath(), "bundle.zip", allCodes(rows), 512);

        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                AiJsonUtils.OBJECT_MAPPER.readValue(mixedZip, ImportPrepareSubmission.class)))
                .as("ZIP 不得混合多个 uploadFileId").isInstanceOf(IllegalArgumentException.class);
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getPreflight()).doesNotContainKey("submission");

        uploadZipGroup(task.getId(), "zip-upload-2", Map.of("A", "A-zip-data", "B", "B-zip-data"));
        List<TaskFile> zipRows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        String partial = zipSubmissionJson(zipRows, "zip-upload-2", "bundle.zip",
                List.of(zipRows.getFirst().getDefCode()), 512);

        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                AiJsonUtils.OBJECT_MAPPER.readValue(partial, ImportPrepareSubmission.class)))
                .as("ZIP 必须覆盖全部选择项").isInstanceOf(IllegalArgumentException.class);
        PendingToolCall pending = this.store.pending(this.runId, pendingToolCallId());
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getPreflight()).doesNotContainKey("submission");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void excelSubmissionRejectsMixedFileIdsDuplicateCodesAndForbiddenFields() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        upload(task.getId(), "A", "A-data-v1");
        upload(task.getId(), "B", "B-data-v2");
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");

        String duplicateCodes = excelSubmissionJson(rows, true).replace("\"coveredDefCodes\":[\""
                + rows.getFirst().getDefCode() + "\"]", "\"coveredDefCodes\":[\"" + rows.getFirst().getDefCode()
                + "\",\"" + rows.getFirst().getDefCode() + "\"]");
        String wrongUploadId = excelSubmissionJson(rows, false);
        String forbidden = excelSubmissionJson(rows, true).replaceFirst("\\{", "{\"contentBase64\":\"AAAA\",");
        String partial = excelSubmissionJson(rows.subList(0, 1), true);

        for (String invalid : List.of(duplicateCodes, wrongUploadId, forbidden, partial)) {
            assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                    AiJsonUtils.OBJECT_MAPPER.readValue(invalid, ImportPrepareSubmission.class)))
                    .as("非法提交必须拒绝：%s", invalid).isInstanceOf(IllegalArgumentException.class);
        }
        PendingToolCall pending = this.store.pending(this.runId, pendingToolCallId());
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getPreflight()).doesNotContainKey("submission");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    private static String rowA(Map<String, Object> file) {
        return String.valueOf(((List<?>) file.get("coveredDefCodes")).getFirst());
    }

    private List<String> allCodes(List<TaskFile> rows) {
        return rows.stream().map(TaskFile::getDefCode).sorted().toList();
    }

    private String excelSubmissionJson(List<TaskFile> rows, boolean matchingUploadIds) throws Exception {
        return excelSubmissionJson(rows, matchingUploadIds, null);
    }

    private String excelSubmissionJson(List<TaskFile> rows, boolean matchingUploadIds, Long firstFileSize)
            throws Exception {
        List<Map<String, Object>> files = new ArrayList<>();
        for (int index = 0; index < rows.size(); index++) {
            TaskFile row = rows.get(index);
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("fileId", matchingUploadIds ? row.getOriginalPath() : "wrong-" + index);
            file.put("fileName", row.getFileName());
            if (index == 0 && firstFileSize != null) {
                file.put("size", firstFileSize);
            }
            file.put("type", "xlsx");
            file.put("coveredDefCodes", List.of(row.getDefCode()));
            files.add(file);
        }
        return submissionJson("EXCEL", rows, files);
    }

    private String zipSubmissionJson(List<TaskFile> rows, String uploadFileId, String fileName,
                                     List<String> coveredCodes, Integer clientSize) throws Exception {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("uploadFileId", uploadFileId);
        file.put("fileName", fileName);
        if (clientSize != null) {
            file.put("size", clientSize);
        }
        file.put("type", "zip");
        file.put("coveredDefCodes", coveredCodes);
        return submissionJson("ZIP", rows, List.of(file));
    }

    private String submissionJson(String mode, List<TaskFile> rows, List<Map<String, Object>> files)
            throws Exception {
        Map<String, Object> submission = new LinkedHashMap<>();
        submission.put("mode", mode);
        submission.put("defCodes", allCodes(rows));
        submission.put("files", files);
        List<Map<String, Object>> serverFiles = new ArrayList<>();
        for (TaskFile row : rows) {
            Map<String, Object> serverFile = new LinkedHashMap<>();
            serverFile.put("defCode", row.getDefCode());
            serverFile.put("fileName", row.getFileName());
            serverFile.put("fileType", "UPLOAD");
            serverFile.put("storageKey", row.getStoragePath());
            serverFiles.add(serverFile);
        }
        submission.put("serverFiles", serverFiles);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(submission);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> storedSubmission(PendingToolCall pending) {
        Object stored = pending.getPreflight().get("submission");
        assertThat(stored).isInstanceOf(Map.class);
        return (Map<String, Object>) stored;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> submissionFiles(Map<String, Object> stored) {
        return (List<Map<String, Object>>) stored.get("files");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> submissionServerFiles(Map<String, Object> stored) {
        return (List<Map<String, Object>>) stored.get("serverFiles");
    }

    private void uploadZipGroup(long taskId, String uploadFileId, Map<String, String> contentsByShortCode)
            throws Exception {
        for (Map.Entry<String, String> entry : contentsByShortCode.entrySet()) {
            String defCode = this.taskService.findById(taskId).getItems().stream()
                    .map(item -> item.getDefCode()).filter(code -> code.startsWith(entry.getKey() + "_"))
                    .findFirst().orElseThrow();
            String fileName = defCode + ".xlsx";
            var stored = this.fileStorage.store(new ByteArrayInputStream(entry.getValue()
                    .getBytes(StandardCharsets.UTF_8)), fileName);
            TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                    .orElseGet(TaskFile::new);
            file.setTaskId(taskId);
            file.setDefCode(defCode);
            file.setFileType("UPLOAD");
            file.setStoragePath(stored.key());
            file.setOriginalPath(uploadFileId);
            file.setFileName(fileName);
            this.taskFileRepository.saveAndFlush(file);
        }
    }

    private boolean gateSubmitApproved() {
        long taskId = AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId();
        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidateForTask(taskId));
        return submission.outcome() == ConfirmGate.Outcome.ACCEPTED;
    }

    /**
     * 由当前权威行构造 EXCEL 白名单候选（客户端 {@code size} 缺省 —— 契约要求服务端以 launch facts 权威
     * size 填充，缺省不得导致拒绝）。
     */
    private ImportPrepareSubmission candidateForTask(long taskId) {
        Task task = this.taskService.findById(taskId);
        List<String> codes = ImportPrecheckFacts.sortedSelection(task);
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(taskId, "UPLOAD");
        List<ImportPrepareSubmission.File> files = new ArrayList<>();
        List<ImportPrepareSubmission.ServerFile> serverFiles = new ArrayList<>();
        for (TaskFile row : rows) {
            files.add(new ImportPrepareSubmission.File(row.getOriginalPath(), row.getFileName(), null, "xlsx",
                    List.of(row.getDefCode())));
            serverFiles.add(new ImportPrepareSubmission.ServerFile(row.getDefCode(), row.getFileName(), "UPLOAD",
                    row.getStoragePath()));
        }
        return new ImportPrepareSubmission("EXCEL", codes, files, serverFiles);
    }

    private String pendingToolCallId() {
        Long taskId = AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId();
        return ImportPrepareForm.toolCallId(this.runId, taskId);
    }

    private long digestCalls(String key) {
        return mockingDetails(this.fileStorage).getInvocations().stream()
                .filter(invocation -> "digest".equals(invocation.getMethod().getName())
                        && key.equals(invocation.getArgument(0)))
                .count();
    }

    private String currentLaunchFactsHash(long taskId) {
        Task task = this.taskService.findById(taskId);
        List<TaskFile> uploads = this.taskFileRepository.findByTaskIdAndFileType(taskId, "UPLOAD");
        ImportPrecheckFacts.LaunchSnapshot snapshot = ImportPrecheckFacts.launch(taskId,
                ImportPrecheckFacts.sortedSelection(task), uploads, this.fileStorage);
        return ImportPrecheckFacts.launchFactsHash(snapshot);
    }

    private String defineCode() {
        String code = "IPT" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName("两段事实-" + code);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setSortOrder(99);
        this.definitionService.save(definition);
        return code;
    }

    private Task importTask(String... defCodes) {
        String[] codes = new String[defCodes.length];
        for (int i = 0; i < defCodes.length; i++) {
            codes[i] = "A".equals(defCodes[i]) || "B".equals(defCodes[i]) ? defineFixed(defCodes[i]) : defCodes[i];
        }
        Task task = this.taskService.create(Task.TaskType.IMPORT, "两段事实-" + UUID.randomUUID());
        return this.taskService.selectDefs(task.getId(), List.of(codes));
    }

    private String defineFixed(String shortCode) {
        String code = shortCode + "_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName("两段事实-" + code);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setSortOrder(99);
        this.definitionService.save(definition);
        return code;
    }

    private AiContext importContext(long taskId) {
        return AiContext.of("import", "IMPORT", "UPLOAD", taskId, "ACTIVE", new LinkedHashMap<>());
    }

    private void seedRun(AiContext context) {
        RunSnapshot snapshot = this.store.seedRun(this.runId, this.sessionId);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setCreatedBy("test-instance");
        snapshot.setCreatedAtMs(System.currentTimeMillis());
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(context.toMap());
        snapshot.setMessageJson(new MessageJsonCodec().serializeAll(
                List.of(new SystemMessage("你是配置助手"), new UserMessage("开始导入"))));
        this.store.save(snapshot);
    }

    private void driftUploadInNewTransaction(long taskId, String defCode, String content) throws IOException {
        var stored = this.fileStorage.store(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                defCode + ".xlsx");
        TransactionTemplate tx = new TransactionTemplate(this.transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> {
            TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                    .orElseThrow();
            file.setStoragePath(stored.key());
            file.setOriginalPath(stored.key());
            this.taskFileRepository.saveAndFlush(file);
        });
    }

    private void upload(long taskId, String shortCode, String content) throws Exception {
        String prefix = shortCode + "_";
        String defCode = this.taskService.findById(taskId).getItems().stream()
                .map(item -> item.getDefCode()).filter(code -> code.startsWith(prefix)).findFirst().orElseThrow();
        String fileName = defCode + ".xlsx";
        var stored = this.fileStorage.store(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                fileName);
        TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(defCode);
        file.setFileType("UPLOAD");
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(fileName);
        this.taskFileRepository.saveAndFlush(file);
    }

    private Prompt prompt() {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", this.runId);
        toolContext.put("sessionId", this.sessionId);
        toolContext.put(PendingToolCall.CREATED_JOB_ID, this.createdJobHolder);
        return new Prompt(List.of(new UserMessage("执行预检")),
                ToolCallingChatOptions.builder().toolContext(toolContext).build());
    }

    private static Path createStorageRoot() {
        try {
            return Files.createTempDirectory("import-precheck-two-stage-");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class TestRunStore extends InMemoryRunStore {

        private TestRunStore() {
            super(true);
        }

        @Override
        public void completeExecution(String runId, PendingToolCall pending, long claimedEpoch, String claimedBy) {
            putPending(runId, pending);
        }

        @Override
        public SnapshotOwner snapshotOwner(String runId) {
            return new SnapshotOwner(SnapshotOwner.State.ATTRIBUTED, "s-" + runId);
        }
    }
}
