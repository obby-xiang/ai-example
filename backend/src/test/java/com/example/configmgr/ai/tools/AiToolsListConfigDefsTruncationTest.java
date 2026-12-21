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

/**
 * {@code list_config_defs} 完整目录与统计口径的回归锁。
 *
 * <h2>为什么必须锁</h2>
 * 生产配置目录固定小于 50，工具不再做输出截断；即使目录超过 50 也必须完整返回，不能把截断清单
 * 当完整目录。判据是三条：头部权威总数 / 本次返回数 / 层级分布必须真实，且每一行都必须出现。
 *
 * <p>纯单测：只桩 {@link DefinitionService#findAll()}（排序由服务层负责，用例按稳定顺序喂入），
 * 不经 Spring 容器。
 */
class AiToolsListConfigDefsTruncationTest {

    private final DefinitionService definitionService = mock(DefinitionService.class);

    private final AiTools aiTools = new AiTools(definitionService, mock(TaskService.class), mock(JobService.class));

    @Test
    void returnsAllDefinitionsWithAuthoritativeStatsAboveFifty() {
        when(definitionService.findAll()).thenReturn(definitions(51));

        String text = aiTools.listConfigDefs();
        List<String> lines = List.of(text.split("\n", -1));

        assertThat(lines).hasSize(52);
        assertThat(lines.getFirst())
                .contains("共 51 个")
                .contains("本次返回 51 个")
                .contains("完整目录")
                .contains("GLOBAL=17")
                .contains("COUNTRY=17")
                .contains("TAX_UNIT=17");
        assertThat(lines.stream().filter(line -> line.startsWith(AiTools.LIST_CONFIG_DEFS_ROW_PREFIX)).count())
                .isEqualTo(51);
        assertThat(text).contains("DEF_51");
        assertThat(text).doesNotContain("仅显示前");
    }

    @Test
    void returnsAllDefinitionsAtTheFormerBoundary() {
        when(definitionService.findAll()).thenReturn(definitions(50));

        String text = aiTools.listConfigDefs();
        List<String> lines = List.of(text.split("\n", -1));

        assertThat(lines).hasSize(51);
        assertThat(lines.getFirst())
                .contains("共 50 个")
                .contains("本次返回 50 个")
                .contains("完整目录")
                .contains("GLOBAL=16")
                .contains("COUNTRY=17")
                .contains("TAX_UNIT=17");
        assertThat(text).contains("DEF_50");
        assertThat(text).doesNotContain("仅显示前");
    }

    /** 与产品同形的行：`- <code>（<name>）层级:<LEVEL> 说明:<description>`。 */
    private static List<ConfigDefinition> definitions(int count) {
        List<ConfigDefinition> defs = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            ConfigDefinition def = new ConfigDefinition();
            def.setCode(String.format("DEF_%d", i));
            def.setName("定义 " + i);
            def.setLevel(ConfigDefinition.ConfigLevel.values()[i % 3]);
            def.setSortOrder(i);
            def.setFields(List.of(field("f" + i)));
            defs.add(def);
        }
        return defs;
    }

    private static ConfigField field(String code) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(code);
        field.setFieldType(ConfigField.FieldType.STRING);
        return field;
    }
}
