package com.example.configmgr.ai.tool;

import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WizardActionGuardTest {

    private final DefinitionService definitions = mock(DefinitionService.class);

    private final TaskService tasks = mock(TaskService.class);

    private final WizardActionGuard guard = new WizardActionGuard(this.definitions, this.tasks, new TaskSlotResolver());

    {
        when(this.definitions.findByCode(anyString())).thenAnswer(invocation -> {
            String code = invocation.getArgument(0);
            if ("CURRENCY".equals(code) || "REGION".equals(code)) {
                ConfigDefinition definition = new ConfigDefinition();
                definition.setCode(code);
                return definition;
            }
            throw new ResourceNotFoundException("配置定义不存在");
        });
    }

    @Test
    void supportsSelectDefinitionsAndConfirmStep() {
        assertThat(this.guard.supports("unknown_tool")).isFalse();
        assertThat(this.guard.supports("select_definitions")).isTrue();
        assertThat(this.guard.supports("confirm_step")).isTrue();
        assertThat(this.guard.supports("set_condition")).isFalse();
        assertThat(this.guard.supports("generative_form")).isFalse();
    }

    @Test
    void acceptsAWellFormedSelectDefinitions() {
        assertThat(this.guard.inspectArguments("select_definitions",
                "{\"codes\":[\"CURRENCY\",\"REGION\"],\"mode\":\"ADD\"}").accepted()).isTrue();
        assertThat(this.guard.inspectArguments("select_definitions", "{\"defCodes\":[\"CURRENCY\"]}").accepted())
                .isTrue();
    }

    @Test
    void rejectsEmptyOrNonArrayCodes() {
        assertRejected("{}", "codes");
        assertRejected("{\"codes\":[]}", "codes");
        assertRejected("{\"codes\":\"CURRENCY\"}", "codes");
        assertRejected("{\"codes\":[\"CURRENCY\",\"  \"]}", "codes");
    }

    @Test
    void rejectsUnknownCodeInTheSelection() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments("select_definitions",
                "{\"codes\":[\"CURRENCY\",\"NOT_A_DEF\"]}");
        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(WizardActionGuard.REJECTED_CODE);
        assertThat(String.join("\n", verdict.reasons())).contains("NOT_A_DEF").contains("CURRENCY");
    }

    @Test
    void rejectsLowercaseOrUnknownMode() {
        assertRejected("{\"codes\":[\"CURRENCY\"],\"mode\":\"add\"}", "mode");
        assertRejected("{\"codes\":[\"CURRENCY\"],\"mode\":\"MERGE\"}", "mode");
    }

    @Test
    void doesNotTouchTheRegistryWhenShapeIsAlreadyInvalid() {
        this.guard.inspectArguments("select_definitions", "{\"codes\":[]}");
        verify(this.definitions, never()).findByCode(anyString());
    }

    private void assertRejected(String args, String expectedReasonFragment) {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments("select_definitions", args);
        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(WizardActionGuard.REJECTED_CODE);
        assertThat(String.join("\n", verdict.reasons())).contains(expectedReasonFragment);
    }

}
