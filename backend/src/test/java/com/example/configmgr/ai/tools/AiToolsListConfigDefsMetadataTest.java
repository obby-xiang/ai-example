package com.example.configmgr.ai.tools;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiToolsListConfigDefsMetadataTest {

    @Test
    void listContainsExactlyCodeNameLevelAndUntruncatedDescription() {
        String description = "完整说明必须原样保留，包含筛选用途、值域解释和足够长的细节 0123456789abcdefghijklmnopqrstuvwxyz";
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("TAX");
        definition.setName("税制配置");
        definition.setLevel(ConfigDefinition.ConfigLevel.TAX_UNIT);
        definition.setDescription(description);
        definition.setFields(List.of(new ConfigField(), new ConfigField()));
        DefinitionService definitions = mock(DefinitionService.class);
        when(definitions.findAll()).thenReturn(List.of(definition));
        AiTools tools = new AiTools(definitions, mock(TaskService.class), mock(JobService.class));

        String result = tools.listConfigDefs(null);

        assertThat(result).isEqualTo("- TAX（税制配置）层级:TAX_UNIT 说明:" + description);
    }
}
