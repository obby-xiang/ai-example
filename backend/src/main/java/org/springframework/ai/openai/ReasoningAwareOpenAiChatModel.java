package org.springframework.ai.openai;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.configmgr.ai.memory.ReasoningOrigin;
import com.example.configmgr.ai.memory.ReasoningReplayMissingException;
import io.micrometer.observation.ObservationRegistry;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.model.tool.DefaultToolExecutionEligibilityPredicate;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionEligibilityPredicate;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/**
 * Spring AI 1.1.7 的 OpenAI 兼容扩展适配：父类 {@code OpenAiChatModel.createRequest}
 * 不传播 assistant 消息 metadata 中的 reasoningContent，而部分兼容服务把非标准的
 * {@code reasoning_content} 作为逐消息扩展，并要求工具续轮回放实际产生的推理段。
 * 本类放在同名包下以 Override 包私有的 createRequest，先由父类完成标准请求组装，
 * 再仅合并受能力与来源约束的 reasoningContent 增量。工具执行前还会按当前 hop 累加原始响应分片，
 * 避免工具管理器只拿到最后一个 tool_calls 分片而丢失此前思考。
 *
 * <p>{@code reasoning_content} 不是 OpenAI 标准字段。只有当前 provider + model 显式声明
 * {@code supportsReasoning=true}、请求实际 thinking 未被关闭、{@link ReasoningOrigin#replayAllowed}
 * 确认同源且值非空白时才回放；旧构造、缺能力、空白值、来源未知或跨 provider/model 都不生成该字段。
 * 需要回放却缺失时按本地确定性失败（不重试、不发 HTTP）。其它 metadata 仍由快照和记忆原样保存，
 * 不因此进入请求。升级 Spring AI 版本后应评审官方是否已覆盖该扩展点并移除本适配。
 */
public class ReasoningAwareOpenAiChatModel extends OpenAiChatModel {

    private static final Logger logger = LoggerFactory.getLogger(ReasoningAwareOpenAiChatModel.class);

    private static final String TOOL_CONTEXT_REASONING_BUFFER =
            "org.springframework.ai.openai.ReasoningAwareOpenAiChatModel.reasoningBuffer";

    /**
     * 当前实例所属供应方主键；{@code null} = 未接线，回放按 fail-closed 处理。
     */
    private final Long currentProviderId;

    private final boolean supportsReasoning;

    public ReasoningAwareOpenAiChatModel(OpenAiApi openAiApi, OpenAiChatOptions defaultOptions,
                                         ToolCallingManager toolCallingManager, RetryTemplate retryTemplate,
                                         ObservationRegistry observationRegistry) {
        this(openAiApi, defaultOptions, toolCallingManager, retryTemplate, observationRegistry, null);
    }

    public ReasoningAwareOpenAiChatModel(OpenAiApi openAiApi, OpenAiChatOptions defaultOptions,
                                         ToolCallingManager toolCallingManager, RetryTemplate retryTemplate,
                                         ObservationRegistry observationRegistry, Long currentProviderId) {
        this(openAiApi, defaultOptions, toolCallingManager, retryTemplate, observationRegistry, currentProviderId, false);
    }

    public ReasoningAwareOpenAiChatModel(OpenAiApi openAiApi, OpenAiChatOptions defaultOptions,
                                         ToolCallingManager toolCallingManager, RetryTemplate retryTemplate,
                                         ObservationRegistry observationRegistry, Long currentProviderId, boolean supportsReasoning) {
        this(openAiApi, defaultOptions, toolCallingManager, retryTemplate, observationRegistry, currentProviderId,
                supportsReasoning, new ReasoningContentTracker(supportsReasoning));
    }

