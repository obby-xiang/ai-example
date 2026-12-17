package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.GraphemeText;
import com.example.configmgr.common.ResourceNotFoundException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code RunStore#readToolResult} 的游标与页尾字素安全（真实公共调用链 + FakeLeaseRedis）。
 */
class RunStoreToolResultGraphemeTest {

    private static final long TENANT_ID = 7L;

    private static final long USER_ID = 11L;

    private static final String SESSION_ID = "session-read-tool-result-grapheme";

    private static final String RUN_ID_PREFIX = "run-read-tool-result-grapheme-";

    private static final String TOOL_CALL_ID = "call-read-tool-result";

    private static final String TOOL_NAME = "list_tasks";

    private static final String COMBINING = "e\u0301";

    private static final String FAMILY_ZWJ =
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66";

    private static final String SKIN_TONE = "\uD83D\uDC4B\uD83C\uDFFD";

    private static final String FLAG = "\uD83C\uDDE8\uD83C\uDDF3";

    private static final String KEYCAP = "1\uFE0F\u20E3";

    private static final String TAG =
            "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F";

    private static final List<Cluster> CLUSTERS = List.of(
            new Cluster("combining", COMBINING),
            new Cluster("family-zwj", FAMILY_ZWJ),
            new Cluster("skin-tone", SKIN_TONE),
            new Cluster("flag", FLAG),
            new Cluster("keycap", KEYCAP),
            new Cluster("tag", TAG));

    private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final RunStore store = new RunStore(this.fake.redis, new AiProperties());

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private int runSequence;

    private String runId;

