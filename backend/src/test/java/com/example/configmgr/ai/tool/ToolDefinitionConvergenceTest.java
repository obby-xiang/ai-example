package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.kb.KbService;
import com.example.configmgr.ai.kb.KbTools;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具定义收敛基线：注解迁移后与加载器删除前后，20 个工具在真实注册、schema 归一化和披露路径上的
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
            check_job_status|desc=c2588d3056c63ab3ae43d21ba257b8227bd3834a8e1e8d799d49aea3bfee1b5d|schema=10e43a4ceac450daad0cd36316bad276785844b8d4088a1fd16f26cfaa9028b8|scope=[page:tasks, task:*]|risk=READ|channel=BACKEND|category=R
            create_task|desc=f5a8e50cfcb8f4443421775a2193c18678a0e0bf58bd71835152bf89735c38bc|schema=631e44cfb6a21244fa0f11754bf69baa77d83d7759b1e3783b70fa90d124580a|scope=[*]|risk=DANGER|channel=BACKEND|category=W
            download_export_files|desc=476f846c30c60a73d2f8c7acca1e1906c15e7adfde0b1756b92950612deafa6d|schema=1b2b7bd8ddad2535c6206ba6bebbf25d024a22dc20f383a48fe0ee3c07865541|scope=[task:EXPORT/EXPORT]|risk=READ|channel=FRONTEND|category=F
            excel_edit|desc=adc17adf96cae02e92a1de80ebf9790d597a05eae36f6841d86df43de33c15e2|schema=e67acb359e8f5c54e95a7b910b77dffc758440219bd9d3e9a4d7a8de6650e2c6|scope=[page:excel-editor]|risk=DANGER|channel=FRONTEND|category=W
            excel_find|desc=37a47d9c79f84340c4e1c671eabffab0f4a168f5ac6070472fc5980f29da6da8|schema=3f68f7f17a4aced9202db278a460bac5ebd45bd3225ee18dd69840c7dfb02bc1|scope=[page:excel-editor]|risk=READ|channel=FRONTEND|category=R
            excel_history|desc=6acba7a71abe4255d66460215a49026d9a962cc623af92a9eeee6c6abb8b65f8|schema=a21eee130614e01cc38959d71504e5ca73843ab0353d04b2b0a7d0e0bd7b443a|scope=[page:excel-editor]|risk=DANGER|channel=FRONTEND|category=U
            excel_navigate|desc=d27b8f2a2e17c87688d9d407f27f3485f8f6b15a4dd584b47dccb9e72b9c1b88|schema=83941180721f654ec261c812fe6134e7aba5c1f763e00a94da1f93a77dcaad5c|scope=[page:excel-editor]|risk=READ|channel=FRONTEND|category=U
            excel_replace|desc=727179266d0d4864db9b6b2269f691bf4cfd29b206dcd99d1670211bad166b4d|schema=8d2716980eea1551b57104f76001040cbfbb123f6fa5bdc28df387f0751772e8|scope=[page:excel-editor]|risk=DANGER|channel=FRONTEND|category=W
            excel_state|desc=944dca3390531434da1f300014b326726bc8af2258267b8e1449ea0c4243b6e4|schema=23c4e32842d691d7818c7a457c0bac356010341982d544c148f638b74341ee1f|scope=[page:excel-editor]|risk=READ|channel=FRONTEND|category=R
            generative_form|desc=05581b857098548e556e75a60de384cc8ef664af5665e4330ab5df814a0d2a73|schema=9a258b5afe01e472ca1b239d08c11db1ac3c3499ed4ee2b546615d564605a385|scope=[*]|risk=READ|channel=FRONTEND|category=H
            get_config_def|desc=41577888584210c50c84641f21b30135b501b524e18025ad4b33510a2fbbc69c|schema=533b2ca143c6aa16411762199519e01790766597b16a6dcab17f9a9bce57e3dd|scope=[*]|risk=READ|channel=BACKEND|category=R
            get_workspace_state|desc=d42f8e7e8ef6caafda6f29ef376c05dfddfc3e1f257bbe948e6c1f52c0a62d85|schema=58213a5aeb86afdb7321b5b06d734c4391041070873212e07b82d95bdb3b0693|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_lookup_term|desc=7d78a7fad3599dc7d92f33020a21b6546a25b04bc34f4b9ed456ddacd494196f|schema=95d0b9f2fb3f10c1b116a7cafd3a9d41a0e741d3b722462912aef430f7ec5c52|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_read_doc|desc=4ac7dd90af2c09d612b7b28193820646acee9779403edf58a25473f398318078|schema=921a100656c2e43ccec23bd63ff898d5497f61c6720b1c2a3cd5c878d64f757b|scope=[*]|risk=READ|channel=BACKEND|category=R
            kb_search|desc=dc2b2e08a7a65797f45051cbb9316a1ef895b06a7454b54a813b6b0ceb662a0e|schema=8c759b6aacc7157d9c1c81e5b336acc561a584cfe6f130a8d53d73a6188a92c8|scope=[*]|risk=READ|channel=BACKEND|category=R
            list_config_defs|desc=3b6bbb999c0a9ff762b1154a79d221a6d82064eb470a4b30411eaca8e0c9257a|schema=7ab262c0ca01fb8ab65f2659fa5282922eb1a0cbbd91ec0c9bb909ca436f3561|scope=[*]|risk=READ|channel=BACKEND|category=R
            list_tasks|desc=199bfd28f5cb4c6ca086f61d81ecd882cf5c6688cd0c78054dc1562c2d343c77|schema=7ab262c0ca01fb8ab65f2659fa5282922eb1a0cbbd91ec0c9bb909ca436f3561|scope=[*]|risk=READ|channel=BACKEND|category=R
            navigate_to|desc=e3f5637ac9d3468cd01e6cf05ce74aae2860b0d1b17d698fc59f8f91d53232b5|schema=d477114c30b15e4df36868d9782e8db3f69d3e169c7a22e5a53e15111865ec60|scope=[*]|risk=READ|channel=FRONTEND|category=U
            read_tool_result|desc=3db43c21ba4e618942f6590c09f3fd6697e4df81e5dc2d090f307676249a9193|schema=fd8944d3df8ce517ef52de333d49e95fa8eb8797997a64c8f84cff73d5efa357|scope=[*]|risk=READ|channel=BACKEND|category=R
            start_review|desc=30e778d23b8b05cbed1c8f14675bdac975630d59d5c7cbd86494b055ed743999|schema=68877baa733d20aa3c2a22dfada101051acd715b9b88c9fcd175cb3fb00369e8|scope=[task:IMPORT]|risk=DANGER|channel=BACKEND|category=W""";

    @Test
    void twentyToolsKeepExactDefinitionsAcrossAnnotationOnlySource() {
        String baseline = renderedBaseline();
        System.out.println("TOOL_BASELINE_BEGIN\n" + baseline + "\nTOOL_BASELINE_END");
        assertThat(baseline).isEqualTo(EXPECTED_BASELINE);
    }

    @Test
    void downloadExportFilesSchemaAnchorsTaskIdToCurrentWorkspaceAndExplicitNavigation() throws Exception {
        ToolCallback download = disclosedCallbacks().stream()
                .filter(callback -> AiToolNames.DOWNLOAD_EXPORT_FILES.equals(
                        callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();
        JsonNode schema = AiJsonUtils.OBJECT_MAPPER.readTree(download.getToolDefinition().inputSchema());
        JsonNode taskId = schema.path("properties").path("taskId");
        assertThat(taskId.path("type").asText()).isEqualTo("string");
        assertThat(taskId.path("description").asText()).isEqualTo(
                "任务 ID 十进制字符串。调用前核对当前 <workspace_state> 中的任务号（context.taskId）：用户说“这个/当前/本任务”时，taskId 必须等于该任务号，即使历史消息、工具结果或任务列表中出现了更新的任务号也不得改用或优先选用历史较新任务。用户明确指定其他 EXPORT 任务号时，必须先调用 navigate_to(page=\"export\", taskId=目标任务)，导航成功并刷新当前工作区后再调用本工具下载。");
        JsonNode defCodes = schema.path("properties").path("defCodes");
        assertThat(defCodes.path("type").asText()).isEqualTo("array");
        assertThat(defCodes.path("items").path("type").asText()).isEqualTo("string");
    }

    private static String renderedBaseline() {
        try (AnnotationConfigApplicationContext context = registeredContext()) {
            ToolRegistry registry = context.getBean(ToolRegistry.class);
            List<ToolCallback> disclosed = disclosedCallbacks(registry);
            List<String> names = disclosed.stream().map(callback -> callback.getToolDefinition().name()).sorted().toList();
            assertThat(names).hasSize(20).containsExactlyInAnyOrderElementsOf(AiToolNames.ALL);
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

    private static List<ToolCallback> disclosedCallbacks() {
        try (AnnotationConfigApplicationContext context = registeredContext()) {
            return disclosedCallbacks(context.getBean(ToolRegistry.class));
        }
    }

    private static List<ToolCallback> disclosedCallbacks(ToolRegistry registry) {
        Map<String, ToolCallback> byName = new LinkedHashMap<>();
        for (ToolCallback callback : registry.forContext(AiContext.of("tasks", "EXPORT", "EXPORT", null, null))) {
            byName.putIfAbsent(callback.getToolDefinition().name(), callback);
        }
        for (ToolCallback callback : registry.forContext(
                AiContext.of("excel-editor", "EXPORT", "EXPORT", null, null))) {
            byName.putIfAbsent(callback.getToolDefinition().name(), callback);
        }
        for (ToolCallback callback : registry.forContext(
                AiContext.of("import", "IMPORT", "PRECHECK", null, null))) {
            byName.putIfAbsent(callback.getToolDefinition().name(), callback);
        }
        return new ArrayList<>(byName.values());
    }

    private static AnnotationConfigApplicationContext registeredContext() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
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
        return context;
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
