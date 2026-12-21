package com.example.configmgr.ai.tools;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiToolsListConfigDefsMetadataTest {

    @Test
    void noArgumentListsAll27DefinitionsInServiceOrder() {
        List<Object[]> rows = new ArrayList<>();
        for (int index = 1; index <= 27; index++) {
            rows.add(new Object[]{
                    String.format("DEF_%02d", index),
                    "定义 " + index,
                    ConfigDefinition.ConfigLevel.values()[(index - 1) % 3],
                    "说明 " + index});
        }
        EntityManager entityManager = projectionEntityManager(rows);
        DefinitionService service = mock(DefinitionService.class);
        AiTools tools = new AiTools(service, mock(TaskService.class), mock(JobService.class),
                null, null, entityManager);

        String result = tools.listConfigDefs();
        String[] lines = result.split("\n");

        assertThat(lines).hasSize(28);
        assertThat(lines[0]).contains("共 27 个").contains("本次返回 27 个")
                .contains("GLOBAL=9").contains("COUNTRY=9").contains("TAX_UNIT=9");
        for (int index = 1; index <= 27; index++) {
            String code = String.format("DEF_%02d", index);
            assertThat(lines[index]).startsWith(AiTools.LIST_CONFIG_DEFS_ROW_PREFIX + code)
                    .contains("层级:" + ConfigDefinition.ConfigLevel.values()[(index - 1) % 3].name());
        }
        verify(service, never()).findAll();
    }

    @Test
    void listContainsExactlyCodeNameLevelAndUntruncatedDescription() {
        String description = "完整说明必须原样保留，包含筛选用途、值域解释和足够长的细节 0123456789abcdefghijklmnopqrstuvwxyz";
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{"TAX", "税制配置", ConfigDefinition.ConfigLevel.TAX_UNIT, description});
        EntityManager entityManager = projectionEntityManager(rows);
        DefinitionService definitions = mock(DefinitionService.class);
        AiTools tools = new AiTools(definitions, mock(TaskService.class), mock(JobService.class),
                null, null, entityManager);

        String result = tools.listConfigDefs();

        assertThat(result).isEqualTo("（共 1 个，本次返回 1 个，完整目录；层级分布:GLOBAL=0,COUNTRY=0,TAX_UNIT=1）\n- TAX（税制配置）层级:TAX_UNIT 说明:" + description);
        ArgumentCaptor<String> jpql = ArgumentCaptor.forClass(String.class);
        verify(entityManager).createQuery(jpql.capture());
        assertThat(jpql.getValue())
                .contains("SELECT d.code, d.name, d.level, d.description")
                .contains("ORDER BY d.sortOrder, d.code")
                .doesNotContain("fields")
                .doesNotContain("SELECT d FROM");
        verify(definitions, never()).findAll();
    }

    private static EntityManager projectionEntityManager(List<Object[]> rows) {
        EntityManager entityManager = mock(EntityManager.class);
        Query query = mock(Query.class);
        when(entityManager.createQuery(anyString())).thenReturn(query);
        when(query.getResultList()).thenReturn(rows);
        return entityManager;
    }
}
