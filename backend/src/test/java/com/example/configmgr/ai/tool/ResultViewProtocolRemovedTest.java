package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.web.AiController;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResultViewProtocolRemovedTest {

    private static final List<String> REMOVED_TYPES = List.of(
            "com.example.configmgr.ai.resultview.ListTasksResultViewProvider",
            "com.example.configmgr.ai.resultview.ResultView",
            "com.example.configmgr.ai.resultview.ResultViewColumn",
            "com.example.configmgr.ai.resultview.ResultViewColumnType",
            "com.example.configmgr.ai.resultview.ResultViewKind",
            "com.example.configmgr.ai.resultview.ResultViewStatus",
            "com.example.configmgr.ai.resultview.ResultViews",
            "com.example.configmgr.ai.resultview.ToolResultViewProvider",
            "com.example.configmgr.ai.tool.CheckJobStatusResult");

    @Test
    void removedResultViewAndJobStatusTypesDoNotExist() {
        for (String typeName : REMOVED_TYPES) {
            assertThatThrownBy(() -> Class.forName(typeName))
                    .as(typeName + " should be deleted")
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void resultViewAndPrunedToolWiringIsRemovedFromProductionClasses() {
        assertThat(fieldNames(SpToolCallingManager.class)).doesNotContain("resultViewProviders");
        assertThat(methodNames(SpToolCallingManager.class)).doesNotContain("setResultViewProviders",
                "resultViewOf", "hasResultViewProvider", "emitHistoricalResultView",
                "ensureResumedResultViewBeforeSettlement");
        assertThat(fieldNames(AiController.class)).doesNotContain("resultViewProviders");
        assertThat(methodNames(AiController.class)).doesNotContain("historicalResultView");
        assertThat(parameterTypeNames(SseChatEmitter.class)).noneMatch(name -> name.endsWith("ResultView"));
        assertThat(methodNames(ToolResultEnvelope.class)).doesNotContain("withJobStatus");
        assertThat(methodNames(PendingToolCall.class)).doesNotContain("effectiveJobStatus",
                "effectiveStructuredJobStatus");
        assertThat(methodNames(PendingToolCall.class)).contains("effectiveLaunchJobStatus");
    }

    @Test
    void toolResultEnvelopeNoLongerProjectsPrunedToolTargets() {
        ToolResultEnvelope envelope = ToolResultEnvelope.failed(ToolOutcome.CODE_TOOL_EXECUTION_FAILED, "failed",
                "{\"code\":\"CURRENCY\",\"taskId\":7}");

        assertThat(envelope.target()).containsOnlyKeys("taskId");

        PendingToolCall pending = new PendingToolCall();
        pending.setName("check_job_status");
        pending.setArguments("{\"jobId\":42,\"code\":\"CURRENCY\"}");
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        pending.setJobStatus("COMPLETED");
        pending.setResultText("作业 #42 状态 COMPLETED");

        ToolResultEnvelope projected = ToolResultEnvelope.fromPending(pending, pending.getArguments(),
                pending.getResultText());

        assertThat(projected.target()).doesNotContainKeys("jobStatus", "code");
    }

    private static List<String> fieldNames(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields()).map(Field::getName).toList();
    }

    private static List<String> methodNames(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods()).map(Method::getName).toList();
    }

    private static List<String> parameterTypeNames(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods())
                .flatMap(method -> Arrays.stream(method.getParameterTypes()))
                .map(Class::getName)
                .toList();
    }
}
