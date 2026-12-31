package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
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
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.FileUploadMetadataStore;
import com.example.configmgr.file.FileUploadService;
import com.example.configmgr.file.ImportUploadCandidateStore;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.service.AsyncJobExecutor;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.config.AppProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DelegatingTransactionDefinition;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Task 1：AI 导入临时上传引用只读校验、受理后正式落库与临时清理边界。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:import-temp-upload;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0"
})
class ImportTempUploadAcceptanceTest {

    private static final Path STORAGE_ROOT = createStorageRoot();

    @DynamicPropertySource
    static void storagePath(DynamicPropertyRegistry registry) {
        registry.add("app.file.storage-path", STORAGE_ROOT::toString);
    }

    @Autowired
    private TaskService taskService;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private FileStorageService fileStorage;
    @Autowired
    private FileUploadService fileUploadService;
    @Autowired
    private FileUploadMetadataStore metadataStore;
    @Autowired
    private ToolPreflightService preflight;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private JobService jobService;
    @MockitoSpyBean
    private ImportUploadCandidateStore candidateStore;
    @Autowired
    private ImportCommitVerifier commitVerifier;
    @Autowired
    private ApplicationContext applicationContext;

    @MockitoBean
    private AsyncJobExecutor asyncJobExecutor;

    private final List<String> uploadedFileIds = new ArrayList<>();
    private TestRunStore store;
    private FakeLeaseRedis leaseRedis;
    private String runId;
    private String sessionId;
    private ImportPrepareForm prepareForm;
    private ConfirmGate gate;
    private ImportSubmissionService importSubmissionService;
    private ExecutorService timeoutExecutor;
    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.runId = "run-import-temp-" + UUID.randomUUID();
        this.sessionId = "s-import-temp-" + UUID.randomUUID();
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
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.resume(anyString())).thenReturn(
                new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("resumed", true)));
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        this.gate = new ConfirmGate(this.store, registry, properties, cancellations, beacon, List.of(),
                provider, Runnable::run);
        this.gate.setPreflight(this.preflight);
        this.importSubmissionService = newService(this.transactionManager);
        ReflectionTestUtils.setField(this.gate, "importSubmissions", this.importSubmissionService);
        this.prepareForm = new ImportPrepareForm(this.store, registry, this.gate, new MessageJsonCodec(),
                properties, this.taskService, this.jobService, this.preflight);
        this.timeoutExecutor = Executors.newFixedThreadPool(2);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(toolRegistry);
        new SpToolCallingManager(this.store, registry, this.gate, toolRegistry, new MessageJsonCodec(),
                beacon, cancellations, new ToolResultLimiter(properties), List.of(), this.preflight, null, null,
                null, properties, this.timeoutExecutor);
    }

    private void wireProjection() {
        try {
            Object projection = this.applicationContext.getBean("importCommitVerifier");
            ReflectionTestUtils.invokeMethod(this.store, "setImportAcceptanceProjection", projection);
        } catch (NoSuchBeanDefinitionException ignored) {
            // RED before the production verifier exists.
        }
    }

    @AfterEach
    void tearDown() throws IOException {
        if (this.timeoutExecutor != null) {
            this.timeoutExecutor.shutdownNow();
        }
        for (String fileId : this.uploadedFileIds) {
            this.redis.delete(FileUploadMetadataStore.key(1L, 101L, fileId));
            this.redis.opsForZSet().remove(FileUploadMetadataStore.INDEX_KEY, "1:101:" + fileId);
            this.redis.delete(FileUploadMetadataStore.ownerKey(fileId));
        }
        if (Files.exists(STORAGE_ROOT)) {
            try (var walk = Files.walk(STORAGE_ROOT)) {
                for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    if (!path.equals(STORAGE_ROOT)) {
                        Files.deleteIfExists(path);
                    }
                }
            }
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
    void partialZipRejectsWithoutFormalWritesAndCompleteZipIsAcceptedFromServerDerivedCoverage() throws Exception {
        String[] codes = new String[5];
        for (int i = 0; i < codes.length; i++) {
            codes[i] = defineCode("T" + i);
        }
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);

        Map<String, byte[]> partialEntries = new LinkedHashMap<>();
        partialEntries.put(codes[0] + ".xlsx", "A-data".getBytes(StandardCharsets.UTF_8));
        String partialId = uploadTemp("partial.zip", zipOf(partialEntries));
        ImportPrepareSubmission partial = candidate("ZIP", codes, "attempt-partial", partialId, "partial.zip",
                List.of(codes));
        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                partial)).isInstanceOf(IllegalArgumentException.class);

        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).isEmpty();
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getPreflight())
                .doesNotContainKey("submission");
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNull();
        assertThat(this.store.get(this.runId).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
        assertThat(this.metadataStore.find(1L, 101L, partialId)).isEmpty();
        assertThat(this.fileStorage.resolve(partialId)).doesNotExist();
        assertRedisClean(partialId);

        byte[] completeBytes = zipOf(allEntries(codes));
        String completeId = uploadTemp("complete.zip", completeBytes);
        ImportPrepareSubmission complete = candidate("ZIP", codes, "attempt-complete", completeId,
                "client-lie.zip", List.of(codes[0]));
        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, complete);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        assertThat(rows).hasSize(5);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getOriginalPath()).isEqualTo(completeId);
            assertThat(row.getFileName()).isEqualTo(row.getDefCode() + ".xlsx");
            assertThat(this.fileStorage.resolve(row.getStoragePath())).exists();
        });
        assertThat(rows).extracting(TaskFile::getDefCode).containsExactlyInAnyOrder(codes);
        PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(raw.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(raw.isCommitting()).isFalse();
        assertThat(raw.getAcceptance()).isNull();
        assertThat(raw.getAcceptanceAttempt()).isEqualTo("attempt-complete");
        Map<String, Object> stored = storedSubmission(raw);
        assertThat(stored).containsEntry("mode", "ZIP");
        List<Map<String, Object>> files = submissionFiles(stored);
        assertThat(files).hasSize(1);
        assertThat(files.getFirst()).containsEntry("uploadFileId", completeId)
                .containsEntry("fileName", "complete.zip")
                .containsEntry("type", "zip")
                .containsEntry("size", completeBytes.length);
        assertThat(files.getFirst().get("coveredDefCodes")).isEqualTo(List.of(codes).stream().sorted().toList());
        assertThat(submissionServerFiles(stored)).hasSize(5);
        assertThat(raw.getPreflight()).containsEntry("reportHash", currentLaunchFactsHash(task.getId()));
        assertThat(this.metadataStore.find(1L, 101L, completeId)).isEmpty();
        assertThat(this.fileStorage.resolve(completeId)).doesNotExist();
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void incompleteOrMalformedZipCandidatesRejectAndCleanTemporaryUploads() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);

        Map<String, byte[]> empty = Map.of();
        Map<String, byte[]> duplicate = new LinkedHashMap<>();
        duplicate.put(codes[0] + ".xlsx", "A".getBytes(StandardCharsets.UTF_8));
        duplicate.put(codes[0] + "_copy.xlsx", "A2".getBytes(StandardCharsets.UTF_8));
        duplicate.put(codes[1] + ".xlsx", "B".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> nonExcel = new LinkedHashMap<>();
        nonExcel.put(codes[0] + ".xlsx", "A".getBytes(StandardCharsets.UTF_8));
        nonExcel.put(codes[1] + ".txt", "B".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> unmatched = new LinkedHashMap<>();
        unmatched.put(codes[0] + ".xlsx", "A".getBytes(StandardCharsets.UTF_8));
        unmatched.put(codes[1] + ".xlsx", "B".getBytes(StandardCharsets.UTF_8));
        unmatched.put("UNRELATED.xlsx", "C".getBytes(StandardCharsets.UTF_8));

        int index = 0;
        for (Map<String, byte[]> entries : List.of(empty, duplicate, nonExcel, unmatched)) {
            index++;
            String fileId = uploadTemp("bad-" + index + ".zip", zipOf(entries));
            ImportPrepareSubmission candidate = candidate("ZIP", codes, "attempt-bad-" + index, fileId,
                    "bad-" + index + ".zip", List.of(codes));
            assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                    candidate)).isInstanceOf(IllegalArgumentException.class);
            assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).isEmpty();
            PendingToolCall pending = this.store.pending(this.runId, pendingToolCallId());
            assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
            assertThat(pending.getPreflight()).doesNotContainKey("submission");
            assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNull();
            assertThat(this.metadataStore.find(1L, 101L, fileId)).isEmpty();
            assertThat(this.fileStorage.resolve(fileId)).doesNotExist();
        }
    }

    @Test
    void excelTempUploadsAreAcceptedOnlyWithExactServerDerivedCoverageAndMixedFormalUploadIsRejected()
            throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);

        // Old formal upload reference cannot be mixed into an AI temporary candidate.
        String formalId = uploadTemp(codes[0] + ".xlsx", "A-formal".getBytes(StandardCharsets.UTF_8));
        this.fileUploadService.uploadToTask(task, "EXCEL", List.of(formalId), List.of(codes[0]));
        String tempB = uploadTemp(codes[1] + ".xlsx", "B-temp".getBytes(StandardCharsets.UTF_8));
        ImportPrepareSubmission mixed = candidate("EXCEL", codes, "attempt-mixed",
                List.of(formalId, tempB), List.of(codes[0] + ".xlsx", codes[1] + ".xlsx"),
                List.of(List.of(codes[0]), List.of(codes[1])));
        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                mixed)).isInstanceOf(IllegalArgumentException.class);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).hasSize(1)
                .allSatisfy(row -> {
                    assertThat(row.getStoragePath()).isEqualTo(formalId);
                    assertThat(this.fileStorage.resolve(row.getStoragePath())).exists();
                });
        assertThat(this.metadataStore.find(1L, 101L, tempB)).isEmpty();
        assertThat(this.fileStorage.resolve(tempB)).doesNotExist();

        // Duplicate configuration coverage derived from server file names is rejected and cleaned.
        String dupA = uploadTemp(codes[0] + "_dup.xlsx", "A-dup".getBytes(StandardCharsets.UTF_8));
        String tempB2 = uploadTemp(codes[0] + "_second.xlsx", "A-second".getBytes(StandardCharsets.UTF_8));
        ImportPrepareSubmission duplicate = candidate("EXCEL", codes, "attempt-dup",
                List.of(dupA, tempB2), List.of(codes[0] + ".xlsx", codes[1] + ".xlsx"),
                List.of(List.of(codes[0]), List.of(codes[1])));
        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                duplicate)).isInstanceOf(IllegalArgumentException.class);
        assertThat(this.metadataStore.find(1L, 101L, dupA)).isEmpty();
        assertThat(this.metadataStore.find(1L, 101L, tempB2)).isEmpty();
        assertThat(this.fileStorage.resolve(dupA)).doesNotExist();
        assertThat(this.fileStorage.resolve(tempB2)).doesNotExist();

        String fileA = uploadTemp(codes[0] + ".xlsx", "A-data".getBytes(StandardCharsets.UTF_8));
        String fileB = uploadTemp(codes[1] + ".xlsx", "B-data".getBytes(StandardCharsets.UTF_8));
        ImportPrepareSubmission accept = candidate("EXCEL", codes, "attempt-excel", List.of(fileA, fileB),
                List.of(codes[0] + ".xlsx", codes[1] + ".xlsx"), List.of(List.of(codes[0]), List.of(codes[0])));
        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, accept);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        assertThat(rows).extracting(TaskFile::getDefCode).containsExactlyInAnyOrder(codes);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getStoragePath()).isIn(fileA, fileB);
            assertThat(row.getOriginalPath()).isEqualTo(row.getStoragePath());
            assertThat(this.fileStorage.resolve(row.getStoragePath())).exists();
        });
        assertThat(this.fileStorage.resolve(formalId)).as("旧正式 storageKey 仅在提交后删除").doesNotExist();
        Map<String, Object> stored = storedSubmission(this.store.pendingRaw(this.runId, pendingToolCallId()));
        assertThat(stored).containsEntry("mode", "EXCEL");
        assertThat(submissionFiles(stored)).hasSize(2)
                .allSatisfy(file -> assertThat(file).containsEntry("type", "xlsx"));
        assertThat(submissionFiles(stored).stream()
                .map(file -> String.valueOf(((List<?>) file.get("coveredDefCodes")).getFirst())).toList())
                .containsExactlyInAnyOrderElementsOf(List.of(codes));
    }

    @Test
    void replacingAttemptCleansOldTempReferencesAndKeepsHistoricalRowsUntouched() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String historicalKey = createFormalRow(task.getId(), "HIST_" + UUID.randomUUID(), "keep");
        String oldZip = uploadTemp("old.zip", zipOf(allEntries(codes)));
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), "old-attempt", "ZIP", List.of(codes), List.of(oldZip), List.of()));

        byte[] newBytes = zipOf(allEntries(codes));
        String newZip = uploadTemp("new.zip", newBytes);
        ImportPrepareSubmission candidate = candidate("ZIP", codes, "new-attempt", newZip, "new.zip",
                List.of(codes));
        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.metadataStore.find(1L, 101L, oldZip)).isEmpty();
        assertThat(this.fileStorage.resolve(oldZip)).doesNotExist();
        assertThat(this.candidateStore.list(new com.example.configmgr.ai.tenant.TenantUser(1L, 101L), this.runId,
                pendingToolCallId())).isEmpty();
        assertThat(this.fileStorage.resolve(historicalKey)).exists();
        assertThat(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(task.getId(), "UPLOAD",
                historicalKey)).hasSize(1);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).hasSize(3);
    }

    @Test
    void rejectionCleansTemporaryCandidatesAndKeepsHistoricalRowsUntouched() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String historicalKey = createFormalRow(task.getId(), "HIST_" + UUID.randomUUID(), "keep");
        String zip = uploadTemp("reject.zip", zipOf(allEntries(codes)));
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), "attempt-reject", "ZIP", List.of(codes), List.of(zip), List.of()));

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), false, "不要了");

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.REJECTED);
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(this.fileStorage.resolve(zip)).doesNotExist();
        assertThat(this.candidateStore.list(new com.example.configmgr.ai.tenant.TenantUser(1L, 101L), this.runId,
                pendingToolCallId())).isEmpty();
        assertThat(this.fileStorage.resolve(historicalKey)).exists();
    }

    @Test
    void cancelCleansTemporaryCandidatesAndKeepsHistoricalRowsUntouched() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String historicalKey = createFormalRow(task.getId(), "HIST_" + UUID.randomUUID(), "keep");
        String zip = uploadTemp("cancel.zip", zipOf(allEntries(codes)));
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), "attempt-cancel", "ZIP", List.of(codes), List.of(zip), List.of()));

        assertThat(this.store.cancelPendings(this.runId)).isEqualTo(1);

        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.CANCELLED);
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(this.fileStorage.resolve(zip)).doesNotExist();
        assertThat(this.candidateStore.list(new com.example.configmgr.ai.tenant.TenantUser(1L, 101L), this.runId,
                pendingToolCallId())).isEmpty();
        assertThat(this.fileStorage.resolve(historicalKey)).exists();
    }

    @Test
    void duplicateApprovalIsIdempotentAndAcceptedSnapshotSurvivesExecutionFailure() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("dup.zip", zipOf(allEntries(codes)));
        ImportPrepareSubmission candidate = candidate("ZIP", codes, "attempt-dup", zip, "dup.zip", List.of(codes));
        assertThat(this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null, candidate).outcome())
                .isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        String guard = this.store.decisionOf(this.runId, pendingToolCallId());

        ConfirmGate.Submission duplicate = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);

        assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isEqualTo(guard);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).hasSize(2);
        PendingToolCall projected = this.store.pending(this.runId, pendingToolCallId());
        assertThat(projected.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(projected.getAcceptanceAttempt()).isEqualTo("attempt-dup");
        Map<String, Object> state = TranscriptEntries.toolCallState(projected, "EXECUTED");
        assertThat(String.valueOf(state.get("submittedValues"))).contains("\"mode\":\"ZIP\"")
                .contains("\"defCodes\"");
        projected.setOutcome("failed");
        projected.setCode("TOOL_EXECUTION_FAILED");
        Map<String, Object> failedState = TranscriptEntries.toolCallState(projected, "EXECUTED");
        assertThat(String.valueOf(failedState.get("submittedValues")))
                .as("已受理后执行失败仍保留提交快照").contains("\"mode\":\"ZIP\"");
    }

    @Test
    void committingWithoutFormalRowsProjectsPendingAndRecoveryUndoes() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("pending.zip", zipOf(allEntries(codes)));
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), "attempt-pending", "ZIP", List.of(codes), List.of(zip), List.of()));
        PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
        String originalJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(raw);
        raw.setStatus(PendingToolCall.APPROVED);
        raw.setAcceptance(PendingToolCall.ACCEPTANCE_COMMITTING);
        raw.setAcceptanceAttempt("attempt-pending");
        Map<String, Object> preflight = new LinkedHashMap<>(raw.getPreflight());
        preflight.put("submission", Map.of("mode", "ZIP", "defCodes", List.of(codes), "files", List.of(),
                "serverFiles", List.of()));
        raw.setPreflight(preflight);
        assertThat(this.store.tryApplyImportCommittingDecision(this.runId, raw, "attempt-pending", originalJson).won())
                .isTrue();

        PendingToolCall projected = this.store.pending(this.runId, pendingToolCallId());
        assertThat(projected.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(projected.getPreflight()).doesNotContainKey("submission");
        assertThat(TranscriptEntries.toolCallState(projected, "PENDING")).doesNotContainKey("submittedValues");
        assertThat(TranscriptEntries.toolCallState(raw, "APPROVED")).doesNotContainKey("submittedValues");
        String guard = this.store.decisionOf(this.runId, pendingToolCallId());
        assertThat(this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate("ZIP", codes, "attempt-pending", zip, "pending.zip", List.of(codes))).outcome())
                .isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isEqualTo(guard);
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();

        this.importSubmissionService.recoverRun(this.runId, 1L, 101L);

        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNull();
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(this.fileStorage.resolve(zip)).doesNotExist();
    }

    @Test
    void consumingSameTargetMetadataRetryAccepts() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        byte[] bytes = zipOf(allEntries(codes));
        String zip = uploadTemp("consuming.zip", bytes);
        FileUploadMetadataStore.FileUploadMetadata metadata = this.metadataStore.find(1L, 101L, zip).orElseThrow();
        String sorted = String.join(",", List.of(codes).stream().sorted().toList());
        assertThat(this.metadataStore.consumeForImport(metadata, task.getId(), sorted, "ZIP", "old-batch").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED);
        assertThat(this.metadataStore.find(1L, 101L, zip).orElseThrow().status())
                .isEqualTo(FileUploadMetadataStore.STATUS_CONSUMING);

        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate("ZIP", codes, "attempt-retry", zip, "consuming.zip", List.of(codes)));

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).hasSize(2);
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(this.fileStorage.resolve(zip)).doesNotExist();
    }

    @Test
    void redisDecisionFailureRollsBackFormalRowsAndCleansTempFiles() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String oldKey = createFormalRow(task.getId(), codes[0], "OLD-A");
        String zip = uploadTemp("redis-fail.zip", zipOf(allEntries(codes)));
        this.store.failNextImportDecision();

        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate("ZIP", codes, "attempt-redis-fail", zip, "redis-fail.zip", List.of(codes))))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), codes[0], "UPLOAD")
                .orElseThrow().getStoragePath()).isEqualTo(oldKey);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), codes[1], "UPLOAD"))
                .isEmpty();
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getPreflight())
                .doesNotContainKey("submission");
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNull();
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(storageFiles()).containsExactly(oldKey);
    }

    @Test
    void dbCommitFailureUndoesRedisDecisionRestoresOldRowsAndCleansTempFiles() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String oldKey = createFormalRow(task.getId(), codes[0], "OLD-A");
        String zip = uploadTemp("commit-fail.zip", zipOf(allEntries(codes)));
        ReflectionTestUtils.setField(this.gate, "importSubmissions",
                newService(new CommitFailingTransactionManager(this.transactionManager)));

        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate("ZIP", codes, "attempt-commit-fail", zip, "commit-fail.zip", List.of(codes))))
                .isInstanceOf(RuntimeException.class);

        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), codes[0], "UPLOAD")
                .orElseThrow().getStoragePath()).isEqualTo(oldKey);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), codes[1], "UPLOAD"))
                .isEmpty();
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getPreflight())
                .doesNotContainKey("submission");
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNull();
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(storageFiles()).containsExactly(oldKey);
    }

    @Test
    void compensationFailureStaysProjectedPendingAndRecoveryCompletesUndoAndCleanup() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String oldKey = createFormalRow(task.getId(), codes[0], "OLD-A");
        String zip = uploadTemp("comp-fail.zip", zipOf(allEntries(codes)));
        this.store.failNextUndo();
        ReflectionTestUtils.setField(this.gate, "importSubmissions",
                newService(new CommitFailingTransactionManager(this.transactionManager)));

        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate("ZIP", codes, "attempt-comp-fail", zip, "comp-fail.zip", List.of(codes))))
                .isInstanceOf(RuntimeException.class);

        PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(raw.isCommitting()).isTrue();
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNotNull();
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNotNull();
        PendingToolCall projected = this.store.pending(this.runId, pendingToolCallId());
        assertThat(projected.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(projected.getPreflight()).doesNotContainKey("submission");
        assertThat(this.metadataStore.find(1L, 101L, zip)).isPresent();
        assertThat(this.fileStorage.resolve(zip)).exists();
        assertThat(storageFiles()).contains(oldKey, zip);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), codes[0], "UPLOAD")
                .orElseThrow().getStoragePath()).isEqualTo(oldKey);

        this.importSubmissionService.recoverRun(this.runId, 1L, 101L);

        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNull();
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(storageFiles()).containsExactly(oldKey);
    }

    @Test
    void committingCancelAndRecoveryRespectActiveLeaseUntilCommitCompletes() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("lease.zip", zipOf(allEntries(codes)));
        ImportPrepareSubmission candidate = candidate("ZIP", codes, "attempt-lease", zip, "lease.zip", List.of(codes));
        CommitBlockingTransactionManager blocking = new CommitBlockingTransactionManager(this.transactionManager);
        ReflectionTestUtils.setField(this.gate, "importSubmissions", newService(blocking));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ConfirmGate.Submission> future = pool.submit(() ->
                    this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null, candidate));
            assertThat(blocking.awaitCommitStarted(10)).isTrue();
            PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
            assertThat(raw.isCommitting()).isTrue();
            String attempt = raw.getAcceptanceAttempt();
            ImportUploadCandidateStore.ImportUploadCandidate bound = boundCandidate();
            assertThat(bound.derivedKeys()).hasSize(2).allSatisfy(key ->
                    assertThat(this.fileStorage.resolve(key)).exists());

            assertThat(this.store.cancelPendings(this.runId)).isZero();
            assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();
            assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNotNull();
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNotNull();
            assertThat(boundCandidate().derivedKeys()).allSatisfy(key ->
                    assertThat(this.fileStorage.resolve(key)).exists());

            ConfirmGate.Submission duplicate = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                    null, candidate);
            assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
            this.importSubmissionService.recoverRun(this.runId, 1L, 101L);
            assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNotNull();
            assertThat(boundCandidate().derivedKeys()).allSatisfy(key ->
                    assertThat(this.fileStorage.resolve(key)).exists());

            blocking.allowCommit();
            ConfirmGate.Submission result = future.get(10, TimeUnit.SECONDS);
            assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            PendingToolCall committed = this.store.pendingRaw(this.runId, pendingToolCallId());
            assertThat(committed.getStatus()).isEqualTo(PendingToolCall.APPROVED);
            assertThat(committed.getAcceptance()).isNull();
            assertThat(committed.getAcceptanceAttempt()).isEqualTo(attempt);
            assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).startsWith("APPROVED|");
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
            assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
            List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
            assertThat(rows).hasSize(2);
            assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());
            assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
            assertThat(this.fileStorage.resolve(zip)).doesNotExist();
            assertThat(storageFiles()).containsExactlyInAnyOrderElementsOf(
                    rows.stream().map(TaskFile::getStoragePath).toList());
        } finally {
            blocking.forceRelease();
            pool.shutdownNow();
        }
    }

    @Test
    void delayedCommitBeyondOriginalTtlRenewsLeaseAndRecoveryDoesNotUndo() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("delayed.zip", zipOf(allEntries(codes)));
        ImportPrepareSubmission candidate = candidate("ZIP", codes, "attempt-delayed", zip, "delayed.zip",
                List.of(codes));
        FakeRenewScheduler renewals = wireRenewingCommitLease("inst-import-delayed");
        CommitBlockingTransactionManager blocking = new CommitBlockingTransactionManager(this.transactionManager);
        ReflectionTestUtils.setField(this.gate, "importSubmissions", newService(blocking));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ConfirmGate.Submission> future = pool.submit(() ->
                    this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null, candidate));
            assertThat(blocking.awaitCommitStarted(10)).isTrue();
            PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
            assertThat(raw.isCommitting()).isTrue();
            String attempt = raw.getAcceptanceAttempt();
            assertThat(renewals.activeCount()).isEqualTo(1);
            leaseTimePassesWithRenewal(renewals, Duration.ofSeconds(40));
            leaseTimePassesWithRenewal(renewals, Duration.ofSeconds(40));
            assertThat(this.store.hasActiveImportCommitLease(this.runId, pendingToolCallId())).isTrue();
            this.importSubmissionService.recoverRun(this.runId, 1L, 101L);
            assertThat(this.store.cancelPendings(this.runId)).isZero();
            assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();
            assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).startsWith("APPROVED|");
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).contains(attempt);
            ImportUploadCandidateStore.ImportUploadCandidate bound = boundCandidate();
            assertThat(bound.derivedKeys()).hasSize(2).allSatisfy(key ->
                    assertThat(this.fileStorage.resolve(key)).exists());
            assertThat(this.metadataStore.find(1L, 101L, zip)).isPresent();
            assertThat(this.fileStorage.resolve(zip)).exists();

            blocking.allowCommit();
            ConfirmGate.Submission result = future.get(10, TimeUnit.SECONDS);
            assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            PendingToolCall committed = this.store.pendingRaw(this.runId, pendingToolCallId());
            assertThat(committed.getStatus()).isEqualTo(PendingToolCall.APPROVED);
            assertThat(committed.getAcceptance()).isNull();
            assertThat(committed.getAcceptanceAttempt()).isEqualTo(attempt);
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
            assertThat(this.store.hasActiveImportCommitLease(this.runId, pendingToolCallId())).isFalse();
            assertThat(renewals.activeCount()).isZero();
            assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
            List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
            assertThat(rows).hasSize(2);
            assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());
            assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
            assertThat(this.fileStorage.resolve(zip)).doesNotExist();
            assertThat(storageFiles()).containsExactlyInAnyOrderElementsOf(
                    rows.stream().map(TaskFile::getStoragePath).toList());
        } finally {
            blocking.forceRelease();
            pool.shutdownNow();
        }
    }

    @Test
    void recoveryUndoesCommittingOnlyAfterRenewalStopsAndLeaseExpires() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("expire.zip", zipOf(allEntries(codes)));
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), "attempt-expire", "ZIP", List.of(codes), List.of(zip), List.of()));
        PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
        String originalJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(raw);
        raw.setStatus(PendingToolCall.APPROVED);
        raw.setAcceptance(PendingToolCall.ACCEPTANCE_COMMITTING);
        raw.setAcceptanceAttempt("attempt-expire");
        Map<String, Object> preflight = new LinkedHashMap<>(raw.getPreflight());
        preflight.put("submission", Map.of("mode", "ZIP", "defCodes", List.of(codes), "files", List.of(),
                "serverFiles", List.of()));
        raw.setPreflight(preflight);
        assertThat(this.store.tryApplyImportCommittingDecision(this.runId, raw, "attempt-expire", originalJson).won())
                .isTrue();
        FakeRenewScheduler renewals = wireRenewingCommitLease("inst-import-recover");
        String token = UUID.randomUUID().toString();
        assertThat(this.store.tryAcquireImportCommitLease(this.runId, pendingToolCallId(), "attempt-expire",
                List.of(zip), token).acquired()).isTrue();
        try {
            assertThat(renewals.activeCount()).isEqualTo(1);
            this.importSubmissionService.recoverRun(this.runId, 1L, 101L);
            assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNotNull();
            assertThat(this.metadataStore.find(1L, 101L, zip)).isPresent();
            assertThat(this.fileStorage.resolve(zip)).exists();

            leaseTimePassesWithRenewal(renewals, Duration.ofSeconds(40));
            leaseTimePassesWithRenewal(renewals, Duration.ofSeconds(40));
            assertThat(this.store.hasActiveImportCommitLease(this.runId, pendingToolCallId())).isTrue();
            this.importSubmissionService.recoverRun(this.runId, 1L, 101L);
            assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNotNull();
            assertThat(this.metadataStore.find(1L, 101L, zip)).isPresent();
            assertThat(this.fileStorage.resolve(zip)).exists();

            renewLeaseExpiredWithoutRenewal();
            assertThat(this.store.hasActiveImportCommitLease(this.runId, pendingToolCallId())).isFalse();
            this.importSubmissionService.recoverRun(this.runId, 1L, 101L);
            assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                    .isEqualTo(PendingToolCall.PENDING);
            assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).isNull();
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
            assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
            assertThat(this.fileStorage.resolve(zip)).doesNotExist();
            assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
        } finally {
            this.store.releaseImportCommitLease(this.runId, pendingToolCallId(), token);
        }
    }

    @Test
    void recoveryFailsClosedWhenCommitVerificationRepositoryThrows() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        List<TaskFile> rows = seedCommittedCommitting(codes, "attempt-verify-repo", task);
        AtomicBoolean failRepository = new AtomicBoolean(true);
        TaskFileRepository failingRepository = mock(TaskFileRepository.class);
        when(failingRepository.findByTaskIdAndFileType(anyLong(), anyString())).thenAnswer(invocation -> {
            if (failRepository.get()) {
                throw new IllegalStateException("simulated repository failure");
            }
            return this.taskFileRepository.findByTaskIdAndFileType(invocation.getArgument(0),
                    invocation.getArgument(1));
        });
        ImportCommitVerifier failingVerifier = new ImportCommitVerifier(failingRepository, this.fileStorage);
        ReflectionTestUtils.invokeMethod(this.store, "setImportAcceptanceProjection", failingVerifier);
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus())
                .as("普通投影在校验异常时仍显示 PENDING").isEqualTo(PendingToolCall.PENDING);
        ImportSubmissionService recovery = newService(this.transactionManager, this.fileUploadService,
                failingVerifier);
        recovery.recoverRun(this.runId, 1L, 101L);
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNotNull();
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).startsWith("APPROVED|");
        assertThat(this.candidateStore.findAttempt(identity(), this.runId, pendingToolCallId(),
                "attempt-verify-repo")).isNotNull();
        assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());

        failRepository.set(false);
        recovery.recoverRun(this.runId, 1L, 101L);
        PendingToolCall committed = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(committed.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(committed.getAcceptance()).isNull();
        assertThat(committed.getAcceptanceAttempt()).isEqualTo("attempt-verify-repo");
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
        assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).hasSize(2);
        assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());
    }

    @Test
    void recoveryFailsClosedWhenCommitVerificationHashReadThrows() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        List<TaskFile> rows = seedCommittedCommitting(codes, "attempt-verify-hash", task);
        AtomicBoolean failHash = new AtomicBoolean(true);
        FileStorageService failingStorage = new FileStorageService(storageProperties()) {
            @Override
            public FileStorageService.FileDigest digest(String key) throws IOException {
                if (failHash.get()) {
                    throw new IOException("simulated hash read failure");
                }
                return ImportTempUploadAcceptanceTest.this.fileStorage.digest(key);
            }
        };
        ImportCommitVerifier failingVerifier = new ImportCommitVerifier(this.taskFileRepository, failingStorage);
        ReflectionTestUtils.invokeMethod(this.store, "setImportAcceptanceProjection", failingVerifier);
        assertThat(this.store.pending(this.runId, pendingToolCallId()).getStatus())
                .as("普通投影在 hash 读取异常时仍显示 PENDING").isEqualTo(PendingToolCall.PENDING);
        ImportSubmissionService recovery = newService(this.transactionManager, this.fileUploadService,
                failingVerifier);
        recovery.recoverRun(this.runId, 1L, 101L);
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isTrue();
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNotNull();
        assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).startsWith("APPROVED|");
        assertThat(this.candidateStore.findAttempt(identity(), this.runId, pendingToolCallId(),
                "attempt-verify-hash")).isNotNull();
        assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());

        failHash.set(false);
        recovery.recoverRun(this.runId, 1L, 101L);
        PendingToolCall committed = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(committed.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(committed.getAcceptance()).isNull();
        assertThat(committed.getAcceptanceAttempt()).isEqualTo("attempt-verify-hash");
        assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
        assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).hasSize(2);
        assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());
    }

    @Test
    void recoveryWaitsForOriginalCommitLockAndOnlyCleansWithoutUndo() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("recover-wait.zip", zipOf(allEntries(codes)));
        ImportPrepareSubmission candidate = candidate("ZIP", codes, "attempt-original", zip, "recover-wait.zip",
                List.of(codes));
        FakeRenewScheduler renewals = wireRenewingCommitLease("inst-import-recover-wait");
        CommitBlockingTransactionManager blocking = new CommitBlockingTransactionManager(this.transactionManager);
        ReflectionTestUtils.setField(this.gate, "importSubmissions", newService(blocking));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ConfirmGate.Submission> original = pool.submit(() ->
                    this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null, candidate));
            assertThat(blocking.awaitCommitStarted(10)).isTrue();
            PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
            assertThat(raw.isCommitting()).isTrue();
            String attempt = raw.getAcceptanceAttempt();
            assertThat(renewals.activeCount()).isEqualTo(1);
            renewLeaseExpiredWithoutRenewal();
            assertThat(this.store.hasActiveImportCommitLease(this.runId, pendingToolCallId())).isFalse();
            assertThat(original.isDone()).as("原提交线程仍存活并阻塞在 DB commit").isFalse();

            TrackingTransactionManager recoveryTx = new TrackingTransactionManager(this.transactionManager);
            ImportSubmissionService recovery = newService(recoveryTx);
            Future<?> recovering = pool.submit(() -> recovery.recoverRun(this.runId, 1L, 101L));
            assertThat(recoveryTx.awaitStarted(10))
                    .as("恢复撤销必须先进入数据库事务并等待原提交锁").isTrue();
            assertThat(recovering.isDone()).as("任务行锁仍由原提交持有，恢复必须等待").isFalse();

            blocking.allowCommit();
            assertThat(original.get(10, TimeUnit.SECONDS).outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            recovering.get(10, TimeUnit.SECONDS);
            PendingToolCall committed = this.store.pendingRaw(this.runId, pendingToolCallId());
            assertThat(committed.getStatus()).isEqualTo(PendingToolCall.APPROVED);
            assertThat(committed.getAcceptance()).isNull();
            assertThat(committed.getAcceptanceAttempt()).isEqualTo(attempt);
            assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).startsWith("APPROVED|");
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
            assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
            List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
            assertThat(rows).hasSize(2);
            assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());
            assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
            assertThat(this.fileStorage.resolve(zip)).doesNotExist();
            assertThat(storageFiles()).containsExactlyInAnyOrderElementsOf(
                    rows.stream().map(TaskFile::getStoragePath).toList());
        } finally {
            blocking.forceRelease();
            pool.shutdownNow();
        }
    }

    @Test
    void secondApprovalCleanupWaitsForTaskLockAndRechecksPending() throws Exception {
        String code = defineCode("A");
        Task task = importTask(code);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String originalFile = uploadTemp(code + ".xlsx", "original".getBytes(StandardCharsets.UTF_8));
        String secondFile = uploadTemp(code + ".xlsx", "second".getBytes(StandardCharsets.UTF_8));
        PendingToolCall stalePending = AiJsonUtils.OBJECT_MAPPER.readValue(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(this.store.pendingRaw(this.runId, pendingToolCallId())),
                PendingToolCall.class);
        ImportPrepareSubmission candidateOriginal = candidate("EXCEL", new String[]{code}, "attempt-original",
                List.of(originalFile), List.of(code + ".xlsx"), List.of(List.of(code)));
        ImportPrepareSubmission candidateSecond = candidate("EXCEL", new String[]{code}, "attempt-second",
                List.of(secondFile), List.of(code + ".xlsx"), List.of(List.of(code)));
        FakeRenewScheduler renewals = wireRenewingCommitLease("inst-import-second");
        CountDownLatch originalWriting = new CountDownLatch(1);
        CountDownLatch allowOriginalWrite = new CountDownLatch(1);
        AtomicBoolean blockWriteOnce = new AtomicBoolean(true);
        FileUploadService blockingUpload = new FileUploadService(this.fileStorage, this.metadataStore,
                this.taskFileRepository, this.definitionService) {
            @Override
            public void writeTempTaskFiles(FileUploadService.TempImportPlan plan, long taskId) {
                if (blockWriteOnce.getAndSet(false)) {
                    originalWriting.countDown();
                    try {
                        if (!allowOriginalWrite.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("simulated write wait timeout");
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("simulated write interrupted", ex);
                    }
                }
                super.writeTempTaskFiles(plan, taskId);
            }
        };
        ReflectionTestUtils.setField(this.gate, "importSubmissions",
                newService(this.transactionManager, blockingUpload));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ConfirmGate.Submission> original = pool.submit(() ->
                    this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null, candidateOriginal));
            assertThat(originalWriting.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).isCommitting()).isFalse();
            assertThat(renewals.activeCount()).isEqualTo(1);
            renewLeaseExpiredWithoutRenewal();
            assertThat(this.store.hasActiveImportCommitLease(this.runId, pendingToolCallId())).isFalse();
            assertThat(original.isDone()).isFalse();

            this.store.returnStalePendingOnce(pendingToolCallId(), stalePending);
            TrackingTransactionManager secondTx = new TrackingTransactionManager(this.transactionManager);
            ImportSubmissionService second = newService(secondTx);
            Future<?> secondFuture = pool.submit(() -> second.accept(this.runId, stalePending, candidateSecond));
            assertThat(secondTx.awaitStarted(10)).isTrue();
            assertThat(secondFuture.isDone()).as("第二批准清理不得越过原提交持有的任务锁").isFalse();
            assertThat(this.fileStorage.resolve(originalFile)).exists();
            assertThat(this.metadataStore.find(1L, 101L, originalFile)).isPresent();
            assertThat(this.candidateStore.findAttempt(identity(), this.runId, pendingToolCallId(),
                    "attempt-original")).isNotNull();

            allowOriginalWrite.countDown();
            assertThat(original.get(10, TimeUnit.SECONDS).outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            assertThatThrownBy(() -> secondFuture.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
            List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
            assertThat(rows).hasSize(1);
            assertThat(rows.getFirst().getStoragePath()).isEqualTo(originalFile);
            assertThat(this.fileStorage.resolve(originalFile)).exists();
            PendingToolCall committed = this.store.pendingRaw(this.runId, pendingToolCallId());
            assertThat(committed.getStatus()).isEqualTo(PendingToolCall.APPROVED);
            assertThat(committed.getAcceptance()).isNull();
            assertThat(committed.getAcceptanceAttempt()).isEqualTo("attempt-original");
            assertThat(this.store.decisionOf(this.runId, pendingToolCallId())).startsWith("APPROVED|");
            assertThat(this.store.importUndoRaw(this.runId, pendingToolCallId())).isNull();
            assertThat(this.metadataStore.find(1L, 101L, secondFile)).isEmpty();
            assertThat(this.fileStorage.resolve(secondFile)).doesNotExist();
            assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
            assertThat(storageFiles()).containsExactly(originalFile);
        } finally {
            allowOriginalWrite.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cleanupSkipsAfterPublicUploadFormalizesDuringRace() throws Exception {
        String code = defineCode("A");
        Task task = importTask(code);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String fileId = uploadTemp(code + ".xlsx", "race-public".getBytes(StandardCharsets.UTF_8));
        bindCandidate("attempt-race", fileId);
        ImportUploadCandidateStore.ImportUploadCandidate bound = this.candidateStore.findAttempt(identity(),
                this.runId, pendingToolCallId(), "attempt-race");
        CountDownLatch cleanupPaused = new CountDownLatch(1);
        CountDownLatch allowCleanup = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean(true);
        FileUploadMetadataStore blockingMetadata = new FileUploadMetadataStore(this.redis) {
            @Override
            public Optional<FileUploadMetadataStore.FileUploadMetadata> find(long tenantId, long userId,
                                                                               String targetFileId) {
                Optional<FileUploadMetadataStore.FileUploadMetadata> found = super.find(tenantId, userId,
                        targetFileId);
                if (fileId.equals(targetFileId) && pauseOnce.getAndSet(false)) {
                    cleanupPaused.countDown();
                    try {
                        if (!allowCleanup.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("simulated cleanup wait timeout");
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("simulated cleanup interrupted", ex);
                    }
                }
                return found;
            }
        };
        ImportUploadCandidateStore hooked = new ImportUploadCandidateStore(this.redis, blockingMetadata,
                this.fileStorage, this.taskFileRepository);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> cleanup = pool.submit(() -> hooked.cleanup(bound));
            assertThat(cleanupPaused.await(10, TimeUnit.SECONDS)).isTrue();
            this.fileUploadService.uploadToTask(task, "EXCEL", List.of(fileId), List.of(code));
            assertThat(this.fileStorage.resolve(fileId)).exists();
            assertThat(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(task.getId(), "UPLOAD",
                    fileId)).hasSize(1);
            allowCleanup.countDown();
            assertThat(cleanup.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(this.fileStorage.resolve(fileId)).exists();
            assertThat(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(task.getId(), "UPLOAD",
                    fileId)).hasSize(1);
            assertThat(this.metadataStore.find(1L, 101L, fileId)).isEmpty();
        } finally {
            allowCleanup.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cleanupDeletingTransitionBlocksConsumeAndDeletesAfterWinner() throws Exception {
        String code = defineCode("A");
        Task task = importTask(code);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String fileId = uploadTemp(code + ".xlsx", "race-cleanup".getBytes(StandardCharsets.UTF_8));
        bindCandidate("attempt-delete", fileId);
        ImportUploadCandidateStore.ImportUploadCandidate bound = this.candidateStore.findAttempt(identity(),
                this.runId, pendingToolCallId(), "attempt-delete");
        CountDownLatch deletePaused = new CountDownLatch(1);
        CountDownLatch allowDelete = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean(true);
        FileStorageService blockingStorage = new FileStorageService(storageProperties()) {
            @Override
            public boolean isDeleted(String key) {
                if (fileId.equals(key) && pauseOnce.getAndSet(false)) {
                    deletePaused.countDown();
                    try {
                        if (!allowDelete.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("simulated delete wait timeout");
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("simulated delete interrupted", ex);
                    }
                }
                return super.isDeleted(key);
            }
        };
        ImportUploadCandidateStore hooked = new ImportUploadCandidateStore(this.redis, this.metadataStore,
                blockingStorage, this.taskFileRepository);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> cleanup = pool.submit(() -> hooked.cleanup(bound));
            assertThat(deletePaused.await(10, TimeUnit.SECONDS)).isTrue();
            FileUploadMetadataStore.FileUploadMetadata deleting = this.metadataStore.find(1L, 101L, fileId)
                    .orElseThrow();
            assertThat(deleting.status()).isEqualTo("DELETING");
            assertThat(this.metadataStore.consume(deleting, task.getId(), code, "EXCEL", "other-batch").outcome())
                    .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONFLICT);
            assertThat(this.metadataStore.consumeForImport(deleting, task.getId(), code, "EXCEL",
                    "other-batch").outcome()).isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONFLICT);
            assertThatThrownBy(() -> this.fileUploadService.uploadToTask(task, "EXCEL", List.of(fileId),
                    List.of(code))).isInstanceOf(RuntimeException.class);
            assertThat(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(task.getId(), "UPLOAD",
                    fileId)).isEmpty();
            assertThat(this.fileStorage.resolve(fileId)).exists();
            allowDelete.countDown();
            assertThat(cleanup.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(this.fileStorage.resolve(fileId)).doesNotExist();
            assertThat(this.metadataStore.find(1L, 101L, fileId)).isEmpty();
            assertRedisClean(fileId);
        } finally {
            allowDelete.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cleanupDeletingPhysicalFailureRetainsRecordForBoundedCleanup() throws Exception {
        String code = defineCode("A");
        Task task = importTask(code);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String fileId = uploadTemp(code + ".xlsx", "phys-fail".getBytes(StandardCharsets.UTF_8));
        bindCandidate("attempt-phys", fileId);
        ImportUploadCandidateStore.ImportUploadCandidate bound = this.candidateStore.findAttempt(identity(),
                this.runId, pendingToolCallId(), "attempt-phys");
        FileStorageService failingStorage = new FileStorageService(storageProperties()) {
            @Override
            public boolean isDeleted(String key) {
                if (fileId.equals(key)) {
                    return false;
                }
                return super.isDeleted(key);
            }
        };
        ImportUploadCandidateStore hooked = new ImportUploadCandidateStore(this.redis, this.metadataStore,
                failingStorage, this.taskFileRepository);
        assertThat(hooked.cleanup(bound)).isFalse();
        FileUploadMetadataStore.FileUploadMetadata deleting = this.metadataStore.find(1L, 101L, fileId)
                .orElseThrow();
        assertThat(deleting.status()).isEqualTo("DELETING");
        assertThat(this.fileStorage.resolve(fileId)).exists();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ownerKey(fileId))).isTrue();
        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, "1:101:" + fileId))
                .isNotNull();
        assertThat(this.metadataStore.consume(deleting, task.getId(), code, "EXCEL", "other-batch").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONFLICT);
        assertThat(this.metadataStore.consumeForImport(deleting, task.getId(), code, "EXCEL",
                "other-batch").outcome()).isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONFLICT);
        assertThatThrownBy(() -> this.fileUploadService.uploadToTask(task, "EXCEL", List.of(fileId), List.of(code)))
                .isInstanceOf(RuntimeException.class);
        assertThat(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(task.getId(), "UPLOAD",
                fileId)).isEmpty();
        assertThat(this.candidateStore.findAttempt(identity(), this.runId, pendingToolCallId(), "attempt-phys"))
                .isNotNull();
        int cleaned = this.metadataStore.cleanupExpired(this.fileStorage,
                key -> this.taskFileRepository.existsByStoragePath(key));
        assertThat(cleaned).isEqualTo(1);
        assertThat(this.fileStorage.resolve(fileId)).doesNotExist();
        assertThat(this.metadataStore.find(1L, 101L, fileId)).isEmpty();
        assertRedisClean(fileId);
    }

    @Test
    void cleanupNeverDeletesSharedFilePublicUploadOrResidualMetadataFormalFile() throws Exception {
        String codeA = defineCode("A");
        Task task = importTask(codeA, defineCode("B"));
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String shared = uploadTemp("shared.xlsx", "shared".getBytes(StandardCharsets.UTF_8));
        bindCandidate("share-a", shared);
        bindCandidate("share-b", shared);
        assertThat(this.candidateStore.cleanup(this.candidateStore.findAttempt(identity(), this.runId,
                pendingToolCallId(), "share-a"))).isTrue();
        this.candidateStore.dropAttempt(identity(), this.runId, pendingToolCallId(), "share-a");
        assertThat(this.metadataStore.find(1L, 101L, shared)).isPresent();
        assertThat(this.fileStorage.resolve(shared)).exists();
        assertThat(this.candidateStore.cleanup(this.candidateStore.findAttempt(identity(), this.runId,
                pendingToolCallId(), "share-b"))).isTrue();
        this.candidateStore.dropAttempt(identity(), this.runId, pendingToolCallId(), "share-b");
        assertThat(this.metadataStore.find(1L, 101L, shared)).isEmpty();
        assertThat(this.fileStorage.resolve(shared)).doesNotExist();

        String publicFile = uploadTemp(codeA + ".xlsx", "PUBLIC-DATA".getBytes(StandardCharsets.UTF_8));
        bindCandidate("public-attempt", publicFile);
        this.fileUploadService.uploadToTask(task, "EXCEL", List.of(publicFile), List.of(codeA));
        assertThat(this.fileStorage.resolve(publicFile)).exists();
        assertThat(this.candidateStore.cleanup(this.candidateStore.findAttempt(identity(), this.runId,
                pendingToolCallId(), "public-attempt"))).isTrue();
        this.candidateStore.dropAttempt(identity(), this.runId, pendingToolCallId(), "public-attempt");
        assertThat(this.fileStorage.resolve(publicFile)).exists();
        assertThat(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(task.getId(), "UPLOAD",
                publicFile)).hasSize(1);

        FileStorageService.FileDigest digest = this.fileStorage.digest(publicFile);
        this.metadataStore.save(new FileUploadMetadataStore.FileUploadMetadata(1L, 101L, publicFile,
                codeA + ".xlsx", digest.size(), digest.sha256(), FileUploadMetadataStore.STATUS_AVAILABLE,
                null, null, null, null));
        bindCandidate("residual-attempt", publicFile);
        assertThat(this.candidateStore.cleanup(this.candidateStore.findAttempt(identity(), this.runId,
                pendingToolCallId(), "residual-attempt"))).isTrue();
        this.candidateStore.dropAttempt(identity(), this.runId, pendingToolCallId(), "residual-attempt");
        assertThat(this.fileStorage.resolve(publicFile)).exists();
        assertThat(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(task.getId(), "UPLOAD",
                publicFile)).hasSize(1);
    }

    @Test
    void acceptedFormalFilesSurviveStaleCandidateCleanup() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("accepted.zip", zipOf(allEntries(codes)));
        assertThat(this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate("ZIP", codes, "attempt-accepted", zip, "accepted.zip", List.of(codes))).outcome())
                .isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        assertThat(rows).hasSize(2);
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), "stale-derived", "ZIP", List.of(codes), List.of(),
                rows.stream().map(TaskFile::getStoragePath).toList()));
        assertThat(this.candidateStore.cleanup(this.candidateStore.findAttempt(identity(), this.runId,
                pendingToolCallId(), "stale-derived"))).isTrue();
        this.candidateStore.dropAttempt(identity(), this.runId, pendingToolCallId(), "stale-derived");
        assertThat(rows).allSatisfy(row -> assertThat(this.fileStorage.resolve(row.getStoragePath())).exists());
        assertThat(storageFiles()).containsExactlyInAnyOrderElementsOf(
                rows.stream().map(TaskFile::getStoragePath).toList());
    }

    @Test
    void concurrentApprovalsWithSameSubmissionKeepSingleWinnerAndFirstValue() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("same-concurrent.zip", zipOf(allEntries(codes)));
        ImportPrepareSubmission candidate = candidate("ZIP", codes, "attempt-same", zip, "same-concurrent.zip",
                List.of(codes));
        List<ConfirmGate.Submission> outcomes = runConcurrentApprovals(candidate, candidate);
        assertThat(outcomes).extracting(ConfirmGate.Submission::outcome)
                .containsExactlyInAnyOrder(ConfirmGate.Outcome.ACCEPTED, ConfirmGate.Outcome.DUPLICATE);
        assertWinnerState(task, codes, zip, "attempt-same");
    }

    @Test
    void concurrentApprovalsWithDifferentSubmissionsKeepSingleWinnerAndWinnerContent() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        Map<String, byte[]> firstEntries = new LinkedHashMap<>();
        Map<String, byte[]> secondEntries = new LinkedHashMap<>();
        for (String code : codes) {
            firstEntries.put(code + ".xlsx", (code + "-first").getBytes(StandardCharsets.UTF_8));
            secondEntries.put(code + ".xlsx", (code + "-second").getBytes(StandardCharsets.UTF_8));
        }
        String firstZip = uploadTemp("first.zip", zipOf(firstEntries));
        String secondZip = uploadTemp("second.zip", zipOf(secondEntries));
        ImportPrepareSubmission first = candidate("ZIP", codes, "attempt-first", firstZip, "first.zip", List.of(codes));
        ImportPrepareSubmission second = candidate("ZIP", codes, "attempt-second", secondZip, "second.zip",
                List.of(codes));
        List<ConfirmGate.Submission> outcomes = runConcurrentApprovals(first, second);
        assertThat(outcomes).extracting(ConfirmGate.Submission::outcome)
                .containsExactlyInAnyOrder(ConfirmGate.Outcome.ACCEPTED, ConfirmGate.Outcome.DUPLICATE);
        ConfirmGate.Submission winner = outcomes.stream()
                .filter(item -> item.outcome() == ConfirmGate.Outcome.ACCEPTED).findFirst().orElseThrow();
        String winnerAttempt = winner.pending().getAcceptanceAttempt();
        boolean firstWon = "attempt-first".equals(winnerAttempt);
        String winnerZip = firstWon ? firstZip : secondZip;
        String loserZip = firstWon ? secondZip : firstZip;
        Map<String, byte[]> winnerEntries = firstWon ? firstEntries : secondEntries;
        assertThat(this.metadataStore.find(1L, 101L, loserZip)).isEmpty();
        assertThat(this.fileStorage.resolve(loserZip)).doesNotExist();
        assertThat(this.metadataStore.find(1L, 101L, winnerZip)).isEmpty();
        assertThat(this.fileStorage.resolve(winnerZip)).doesNotExist();
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        assertThat(rows).hasSize(2);
        for (TaskFile row : rows) {
            assertThat(row.getOriginalPath()).isEqualTo(winnerZip);
            assertThat(Files.readAllBytes(this.fileStorage.resolve(row.getStoragePath())))
                    .isEqualTo(winnerEntries.get(row.getDefCode() + ".xlsx"));
        }
        assertThat(winner.pending().getPreflight()).containsKey("submission");
        PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(raw.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(raw.getAcceptance()).isNull();
        assertThat(raw.getAcceptanceAttempt()).isEqualTo(winnerAttempt);
        assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
    }

    @Test
    void invalidAttemptFormatRejectsAndCleansTemporaryFiles() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("bad-attempt.zip", zipOf(allEntries(codes)));
        ImportPrepareSubmission candidate = candidate("ZIP", codes, "bad attempt/../x", zip, "bad-attempt.zip",
                List.of(codes));
        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate)).isInstanceOf(IllegalArgumentException.class);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).isEmpty();
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(this.fileStorage.resolve(zip)).doesNotExist();
    }

    @Test
    void missingAttemptIsServerGeneratedAndAccepted() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("generated-attempt.zip", zipOf(allEntries(codes)));
        ImportPrepareSubmission candidate = candidate("ZIP", codes, null, zip, "generated-attempt.zip",
                List.of(codes));
        ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, pendingToolCallId(), true, null,
                null, candidate);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        String generated = this.store.pendingRaw(this.runId, pendingToolCallId()).getAcceptanceAttempt();
        assertThat(generated).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    @Test
    void derivedZipFilesAreCleanedWhenCandidateBindFails() throws Exception {
        String[] codes = new String[2];
        codes[0] = defineCode("A");
        codes[1] = defineCode("B");
        Task task = importTask(codes);
        AiContext context = importContext(task.getId());
        seedRun(context);
        assertThat(this.prepareForm.parkIfDueAtUpload(this.runId, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        String zip = uploadTemp("bind-fail.zip", zipOf(allEntries(codes)));
        doThrow(new IllegalStateException("simulated bind failure")).when(this.candidateStore)
                .bind(org.mockito.ArgumentMatchers.any());
        assertThatThrownBy(() -> this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null,
                candidate("ZIP", codes, "attempt-bind-fail", zip, "bind-fail.zip", List.of(codes))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD")).isEmpty();
        assertThat(this.store.pendingRaw(this.runId, pendingToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(storageFiles()).isEmpty();
    }

    private List<ConfirmGate.Submission> runConcurrentApprovals(ImportPrepareSubmission first,
                                                                 ImportPrepareSubmission second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<ConfirmGate.Submission> f1 = pool.submit(() -> {
                start.await();
                return this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null, first);
            });
            Future<ConfirmGate.Submission> f2 = pool.submit(() -> {
                start.await();
                return this.gate.submitDecision(this.runId, pendingToolCallId(), true, null, null, second);
            });
            start.countDown();
            return List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertWinnerState(Task task, String[] codes, String zip, String attempt) {
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getOriginalPath()).isEqualTo(zip);
            assertThat(this.fileStorage.resolve(row.getStoragePath())).exists();
        });
        PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
        assertThat(raw.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(raw.getAcceptance()).isNull();
        assertThat(raw.getAcceptanceAttempt()).isEqualTo(attempt);
        assertThat(this.metadataStore.find(1L, 101L, zip)).isEmpty();
        assertThat(this.fileStorage.resolve(zip)).doesNotExist();
        assertThat(this.candidateStore.list(identity(), this.runId, pendingToolCallId())).isEmpty();
    }

    private ImportUploadCandidateStore.ImportUploadCandidate boundCandidate() {
        return this.candidateStore.findAttempt(identity(), this.runId, pendingToolCallId(),
                this.store.pendingRaw(this.runId, pendingToolCallId()).getAcceptanceAttempt());
    }

    private void bindCandidate(String attempt, String fileId) {
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), attempt, "EXCEL", List.of("A"), List.of(fileId), List.of()));
    }

    private static com.example.configmgr.ai.tenant.TenantUser identity() {
        return new com.example.configmgr.ai.tenant.TenantUser(1L, 101L);
    }

    private String defCodeOf(long taskId, String shortCode) {
        String prefix = shortCode + "_";
        return this.taskService.findById(taskId).getItems().stream()
                .map(item -> item.getDefCode()).filter(code -> code.startsWith(prefix)).findFirst().orElseThrow();
    }

    private static final class CommitBlockingTransactionManager implements PlatformTransactionManager {

        private final PlatformTransactionManager delegate;
        private final CountDownLatch commitStarted = new CountDownLatch(1);
        private final CountDownLatch allowCommit = new CountDownLatch(1);

        private CommitBlockingTransactionManager(PlatformTransactionManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return this.delegate.getTransaction(definition);
        }

        @Override
        public void commit(TransactionStatus status) {
            this.commitStarted.countDown();
            try {
                if (!this.allowCommit.await(30, TimeUnit.SECONDS)) {
                    this.delegate.rollback(status);
                    throw new TransactionSystemException("simulated commit wait timeout");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                this.delegate.rollback(status);
                throw new TransactionSystemException("simulated commit interrupted", ex);
            }
            this.delegate.commit(status);
        }

        @Override
        public void rollback(TransactionStatus status) {
            this.delegate.rollback(status);
        }

        private boolean awaitCommitStarted(long seconds) throws InterruptedException {
            return this.commitStarted.await(seconds, TimeUnit.SECONDS);
        }

        private void allowCommit() {
            this.allowCommit.countDown();
        }

        private void forceRelease() {
            this.allowCommit.countDown();
        }
    }

    private FakeRenewScheduler wireRenewingCommitLease(String instanceId) {
        this.leaseRedis = new FakeLeaseRedis();
        FakeRenewScheduler renewals = new FakeRenewScheduler();
        LeaseService leases = new LeaseService(this.leaseRedis.redis, new AiProperties(), renewals, instanceId);
        this.store.useLeaseFacility(leases);
        return renewals;
    }

    private void leaseTimePassesWithRenewal(FakeRenewScheduler renewals, Duration delta) {
        this.leaseRedis.advanceTime(delta);
        assertThat(renewals.tick()).isEqualTo(1);
    }

    private void renewLeaseExpiredWithoutRenewal() {
        this.leaseRedis.advanceTime(Duration.ofSeconds(61));
    }

    private ImportSubmissionService newService(PlatformTransactionManager transactionManager) {
        return newService(transactionManager, this.fileUploadService);
    }

    private ImportSubmissionService newService(PlatformTransactionManager transactionManager,
                                               FileUploadService uploadService) {
        return newService(transactionManager, uploadService, this.commitVerifier);
    }

    private ImportSubmissionService newService(PlatformTransactionManager transactionManager,
                                               FileUploadService uploadService,
                                               ImportCommitVerifier verifier) {
        return new ImportSubmissionService(transactionManager, this.taskService, this.taskFileRepository,
                uploadService, this.fileStorage, this.candidateStore, this.store, verifier, this.preflight);
    }

    private List<TaskFile> seedCommittedCommitting(String[] codes, String attempt, Task task) throws Exception {
        for (String code : codes) {
            createFormalRow(task.getId(), code, code + "-bytes");
        }
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), "UPLOAD");
        PendingToolCall raw = this.store.pendingRaw(this.runId, pendingToolCallId());
        String originalJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(raw);
        raw.setStatus(PendingToolCall.APPROVED);
        raw.setAcceptance(PendingToolCall.ACCEPTANCE_COMMITTING);
        raw.setAcceptanceAttempt(attempt);
        Map<String, Object> preflight = new LinkedHashMap<>(raw.getPreflight());
        preflight.put("reportHash", currentLaunchFactsHash(task.getId()));
        List<Map<String, Object>> serverFiles = new ArrayList<>();
        for (TaskFile row : rows) {
            Map<String, Object> serverFile = new LinkedHashMap<>();
            serverFile.put("defCode", row.getDefCode());
            serverFile.put("fileName", row.getFileName());
            serverFile.put("fileType", row.getFileType());
            serverFile.put("storageKey", row.getStoragePath());
            serverFiles.add(serverFile);
        }
        Map<String, Object> submission = new LinkedHashMap<>();
        submission.put("mode", "EXCEL");
        submission.put("defCodes", List.of(codes));
        submission.put("files", List.of());
        submission.put("serverFiles", serverFiles);
        preflight.put("submission", submission);
        raw.setPreflight(preflight);
        assertThat(this.store.tryApplyImportCommittingDecision(this.runId, raw, attempt, originalJson).won())
                .isTrue();
        this.candidateStore.bind(new ImportUploadCandidateStore.ImportUploadCandidate(1L, 101L, this.runId,
                pendingToolCallId(), attempt, "EXCEL", List.of(codes),
                List.of(rows.getFirst().getStoragePath()), List.of(), task.getId(), "batch-verify"));
        return rows;
    }

    private static AppProperties storageProperties() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath(STORAGE_ROOT.toString());
        return properties;
    }

    private static final class TrackingTransactionManager implements PlatformTransactionManager {

        private final PlatformTransactionManager delegate;
        private final CountDownLatch started = new CountDownLatch(1);

        private TrackingTransactionManager(PlatformTransactionManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            TransactionStatus status = this.delegate.getTransaction(definition);
            this.started.countDown();
            return status;
        }

        @Override
        public void commit(TransactionStatus status) {
            this.delegate.commit(status);
        }

        @Override
        public void rollback(TransactionStatus status) {
            this.delegate.rollback(status);
        }

        private boolean awaitStarted(long seconds) throws InterruptedException {
            return this.started.await(seconds, TimeUnit.SECONDS);
        }
    }

    private String createFormalRow(long taskId, String defCode, String content) throws IOException {
        StoredFile stored = this.fileStorage.store(
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), defCode + ".xlsx");
        TaskFile row = new TaskFile();
        row.setTaskId(taskId);
        row.setDefCode(defCode);
        row.setFileType("UPLOAD");
        row.setStoragePath(stored.key());
        row.setOriginalPath(stored.key());
        row.setFileName(defCode + ".xlsx");
        this.taskFileRepository.saveAndFlush(row);
        return stored.key();
    }

    private List<String> storageFiles() throws IOException {
        if (!Files.exists(STORAGE_ROOT)) {
            return List.of();
        }
        try (var walk = Files.walk(STORAGE_ROOT)) {
            return walk.filter(Files::isRegularFile).map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static final class CommitFailingTransactionManager implements PlatformTransactionManager {

        private final PlatformTransactionManager delegate;

        private CommitFailingTransactionManager(PlatformTransactionManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return this.delegate.getTransaction(definition);
        }

        @Override
        public void commit(TransactionStatus status) {
            this.delegate.rollback(status);
            throw new TransactionSystemException("simulated commit failure");
        }

        @Override
        public void rollback(TransactionStatus status) {
            this.delegate.rollback(status);
        }
    }

    private static String defineCodeSuffix() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private String defineCode(String prefix) {
        String code = prefix + "_" + defineCodeSuffix();
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName("临时上传-" + code);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setSortOrder(99);
        this.definitionService.save(definition);
        return code;
    }

    private Task importTask(String... codes) {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "临时上传-" + UUID.randomUUID());
        return this.taskService.selectDefs(task.getId(), List.of(codes));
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
        this.store.save(snapshot);
    }

    private String pendingToolCallId() {
        Long taskId = AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId();
        return ImportPrepareForm.toolCallId(this.runId, taskId);
    }

    private String uploadTemp(String fileName, byte[] bytes) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", fileName, "application/octet-stream", bytes);
        String fileId = this.fileUploadService.uploadGeneral(file);
        this.uploadedFileIds.add(fileId);
        return fileId;
    }

    private ImportPrepareSubmission candidate(String mode, String[] defCodes, String attempt, String fileId,
                                              String fileName, List<String> covered) throws Exception {
        String json = candidateJson(mode, defCodes, attempt,
                List.of(fileRef(fileId, fileName, covered)));
        return AiJsonUtils.OBJECT_MAPPER.readValue(json, ImportPrepareSubmission.class);
    }

    private ImportPrepareSubmission candidate(String mode, String[] defCodes, String attempt,
                                              List<String> fileIds, List<String> fileNames,
                                              List<List<String>> covered) throws Exception {
        List<Map<String, Object>> files = new ArrayList<>();
        for (int i = 0; i < fileIds.size(); i++) {
            files.add(fileRef(fileIds.get(i), fileNames.get(i), covered.get(i)));
        }
        return AiJsonUtils.OBJECT_MAPPER.readValue(candidateJson(mode, defCodes, attempt, files),
                ImportPrepareSubmission.class);
    }

    private static Map<String, Object> fileRef(String fileId, String fileName, List<String> covered) {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("uploadFileId", fileId);
        file.put("fileName", fileName);
        file.put("size", 1);
        file.put("type", "zip");
        file.put("coveredDefCodes", covered);
        return file;
    }

    private static String candidateJson(String mode, String[] defCodes, String attempt,
                                        List<Map<String, Object>> files) throws Exception {
        Map<String, Object> submission = new LinkedHashMap<>();
        submission.put("mode", mode);
        submission.put("defCodes", List.of(defCodes));
        if (attempt != null) {
            submission.put("attempt", attempt);
        }
        submission.put("files", files);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(submission);
    }

    private static Map<String, byte[]> allEntries(String[] codes) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        for (String code : codes) {
            entries.put(code + ".xlsx", (code + "-data").getBytes(StandardCharsets.UTF_8));
        }
        return entries;
    }

    private static byte[] zipOf(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue());
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private Integer completeZipSize(String fileId) {
        try {
            return (int) Files.size(this.fileStorage.resolve(fileId));
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void assertRedisClean(String fileId) {
        String member = "1:101:" + fileId;
        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member)).isNull();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ownerKey(fileId))).isFalse();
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

    private static Path createStorageRoot() {
        try {
            return Files.createTempDirectory("import-temp-upload-");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class TestRunStore extends InMemoryRunStore {
        private boolean failImportDecision;
        private boolean failUndo;
        private String stalePendingToolCallId;
        private PendingToolCall stalePendingView;
        private final AtomicBoolean stalePendingOnce = new AtomicBoolean();

        private TestRunStore() {
            super(true);
        }

        private void returnStalePendingOnce(String toolCallId, PendingToolCall view) {
            this.stalePendingToolCallId = toolCallId;
            this.stalePendingView = view;
            this.stalePendingOnce.set(true);
        }

        @Override
        public PendingToolCall pendingRaw(String runId, String toolCallId) {
            if (this.stalePendingOnce.compareAndSet(true, false)
                    && Objects.equals(this.stalePendingToolCallId, toolCallId)) {
                return this.stalePendingView;
            }
            return super.pendingRaw(runId, toolCallId);
        }

        private void failNextImportDecision() {
            this.failImportDecision = true;
        }

        private void failNextUndo() {
            this.failUndo = true;
        }

        @Override
        public com.example.configmgr.ai.run.RunStore.DecisionClaim tryApplyImportCommittingDecision(
                String runId, PendingToolCall pending, String attempt, String originalPendingJson) {
            if (this.failImportDecision) {
                this.failImportDecision = false;
                throw new AiStateUnavailableException("simulated import decision failure");
            }
            return super.tryApplyImportCommittingDecision(runId, pending, attempt, originalPendingJson);
        }

        @Override
        public boolean undoImportCommitting(String runId, String toolCallId, String attempt) {
            if (this.failUndo) {
                this.failUndo = false;
                return false;
            }
            return super.undoImportCommitting(runId, toolCallId, attempt);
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
