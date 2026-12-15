package com.example.configmgr.task.controller;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PurgeResult;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * D14-ART-003~008 生产链接口证据：产物注册、取回、下载鉴权、TTL、删除分离、刷新重挂与幂等。
 *
 * <p>边界：不宣称 D14-ART-001/002；生产代码未新增 artifact_ref part 写入者，
 * D14-ART-007 仅验证既有读取投影路径对已持久化 artifact_ref 事实的重挂。
 *
 * <ul>
 * <li>D14-ART-003 → d14Art003ForeignIdentityCannotRetrieveArtifactOrLeakMetadata</li>
 * <li>D14-ART-004 → d14Art004TamperedSha256FailsRetrievalWithoutEmptySuccess / d14Art004ContentChangedUnderSameVersionFailsRetrieval</li>
 * <li>D14-ART-005 → d14Art005ExpiredReferenceFailsButBusinessDownloadStillWorks</li>
 * <li>D14-ART-006 → d14Art006TranscriptDeletionKeepsArtifact / d14Art006ProductDeletionMakesReferenceGoneWithoutRecreatingProduct</li>
 * <li>D14-ART-007 → d14Art007RefreshReattachesArtifactByToolCallIdWithoutReexecution</li>
 * <li>D14-ART-008 → d14Art008RepeatedRetrievalIsIdempotentWithSameVersionAndNoNewProduct</li>
 * <li>错误映射补充 → rejectsInvalidRequestsWith400 / rejectsStaleEpochAndConflictWith409 / d14Art005 宽限窗口 / purgedConversationReturns410ForGetAndRegister / purgingConversationReturns409WithStableCode</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:artifact-ref-http-it;DB_CLOSE_DELAY=-1",
        "app.file.storage-path=${java.io.tmpdir}/artifact-ref-http-it"
})
@Import(ArtifactRefHttpIntegrationTest.FactStoreTestConfig.class)
class ArtifactRefHttpIntegrationTest {

    private static final long TENANT_A = 1L;

    private static final long USER_A = 101L;

    private static final long TENANT_B = 2L;

    private static final long USER_B = 202L;

    private static final String DEF_CODE = "CURRENCY";

    private static final String FILE_NAME = "报告.xlsx";

    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private static final Instant BASE_TIME = Instant.parse("2026-12-15T00:00:00Z");

    private static final MutableClock CLOCK = new MutableClock(BASE_TIME);

    private static final FakeFactRedis FAKE = new FakeFactRedis();

    @TestConfiguration
    static class FactStoreTestConfig {

