package org.springframework.ai.openai.api;

import org.junit.jupiter.api.Test;
import org.springframework.ai.model.NoopApiKey;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk.ChunkChoice;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.ChatCompletionFunction;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.Role;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.ToolCall;
import org.springframework.ai.openai.api.OpenAiApi.Usage;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 响应边界的工具交付契约：最后一个非空 {@code finishReason} 是 {@code length} 时，
 * 整响应的工具调用一律不交付（即使参数已经完整），正文/推理/usage 的补帧语义不变。
 *
 * <p>放在同包：{@code deferToolCalls} 是包私有的补丁入口，不需要经网络或补丁模型。
 */
class ResponseBoundOpenAiApiToolBoundaryTest {

    private static final String MODEL = "test-model";

    private static final String TOOL_ID = "call-1";

    private static final String TOOL_NAME = "do_thing";

    private static final String TOOL_ARGS = "{\"a\":1}";

    @Test
    void lengthFinishClearsToolCallsButKeepsText() {
        List<ChatCompletionChunk> out = run(Flux.just(
                textChunk("部分回答", null),
                toolChunk(FINISH_TOOL_CALLS),
                emptyChunk(FINISH_LENGTH)));

        ChatCompletionChunk deferred = last(out);
        assertThat(deferred.choices().getFirst().finishReason()).isEqualTo(FINISH_LENGTH);
        assertThat(delta(deferred).content()).isEqualTo("部分回答");
        assertThat(delta(deferred).toolCalls()).isNullOrEmpty();
        assertThat(out).allSatisfy(chunk -> assertThat(chunk.choices()).allSatisfy(choice ->
                assertThat(choice.delta() == null ? null : choice.delta().toolCalls()).isNullOrEmpty()));

        List<ChatCompletionChunk> noText = run(Flux.just(toolChunk(FINISH_TOOL_CALLS), emptyChunk(FINISH_LENGTH)));
        ChatCompletionChunk noTextDeferred = last(noText);
        assertThat(noTextDeferred.choices().getFirst().finishReason())
                .as("无正文也必须以 length 终态交付，不得静默成功")
                .isEqualTo(FINISH_LENGTH);
        assertThat(delta(noTextDeferred).content()).isNull();
        assertThat(delta(noTextDeferred).toolCalls()).isNullOrEmpty();
    }

    @Test
    void stopAndToolCallsFinishStillDeliverToolCalls() {
        for (ChatCompletionFinishReason finish : List.of(FINISH_STOP, FINISH_TOOL_CALLS)) {
            List<ChatCompletionChunk> out = run(Flux.just(toolChunk(finish)));

            ChatCompletionChunk deferred = last(out);
            assertThat(deferred.choices().getFirst().finishReason()).isEqualTo(finish);
            assertThat(delta(deferred).toolCalls()).hasSize(1);
            ToolCall call = delta(deferred).toolCalls().getFirst();
            assertThat(call.id()).isEqualTo(TOOL_ID);
            assertThat(call.function().name()).isEqualTo(TOOL_NAME);
            assertThat(call.function().arguments()).isEqualTo(TOOL_ARGS);
        }
    }

    @Test
    void stopAfterLengthRestoresToolDelivery() {
        List<ChatCompletionChunk> out = run(Flux.just(
                toolChunk(FINISH_TOOL_CALLS),
                emptyChunk(FINISH_LENGTH),
                emptyChunk(FINISH_STOP)));

        ChatCompletionChunk deferred = last(out);
        assertThat(deferred.choices().getFirst().finishReason())
                .as("后到的非空 STOP 覆盖先前 LENGTH，不能被永久拒绝")
                .isEqualTo(FINISH_STOP);
        assertThat(delta(deferred).toolCalls()).hasSize(1);
        assertThat(delta(deferred).toolCalls().getFirst().id()).isEqualTo(TOOL_ID);
    }

    @Test
    void latePureLengthFrameClearsToolCalls() {
        List<ChatCompletionChunk> out = run(Flux.just(
                toolChunk(FINISH_TOOL_CALLS),
                textChunk("工具后的正文", null),
                emptyChunk(FINISH_LENGTH)));

        ChatCompletionChunk deferred = last(out);
        assertThat(deferred.choices().getFirst().finishReason()).isEqualTo(FINISH_LENGTH);
        assertThat(delta(deferred).content()).isEqualTo("工具后的正文");
        assertThat(delta(deferred).toolCalls()).as("无工具的晚期终帧同样必须清工具").isNullOrEmpty();
    }