    @Test
    void parameterBoundsEmptyTailAndOwnerEvidenceStayUnchanged() throws Exception {
        seed("abc");

        assertIllegalArgument(offset -> read(offset, 10), -1, "Invalid page cursor");
        assertIllegalArgument(offset -> read(offset, 1), 0, "Invalid page cursor");
        assertIllegalArgument(offset -> read(offset, 8001), 0, "Invalid page cursor");
        assertIllegalArgument(offset -> read(offset, 2), 4, "grapheme cluster");

        JsonNode full = readPage(0, 2);
        assertPage(full, "abc", 0, 2, "ab", 2);
        JsonNode tail = readPage(3, 2);
        assertPage(tail, "abc", 3, 2, "", null);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            assertThatThrownBy(() -> this.store.readToolResult(this.runId, "other-session", TOOL_CALL_ID, 0, 2))
                    .isInstanceOf(ResourceNotFoundException.class)
                    .hasMessageContaining("does not exist");
        }
    }

    @Test
    void nonTruncatedEvidenceStillRejectsReadBack() throws Exception {
        seed("abc", false);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            assertThatThrownBy(() -> this.store.readToolResult(this.runId, SESSION_ID, TOOL_CALL_ID, 0, 2))
                    .isInstanceOf(ResourceNotFoundException.class)
                    .hasMessageContaining("truncation evidence");
        }
    }

    @Test
    void everyInteriorGraphemeOffsetIsRejectedWithGenericMessage() throws Exception {
        for (Cluster cluster : CLUSTERS) {
            String text = "a" + cluster.value() + "b";
            seed(text);
            for (int offset = 2; offset < 1 + cluster.value().length(); offset++) {
                int candidate = offset;
                assertThatThrownBy(() -> read(candidate, 2))
                        .as("%s offset=%d 必须被拒绝", cluster.name(), candidate)
                        .isInstanceOf(ConflictException.class)
                        .hasMessageContaining("grapheme cluster")
                        .satisfies(ex -> assertThat(((ConflictException) ex).getCode())
                                .isEqualTo(ToolOutcome.CODE_ILLEGAL_ARGUMENT));
            }
        }
    }

    @Test
    void pageEndRollsBackToCompleteGraphemeForEveryClusterKind() throws Exception {
        for (Cluster cluster : CLUSTERS) {
            String text = "a" + cluster.value() + "b";
            seed(text);
            int limit = cluster.value().length();

            JsonNode first = readPage(0, limit);
            assertPage(first, text, 0, limit, "a", 1);

            JsonNode second = readPage(1, text.length());
            assertPage(second, text, 1, text.length(), cluster.value() + "b", null);
        }
    }

    @Test
    void budgetThatCannotFitNextGraphemeFailsClosedInsteadOfFragment() throws Exception {
        for (Cluster cluster : CLUSTERS) {
            if (cluster.value().length() <= 2) {
                continue;
            }
            seed(cluster.value());
            assertThatThrownBy(() -> read(0, 2))
                    .as("%s 的首字素超过 maxChars=2 必须明确失败", cluster.name())
                    .isInstanceOf(ConflictException.class)
                    .hasMessageContaining("grapheme")
                    .hasMessageContaining("maxChars")
                    .satisfies(ex -> assertThat(((ConflictException) ex).getCode())
                            .isEqualTo(ToolOutcome.CODE_ILLEGAL_ARGUMENT));
        }
        String extendedCombining = "e" + "\u0301".repeat(2);
        seed(extendedCombining);
        assertThatThrownBy(() -> read(0, 2))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("grapheme")
                .hasMessageContaining("maxChars");
        String longCombining = "e" + "\u0301".repeat(256);
        seed(longCombining);
        assertThatThrownBy(() -> read(0, 2))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("grapheme")
                .hasMessageContaining("maxChars");
    }

    @Test
    void continuousPaginationFromZeroReassemblesGraphemeText() throws Exception {
        for (Cluster cluster : CLUSTERS) {
            String text = ("a" + cluster.value() + "b" + COMBINING).repeat(4);
            seed(text);
            int maxChars = cluster.value().length() + 3;
            assembleAndAssert(text, maxChars);
        }

        String ascii = "abcdefghij";
        seed(ascii);
        StringBuilder assembled = new StringBuilder();
        int offset = 0;
        while (true) {
            JsonNode page = readPage(offset, 3);
            String content = page.path("content").asText();
            assertThat(content).isNotEmpty();
            assertThat(content).isEqualTo(ascii.substring(offset, Math.min(ascii.length(), offset + 3)));
            assembled.append(content);
            if (!page.hasNonNull("nextOffset")) {
                assertThat(offset + content.length()).isEqualTo(ascii.length());
                break;
            }
            int next = page.path("nextOffset").asInt();
            assertThat(next).isEqualTo(offset + content.length());
            offset = next;
        }
        assertThat(assembled.toString()).isEqualTo(ascii);
    }

    @Test
    void alreadyLegalNextOffsetDoesNotAdvanceAgain() throws Exception {
        String text = COMBINING + "ABCDE";
        seed(text);
        int legalOffset = COMBINING.length();

        JsonNode page = readPage(legalOffset, 2);

        assertPage(page, text, legalOffset, 2, "AB", legalOffset + 2);
    }

    private void assembleAndAssert(String text, int maxChars) throws Exception {
        StringBuilder assembled = new StringBuilder();
        int offset = 0;
        int pages = 0;
        while (true) {
            assertThat(GraphemeText.precedingBoundary(text, offset)).as("页起点必须是字素边界").isEqualTo(offset);
            JsonNode page = readPage(offset, maxChars);
            String content = page.path("content").asText();
            assertThat(content).as("非空文本在未终止时页不得为空").isNotEmpty();
            assertThat(page.path("offset").asInt()).isEqualTo(offset);
            assertThat(page.path("maxChars").asInt()).isEqualTo(maxChars);
            assertThat(page.path("originalChars").asInt()).isEqualTo(text.length());
            assertThat(page.path("returnedChars").asInt()).isEqualTo(content.length());
            assertThat(content).isEqualTo(text.substring(offset, offset + content.length()));
            int end = offset + content.length();
            assertThat(GraphemeText.precedingBoundary(text, end)).as("页尾必须是字素边界").isEqualTo(end);
            assembled.append(content);
            pages++;
            assertThat(pages).isLessThan(100);
            if (!page.hasNonNull("nextOffset")) {
                assertThat(end).isEqualTo(text.length());
                break;
            }
            assertThat(page.path("nextOffset").asInt()).isEqualTo(end);
            assertThat(end).isGreaterThan(offset);
            assertThat(end).isLessThan(text.length());
            offset = end;
        }
        assertThat(assembled.toString()).isEqualTo(text);
    }

    private void seed(String text) throws Exception {
        seed(text, true);
    }

    private void seed(String text, boolean truncated) throws Exception {
        this.runId = RUN_ID_PREFIX + (++this.runSequence);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            this.store.create(this.runId, SESSION_ID, AiContext.empty(), List.of(), this.codec, 1L,
                    "test-model", new RunSnapshot.FrozenParams(null, null, 4096, false),
                    "client-grapheme", "request-grapheme", 1000L);
            RunSnapshot snapshot = this.store.get(this.runId);
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("ok", true);
            envelope.put("outcome", ToolOutcome.OK.wire());
            envelope.put("truncated", truncated);
            envelope.put("originalChars", text.length());
            envelope.put("returnedChars", text.length());
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("id", TOOL_CALL_ID);
            response.put("name", TOOL_NAME);
            response.put("responseData", this.mapper.writeValueAsString(envelope));
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("type", "TOOL");
            message.put("content", "");
            message.put("toolResponses", List.of(response));
            snapshot.setMessageJson(List.of(this.mapper.writeValueAsString(message)));
            this.store.save(snapshot);

            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId(TOOL_CALL_ID);
            pending.setName(TOOL_NAME);
            pending.setKind(PendingToolCall.KIND_BACKEND);
            pending.setStatus(PendingToolCall.EXECUTED);
            pending.setOutcome(ToolOutcome.OK.wire());
            pending.setExecuted(true);
            pending.setExecutedBy(this.store.instanceId());
            this.store.appendLedger(this.runId, pending, text);
        }
    }

    private String read(int offset, int maxChars) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            return this.store.readToolResult(this.runId, SESSION_ID, TOOL_CALL_ID, offset, maxChars);
        }
    }

    private JsonNode readPage(int offset, int maxChars) throws Exception {
        return this.mapper.readTree(read(offset, maxChars));
    }

    private void assertPage(JsonNode page, String source, int offset, int maxChars, String expectedContent,
                            Integer expectedNext) {
        assertThat(page.path("toolCallId").asText()).isEqualTo(TOOL_CALL_ID);
        assertThat(page.path("name").asText()).isEqualTo(TOOL_NAME);
        assertThat(page.path("offset").asInt()).isEqualTo(offset);
        assertThat(page.path("maxChars").asInt()).isEqualTo(maxChars);
        assertThat(page.path("originalChars").asInt()).isEqualTo(source.length());
        String content = page.path("content").asText();
        assertThat(content).isEqualTo(expectedContent);
        assertThat(page.path("returnedChars").asInt()).isEqualTo(content.length());
        if (expectedNext == null) {
            assertThat(page.hasNonNull("nextOffset")).as("终页 nextOffset 必须缺省或为 null").isFalse();
            assertThat(offset + content.length()).isEqualTo(source.length());
        } else {
            assertThat(page.path("nextOffset").asInt()).isEqualTo(expectedNext);
            assertThat(offset + content.length()).isEqualTo(expectedNext);
        }
    }

    private void assertIllegalArgument(OffsetRead call, int offset, String messagePart) {
        assertThatThrownBy(() -> call.read(offset))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining(messagePart)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode())
                        .isEqualTo(ToolOutcome.CODE_ILLEGAL_ARGUMENT));
    }

    @FunctionalInterface
    private interface OffsetRead {
        String read(int offset);
    }

    private record Cluster(String name, String value) {
    }
}