    private ReasoningAwareOpenAiChatModel(OpenAiApi openAiApi, OpenAiChatOptions defaultOptions,
                                          ToolCallingManager toolCallingManager, RetryTemplate retryTemplate,
                                          ObservationRegistry observationRegistry, Long currentProviderId,
                                          boolean supportsReasoning, ReasoningContentTracker tracker) {
        super(openAiApi, defaultOptions, tracker.wrap(toolCallingManager), retryTemplate, observationRegistry,
                tracker.eligibilityPredicate());
        this.currentProviderId = currentProviderId;
        this.supportsReasoning = supportsReasoning;
    }

    @Override
    Prompt buildRequestPrompt(Prompt prompt) {
        Prompt request = super.buildRequestPrompt(prompt);
        if (!this.supportsReasoning) {
            return request;
        }
        OpenAiChatOptions options = (OpenAiChatOptions) request.getOptions();
        if (!thinkingEnabled(options.getExtraBody())) {
            return request;
        }
        Map<String, Object> toolContext = new LinkedHashMap<>(MapUtils.emptyIfNull(options.getToolContext()));
        toolContext.put(TOOL_CONTEXT_REASONING_BUFFER, new ReasoningContentBuffer());
        options.setToolContext(toolContext);
        return new Prompt(request.getInstructions(), options);
    }

    public boolean isReasoningReplayEnabled() {
        return this.supportsReasoning;
    }

    /**
     * 当前实例的供应方主键（诊断/接线断言用；{@code null} = 未接线）。
     */
    public Long currentProviderId() {
        return this.currentProviderId;
    }

    /**
     * 父类负责标准消息、工具及 options；此处只替换 assistant 消息并保留完整请求。
     */
    @Override
    ChatCompletionRequest createRequest(Prompt prompt, boolean stream) {
        ChatCompletionRequest parent = super.createRequest(prompt, stream);
        Iterator<AssistantMessage> assistants = prompt.getInstructions().stream()
                .filter(message -> message.getMessageType() == MessageType.ASSISTANT)
                .map(AssistantMessage.class::cast)
                .iterator();
        if (requiresReasoningReplay(parent)) {
            requireReasoningForMarkedReplayableAssistant(prompt);
        }
        List<ChatCompletionMessage> messages = parent.messages().stream().map(message -> {
            if (message.role() != ChatCompletionMessage.Role.ASSISTANT) {
                return message;
            }
            Assert.isTrue(assistants.hasNext(), "Parent request has more assistant messages than the prompt");
            return withReasoning(message, assistants.next(), prompt, parent.extraBody());
        }).toList();
        Assert.isTrue(!assistants.hasNext(), "Prompt has more assistant messages than the parent request");
        ChatCompletionRequest increment = new ChatCompletionRequest(messages, stream);
        ChatCompletionRequest merged = ModelOptionsUtils.merge(increment, parent, ChatCompletionRequest.class);
        return ModelOptionsUtils.merge(OpenAiChatOptions.builder().extraBody(parent.extraBody()).build(), merged,
                ChatCompletionRequest.class);
    }

    /**
     * 请求级门槛：当前目标声明 reasoning 能力、实际请求的 thinking 未被显式关闭，且请求带 tools。
     *
     * <p>
     * thinking 状态取父类已合并好的 {@code request.extraBody()}——即真正发往上游的同一份扩展；
     * 目标级 {@code requestExtraBody} 已由装配层合并进默认 options，这里不另读配置。
     */
    private boolean requiresReasoningReplay(ChatCompletionRequest request) {
        return this.supportsReasoning && thinkingEnabled(request.extraBody())
                && CollectionUtils.isNotEmpty(request.tools());
    }

    /**
     * {@code thinking.type=disabled} 视为关闭；未配置或其它值按开启处理（能力已声明）。
     */
    private static boolean thinkingEnabled(Map<String, Object> extraBody) {
        Object thinking = MapUtils.emptyIfNull(extraBody).get("thinking");
        if (thinking instanceof Map<?, ?> config) {
            Object type = config.get("type");
            return !(type instanceof String text && "disabled".equalsIgnoreCase(text));
        }
        return true;
    }

