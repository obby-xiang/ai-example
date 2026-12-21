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
            create_task|desc=13a62278e7b58862fb41aa9370b1ea60a9a78156c957ccdf3deb8d19f08e7ed1|schema=cb3d94eda4a2b4a3f395b9054c870ce72a44c9310d9b3e8d26818b6de03b7747|scope=[*]|risk=DANGER|channel=BACKEND|category=W
            download_export_files|desc=3cb7a2227668e26825663ebec1bbbfbcd5f52753ce632ab4d46ef23adf57b518|schema=2278e4727bd7483fe114024df35e7cba85116e53a6136976cc4e08005431c0a6|scope=[task:EXPORT/EXPORT]|risk=READ|channel=FRONTEND|category=F
            generative_form|desc=7eebbb2888a43393e5bcff6e8c1e44e3f4e3bd9ae662e670db08850e166aef52|schema=d8b847ce16fa3ed08ee9bc36b71c7b4230894db276f9ecc5e41242cf5f137aa8|scope=[*]|risk=READ|channel=FRONTEND|category=H
            get_config_def|desc=efcb4d4c0c864c229bfdd87bb095e7ed0822aa5d019faa1f13af23ba18342882|schema=9bd41ee9211d3887d9bc9f1b9bae1d96af5daa1fd907cc4a0bdb980260f7afbb|scope=[*]|risk=READ|channel=BACKEND|category=R
            get_workspace_state|desc=982be0dee15ab9d09770e5563bdc6e454e057cfbeb0192dfa214df4bd4687106|schema=04b163ded9760f36e7955f7af4aa298ca088e4c3baaae8f47771a5b65d3f399e|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_lookup_term|desc=263b2666146b3a9d2420f60f7633017c221eb1537169fc2ca625e8190afbdc3a|schema=e5297bacbe60e3bef7aa0917ca8e876d450f30cd38dbfad3cf460a17ace5b52a|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_read_doc|desc=283bf705d8b4762793928d52e0cbb387c6d8617228db7fb21d6d5dea9dbef682|schema=a627155d3a572b732e6e814b01d43ccb63861f825ba6771959e3a2e4754cae1e|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_search|desc=5e5eeccb31afeaba912e1d5980d06bffda79c7979210c438eb4ae0400e33b5ae|schema=fa5786b4f4c27f256baa27468961026d78fda3f23f7c63977dfab1a7b177acee|scope=[*]|risk=READ|channel=BACKEND|category=R
            list_config_defs|desc=ec2878198f0a8dfd8cbe7dd24f1d22baab25d2ebab56c5977d5666c8369bf68f|schema=7ab262c0ca01fb8ab65f2659fa5282922eb1a0cbbd91ec0c9bb909ca436f3561|scope=[*]|risk=READ|channel=BACKEND|category=R
            list_tasks|desc=13976c288bd014605738fe9f2ef4e2444f93f3ba4f049383edf4c8430ef775a0|schema=7ab262c0ca01fb8ab65f2659fa5282922eb1a0cbbd91ec0c9bb909ca436f3561|scope=[*]|risk=READ|channel=BACKEND|category=R
            navigate_to|desc=de5f7a52da97a663796c68f4cb85d49a8680acc4ddb48d8c49a2375ec78e37dd|schema=a967fc09369b75e5ad4982ed668ec35e61476c2b98ea7f57fb81b87faf1a1c2d|scope=[*]|risk=READ|channel=FRONTEND|category=U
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
