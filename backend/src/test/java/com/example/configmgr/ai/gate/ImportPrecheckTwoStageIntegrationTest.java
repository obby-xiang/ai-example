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
import com.example.configmgr.file.FileUploadMetadataStore;
import com.example.configmgr.file.FileUploadService;
import com.example.configmgr.file.ImportUploadCandidateStore;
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
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockMultipartFile;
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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * start_precheck 临时上传受理 + 执行前复核整链（真实 ToolPreflightService + ConfirmGate +
 * SpToolCallingManager + JobService + H2 + 真实文件存储/通用上传元数据；RunStore/帧出口/异步执行器为替身）。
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
    @Autowired
    private FileUploadService fileUploadService;
    @Autowired
    private FileUploadMetadataStore metadataStore;
    @Autowired
    private ImportUploadCandidateStore candidateStore;
    @Autowired
    private ImportCommitVerifier commitVerifier;
    @Autowired
    private ApplicationContext applicationContext;

    @MockitoBean
    private AsyncJobExecutor asyncJobExecutor;

    private final AtomicReference<Runnable> onResume = new AtomicReference<>(() -> {
    });
    private final List<String> tempUploadIds = new ArrayList<>();
    private final Map<String, String> tempByCode = new LinkedHashMap<>();
    private String lastZipId;
    private String lastZipName;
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
        wireProjection();
        ReflectionTestUtils.invokeMethod(this.store, "setImportCandidateCleaner",
                new ImportCandidateCleanerImpl(this.candidateStore));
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
                PendingToolCall pending = this.store.pendingRaw(this.runId, pendingToolCallId());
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
        ReflectionTestUtils.setField(this.gate, "importSubmissions",
                new ImportSubmissionService(this.transactionManager, this.taskService, this.taskFileRepository,
                        this.fileUploadService, this.fileStorage, this.candidateStore, this.store, this.commitVerifier,
                        this.preflight));
        this.prepareForm = new ImportPrepareForm(this.store, registry, this.gate, new MessageJsonCodec(), properties,
                this.taskService, this.jobService, this.preflight);
        this.timeoutExecutor = Executors.newFixedThreadPool(2);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(toolRegistry);
        this.manager = new SpToolCallingManager(this.store, registry, this.gate, toolRegistry,
                new MessageJsonCodec(), beacon, cancellations, new ToolResultLimiter(properties), List.of(),
                this.preflight, null, null, null, properties, this.timeoutExecutor);
        this.manager.setJobService(this.jobService);
    }

    private void wireProjection() {
        ReflectionTestUtils.invokeMethod(this.store, "setImportAcceptanceProjection", this.commitVerifier);
    }

    @AfterEach
    void tearDown() {
        if (this.timeoutExecutor != null) {
            this.timeoutExecutor.shutdownNow();
        }
        for (String fileId : this.tempUploadIds) {
            this.metadataStore.discard(1L, 101L, fileId);
            this.fileStorage.delete(fileId);
        }
        if (this.identity != null) {
            this.identity.close();
        }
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
        assertThat(parked.getName()).isEqualTo("start_precheck");
        Task reloaded = this.taskService.findById(task.getId());
        String expected = ImportPrecheckFacts.preparationHash(ImportPrecheckFacts.preparation(task.getId(),
                reloaded, false, false, false));
        assertThat(parked.getPreflight()).containsEntry("reportHash", expected);
    }

    @Test
    void tempUploadApprovalCreatesPrecheckJobWithNormalizedSubmission() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-data-v1");
        tempXlsx(task.getId(), "B", "B-data-v1");

        assertThat(gateSubmitApproved()).isTrue();

        PendingToolCall settled = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(settled.isExecuted()).isTrue();
        assertThat(settled.effectiveOutcome().name()).isEqualTo("OK");
        assertThat(settled.getCreatedJobId()).isNotNull();
        Job job = this.jobRepository.findById(settled.getCreatedJobId()).orElseThrow();
        assertThat(job.getTaskId()).isEqualTo(task.getId());
        assertThat(job.getJobType()).isEqualTo(Job.JobType.PRECHECK);
        assertThat(this.taskService.findById(task.getId()).getCurrentStep()).isEqualTo("PRECHECK");
        assertThat(settled.getPreflight()).containsEntry("reportHash", currentLaunchFactsHash(task.getId()));
        Map<String, Object> stored = storedSubmission(settled);
        assertThat(stored.keySet()).containsExactly("mode", "defCodes", "files", "serverFiles");
        assertThat(stored).containsEntry("mode", "EXCEL");
        assertThat(submissionFiles(stored)).hasSize(2);
        assertThat(submissionServerFiles(stored)).hasSize(2);
        for (String fileId : this.tempByCode.values()) {
            assertThat(this.metadataStore.find(1L, 101L, fileId)).isEmpty();
            assertThat(this.fileStorage.resolve(fileId)).exists();
        }
    }

    @Test
    void sameCountSelectionChangeIsRejectedAtApprovalWithoutFormalRows() throws Exception {
        String codeC = defineCode();
        Task task = importTask("A", "B");
        String codeA = defCodeOf(task.getId(), "A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-data");
        tempXlsx(task.getId(), "B", "B-data");
        Task updated = this.taskService.selectDefs(task.getId(), List.of(codeA, codeC));
        assertThat(updated.getItems()).hasSize(2);

        assertThatThrownBy(this::gateSubmitApproved).isInstanceOf(IllegalArgumentException.class);

        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).isEmpty();
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
        assertThat(this.taskService.findById(task.getId()).getCurrentStep()).isEqualTo("UPLOAD");
        String tempA = this.tempByCode.get(codeA);
        assertThat(this.metadataStore.find(1L, 101L, tempA)).isEmpty();
        assertThat(this.fileStorage.resolve(tempA)).doesNotExist();
    }

    @Test
    void replaceBeforeApprovalUsesLatestTemporaryCandidate() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-v1");
        tempXlsx(task.getId(), "A", "A-v2");

        assertThat(gateSubmitApproved()).isTrue();

        PendingToolCall settled = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(settled.getPreflight()).containsEntry("reportHash", currentLaunchFactsHash(task.getId()));
        assertThat(settled.getCreatedJobId()).isNotNull();
        assertThat(this.jobRepository.findByTaskId(task.getId())).hasSize(1);
        TaskFile row = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD").getFirst();
        assertThat(Files.readString(this.fileStorage.resolve(row.getStoragePath()))).isEqualTo("A-v2");
    }

    @Test
    void executionReverifiesCurrentFormalFilesInsideJobLock() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-data-v1");
        tempXlsx(task.getId(), "B", "B-data-v1");
        this.autoExecuteOnResume = false;
        assertThat(gateSubmitApproved()).isTrue();
        List<String> keys = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD").stream()
                .map(TaskFile::getStoragePath).toList();
        String approvedHash = String.valueOf(this.store.pendingRaw(this.runId, pendingToolCallId())
                .getPreflight().get("reportHash"));
        clearInvocations(this.fileStorage);
        List<List<Long>> digestCountsInsideLock = new ArrayList<>();
        doAnswer(invocation -> {
            digestCountsInsideLock.add(keys.stream().map(this::digestCalls).toList());
            return invocation.callRealMethod();
        }).when(this.jobService).createAndStartPrecheck(eq(task.getId()), eq(approvedHash), any());

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pendingRaw(this.runId, pendingToolCallId()));

        assertThat(text).contains("预检作业已创建");
        assertThat(digestCountsInsideLock).hasSize(1);
        assertThat(digestCountsInsideLock.getFirst()).allMatch(count -> count >= 1L);
        for (String key : keys) {
            assertThat(digestCalls(key)).isGreaterThanOrEqualTo(2L);
        }
    }

    @Test
    void sameStorageKeyContentReplacementAfterApprovalFailsClosed() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(gateSubmitApproved()).isTrue();
        PendingToolCall approvedRaw = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(approvedRaw.isHostIssued()).isTrue();
        assertThat(this.commitVerifier.isCommitted(approvedRaw)).isTrue();
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.APPROVED);
        assertThat(ImportPrepareForm.isHostPrecheckApproved(this.store, this.runId, approvedRaw)).isTrue();
        TaskFile file = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD").getFirst();
        Files.write(this.fileStorage.resolve(file.getStoragePath()), "A-v2".getBytes(StandardCharsets.UTF_8));

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pendingRaw(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).effectiveCode())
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
        tempXlsx(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(gateSubmitApproved()).isTrue();
        doAnswer(invocation -> {
            TaskFile file = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD").getFirst();
            Files.write(this.fileStorage.resolve(file.getStoragePath()),
                    "A-v2".getBytes(StandardCharsets.UTF_8));
            return invocation.callRealMethod();
        }).when(this.jobService).createAndStartPrecheck(eq(task.getId()), anyString(), any());

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pendingRaw(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void freshPreflightInstanceRecomputesPersistedApprovedHashAndFailsClosed() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(gateSubmitApproved()).isTrue();
        String approvedHash = String.valueOf(this.store.pendingRaw(this.runId, pendingToolCallId())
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
                this.store.pendingRaw(this.runId, pendingToolCallId()));
        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void replaceAfterApprovalFailsClosedWithoutCreatingJob() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(gateSubmitApproved()).isTrue();
        uploadFormal(task.getId(), "A", "A-v2");

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pendingRaw(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        PendingToolCall settled = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(settled.effectiveOutcome().name()).isEqualTo("BLOCKED");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void deleteAfterApprovalFailsClosedWithoutCreatingJob() throws Exception {
        Task task = importTask("A");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        tempXlsx(task.getId(), "A", "A-v1");
        this.autoExecuteOnResume = false;
        assertThat(gateSubmitApproved()).isTrue();
        String defCode = this.taskService.findById(task.getId()).getItems().getFirst().getDefCode();
        TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), defCode, "UPLOAD")
                .orElseThrow();
        this.taskFileRepository.delete(file);
        this.taskFileRepository.flush();

        String text = this.manager.resolvePending(this.runId, prompt(),
                this.store.pendingRaw(this.runId, pendingToolCallId()));

        assertThat(text).contains("PRECHECK_STALE");
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void excelTempCandidateNormalizesAuthoritativeSizesAndForbiddenFieldsFailClosed() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String fileA = tempXlsx(task.getId(), "A", "A-data-v1");
        String fileB = tempXlsx(task.getId(), "B", "B-data-v2");
        String defA = defCodeOf(task.getId(), "A");
        String defB = defCodeOf(task.getId(), "B");
        String forbidden = excelCandidateJson(List.of(defA, defB), Map.of(defA, fileA, defB, fileB), true);
        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                AiJsonUtils.OBJECT_MAPPER.readValue(forbidden, ImportPrepareSubmission.class)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).isEmpty();
        // Re-upload temporary files (rejected candidate cleaned them) and accept with mixed client sizes.
        fileA = tempXlsx(task.getId(), "A", "A-data-v1");
        fileB = tempXlsx(task.getId(), "B", "B-data-v2");
        String candidateJson = "{\"mode\":\"EXCEL\",\"attempt\":\"attempt-excel\",\"defCodes\":[\""
                + defA + "\",\"" + defB + "\"],\"files\":[{\"fileId\":\"" + fileA + "\",\"fileName\":\""
                + defA + ".xlsx\",\"size\":999,\"type\":\"xlsx\",\"coveredDefCodes\":[\"" + defA
                + "\"]},{\"fileId\":\"" + fileB + "\",\"fileName\":\"" + defB
                + ".xlsx\",\"type\":\"xlsx\",\"coveredDefCodes\":[\"" + defB + "\"]}]}";
        ImportPrepareSubmission candidate = AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson,
                ImportPrepareSubmission.class);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        Map<String, Object> stored = storedSubmission(this.store.pendingRaw(this.runId, pendingToolCallId()));
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(2);
        assertThat(files).extracting(file -> file.get("size"))
                .doesNotContain(999)
                .containsOnly(9);
        assertThat(files.getFirst()).containsEntry("type", "xlsx");
    }

    @Test
    void zipTempCandidateAcceptsServerDerivedCoverageAndNormalizesMetadata() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zipId = tempZip(task.getId(), Map.of("A", "A-zip-data", "B", "B-zip-data"));
        List<String> codes = ImportPrecheckFacts.sortedSelection(this.taskService.findById(task.getId()));
        ImportPrepareSubmission candidate = zipCandidate(codes, zipId, "client-lie.zip", List.of(codes.getFirst()), 1);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        Map<String, Object> stored = storedSubmission(this.store.pendingRaw(this.runId, pendingToolCallId()));
        assertThat(stored).containsEntry("mode", "ZIP");
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(1);
        assertThat(files.getFirst()).containsEntry("uploadFileId", zipId)
                .containsEntry("fileName", "bundle.zip")
                .containsEntry("type", "zip")
                .containsEntry("coveredDefCodes", codes);
        assertThat(files.getFirst().get("size")).isNotNull().isNotEqualTo(1);
        assertThat(submissionServerFiles(stored)).hasSize(2);
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        assertThat(rows).hasSize(2).allSatisfy(row -> {
            assertThat(row.getOriginalPath()).isEqualTo(zipId);
            assertThat(this.fileStorage.resolve(row.getStoragePath())).exists();
        });
        assertThat(this.metadataStore.find(1L, 101L, zipId)).isEmpty();
        assertThat(this.fileStorage.resolve(zipId)).doesNotExist();
    }

    @Test
    void partialZipTempCandidateRejectsWithoutFormalRowsAndCleansTemp() throws Exception {
        Task task = importTask("A", "B");
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zipId = tempZip(task.getId(), Map.of("A", "A-only"));
        List<String> codes = ImportPrecheckFacts.sortedSelection(this.taskService.findById(task.getId()));
        ImportPrepareSubmission candidate = zipCandidate(codes, zipId, "bundle.zip", codes, 512);

        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate)).isInstanceOf(IllegalArgumentException.class);

        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).isEmpty();
        PendingToolCall pending = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getPreflight()).doesNotContainKey("submission");
        assertThat(this.metadataStore.find(1L, 101L, zipId)).isEmpty();
        assertThat(this.fileStorage.resolve(zipId)).doesNotExist();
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

    private String excelCandidateJson(List<String> codes, Map<String, String> fileByCode, boolean forbidden)
            throws Exception {
        List<Map<String, Object>> files = new ArrayList<>();
        for (String code : codes) {
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("fileId", fileByCode.get(code));
            file.put("fileName", code + ".xlsx");
            file.put("type", "xlsx");
            file.put("coveredDefCodes", List.of(code));
            files.add(file);
        }
        Map<String, Object> submission = new LinkedHashMap<>();
        submission.put("mode", "EXCEL");
        submission.put("defCodes", codes);
        submission.put("attempt", "attempt-excel");
        submission.put("files", files);
        if (forbidden) {
            submission.put("contentBase64", "AAAA");
        }
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(submission);
    }

    private ImportPrepareSubmission zipCandidate(List<String> codes, String zipId, String fileName,
                                                  List<String> covered, Integer size) {
        return new ImportPrepareSubmission("attempt-zip-" + UUID.randomUUID(), "ZIP", codes,
                List.of(new ImportPrepareSubmission.File(zipId, fileName, size == null ? null : size.longValue(),
                        "zip", covered)), List.of());
    }

    private boolean gateSubmitApproved() {
        long taskId = AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId();
        ImportPrepareSubmission candidate = this.lastZipId != null
                ? zipCandidate(ImportPrecheckFacts.sortedSelection(this.taskService.findById(taskId)),
                this.lastZipId, this.lastZipName, ImportPrecheckFacts.sortedSelection(this.taskService.findById(taskId)),
                null)
                : excelCandidateOf(taskId);
        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);
        return submission.outcome() == ConfirmGate.Outcome.ACCEPTED;
    }

    private ImportPrepareSubmission excelCandidateOf(long taskId) {
        Task task = this.taskService.findById(taskId);
        List<String> codes = ImportPrecheckFacts.sortedSelection(task);
        List<ImportPrepareSubmission.File> files = new ArrayList<>();
        for (String code : codes) {
            String fileId = this.tempByCode.get(code);
            files.add(new ImportPrepareSubmission.File(fileId, code + ".xlsx", null, "xlsx", List.of(code)));
        }
        return new ImportPrepareSubmission("attempt-excel-" + UUID.randomUUID(), "EXCEL", codes, files, List.of());
    }

    private String tempXlsx(long taskId, String shortCode, String content) throws Exception {
        String defCode = defCodeOf(taskId, shortCode);
        MockMultipartFile file = new MockMultipartFile("file", defCode + ".xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                content.getBytes(StandardCharsets.UTF_8));
        String fileId = this.fileUploadService.uploadGeneral(file);
        this.tempUploadIds.add(fileId);
        this.tempByCode.put(defCode, fileId);
        return fileId;
    }

    private String tempZip(long taskId, Map<String, String> contentsByShortCode) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> entry : contentsByShortCode.entrySet()) {
                String defCode = defCodeOf(taskId, entry.getKey());
                zos.putNextEntry(new ZipEntry(defCode + ".xlsx"));
                zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        MockMultipartFile file = new MockMultipartFile("file", "bundle.zip", "application/zip", bos.toByteArray());
        String fileId = this.fileUploadService.uploadGeneral(file);
        this.tempUploadIds.add(fileId);
        this.lastZipId = fileId;
        this.lastZipName = "bundle.zip";
        return fileId;
    }

    private String defCodeOf(long taskId, String shortCode) {
        String prefix = shortCode + "_";
        return this.taskService.findById(taskId).getItems().stream()
                .map(item -> item.getDefCode()).filter(code -> code.startsWith(prefix)).findFirst().orElseThrow();
    }

    private void uploadFormal(long taskId, String shortCode, String content) throws Exception {
        String defCode = defCodeOf(taskId, shortCode);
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

    private String pendingToolCallId() {
        Long taskId = AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId();
        return ImportPrepareForm.toolCallId(this.runId, taskId);
    }

    private Prompt prompt() {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", this.runId);
        toolContext.put("sessionId", this.sessionId);
        toolContext.put(PendingToolCall.CREATED_JOB_ID, new AtomicReference<Long>());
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