    /**
     * thinking + tools 的请求级不变量：仅对同源、且 metadata 明确带有 {@code reasoningContent}
     * 键的历史 assistant 要求非空值。
     *
     * <p>
     * 键不存在 = 该 assistant 没有产生/未携带 reasoning（普通“没想过”或宿主注入 assistant），
     * 维持 {@link #withReasoning} 的省略策略，不升级为本地失败；键存在但值为空/空白 =
     * 载体丢失（例如工具跳捕获滞后），在发 HTTP 前以本地确定性异常失败（不重试）。
     * 记录定位字段（序号/turn/toolCalls/来源/长度），不记录推理正文。
     */
    private void requireReasoningForMarkedReplayableAssistant(Prompt prompt) {
        int assistantIndex = 0;
        int turn = 0;
        int messageIndex = 0;
        for (var message : prompt.getInstructions()) {
            if (message instanceof UserMessage) {
                turn++;
            }
            if (!(message instanceof AssistantMessage assistant)) {
                messageIndex++;
                continue;
            }
            if (replayEligible(assistant, prompt)
                    && assistant.getMetadata().containsKey("reasoningContent")
                    && replayableReasoning(assistant, prompt) == null) {
                logger.warn("Reasoning replay missing for thinking+tools request assistantIndex={} messageIndex={} turn={} "
                                + "toolCalls={} origin={} length={}",
                        assistantIndex, messageIndex, turn, assistant.hasToolCalls() ? assistant.getToolCalls().size() : 0,
                        originSource(assistant), reasoningLength(assistant));
                throw new ReasoningReplayMissingException("Reasoning replay missing for thinking+tools request: assistantIndex="
                        + assistantIndex + ", turn=" + turn);
            }
            assistantIndex++;
            messageIndex++;
        }
    }

    private static String originSource(AssistantMessage message) {
        Object provider = message.getMetadata().get(ReasoningOrigin.KEY_PROVIDER_ID);
        Object model = message.getMetadata().get(ReasoningOrigin.KEY_MODEL_ID);
        if (provider == null && model == null) {
            return "none";
        }
        return provider + "/" + model;
    }

    private static int reasoningLength(AssistantMessage message) {
        Object reasoning = message.getMetadata().get("reasoningContent");
        return reasoning instanceof String text ? text.length() : -1;
    }

    private ChatCompletionMessage withReasoning(ChatCompletionMessage target, AssistantMessage source, Prompt prompt,
                                                Map<String, Object> extraBody) {
        String reasoningContent = thinkingEnabled(extraBody) ? replayableReasoning(source, prompt) : null;
        if (reasoningContent == null) {
            return target;
        }
        return new ChatCompletionMessage(target.rawContent(), target.role(), target.name(), target.toolCallId(),
                target.toolCalls(), target.refusal(), target.audioOutput(), target.annotations(), reasoningContent);
    }

    private boolean replayEligible(AssistantMessage source, Prompt prompt) {
        return this.supportsReasoning && ReasoningOrigin.replayAllowed(source.getMetadata(),
                this.currentProviderId, currentModelId(prompt));
    }

    private String replayableReasoning(AssistantMessage source, Prompt prompt) {
        Object reasoning = source.getMetadata().get("reasoningContent");
        boolean replay = replayEligible(source, prompt);
        if (logger.isDebugEnabled() && !replay && reasoning instanceof String) {
            logger.debug("Skipped reasoning content replay because capability or origin does not allow it (currentProviderId={})",
                    this.currentProviderId);
        }
        return replay && reasoning instanceof String text && StringUtils.hasText(text) ? text : null;
    }

    private static String currentModelId(Prompt prompt) {
        return ((OpenAiChatOptions) prompt.getOptions()).getModel();
    }

    private static final class ReasoningContentTracker implements ToolExecutionEligibilityPredicate {

