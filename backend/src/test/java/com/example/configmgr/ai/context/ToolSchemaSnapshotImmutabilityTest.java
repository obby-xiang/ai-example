package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolSchemaSnapshotImmutabilityTest {

    private static final String FIVE = "目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E";

    private record MutableFixture(OpenAiChatOptions options, ResponseFormat responseFormat, Map<String, Object> schema,
                                  OpenAiApi.FunctionTool tool, OpenAiApi.FunctionTool.Function function,
                                  Map<String, Object> functionParameters, Map<String, Object> toolChoice,
                                  Map<String, Object> toolChoiceFunction, Map<String, Object> extraBody,
                                  Map<String, Object> nestedMap, List<Object> nestedList,
                                  Map<String, Object> nestedListElement, Set<Object> nestedSet) {
    }

    private static MutableFixture fixture() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("name", new LinkedHashMap<>(Map.of("type", "string")));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        ResponseFormat responseFormat = ResponseFormat.builder()
                .type(ResponseFormat.Type.JSON_SCHEMA)
                .jsonSchema(ResponseFormat.JsonSchema.builder().name("schema-a").schema(schema).strict(true).build())
                .build();
        Map<String, Object> functionParameters = new LinkedHashMap<>();
        functionParameters.put("type", "object");
        functionParameters.put("nested", new LinkedHashMap<>(Map.of("k", "v")));
        OpenAiApi.FunctionTool.Function function = new OpenAiApi.FunctionTool.Function(
                "desc-a", "tool-a", functionParameters, true);
        OpenAiApi.FunctionTool tool = new OpenAiApi.FunctionTool(OpenAiApi.FunctionTool.Type.FUNCTION, function);
        Map<String, Object> toolChoiceFunction = new LinkedHashMap<>();
        toolChoiceFunction.put("name", "tool-a");
        Map<String, Object> toolChoice = new LinkedHashMap<>();
        toolChoice.put("type", "function");
        toolChoice.put("function", toolChoiceFunction);
        Map<String, Object> nestedMap = new LinkedHashMap<>(Map.of("k", "v"));
        Map<String, Object> nestedListElement = new LinkedHashMap<>(Map.of("x", 1));
        List<Object> nestedList = new ArrayList<>(List.of(nestedListElement));
        Set<Object> nestedSet = new LinkedHashSet<>(List.of("a", "b"));
        Map<String, Object> extraBody = new LinkedHashMap<>();
        extraBody.put("nestedMap", nestedMap);
        extraBody.put("nestedList", nestedList);
        extraBody.put("nestedSet", nestedSet);
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("model-a").maxTokens(8_192)
                .temperature(0.2d).build();
        options.setResponseFormat(responseFormat);
        options.setTools(new ArrayList<>(List.of(tool)));
        options.setToolChoice(toolChoice);
        options.setOutputAudio(new OpenAiApi.ChatCompletionRequest.AudioParameters(
                OpenAiApi.ChatCompletionRequest.AudioParameters.Voice.ALLOY,
                OpenAiApi.ChatCompletionRequest.AudioParameters.AudioResponseFormat.MP3));
        options.setWebSearchOptions(new OpenAiApi.ChatCompletionRequest.WebSearchOptions(
                OpenAiApi.ChatCompletionRequest.WebSearchOptions.SearchContextSize.LOW,
                new OpenAiApi.ChatCompletionRequest.WebSearchOptions.UserLocation("approximate",
                        new OpenAiApi.ChatCompletionRequest.WebSearchOptions.UserLocation.Approximate(
                                "city", "country", "region", "tz"))));
        options.setExtraBody(extraBody);
        return new MutableFixture(options, responseFormat, schema, tool, function, functionParameters, toolChoice,
                toolChoiceFunction, extraBody, nestedMap, nestedList, nestedListElement, nestedSet);
    }

    private static OpenAiChatOptions summarizeWire(ToolSchemaSnapshot snapshot) {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(
                List.of(new Generation(AssistantMessage.builder().content(FIVE).build(),
                        ChatGenerationMetadata.builder().finishReason("stop").build())),
                ChatResponseMetadata.builder().model("model-a").build()));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), Runnable::run);
        try {
            client.summarize(new SummaryRequest("RULES", snapshot, "TASK", null, List.of("DELTA"), "五段指令"),
                    TestProviderRuntime.runtime("model-a", model));
        } finally {
            client.close();
        }
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        return (OpenAiChatOptions) captor.getValue().getOptions();
    }

    @SuppressWarnings("unchecked")
    private static void assertOriginalData(OpenAiChatOptions options) {
        ResponseFormat responseFormat = options.getResponseFormat();
        assertThat(responseFormat.getType()).isEqualTo(ResponseFormat.Type.JSON_SCHEMA);
        assertThat(responseFormat.getJsonSchema().getName()).isEqualTo("schema-a");
        assertThat(responseFormat.getJsonSchema().getStrict()).isTrue();
        Map<String, Object> schema = responseFormat.getJsonSchema().getSchema();
        assertThat(schema).containsEntry("type", "object");
        assertThat((Map<String, Object>) schema.get("properties"))
                .containsEntry("name", Map.of("type", "string"));
        assertThat(options.getTools()).hasSize(1);
        OpenAiApi.FunctionTool.Function function = options.getTools().getFirst().getFunction();
        assertThat(function.getName()).isEqualTo("tool-a");
        assertThat(function.getDescription()).isEqualTo("desc-a");
        assertThat(function.getStrict()).isTrue();
        assertThat(function.getParameters()).containsEntry("type", "object");
        assertThat((Map<String, Object>) function.getParameters().get("nested")).containsEntry("k", "v");
        Map<String, Object> toolChoice = (Map<String, Object>) options.getToolChoice();
        assertThat(toolChoice).containsEntry("type", "function");
        assertThat((Map<String, Object>) toolChoice.get("function")).containsEntry("name", "tool-a");
        Map<String, Object> extraBody = options.getExtraBody();
        assertThat((Map<String, Object>) extraBody.get("nestedMap")).containsEntry("k", "v");
        assertThat((List<Object>) extraBody.get("nestedList")).hasSize(1);
        assertThat((Map<String, Object>) ((List<Object>) extraBody.get("nestedList")).get(0))
                .containsEntry("x", 1);
        assertThat((Set<Object>) extraBody.get("nestedSet")).containsExactly("a", "b");
        assertThat(options.getOutputAudio()).isEqualTo(new OpenAiApi.ChatCompletionRequest.AudioParameters(
                OpenAiApi.ChatCompletionRequest.AudioParameters.Voice.ALLOY,
                OpenAiApi.ChatCompletionRequest.AudioParameters.AudioResponseFormat.MP3));
        assertThat(options.getWebSearchOptions().searchContextSize())
                .isEqualTo(OpenAiApi.ChatCompletionRequest.WebSearchOptions.SearchContextSize.LOW);
        assertThat(options.getWebSearchOptions().userLocation().approximate().city()).isEqualTo("city");
    }

    @Test
    void sourceMutationAfterSnapshotDoesNotAffectOptionsCopyOrSummaryWire() {
        MutableFixture f = fixture();
        ToolSchemaSnapshot snapshot = ToolSchemaSnapshot.of(List.of(), f.options());

        f.responseFormat().setType(ResponseFormat.Type.TEXT);
        f.responseFormat().setSchema("{\"mutated\":true}");
        f.schema().put("type", "mutated");
        f.function().setName("mutated-name");
        f.function().setDescription("mutated-desc");
        f.functionParameters().put("mutated", true);
        f.tool().setFunction(new OpenAiApi.FunctionTool.Function("new-desc", "new-name", Map.of(), false));
        f.toolChoiceFunction().put("name", "mutated");
        f.toolChoice().put("type", "mutated");
        f.toolChoice().put("extra", "mutated");
        f.extraBody().put("newKey", "mutated");
        f.nestedMap().put("k", "mutated");
        f.nestedListElement().put("x", 99);
        f.nestedSet().add("c");

        OpenAiChatOptions copy = snapshot.optionsCopy();
        assertOriginalData(copy);
        assertThat(copy.getResponseFormat()).isNotSameAs(f.responseFormat());
        assertThat(copy.getResponseFormat().getJsonSchema()).isNotSameAs(f.responseFormat().getJsonSchema());
        assertThat(copy.getTools().getFirst()).isNotSameAs(f.tool());
        assertThat(copy.getTools().getFirst().getFunction()).isNotSameAs(f.function());
        assertThat(copy.getToolChoice()).isNotSameAs(f.toolChoice());
        assertThat(copy.getOutputAudio()).isNotSameAs(f.options().getOutputAudio());
        assertThat(copy.getWebSearchOptions()).isNotSameAs(f.options().getWebSearchOptions());

        OpenAiChatOptions wire = summarizeWire(snapshot);
        assertOriginalData(wire);
        assertThat(wire.getInternalToolExecutionEnabled()).isFalse();
    }

    @SuppressWarnings("unchecked")
    @Test
    void extraBodyGetterMutationDoesNotAffectOptionsCopyOrSummaryWire() {
        MutableFixture f = fixture();
        ToolSchemaSnapshot snapshot = ToolSchemaSnapshot.of(List.of(), f.options());

        Map<String, Object> returned = snapshot.extraBody();
        ((Map<String, Object>) returned.get("nestedMap")).put("k", "getter-mutated");
        List<Object> returnedList = (List<Object>) returned.get("nestedList");
        ((Map<String, Object>) returnedList.get(0)).put("x", 123);
        returnedList.add("getter-extra");
        ((Set<Object>) returned.get("nestedSet")).add("getter");
        returned.put("getter-key", "getter");

        OpenAiChatOptions copy = snapshot.optionsCopy();
        assertOriginalData(copy);
        OpenAiChatOptions wire = summarizeWire(snapshot);
        assertOriginalData(wire);
        assertThat(wire.getInternalToolExecutionEnabled()).isFalse();
    }

    @SuppressWarnings("unchecked")
    @Test
    void functionJsonSchemaAndIndependentParametersBothSurviveCopyAndSummaryWire() {
        String originalSchema = "{\"type\":\"object\",\"properties\":{\"fromSchema\":{\"type\":\"number\"}}}";
        Map<String, Object> independentParameters = new LinkedHashMap<>();
        independentParameters.put("type", "object");
        independentParameters.put("properties", new LinkedHashMap<>(
                Map.of("independent", new LinkedHashMap<>(Map.of("type", "string")))));
        OpenAiApi.FunctionTool.Function function = new OpenAiApi.FunctionTool.Function(
                "desc-dual", "tool-dual", new LinkedHashMap<>(), true);
        function.setJsonSchema(originalSchema);
        function.setParameters(independentParameters);
        OpenAiApi.FunctionTool tool = new OpenAiApi.FunctionTool(
                OpenAiApi.FunctionTool.Type.FUNCTION, function);
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("model-a").maxTokens(8_192).build();
        options.setTools(new ArrayList<>(List.of(tool)));
        ToolSchemaSnapshot snapshot = ToolSchemaSnapshot.of(List.of(), options);

        independentParameters.put("mutated", true);
        ((Map<String, Object>) ((Map<String, Object>) independentParameters.get("properties"))
                .get("independent")).put("type", "mutated");
        function.setJsonSchema("{\"type\":\"object\",\"properties\":{\"mutated\":{\"type\":\"boolean\"}}}");
        function.setParameters(new LinkedHashMap<>(Map.of("mutatedAll", true)));

        OpenAiChatOptions copy = snapshot.optionsCopy();
        assertDualFunction(copy, originalSchema);
        OpenAiChatOptions wire = summarizeWire(snapshot);
        assertDualFunction(wire, originalSchema);
        assertThat(wire.getInternalToolExecutionEnabled()).isFalse();
    }

    @SuppressWarnings("unchecked")
    private static void assertDualFunction(OpenAiChatOptions options, String originalSchema) {
        assertThat(options.getTools()).hasSize(1);
        OpenAiApi.FunctionTool.Function function = options.getTools().getFirst().getFunction();
        assertThat(function.getJsonSchema()).isEqualTo(originalSchema);
        assertThat(function.getParameters()).containsEntry("type", "object")
                .doesNotContainKeys("mutated", "mutatedAll", "fromSchema");
        Map<String, Object> properties = (Map<String, Object>) function.getParameters().get("properties");
        assertThat(properties).containsOnlyKeys("independent");
        assertThat((Map<String, Object>) properties.get("independent")).containsEntry("type", "string");
    }

    @Test
    void unsupportedMutableOptionsValueFailsClosed() {
        Object unsupported = new Object();
        Map<String, Object> extraBody = new LinkedHashMap<>();
        extraBody.put("unsupported", unsupported);
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("model-a").maxTokens(8_192).build();
        options.setExtraBody(extraBody);

        assertThatThrownBy(() -> ToolSchemaSnapshot.of(List.of(), options))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported mutable options value type")
                .hasMessageContaining(Object.class.getName());
    }
}