        @Bean
        @Primary
        ConversationFactStore artifactRefHttpFactStore() {
            return new ConversationFactStore(FAKE.redis, new AiProperties(), CLOCK);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TaskService taskService;

    @Autowired
    private TaskFileRepository taskFileRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private FileStorageService fileStorage;

    @Autowired
    private ConversationFactStore factStore;

    private String conversationId;

    private long taskId;

    private long fileId;

    private String storageKey;

    private byte[] content;

    @BeforeEach
    void setUp() throws Exception {
        CLOCK.set(BASE_TIME);
        this.conversationId = "conv-art-" + UUID.randomUUID();
        this.content = ("artifact-bytes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            Task task = this.taskService.create(Task.TaskType.EXPORT, "artifact-http-" + UUID.randomUUID());
            this.taskId = task.getId();
            StoredFile stored = this.fileStorage.store(new ByteArrayInputStream(this.content), FILE_NAME);
            this.storageKey = stored.key();
            TaskFile file = new TaskFile();
            file.setTaskId(this.taskId);
            file.setDefCode(DEF_CODE);
            file.setFileType("EXPORT");
            file.setStoragePath(stored.key());
            file.setOriginalPath(stored.key());
            file.setFileName(FILE_NAME);
            file.setVersion(1L);
            file = this.taskFileRepository.saveAndFlush(file);
            this.fileId = file.getId();
            this.factStore.create(this.conversationId, CLOCK.instant());
        }
    }

    @AfterEach
    void tearDown() {
        CLOCK.set(BASE_TIME);
    }

    @Test
    void d14Art003ForeignIdentityCannotRetrieveArtifactOrLeakMetadata() throws Exception {
        ArtifactRef ref = registerAsA();

        MvcResult foreignRetrieve = this.mockMvc.perform(get(
                        "/api/ai/conversations/{cid}/artifacts/{artifactId}",
                        this.conversationId, ref.artifactId())
                        .param("version", String.valueOf(ref.version()))
                        .header("X-Tenant-Id", String.valueOf(TENANT_B))
                        .header("X-User-Id", String.valueOf(USER_B)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andReturn();
        assertNoLeak(foreignRetrieve, ref);

        String otherConversation = "conv-art-other-" + UUID.randomUUID();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
            this.factStore.create(otherConversation, CLOCK.instant());
        }
        MvcResult foreignRegister = this.mockMvc.perform(post(
                        "/api/ai/conversations/{cid}/artifacts", otherConversation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_B))
                        .header("X-User-Id", String.valueOf(USER_B)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andReturn();
        assertNoLeak(foreignRegister, ref);

        this.mockMvc.perform(get("/api/tasks/{taskId}/files/{defCode}", this.taskId, DEF_CODE)
                        .header("X-Tenant-Id", String.valueOf(TENANT_B))
                        .header("X-User-Id", String.valueOf(USER_B)))
                .andExpect(status().isNotFound());

        assertThat(this.taskFileRepository.findById(this.fileId)).isPresent();
    }

    @Test
    void d14Art004TamperedSha256FailsRetrievalWithoutEmptySuccess() throws Exception {
        long version = fileVersion();
        ArtifactRef tampered = new ArtifactRef(String.valueOf(this.fileId), version, "b".repeat(64),
                FILE_NAME, XLSX_MIME, this.content.length, FILE_NAME, null);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            this.factStore.putArtifactRef(this.conversationId, tampered,
                    this.factStore.currentEpoch(this.conversationId));
        }

        MvcResult result = getArtifactAsA(tampered.artifactId(), tampered.version())
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andReturn();
        assertNoLeak(result, tampered);
        assertThat(result.getResponse().getContentAsByteArray())
                .isNotEqualTo(this.content)
                .isNotEmpty();
    }

    @Test
    void d14Art004ContentChangedUnderSameVersionFailsRetrieval() throws Exception {
        ArtifactRef ref = registerAsA();
        Files.write(this.fileStorage.resolve(this.storageKey), "tampered-content".getBytes(StandardCharsets.UTF_8));

        MvcResult result = getArtifactAsA(ref.artifactId(), ref.version())
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andReturn();
        assertNoLeak(result, ref);
        assertThat(result.getResponse().getContentAsByteArray())
                .isNotEqualTo("tampered-content".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void d14Art005ExpiredReferenceFailsButBusinessDownloadStillWorks() throws Exception {
        ArtifactRef ref = registerAsA();
        String refsKey = ConversationFactStore.artifactRefsKey(this.conversationId);
        Duration refTtl = storedTtl(refsKey);
        Instant expiresAt = BASE_TIME.plus(Duration.ofHours(24));
        Instant cleanupDeadline = BASE_TIME.plus(refTtl);
        assertThat(refTtl).isEqualTo(Duration.ofHours(24).plusMinutes(30));
        assertThat(cleanupDeadline).isEqualTo(expiresAt.plus(Duration.ofMinutes(30)));

        CLOCK.set(expiresAt.plus(Duration.ofMinutes(10)));
        getArtifactAsA(ref.artifactId(), ref.version())
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
        assertThat(CLOCK.instant()).isBefore(cleanupDeadline);
        assertThat(FAKE.redis.hasKey(refsKey)).isTrue();
        assertThat(FAKE.redis.opsForHash().entries(refsKey)).containsKey(ref.storageField());
        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
        assertBusinessDownloadStillWorks();

        CLOCK.set(expiresAt.plus(Duration.ofMinutes(31)));
        assertThat(CLOCK.instant()).isAfterOrEqualTo(cleanupDeadline);
        getArtifactAsA(ref.artifactId(), ref.version())
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
        assertBusinessDownloadStillWorks();

        assertThat(this.taskFileRepository.findById(this.fileId)).isPresent();
        assertThat(Files.readAllBytes(this.fileStorage.resolve(this.storageKey)))
                .isEqualTo(this.content);
    }

    @Test
    void rejectsInvalidRequestsWith400() throws Exception {
        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":0}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + ",\"expectedEpoch\":0}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        this.mockMvc.perform(get("/api/ai/conversations/{cid}/artifacts/{artifactId}",
                        this.conversationId, this.fileId)
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        this.mockMvc.perform(get("/api/ai/conversations/{cid}/artifacts/{artifactId}",
                        this.conversationId, this.fileId)
                        .param("version", "0")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        assertThat(this.taskFileRepository.findById(this.fileId)).isPresent();
    }

    @Test
    void rejectsStaleEpochAndConflictWith409() throws Exception {
        ArtifactRef first = registerAsA();
        long secondFileId = createExtraTaskFile("TAX", "TAX_报告.xlsx");
        MvcResult stale = this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts",
                        this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + secondFileId + ",\"expectedEpoch\":1}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"))
                .andReturn();
        assertNoLeak(stale, first);

        Files.write(this.fileStorage.resolve(this.storageKey), "changed-same-version".getBytes(StandardCharsets.UTF_8));
        MvcResult conflict = this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts",
                        this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"))
                .andReturn();
        assertNoLeak(conflict, first);
        assertThat(this.taskFileRepository.findById(this.fileId)).isPresent();
    }

    @Test
    void purgedConversationReturns410ForGetAndRegister() throws Exception {
        ArtifactRef ref = registerAsA();
        long epoch = currentEpochAsA();
        putGuard("PURGED");

        MvcResult getResult = getArtifactAsA(ref.artifactId(), ref.version())
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"))
                .andReturn();
        assertNoLeak(getResult, ref);

        MvcResult omitted = this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts",
                        this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"))
                .andReturn();
        assertNoLeak(omitted, ref);

        MvcResult explicit = this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts",
                        this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + ",\"expectedEpoch\":" + epoch + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"))
                .andReturn();
        assertNoLeak(explicit, ref);
    }

    @Test
    void purgingConversationReturns409WithStableCode() throws Exception {
        ArtifactRef ref = registerAsA();
        long epoch = currentEpochAsA();
        putGuard("PURGING");

        MvcResult getResult = getArtifactAsA(ref.artifactId(), ref.version())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"))
                .andReturn();
        assertNoLeak(getResult, ref);

        MvcResult omitted = this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts",
                        this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"))
                .andReturn();
        assertNoLeak(omitted, ref);

        MvcResult explicit = this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts",
                        this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + ",\"expectedEpoch\":" + epoch + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"))
                .andReturn();
        assertNoLeak(explicit, ref);
    }

    @Test
    void guardOnlyPurgedMetaDeletedPostWithoutExpectedEpochReturns410() throws Exception {
        String guardOnlyConversation = createGuardOnlyConversation("PURGED");

        getArtifactAsA(guardOnlyConversation, String.valueOf(this.fileId), 1L)
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", guardOnlyConversation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
    }

    @Test
    void guardOnlyPurgingMetaDeletedPostWithoutExpectedEpochReturns409() throws Exception {
        String guardOnlyConversation = createGuardOnlyConversation("PURGING");

        getArtifactAsA(guardOnlyConversation, String.valueOf(this.fileId), 1L)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"));
        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", guardOnlyConversation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"));
    }

