package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.kb.KbService;
import com.example.configmgr.ai.kb.KbTools;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具定义收敛基线：注解迁移后与加载器删除前后，13 个工具在真实注册、schema 归一化和披露路径上的
 * 名称集合（按名称排序后的逐项定义）、模型侧 description、inputSchema 及
 * scope/risk/channel/category 必须逐字不变。
 *
 * <p>本测试不注册 YAML 覆盖源，因此不比较“YAML 生效时”的状态；迁移内容等价由 10 条 YAML
 * 有效文本与 {@code @Tool} description 的独立 SHA-256 对账支撑。披露顺序不是本批稳定契约，
 * 测试对名称和输出行都排序，不声称顺序不变。
 *
 * <p>description 与 schema 以 UTF-8 全量 SHA-256 固化：任一字面差异都会让基线变红，
 * 而不是靠抽样关键字漏掉标点或空白漂移。
 */
class ToolDefinitionConvergenceTest {

    private static final String EXPECTED_BASELINE = """
            check_job_status|desc=e4038249fc0da2a12e57c2148b4684590fa952f40dcfff011d9c289d837c8470|schema=99cec103f997610b0eee820401c3a02427db39694649e9cbdccf05248a4d882a|scope=[page:tasks, task:*]|risk=READ|channel=BACKEND|category=R
            create_task|desc=11ee13e979fff0e50b4cafe5c2d1a87ee6dacbd9b280d9453a8cb364a20c98fe|schema=f9e7165f579f8d033cbbb0862d9641700453bef4aab9b5253463b90593a7ecda|scope=[*]|risk=DANGER|channel=BACKEND|category=W
            download_export_files|desc=3cb7a2227668e26825663ebec1bbbfbcd5f52753ce632ab4d46ef23adf57b518|schema=2278e4727bd7483fe114024df35e7cba85116e53a6136976cc4e08005431c0a6|scope=[task:EXPORT/EXPORT]|risk=READ|channel=FRONTEND|category=F
            generative_form|desc=7eebbb2888a43393e5bcff6e8c1e44e3f4e3bd9ae662e670db08850e166aef52|schema=d8b847ce16fa3ed08ee9bc36b71c7b4230894db276f9ecc5e41242cf5f137aa8|scope=[*]|risk=READ|channel=FRONTEND|category=H
            get_config_def|desc=0f44e3ff72f5c684fe201ef2acb794908fcbb8b7c4365b8b221f1034953fbbef|schema=9bd41ee9211d3887d9bc9f1b9bae1d96af5daa1fd907cc4a0bdb980260f7afbb|scope=[*]|risk=READ|channel=BACKEND|category=R
            get_workspace_state|desc=982be0dee15ab9d09770e5563bdc6e454e057cfbeb0192dfa214df4bd4687106|schema=04b163ded9760f36e7955f7af4aa298ca088e4c3baaae8f47771a5b65d3f399e|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_lookup_term|desc=419bd9297519cbe98b93ff4e5fcc47ee748ffcfd5fe62699ab4d0533dbe749ae|schema=e5297bacbe60e3bef7aa0917ca8e876d450f30cd38dbfad3cf460a17ace5b52a|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_read_doc|desc=88830541c82d66a6eb5029b60f5b3582a8254f51d2edda8bda9958e2c10aac3a|schema=9620132d147c1ab418943a62b7d95211f591cc324d16f29a7109fa19ee093b6d|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_search|desc=2f44062fe1be9bb80b56c57c96427b3d02ebf3fd95a893bdea899ce8f7015222|schema=fa5786b4f4c27f256baa27468961026d78fda3f23f7c63977dfab1a7b177acee|scope=[*]|risk=READ|channel=BACKEND|category=R
            list_config_defs|desc=787e5255c417f54ee8061324dd744ce2500786bcbc92f9035584ae836b5eac44|schema=7ab262c0ca01fb8ab65f2659fa5282922eb1a0cbbd91ec0c9bb909ca436f3561|scope=[*]|risk=READ|channel=BACKEND|category=R
            list_tasks|desc=13976c288bd014605738fe9f2ef4e2444f93f3ba4f049383edf4c8430ef775a0|schema=7ab262c0ca01fb8ab65f2659fa5282922eb1a0cbbd91ec0c9bb909ca436f3561|scope=[*]|risk=READ|channel=BACKEND|category=R
            navigate_to|desc=74ea28662d81b8e4a27affd19bf5abdca859bba6836c81ddc565f6de7738acbf|schema=1d7a2a9b4b4132308eae6427209d29c2f2890fd142a27dde36818db196dbf99c|scope=[*]|risk=READ|channel=FRONTEND|category=U
            read_tool_result|desc=fff45cfe874b16b602e111195abf24c80da3dff3c6ccbd3b47764441821e1a00|schema=b45cb881f0ee87b66101f52e8d4c69c186cd5d7b7081f0901a2264c889a3bcc9|scope=[*]|risk=READ|channel=BACKEND|category=R""";

    @Test
    void thirteenToolsKeepExactDefinitionsAcrossAnnotationOnlySource() {
        String baseline = renderedBaseline();
        System.out.println("TOOL_BASELINE_BEGIN\n" + baseline + "\nTOOL_BASELINE_END");
        assertThat(baseline).isEqualTo(EXPECTED_BASELINE);
    }

    private static String renderedBaseline() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            DefinitionService definitionService = mock(DefinitionService.class);
            TaskService taskService = mock(TaskService.class);
            JobService jobService = mock(JobService.class);
            RunStore runStore = mock(RunStore.class);
            DefinitionSlotCatalog slotCatalog = mock(DefinitionSlotCatalog.class);
            KbService kbService = mock(KbService.class);
            when(kbService.isEnabled()).thenReturn(true);

            context.registerBean(AiTools.class,
                    () -> new AiTools(definitionService, taskService, jobService, runStore, slotCatalog));
            context.registerBean(KbTools.class, () -> new KbTools(kbService, new ToolResultLimiter(new AiProperties())));
            context.registerBean(ToolRegistry.class);
            context.refresh();

            ToolRegistry registry = context.getBean(ToolRegistry.class);
            List<ToolCallback> disclosed = registry.forContext(
                    AiContext.of("tasks", "EXPORT", "EXPORT", null, null));
            List<String> names = disclosed.stream().map(callback -> callback.getToolDefinition().name()).sorted().toList();
            assertThat(names).hasSize(13).containsExactlyInAnyOrderElementsOf(AiToolNames.ALL);
            List<String> lines = new ArrayList<>();
            for (ToolCallback callback : disclosed) {
                String name = callback.getToolDefinition().name();
                ToolMeta meta = registry.getMeta(name);
                lines.add(name
                        + "|desc=" + digest(callback.getToolDefinition().description())
                        + "|schema=" + digest(callback.getToolDefinition().inputSchema())
                        + "|scope=" + Arrays.toString(meta.getScopePatterns())
                        + "|risk=" + registry.riskOf(name)
                        + "|channel=" + registry.channelOf(name)
                        + "|category=" + registry.categoryOf(name));
            }
            lines.sort(null);
            return String.join("\n", lines);
        }
    }

    private static String digest(String text) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha256.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
