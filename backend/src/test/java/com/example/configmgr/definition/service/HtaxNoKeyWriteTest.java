package com.example.configmgr.definition.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.service.PrecheckJobRunner;
import com.example.configmgr.job.service.PublishJobRunner;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:htax-no-key;DB_CLOSE_DELAY=-1")
class HtaxNoKeyWriteTest {

    @Autowired
    private DefinitionService definitionService;

    @Autowired
    private ConfigDataService dataService;

    @Autowired
    private ConfigDataRowRepository dataRowRepository;

    @Autowired
    private PrecheckJobRunner precheckJobRunner;

    @Autowired
    private PublishJobRunner publishJobRunner;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private JobRepository jobRepository;

    @Test
    void manualSingleAndMultiRowWritesWithoutKeyFailClosed() throws Exception {
        ConfigDefinition noKey = definition("NO_KEY_MANUAL", false);
        this.definitionService.save(noKey);

        assertNoKeyFailure(() -> this.dataService.save(noKey.getCode(), "GLOBAL", null,
                "", Map.of("value", "one")));
        assertNoKeyFailure(() -> this.dataService.batchSave(noKey.getCode(), "GLOBAL", null,
                List.of(Map.of("value", "one"), Map.of("value", "two")), List.of()));
        assertThat(this.dataRowRepository.countByDefCode(noKey.getCode())).isZero();

        ConfigDefinition keyed = definition("KEYED_MANUAL", true);
        this.definitionService.save(keyed);
        assertThat(this.dataService.save(keyed.getCode(), "GLOBAL", null,
                "A", Map.of("code", "A"))).isNotNull();
        assertThat(this.dataRowRepository.countByDefCode(keyed.getCode())).isEqualTo(1);
    }

    @Test
    void importWithoutKeyFailsBeforeStagingAndKeyedDefinitionStillStages() {
        ConfigDefinition noKey = definition("NO_KEY_IMPORT", false);
        this.definitionService.save(noKey);
        Job job = new Job();
        job.setTaskId(901L);

        assertNoKeyFailure(() -> ReflectionTestUtils.invokeMethod(this.precheckJobRunner, "stagingRow",
                job, noKey, noKey.getCode(), "GLOBAL", List.of(), Map.of("value", "one")));
        assertThat(this.dataRowRepository.countByDefCode(noKey.getCode())).isZero();

        ConfigDefinition keyed = definition("KEYED_IMPORT", true);
        this.definitionService.save(keyed);
        ConfigStagingRow staged = ReflectionTestUtils.invokeMethod(this.precheckJobRunner, "stagingRow",
                job, keyed, keyed.getCode(), "GLOBAL", keyed.getFields(), Map.of("code", "A"));
        assertThat(staged.getRowKey()).isEqualTo("A");
    }

    @Test
    void publishMultipleRowsAndRepeatedAttemptsWithoutKeyFailBeforeAnyWrite() throws Exception {
        ConfigDefinition noKey = definition("NO_KEY_PUBLISH", false);
        this.definitionService.save(noKey);
        Task task = new Task();
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("NO_KEY_PUBLISH");
        task.setCurrentStep("PUBLISH");
        Job job = new Job();
        job.setTaskId(this.taskRepository.save(task).getId());
        job.setJobType(Job.JobType.PUBLISH);
        job.setStatus(Job.JobStatus.RUNNING);
        this.jobRepository.save(job);
        List<ConfigStagingRow> rows = List.of(stagingRow(job, "one"), stagingRow(job, "two"));
        Object state = publishState();

        assertNoKeyFailure(() -> ReflectionTestUtils.invokeMethod(this.publishJobRunner, "processStagingRows",
                job, noKey, noKey.getCode(), 1L, rows.size(), state));
        assertNoKeyFailure(() -> ReflectionTestUtils.invokeMethod(this.publishJobRunner, "processStagingRows",
                job, noKey, noKey.getCode(), 1L, rows.size(), state));
        assertThat(this.dataRowRepository.countByDefCode(noKey.getCode())).isZero();
    }

    @Test
    void requireWritableRejectsNullDefinitionAndNullFieldCollections() {
        assertThatThrownBy(() -> ConfigRowIdentity.requireWritable(null))
                .isInstanceOf(NullPointerException.class);

        ConfigDefinition nullFields = new ConfigDefinition();
        nullFields.setFields(null);
        assertThatThrownBy(() -> ConfigRowIdentity.requireWritable(nullFields))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.DEFINITION_PRIMARY_KEY_REQUIRED);
                    assertThat(ex.getMessage()).isEqualTo("该配置定义未设置主键，无法写入数据");
                });

        ConfigDefinition nullElement = new ConfigDefinition();
        nullElement.setFields(Collections.singletonList(null));
        assertNoKeyFailure(() -> ConfigRowIdentity.requireWritable(nullElement));
    }

    private ConfigDefinition definition(String code, boolean keyed) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName(code);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        ConfigField field = new ConfigField();
        field.setCode(keyed ? "code" : "value");
        field.setLabel("值");
        field.setFieldType(ConfigField.FieldType.STRING);
        field.setRequired(true);
        field.setKey(keyed);
        definition.setFields(List.of(field));
        return definition;
    }

    private static Object publishState() throws Exception {
        var constructor = Class.forName("com.example.configmgr.job.service.PublishJobRunner$RunState")
                .getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    private static ConfigStagingRow stagingRow(Job job, String value) {
        ConfigStagingRow row = new ConfigStagingRow();
        row.setTaskId(job.getTaskId());
        row.setDefCode("NO_KEY_PUBLISH");
        row.setScopeType("GLOBAL");
        row.setRowKey("");
        row.setDataJson("{\"value\":\"" + value + "\"}");
        row.setStatus("STAGED");
        return row;
    }

    private static void assertNoKeyFailure(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOf(CodedIllegalArgumentException.class)
                .hasFieldOrPropertyWithValue("code", ErrorCodes.DEFINITION_PRIMARY_KEY_REQUIRED);
    }
}
