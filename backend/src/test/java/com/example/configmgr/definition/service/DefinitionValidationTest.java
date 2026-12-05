package com.example.configmgr.definition.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.repo.ConfigFieldRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class DefinitionValidationTest {

    private ConfigDefinitionRepository definitionRepository;
    private ConfigFieldRepository fieldRepository;
    private ConfigDataRowRepository dataRowRepository;
    private ConfigStagingRowRepository stagingRowRepository;
    private TaskItemRepository taskItemRepository;
    private DefinitionService service;

    @BeforeEach
    void setUp() {
        this.definitionRepository = mock(ConfigDefinitionRepository.class);
        this.fieldRepository = mock(ConfigFieldRepository.class);
        this.dataRowRepository = mock(ConfigDataRowRepository.class);
        this.stagingRowRepository = mock(ConfigStagingRowRepository.class);
        this.taskItemRepository = mock(TaskItemRepository.class);
        this.service = new DefinitionService(this.definitionRepository, this.fieldRepository,
                this.dataRowRepository, this.stagingRowRepository, this.taskItemRepository);
    }

    @Test
    void blankDefinitionCodeIsRejectedBeforeAnyRepositoryCall() {
        ConfigDefinition definition = definition("   ", "名称");

        assertThatThrownBy(() -> this.service.save(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.DEFINITION_CODE_EMPTY));
        verifyNoRepositoryInteractions();
    }

    @Test
    void blankDefinitionNameIsRejectedBeforeAnyRepositoryCall() {
        ConfigDefinition definition = definition("CODE", "   ");

        assertThatThrownBy(() -> this.service.save(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.DEFINITION_NAME_EMPTY));
        verifyNoRepositoryInteractions();
    }

    @Test
    void blankFieldLabelIsRejectedBeforeAnyRepositoryCall() {
        ConfigField field = field("amount", "   ", ConfigField.FieldType.NUMBER);
        ConfigDefinition definition = definition("CODE", "名称");
        definition.setFields(List.of(field));

        assertThatThrownBy(() -> this.service.save(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.DEFINITION_FIELD_LABEL_EMPTY));
        verifyNoRepositoryInteractions();
    }

    @Test
    void missingFieldTypeIsRejectedBeforeAnyRepositoryCall() {
        ConfigField field = field("amount", "金额", null);
        ConfigDefinition definition = definition("CODE", "名称");
        definition.setFields(List.of(field));

        assertThatThrownBy(() -> this.service.save(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.DEFINITION_FIELD_TYPE_EMPTY));
        verifyNoRepositoryInteractions();
    }

    @Test
    void blankUpdateNameIsRejectedBeforeLookup() {
        ConfigDefinition update = definition("CODE", "   ");

        assertThatThrownBy(() -> this.service.update("CODE", update))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.DEFINITION_NAME_EMPTY));
        verifyNoRepositoryInteractions();
    }

    private static ConfigDefinition definition(String code, String name) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName(name);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        return definition;
    }

    private static ConfigField field(String code, String label, ConfigField.FieldType type) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(type);
        return field;
    }

    private void verifyNoRepositoryInteractions() {
        verifyNoInteractions(this.definitionRepository, this.fieldRepository, this.dataRowRepository,
                this.stagingRowRepository, this.taskItemRepository);
    }
}
