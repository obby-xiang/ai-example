package com.example.configmgr.task.service;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.FileStorageService.FileDigest;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArtifactRefResolverTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-14T00:00:00Z"), ZoneOffset.UTC);

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private static final long TASK_ID = 7L;

    private static final long FILE_ID = 10L;

    private static final String CONVERSATION = "conv-resolver";

    private static final String STORAGE_KEY = "resolver-key";

    private static final String SHA = "a".repeat(64);

    private static final String OTHER_SHA = "b".repeat(64);

    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private static final byte[] CONTENT = "artifact-bytes".getBytes(StandardCharsets.UTF_8);

    private final FakeFactRedis fake = new FakeFactRedis();

    private final AiProperties properties = new AiProperties();

    private final ConversationFactStore store =
            new ConversationFactStore(this.fake.redis, this.properties, CLOCK);

    private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);

    private final TaskService taskService = mock(TaskService.class);

    private final FileStorageService fileStorage = mock(FileStorageService.class);

    private final ArtifactRefResolver resolver = new ArtifactRefResolver(this.store,
            this.taskFileRepository, this.taskService, this.fileStorage);

    private RequestContextUtils.SafeCloseable identity;

    private TaskFile taskFile;

    @BeforeEach
    void setUp() throws Exception {
        this.identity = RequestContextUtils.useContext(TENANT_ID, USER_ID);
        this.store.create(CONVERSATION, CLOCK.instant());
        Task task = new Task();
        task.setId(TASK_ID);
        task.setTenantId(TENANT_ID);
        task.setUserId(USER_ID);
        this.taskFile = new TaskFile();
        this.taskFile.setId(FILE_ID);
        this.taskFile.setTaskId(TASK_ID);
        this.taskFile.setFileName("报告.xlsx");
        this.taskFile.setDefCode("CURRENCY");
        this.taskFile.setVersion(3L);
        this.taskFile.setStoragePath(STORAGE_KEY);
        when(this.taskService.requireOwnedTaskRaw(TASK_ID)).thenReturn(task);
        when(this.taskService.findOwnedTaskRaw(TASK_ID)).thenReturn(Optional.of(task));
        when(this.taskFileRepository.findById(FILE_ID)).thenReturn(Optional.of(this.taskFile));
        when(this.fileStorage.digest(STORAGE_KEY)).thenReturn(new FileDigest(SHA, CONTENT.length));
        when(this.fileStorage.read(STORAGE_KEY)).thenReturn(CONTENT);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void registerBuildsEnvelopeFromExistingFileAndDigestWithoutCreatingTask() throws Exception {
        com.example.configmgr.ai.fact.ArtifactRef ref = this.resolver.register(CONVERSATION, FILE_ID, 1L);

        assertThat(ref.artifactId()).isEqualTo(String.valueOf(FILE_ID));
        assertThat(ref.version()).isEqualTo(3L);
        assertThat(ref.sha256()).isEqualTo(SHA);
        assertThat(ref.name()).isEqualTo("报告.xlsx");
        assertThat(ref.mime()).isEqualTo(XLSX_MIME);
        assertThat(ref.size()).isEqualTo(CONTENT.length);
        assertThat(ref.summary()).isEqualTo("报告.xlsx");
        assertThat(this.store.findArtifactRef(CONVERSATION, String.valueOf(FILE_ID), 3L)).isEqualTo(ref);
        verify(this.taskService).requireOwnedTaskRaw(TASK_ID);
        verify(this.taskService, never()).create(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(this.fileStorage).digest(STORAGE_KEY);
    }

    @Test
    void resolveReturnsVerifiedRefAndContent() throws Exception {
        com.example.configmgr.ai.fact.ArtifactRef registered =
                this.resolver.register(CONVERSATION, FILE_ID, 1L);

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertThat(result).isInstanceOfSatisfying(ArtifactRefResolver.Resolved.class, resolved -> {
            assertThat(resolved.artifactRef()).isEqualTo(registered);
            assertThat(resolved.content()).isEqualTo(CONTENT);
        });
        verify(this.taskService).findOwnedTaskRaw(TASK_ID);
        verify(this.fileStorage).read(STORAGE_KEY);
    }

    @Test
    void resolveMissingReferenceReturnsGone() {
        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.REFERENCE_MISSING);
    }

    @Test
    void resolveMissingTaskFileReturnsGone() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        when(this.taskFileRepository.findById(FILE_ID)).thenReturn(Optional.empty());

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.ARTIFACT_MISSING);
    }

    @Test
    void resolveForeignTaskOwnerReturnsGoneWithoutReadingStorage() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        when(this.taskService.findOwnedTaskRaw(TASK_ID)).thenReturn(Optional.empty());
        clearInvocations(this.fileStorage);

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.ARTIFACT_MISSING);
        verify(this.fileStorage, never()).digest(STORAGE_KEY);
    }

    @Test
    void resolveUnverifiableRefReturnsGone() {
        putRef(ref(3L, null, CONTENT.length));

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.UNVERIFIABLE);
    }

    @Test
    void resolveVersionMismatchReturnsGone() {
        putRef(ref(2L, SHA, CONTENT.length));

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 2L);

        assertGone(result, ArtifactRefResolver.GoneReason.VERSION_MISMATCH);
    }

    @Test
    void resolveHashMismatchReturnsGone() {
        putRef(ref(3L, OTHER_SHA, CONTENT.length));

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.HASH_MISMATCH);
    }

    @Test
    void resolveMetadataMismatchReturnsGone() {
        putRef(ref(3L, SHA, CONTENT.length + 1L));

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.METADATA_MISMATCH);
    }

    @Test
    void resolveDigestFailureIsNotGone() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        when(this.fileStorage.digest(STORAGE_KEY)).thenThrow(new IOException("disk down"));

        assertThatThrownBy(() -> this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void resolveFactStoreFailureIsNotGone() {
        ConversationFactStore broken = mock(ConversationFactStore.class);
        when(broken.findArtifactRef(CONVERSATION, String.valueOf(FILE_ID), 3L))
                .thenThrow(new DataAccessResourceFailureException("redis down"));
        ArtifactRefResolver brokenResolver = new ArtifactRefResolver(broken,
                this.taskFileRepository, this.taskService, this.fileStorage);

        assertThatThrownBy(() -> brokenResolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void resolveExpiredConversationThrowsExpiredButBusinessDownloadStillWorks() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        ConversationFactStore expired = new ConversationFactStore(this.fake.redis, this.properties,
                Clock.fixed(CLOCK.instant().plus(Duration.ofHours(25)), ZoneOffset.UTC));
        ArtifactRefResolver expiredResolver = new ArtifactRefResolver(expired,
                this.taskFileRepository, this.taskService, this.fileStorage);

        assertThatThrownBy(() -> expiredResolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
        assertThat(this.fileStorage.read(STORAGE_KEY)).isEqualTo(CONTENT);
        assertThat(this.taskService.findOwnedTaskRaw(TASK_ID)).isPresent();
    }

    @Test
    void resolvePurgingConversationThrowsPurging() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        this.fake.putStringValue(ConversationFactStore.guardKey(CONVERSATION), "PURGING:1:1");

        assertThatThrownBy(() -> this.resolver.resolve(CONVERSATION, String.valueOf(FILE_ID), 3L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
    }

    @Test
    void resolvePurgedConversationThrowsExpired() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        this.fake.putStringValue(ConversationFactStore.guardKey(CONVERSATION), "PURGED:1:1");

        assertThatThrownBy(() -> this.resolver.resolve(CONVERSATION, String.valueOf(FILE_ID), 3L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
    }

    @Test
    void resolveNeverExistedConversationReturnsGoneReferenceMissing() {
        ArtifactRefResolver.Result result = this.resolver.resolve("conv-never-existed",
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.REFERENCE_MISSING);
    }

    @Test
    void transcriptDeletionDoesNotAffectResolvedFile() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        this.fake.redis.delete(ConversationFactStore.turnsKey(CONVERSATION));

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertThat(result).isInstanceOfSatisfying(ArtifactRefResolver.Resolved.class, resolved ->
                assertThat(resolved.content()).isEqualTo(CONTENT));
        assertThat(this.taskFileRepository.findById(FILE_ID)).isPresent();
        assertThat(this.fileStorage.read(STORAGE_KEY)).isEqualTo(CONTENT);
    }

    @Test
    void registerFallsBackToDefCodeWhenFileNameIsNull() throws Exception {
        this.taskFile.setFileName(null);

        com.example.configmgr.ai.fact.ArtifactRef ref = this.resolver.register(CONVERSATION, FILE_ID, 1L);

        assertThat(ref.name()).isEqualTo("CURRENCY.xlsx");
        assertThat(ref.summary()).isEqualTo("CURRENCY.xlsx");
        assertThat(ref.mime()).isEqualTo(XLSX_MIME);
        assertThat(ref.name()).doesNotContain(STORAGE_KEY);
    }

    @Test
    void registerFallsBackToDefCodeWhenFileNameIsBlank() throws Exception {
        this.taskFile.setFileName("   ");
        this.taskFile.setDefCode("TAX");

        com.example.configmgr.ai.fact.ArtifactRef ref = this.resolver.register(CONVERSATION, FILE_ID, 1L);

        assertThat(ref.name()).isEqualTo("TAX.xlsx");
        assertThat(ref.summary()).isEqualTo("TAX.xlsx");
        assertThat(ref.mime()).isEqualTo(XLSX_MIME);
        assertThat(ref.name()).doesNotContain(STORAGE_KEY);
    }

    @Test
    void resolveDigestMissingPhysicalFileReturnsGone() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        when(this.fileStorage.digest(STORAGE_KEY)).thenThrow(new NoSuchFileException(STORAGE_KEY));

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.ARTIFACT_MISSING);
    }

    @Test
    void resolveReadMissingPhysicalFileReturnsGone() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        when(this.fileStorage.read(STORAGE_KEY)).thenThrow(new NoSuchFileException(STORAGE_KEY));

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.ARTIFACT_MISSING);
    }

    @Test
    void resolveReadFailureIsNotGone() throws Exception {
        this.resolver.register(CONVERSATION, FILE_ID, 1L);
        when(this.fileStorage.read(STORAGE_KEY)).thenThrow(new IOException("disk down"));

        assertThatThrownBy(() -> this.resolver.resolve(CONVERSATION,
                String.valueOf(FILE_ID), 3L))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void resolveNonNumericArtifactIdReturnsGone() throws Exception {
        putRef(new com.example.configmgr.ai.fact.ArtifactRef("not-a-number", 3L, SHA,
                "报告.xlsx", XLSX_MIME, CONTENT.length, "报告.xlsx", null));
        clearInvocations(this.fileStorage);

        ArtifactRefResolver.Result result = this.resolver.resolve(CONVERSATION, "not-a-number", 3L);

        assertGone(result, ArtifactRefResolver.GoneReason.ARTIFACT_MISSING);
        verify(this.fileStorage, never()).digest(STORAGE_KEY);
    }

    private static com.example.configmgr.ai.fact.ArtifactRef ref(long version, String sha256, long size) {
        return new com.example.configmgr.ai.fact.ArtifactRef(String.valueOf(FILE_ID), version, sha256,
                "报告.xlsx", XLSX_MIME, size, "报告.xlsx", null);
    }

    private void putRef(com.example.configmgr.ai.fact.ArtifactRef ref) {
        this.store.putArtifactRef(CONVERSATION, ref, this.store.currentEpoch(CONVERSATION));
    }

    private static void assertGone(ArtifactRefResolver.Result result,
                                   ArtifactRefResolver.GoneReason reason) {
        assertThat(result).isInstanceOfSatisfying(ArtifactRefResolver.Gone.class,
                gone -> assertThat(gone.reason()).isEqualTo(reason));
    }
}
