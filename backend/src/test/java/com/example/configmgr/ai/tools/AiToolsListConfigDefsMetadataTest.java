package com.example.configmgr.ai.tools;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiToolsListConfigDefsMetadataTest {

    @Test
    void noArgumentListsAll27DefinitionsInServiceOrder() {
        List<ConfigDefinition> definitions = new ArrayList<>();
        for (int index = 1; index <= 27; index++) {
            ConfigDefinition definition = new ConfigDefinition();
            definition.setCode(String.format("DEF_%02d", index));
            definition.setName("定义 " + index);
            definition.setLevel(ConfigDefinition.ConfigLevel.values()[(index - 1) % 3]);
            definition.setDescription("说明 " + index);
            definition.setSortOrder(index);
            definitions.add(definition);
        }
        DefinitionService service = mock(DefinitionService.class);
        when(service.findAll()).thenReturn(definitions);
        AiTools tools = new AiTools(service, mock(TaskService.class), mock(JobService.class));

        String result = tools.listConfigDefs();
        String[] lines = result.split("\n");

        assertThat(lines).hasSize(28);
        assertThat(lines[0]).contains("目录总数 27 个").contains("本次工具生成 27 个")
                .contains("GLOBAL=9").contains("COUNTRY=9").contains("TAX_UNIT=9");
        for (int index = 1; index <= 27; index++) {
            String code = String.format("DEF_%02d", index);
            assertThat(lines[index]).startsWith(AiTools.LIST_CONFIG_DEFS_ROW_PREFIX + code)
                    .contains("层级:" + ConfigDefinition.ConfigLevel.values()[(index - 1) % 3].name());
        }
    }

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

        String result = tools.listConfigDefs();

        assertThat(result).isEqualTo("（目录总数 1 个，本次工具生成 1 个；层级分布:GLOBAL=0,COUNTRY=0,TAX_UNIT=1）\n- TAX（税制配置）层级:TAX_UNIT 说明:" + description);
    }
}
