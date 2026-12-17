package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.context.MemoryWindow;
import com.example.configmgr.ai.context.ToolResultClearing;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.job.entity.Job;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 过度设计删除（后端 Task1）契约：锁住被删除的无消费者映射、未读形参/旧重载、测试独占 API 与
 * {@code irreversible} 可选 JSON 键不再存在，同时确认活跃工具/预检/受保护逻辑保留。
 */
class OverdesignRemovalContractTest {

    private static final List<String> DEAD_TOOL_NAMES = List.of("start_precheck", "start_import", "start_publish");

    @Test
    void confirmToolMappingOnlyContainsActiveStartExport() {
        assertThat(Arrays.stream(AiToolNames.ConfirmTool.values()).map(AiToolNames.ConfirmTool::name).toList())
                .containsExactly("START_EXPORT");
        for (String dead : DEAD_TOOL_NAMES) {
            assertThat(AiToolNames.ConfirmTool.of(dead)).as(dead).isEmpty();
            assertThat(AiToolNames.ALL).doesNotContain(dead);
        }
        assertThat(Arrays.stream(AiToolNames.class.getDeclaredFields()).map(Field::getName))
                .doesNotContain("START_PRECHECK", "START_IMPORT", "START_PUBLISH");
        assertThat(AiToolNames.ConfirmTool.of(AiToolNames.START_EXPORT)).contains(AiToolNames.ConfirmTool.START_EXPORT);
        assertThat(AiToolNames.ConfirmTool.START_EXPORT.jobType()).isEqualTo(Job.JobType.EXPORT);
    }

    @Test
    void targetResolverKeepsTaskIdValidationButDropsDefCodeBranch() {
        for (String dead : DEAD_TOOL_NAMES) {
            assertThat(ToolTargetResolver.jobTypeOf(dead)).as(dead).isNull();
        }
        assertThat(ToolTargetResolver.jobTypeOf(AiToolNames.START_EXPORT)).isEqualTo(Job.JobType.EXPORT);
        assertThat(ToolTargetResolver.expectedTaskType(Job.JobType.EXPORT))
                .isEqualTo(com.example.configmgr.task.entity.Task.TaskType.EXPORT);
        assertThat(Arrays.stream(ToolTargetResolver.class.getDeclaredMethods()).map(Method::getName))
                .doesNotContain("checkDefCode");
    }

    @Test
    void preflightOnlySupportsActiveToolsAndDropsDeadImpactBranches() {
        for (String dead : DEAD_TOOL_NAMES) {
            assertThat(ToolPreflightService.isSupported(dead)).as(dead).isFalse();
        }
        assertThat(ToolPreflightService.isSupported(AiToolNames.START_EXPORT)).isTrue();
        assertThat(ToolPreflightService.isSupported(AiToolNames.CREATE_TASK)).isTrue();
        Constructor<?>[] constructors = ToolPreflightService.class.getDeclaredConstructors();
        assertThat(constructors).singleElement()
                .satisfies(constructor -> assertThat(constructor.getParameterCount()).isEqualTo(3));
        List<String> methods = Arrays.stream(ToolPreflightService.class.getDeclaredMethods()).map(Method::getName).toList();
        assertThat(methods).doesNotContain("stagingImpact", "replaceImpact", "uploadImpact", "publishModeOf",
                "countReplaceDeletions");
        assertThat(methods).contains("exportImpact", "freshPrecheckCheck", "uploadCheck", "reportHash");
    }

    @Test
    void memoryWindowBudgetAndPlanDropUnusedInputs() {
        assertThat(Arrays.stream(MemoryWindow.Budget.class.getRecordComponents()).map(c -> c.getName()).toList())
                .containsExactly("tokenBudget", "minMessages", "maxMessages");
        List<Method> plans = Arrays.stream(MemoryWindow.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("plan")).toList();
        assertThat(plans).singleElement()
                .satisfies(method -> assertThat(method.getParameterCount()).isEqualTo(3));
        assertThat(plans.getFirst().getParameterTypes()[2]).isEqualTo(Set.class);
    }

    @Test
    void toolResultClearingPlaceholderTakesNoArguments() {
        List<Method> placeholders = Arrays.stream(ToolResultClearing.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("placeholder")).toList();
        assertThat(placeholders).singleElement()
                .satisfies(method -> {
                    assertThat(method.getParameterCount()).isZero();
                    assertThat(method.getReturnType()).isEqualTo(String.class);
                    try {
                        method.setAccessible(true);
                        assertThat(method.invoke(null)).isEqualTo(ToolResultClearing.PLACEHOLDER_TEXT);
                    } catch (ReflectiveOperationException ex) {
                        throw new AssertionError(ex);
                    }
                });
    }

    @Test
    void taskSlotResolverDropsUnreadParamsAndTestOnlyPageSelection() {
        List<Method> resolve = Arrays.stream(TaskSlotResolver.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("resolve")).toList();
        assertThat(resolve).singleElement()
                .satisfies(method -> assertThat(method.getParameterCount()).isEqualTo(1));
        List<Method> enrich = Arrays.stream(TaskSlotResolver.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("enrich")).toList();
        assertThat(enrich).singleElement()
                .satisfies(method -> assertThat(method.getParameterCount()).isEqualTo(1));
        assertThat(Arrays.stream(TaskSlotResolver.class.getDeclaredMethods()).map(Method::getName))
                .doesNotContain("pageSelection");
        assertThat(Arrays.stream(TaskSlotResolver.class.getDeclaredClasses()).map(Class::getSimpleName))
                .doesNotContain("PageSelection");
        assertThat(Arrays.stream(TaskSlotResolver.class.getDeclaredMethods()).map(Method::getName))
                .contains("savedDefCodes", "hasPersistedSelection", "isSelectionInitialized");
    }

    @Test
    void resumeHandoffHelpersDropUnreadHistoryParam() {
        Method sync = Arrays.stream(ResumeService.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("syncAuthorityForHandoff"))
                .findFirst()
                .orElseThrow();
        assertThat(sync.getParameterCount()).isEqualTo(2);
        Method recompute = Arrays.stream(ResumeService.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("recomputeSlotsBeforeHandoff"))
                .findFirst()
                .orElseThrow();
        assertThat(recompute.getParameterCount()).isEqualTo(2);
    }

    @Test
    void pendingToolCallDropsIrreversibleFieldAndAsMapKey() {
        assertThat(Arrays.stream(PendingToolCall.class.getDeclaredFields()).map(Field::getName))
                .doesNotContain("irreversible");
        assertThat(Arrays.stream(PendingToolCall.class.getDeclaredMethods()).map(Method::getName))
                .doesNotContain("isIrreversible", "setIrreversible", "getIrreversible");
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("c-1");
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setArguments("{\"taskId\":7}");
        assertThat(pending.asMap()).doesNotContainKey("irreversible");
    }

    @Test
    void emitterSourceStillExistsForActiveConfirmFrames() {
        assertThat(Arrays.stream(SseChatEmitter.class.getDeclaredMethods()).map(Method::getName))
                .contains("confirmRequest", "confirmDecision", "toolResult");
    }

}
