package com.example.configmgr.definition.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.controller.DefinitionController;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.repo.ConfigFieldRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
    void referenceFieldWithoutTargetIsRejectedBeforeRepositoryCall() {
        ConfigField field = field("currencyCode", "币种", ConfigField.FieldType.REFERENCE);
        field.setRefDefCode("CURRENCY");
        ConfigDefinition definition = definition("CODE", "名称");
        definition.setFields(List.of(field));

        assertThatThrownBy(() -> this.service.save(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.DEFINITION_FIELD_REFERENCE_INCOMPLETE));
        verifyNoRepositoryInteractions();
    }

    @Test
    void nullFieldsAreRejectedBeforeAnyRepositoryCall() {
        ConfigDefinition definition = definition("CODE", "名称");
        definition.setFields(null);

        assertThatThrownBy(() -> this.service.save(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.ILLEGAL_ARGUMENT));
        verifyNoRepositoryInteractions();
    }

    @Test
    void nullFieldsOnUpdateAreRejectedBeforeLookup() {
        ConfigDefinition update = definition("CODE", "名称");
        update.setFields(null);

        assertThatThrownBy(() -> this.service.update("CODE", update))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.ILLEGAL_ARGUMENT));
        verifyNoRepositoryInteractions();
    }

    @Test
    void nullFieldEntryIsRejectedBeforeAnyRepositoryCall() {
        ConfigDefinition definition = definition("CODE", "名称");
        List<ConfigField> fields = new ArrayList<>();
        fields.add(null);
        definition.setFields(fields);

        assertThatThrownBy(() -> this.service.save(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.ILLEGAL_ARGUMENT));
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

    @Test
    void controllerUpdateClearsServerManagedIdentifiersBeforeDelegating() {
        DefinitionService service = mock(DefinitionService.class);
        DefinitionController controller = new DefinitionController(
                service, mock(com.example.configmgr.excel.ExcelTemplateBuilder.class));
        ConfigDefinition update = definition("CODE", "名称");
        update.setId(99L);
        ConfigField field = field("code", "编码", ConfigField.FieldType.STRING);
        field.setId(77L);
        field.setDefCode("OTHER");
        update.setFields(List.of(field));
        org.mockito.Mockito.when(service.update(org.mockito.ArgumentMatchers.eq("CODE"),
                org.mockito.ArgumentMatchers.any(ConfigDefinition.class))).thenReturn(update);

        controller.update("CODE", update);

        org.mockito.ArgumentCaptor<ConfigDefinition> captor =
                org.mockito.ArgumentCaptor.forClass(ConfigDefinition.class);
        org.mockito.Mockito.verify(service).update(org.mockito.ArgumentMatchers.eq("CODE"), captor.capture());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getId()).isNull();
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getFields().getFirst().getId()).isNull();
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getFields().getFirst().getDefCode()).isNull();
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getFields().getFirst().getCode()).isEqualTo("code");
    }

    @Test
    void emptyFieldListStillCreatesEmptyDefinition() {
        ConfigDefinition definition = definition("CODE", "名称");
        definition.setFields(List.of());
        when(this.definitionRepository.save(any(ConfigDefinition.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        ConfigDefinition saved = this.service.save(definition);

        assertThat(saved.getFields()).isEmpty();
        verify(this.definitionRepository).save(definition);
    }

    @Test
    void emptyFieldListOnUpdateClearsFields() {
        ConfigDefinition existing = definition("CODE", "旧名称");
        existing.setFields(new ArrayList<>(List.of(field("amount", "金额", ConfigField.FieldType.NUMBER))));
        when(this.definitionRepository.findByCode("CODE")).thenReturn(Optional.of(existing));
        when(this.definitionRepository.save(existing)).thenReturn(existing);

        ConfigDefinition update = definition("CODE", "新名称");
        update.setFields(List.of());

        ConfigDefinition saved = this.service.update("CODE", update);

        assertThat(saved.getFields()).isEmpty();
        verify(this.definitionRepository).save(existing);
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