    @Test
    void emptyUsageFrameDoesNotBreakLengthClearing() {
        Usage emptyUsage = new Usage(0, 0, 0);
        List<ChatCompletionChunk> out = run(Flux.just(
                toolChunk(FINISH_TOOL_CALLS),
                usageOnlyChunk(emptyUsage),
                emptyChunk(FINISH_LENGTH)));

        ChatCompletionChunk deferred = last(out);
        assertThat(deferred.choices().getFirst().finishReason()).isEqualTo(FINISH_LENGTH);
        assertThat(delta(deferred).toolCalls()).isNullOrEmpty();
        assertThat(deferred.usage()).as("空 usage 帧不影响补帧携带的 usage").isSameAs(emptyUsage);
    }

    @Test
    void twoSubscriptionsDoNotShareToolState() {
        ResponseBoundOpenAiApi api = api();
        Flux<ChatCompletionChunk> upstream = Flux.just(
                textChunk("一", null),
                toolChunk(FINISH_TOOL_CALLS),
                emptyChunk(FINISH_STOP));

        List<ChatCompletionChunk> first = api.deferToolCalls(upstream).collectList().block();
        List<ChatCompletionChunk> second = api.deferToolCalls(upstream).collectList().block();

        assertThat(last(first).choices().getFirst().delta().toolCalls()).hasSize(1);
        assertThat(last(second).choices().getFirst().delta().toolCalls()).hasSize(1);
        assertThat(last(first).choices().getFirst().delta().toolCalls().getFirst().id()).isEqualTo(TOOL_ID);
        assertThat(last(second).choices().getFirst().delta().toolCalls().getFirst().id()).isEqualTo(TOOL_ID);
    }

    private static ResponseBoundOpenAiApi api() {
        return new ResponseBoundOpenAiApi("http://localhost:1", new NoopApiKey(), new LinkedMultiValueMap<>(),
                "/v1/chat/completions", "/v1/embeddings", RestClient.builder(), WebClient.builder(),
                new DefaultResponseErrorHandler());
    }

    private static List<ChatCompletionChunk> run(Flux<ChatCompletionChunk> upstream) {
        List<ChatCompletionChunk> out = api().deferToolCalls(upstream).collectList().block();
        assertThat(out).isNotNull();
        return out;
    }

    private static ChatCompletionChunk last(List<ChatCompletionChunk> chunks) {
        assertThat(chunks).isNotEmpty();
        return chunks.getLast();
    }

    private static ChatCompletionMessage delta(ChatCompletionChunk chunk) {
        assertThat(chunk.choices()).hasSize(1);
        return chunk.choices().getFirst().delta();
    }

    private static ChatCompletionChunk textChunk(String content, ChatCompletionFinishReason finish) {
        return chunk(new ChatCompletionMessage(content, Role.ASSISTANT), finish, null);
    }

    private static ChatCompletionChunk toolChunk(ChatCompletionFinishReason finish) {
        ToolCall call = new ToolCall(0, TOOL_ID, "function", new ChatCompletionFunction(TOOL_NAME, TOOL_ARGS));
        ChatCompletionMessage message = new ChatCompletionMessage(null, Role.ASSISTANT, null, null, List.of(call),
                null, null, null, null);
        return chunk(message, finish, null);
    }

    private static ChatCompletionChunk emptyChunk(ChatCompletionFinishReason finish) {
        return chunk(new ChatCompletionMessage(null, Role.ASSISTANT), finish, null);
    }

    private static ChatCompletionChunk usageOnlyChunk(Usage usage) {
        return new ChatCompletionChunk("c-1", List.of(), 1L, MODEL, null, null, "chat.completion.chunk", usage);
    }

    private static ChatCompletionChunk chunk(ChatCompletionMessage delta, ChatCompletionFinishReason finish,
                                             Usage usage) {
        return new ChatCompletionChunk("c-1", List.of(new ChunkChoice(finish, 0, delta, null)), 1L, MODEL, null,
                null, "chat.completion.chunk", usage);
    }

    private static final ChatCompletionFinishReason FINISH_STOP = ChatCompletionFinishReason.STOP;

    private static final ChatCompletionFinishReason FINISH_LENGTH = ChatCompletionFinishReason.LENGTH;

    private static final ChatCompletionFinishReason FINISH_TOOL_CALLS = ChatCompletionFinishReason.TOOL_CALLS;

}
