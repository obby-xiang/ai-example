package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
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
        this.manager = new SpToolCallingManager(this.store, registry, gate, mock(ToolRegistry.class),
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

        assertThat(text).contains("预检作业已启动");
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

    private boolean gateSubmitApproved() {
        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null);
        return submission.outcome() == ConfirmGate.Outcome.ACCEPTED;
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