        private final boolean enabled;

        private final ToolExecutionEligibilityPredicate delegatePredicate =
                new DefaultToolExecutionEligibilityPredicate();

        private ReasoningContentTracker(boolean enabled) {
            this.enabled = enabled;
        }

        private ToolCallingManager wrap(ToolCallingManager delegate) {
            if (!this.enabled) {
                return delegate;
            }
            return new ToolCallingManager() {
                @Override
                public List<org.springframework.ai.tool.definition.ToolDefinition> resolveToolDefinitions(
                        org.springframework.ai.model.tool.ToolCallingChatOptions chatOptions) {
                    return delegate.resolveToolDefinitions(chatOptions);
                }

                @Override
                public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
                    ReasoningContentBuffer buffer = buffer(prompt.getOptions());
                    Map<Integer, String> reasoning = buffer == null ? Map.of() : buffer.drain();
                    return delegate.executeToolCalls(prompt, withReasoning(chatResponse, reasoning));
                }
            };
        }

        private ToolExecutionEligibilityPredicate eligibilityPredicate() {
            return this.enabled ? this : this.delegatePredicate;
        }

        @Override
        public boolean test(ChatOptions promptOptions, ChatResponse chatResponse) {
            ReasoningContentBuffer buffer = buffer(promptOptions);
            if (buffer != null) {
                List<Generation> generations = chatResponse.getResults();
                for (int index = 0; index < CollectionUtils.size(generations); index++) {
                    Object reasoning = generations.get(index).getOutput().getMetadata().get("reasoningContent");
                    if (reasoning instanceof String text && StringUtils.hasLength(text)) {
                        buffer.append(index, text);
                    }
                }
            }
            return this.delegatePredicate.test(promptOptions, chatResponse);
        }

        private static ReasoningContentBuffer buffer(ChatOptions options) {
            Object buffer = MapUtils.emptyIfNull(((OpenAiChatOptions) options).getToolContext())
                    .get(TOOL_CONTEXT_REASONING_BUFFER);
            return buffer instanceof ReasoningContentBuffer reasoning ? reasoning : null;
        }

        private static ChatResponse withReasoning(ChatResponse response, Map<Integer, String> reasoning) {
            if (MapUtils.isEmpty(reasoning)) {
                return response;
            }
            List<Generation> generations = new ArrayList<>();
            for (int index = 0; index < CollectionUtils.size(response.getResults()); index++) {
                Generation generation = response.getResults().get(index);
                generations.add(withReasoning(generation, reasoning.get(index)));
            }
            return ChatResponse.builder().from(response).generations(generations).build();
        }

        private static Generation withReasoning(Generation generation, String reasoning) {
            AssistantMessage assistant = generation.getOutput();
            if (!assistant.hasToolCalls() || !StringUtils.hasLength(reasoning)) {
                return generation;
            }
            Map<String, Object> metadata = new LinkedHashMap<>(assistant.getMetadata());
            metadata.put("reasoningContent", reasoning);
            AssistantMessage.Builder builder = AssistantMessage.builder().content(assistant.getText())
                    .properties(metadata).toolCalls(assistant.getToolCalls());
            if (CollectionUtils.isNotEmpty(assistant.getMedia())) {
                builder.media(assistant.getMedia());
            }
            return new Generation(builder.build(), generation.getMetadata());
        }

    }

    private static final class ReasoningContentBuffer {

        private final Map<Integer, StringBuilder> chunks = new LinkedHashMap<>();

        private synchronized void append(int index, String reasoning) {
            this.chunks.computeIfAbsent(index, key -> new StringBuilder()).append(reasoning);
        }

        private synchronized Map<Integer, String> drain() {
            Map<Integer, String> reasoning = new LinkedHashMap<>();
            this.chunks.forEach((index, text) -> reasoning.put(index, text.toString()));
            this.chunks.clear();
            return reasoning;
        }

    }

}