    @Test
    void neverExistedConversationPostWithoutExpectedEpochReturns404() throws Exception {
        String absentConversation = "conv-art-absent-" + UUID.randomUUID();

        this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", absentConversation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        getArtifactAsA(absentConversation, String.valueOf(this.fileId), 1L)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void d14Art006TranscriptDeletionKeepsArtifact() throws Exception {
        ArtifactRef ref = registerAsA();
        long epoch;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            epoch = this.factStore.currentEpoch(this.conversationId);
        }
        PurgeResult purge;
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(TENANT_A, TenantUser.SYSTEM_USER_ID)) {
            purge = this.factStore.delete(this.conversationId, epoch);
        }
        assertThat(purge.completed()).isTrue();

        getArtifactAsA(ref.artifactId(), ref.version())
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        assertThat(this.taskFileRepository.findById(this.fileId)).isPresent();
        assertThat(Files.readAllBytes(this.fileStorage.resolve(this.storageKey)))
                .isEqualTo(this.content);
        this.mockMvc.perform(get("/api/tasks/{taskId}/files/{defCode}", this.taskId, DEF_CODE)
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsByteArray())
                        .isEqualTo(this.content));
    }

    @Test
    void d14Art006ProductDeletionMakesReferenceGoneWithoutRecreatingProduct() throws Exception {
        ArtifactRef ref = registerAsA();
        long filesBefore = this.taskFileRepository.count();
        long jobsBefore = this.jobRepository.count();

        this.mockMvc.perform(delete("/api/tasks/{taskId}", this.taskId)
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isOk());

        MvcResult result = getArtifactAsA(ref.artifactId(), ref.version())
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andReturn();
        assertNoLeak(result, ref);
        assertThat(this.taskFileRepository.findById(this.fileId)).isEmpty();
        assertThat(this.taskFileRepository.count()).isLessThanOrEqualTo(filesBefore - 1);
        assertThat(this.jobRepository.count()).isEqualTo(jobsBefore);
    }

    @Test
    void d14Art007RefreshReattachesArtifactByToolCallIdWithoutReexecution() throws Exception {
        ArtifactRef ref = registerAsA();
        String toolCallId = "tc-" + UUID.randomUUID();
        long epoch;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            epoch = this.factStore.currentEpoch(this.conversationId);
            TurnFact turn = new TurnFact("turn-1", 0L, epoch, null, CLOCK.instant(), "DONE",
                    List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                                    List.of(new PartFact(toolCallId, 1, "tool_call",
                                            "download_export_files\u0000{}")),
                                    Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, toolCallId)),
                            new MessageFact("m2", 2L, "tool", "FINAL",
                                    List.of(new PartFact(toolCallId, 1, "artifact_ref",
                                            "{\"artifactId\":\"" + ref.artifactId()
                                                    + "\",\"version\":" + ref.version() + "}")),
                                    Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, toolCallId))));
            this.factStore.replaceTurn(this.conversationId, turn);
        }
        long filesBefore = this.taskFileRepository.count();
        long jobsBefore = this.jobRepository.count();
        long factEpoch;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            factEpoch = this.factStore.currentEpoch(this.conversationId);
        }
        ConversationEventStore events = mock(ConversationEventStore.class);
        when(events.head(this.conversationId))
                .thenReturn(new ConversationEventStore.ConversationHead(0L, 0L, null, "IDLE", factEpoch, 0L));
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.factStore, events);

        ConversationViewSnapshot snapshot;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            snapshot = projector.project(this.conversationId);
        }

        ConversationViewSnapshot.ViewPart artifactPart = snapshot.messages().stream()
                .flatMap(message -> message.parts().stream())
                .filter(part -> "tool_result".equals(part.kind()) && toolCallId.equals(part.partId()))
                .findFirst()
                .orElseThrow();
        JsonNode payload = AiJsonUtils.OBJECT_MAPPER.readTree(artifactPart.payload());
        assertThat(payload.path("id").asText()).isEqualTo(toolCallId);
        assertThat(payload.path("toolCallId").asText()).isEqualTo(toolCallId);
        assertThat(payload.path("artifactRef").path("artifactId").asText()).isEqualTo(ref.artifactId());
        assertThat(payload.path("artifactRef").path("version").asLong()).isEqualTo(ref.version());
        assertThat(payload.path("artifactRef").path("sha256").asText()).isEqualTo(ref.sha256());
        assertThat(this.taskFileRepository.count()).isEqualTo(filesBefore);
        assertThat(this.jobRepository.count()).isEqualTo(jobsBefore);
        assertThat(this.taskFileRepository.findById(this.fileId).orElseThrow().getVersion())
                .isEqualTo(ref.version());
    }

    @Test
    void d14Art008RepeatedRetrievalIsIdempotentWithSameVersionAndNoNewProduct() throws Exception {
        ArtifactRef firstRegistration = registerAsA();
        ArtifactRef secondRegistration = registerAsA();
        assertThat(secondRegistration).isEqualTo(firstRegistration);
        long filesBefore = this.taskFileRepository.count();
        long jobsBefore = this.jobRepository.count();

        MvcResult first = getArtifactAsA(firstRegistration.artifactId(), firstRegistration.version())
                .andExpect(status().isOk())
                .andReturn();
        MvcResult second = getArtifactAsA(firstRegistration.artifactId(), firstRegistration.version())
                .andExpect(status().isOk())
                .andReturn();

        assertThat(first.getResponse().getContentAsByteArray()).isEqualTo(this.content);
        assertThat(second.getResponse().getContentAsByteArray()).isEqualTo(this.content);
        assertThat(first.getResponse().getHeader("X-Artifact-Version"))
                .isEqualTo(String.valueOf(firstRegistration.version()));
        assertThat(second.getResponse().getHeader("X-Artifact-Version"))
                .isEqualTo(first.getResponse().getHeader("X-Artifact-Version"));
        assertThat(second.getResponse().getHeader("X-Artifact-Sha256"))
                .isEqualTo(firstRegistration.sha256());
        assertThat(this.taskFileRepository.count()).isEqualTo(filesBefore);
        assertThat(this.jobRepository.count()).isEqualTo(jobsBefore);
        assertThat(this.taskFileRepository.findById(this.fileId).orElseThrow().getVersion())
                .isEqualTo(firstRegistration.version());
    }

    @SuppressWarnings("unchecked")
    private static Duration storedTtl(String key) {
        java.util.Map<String, Duration> ttls =
                (java.util.Map<String, Duration>) ReflectionTestUtils.getField(FAKE, "ttls");
        return ttls == null ? null : ttls.get(key);
    }

    private long currentEpochAsA() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            return this.factStore.currentEpoch(this.conversationId);
        }
    }

    private void putGuard(String state) {
        FAKE.putStringValue(ConversationFactStore.guardKey(this.conversationId), state + ":1:1");
    }

    private String createGuardOnlyConversation(String state) {
        String guardOnlyConversation = "conv-art-guard-" + UUID.randomUUID();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            this.factStore.create(guardOnlyConversation, CLOCK.instant());
        }
        FAKE.redis.delete(ConversationFactStore.metaKey(guardOnlyConversation));
        FAKE.putStringValue(ConversationFactStore.guardKey(guardOnlyConversation), state + ":1:1");
        return guardOnlyConversation;
    }

    private long createExtraTaskFile(String defCode, String fileName) throws Exception {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            StoredFile stored = this.fileStorage.store(new ByteArrayInputStream(this.content), fileName);
            TaskFile file = new TaskFile();
            file.setTaskId(this.taskId);
            file.setDefCode(defCode);
            file.setFileType("EXPORT");
            file.setStoragePath(stored.key());
            file.setOriginalPath(stored.key());
            file.setFileName(fileName);
            file.setVersion(1L);
            return this.taskFileRepository.saveAndFlush(file).getId();
        }
    }

    private void assertBusinessDownloadStillWorks() throws Exception {
        this.mockMvc.perform(get("/api/tasks/{taskId}/files/{defCode}", this.taskId, DEF_CODE)
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsByteArray())
                        .isEqualTo(this.content));
    }

    private ArtifactRef registerAsA() throws Exception {
        MvcResult result = this.mockMvc.perform(post("/api/ai/conversations/{cid}/artifacts", this.conversationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskFileId\":" + this.fileId + "}")
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andReturn();
        JsonNode data = dataOf(result);
        return new ArtifactRef(data.path("artifactId").asText(), data.path("version").asLong(),
                data.path("sha256").asText(), data.path("name").asText(), data.path("mime").asText(),
                data.path("size").asLong(), data.path("summary").asText(),
                data.hasNonNull("preview") ? data.path("preview").asText() : null);
    }

    private org.springframework.test.web.servlet.ResultActions getArtifactAsA(String artifactId, long version)
            throws Exception {
        return getArtifactAsA(this.conversationId, artifactId, version);
    }

    private ResultActions getArtifactAsA(String targetConversationId, String artifactId, long version)
            throws Exception {
        return this.mockMvc.perform(get("/api/ai/conversations/{cid}/artifacts/{artifactId}",
                        targetConversationId, artifactId)
                        .param("version", String.valueOf(version))
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)));
    }

    private long fileVersion() {
        return this.taskFileRepository.findById(this.fileId).orElseThrow().getVersion();
    }

    private static JsonNode dataOf(MvcResult result) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }

    private void assertNoLeak(MvcResult result, ArtifactRef ref) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body)
                .doesNotContain(FILE_NAME)
                .doesNotContain(ref.sha256())
                .doesNotContain(new String(this.content, StandardCharsets.UTF_8));
    }

    private static final class MutableClock extends Clock {

        private final AtomicReference<Instant> now;

        private MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        private void set(Instant instant) {
            this.now.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now.get();
        }
    }
}
