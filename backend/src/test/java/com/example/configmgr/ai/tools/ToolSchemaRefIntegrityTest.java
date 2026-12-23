package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolSchemaNormalizer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 守卫用例：<b>每个工具 inputSchema 里的 {@code $ref} 都必须能在文档根解析</b>。
 *
 * <p>
 * 回归背景（2026-10-22，GF 批）：victools 生成 schema 时，被同一 record 引用 ≥2 次的类型
 * （例如 {@code AiTools.FormOption} 同时被 {@code defaultValue} 与 {@code options} 引用）
 * 会被<strong>提级</strong>成 {@code $defs} 条目，但落点是<b>参数级子 schema</b>
 * （{@code properties.form.$defs}），而 {@code $ref} 写的是从<b>文档根</b>解析的
 * {@code #/$defs/…} —— 根上没有该定义。后端自身不校验（Spring AI 原样透传），
 * 直到上游模型接口回 400「Invalid schema for function 'generative_form'」，表现为
 * "披露 GF 的页面整轮失败、所有 HITL 卡不可达"。
 *
 * <p>
 * 故这里把"根可解析"抬成<b>全量登记工具的硬不变量</b>：经唯一披露入口
 * {@link ToolRegistry#forContext} 取覆盖全部已声明 scope 的上下文，并用
 * {@link ToolRegistry#registeredCount()} 锁定遍历数与登记数一致；对每一条 {@code #/...}
 * 形态的 {@code $ref} 按 JSON Pointer 在整份文档里解析，缺一个就红。修复走
 * {@code ToolSchemaNormalizer}（参数级 {@code $defs} 提升到文档根），不在受害者工具里做症状压制。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:toolschema-ref-integrity;DB_CLOSE_DELAY=-1"
})
class ToolSchemaRefIntegrityTest {

    private static final ObjectMapper MAPPER = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Autowired
    private ToolRegistry toolRegistry;

    @Test
    void createTaskSchemaExposesOnlySupportedFieldsConditionContract() throws Exception {
        ToolCallback callback = this.toolRegistry.getCallback("create_task");
        JsonNode document = MAPPER.readTree(callback.getToolDefinition().inputSchema());

        assertThat(document.toString()).doesNotContain("scopeKeys");
        assertThat(document.at("/properties/conditions/properties/fields").isObject()).isTrue();
        assertThat(document.toString())
                .contains("原始输入必须交预检，不编造、不预删")
                .contains("明确列表句法按常见中英文列表分隔符及其全角形式拆分")
                .contains("创建阶段目录别名可由预检归一为权威编码");
        assertThat(document.at("/properties/conditions/description").asText())
                .contains("taxCalcCommunityCode").contains("IN")
                .contains("公共计税单元在单配置和多配置下都不写 defCode，只作用于 TAX_UNIT")
                .contains("多配置分别给出不同值时也合并为一个公共条件，value 取并集去重保序，非法值由预检过滤并保留审计")
                .contains("其他多配置专属字段必须带目标 defCode")
                .contains("用户已给出公共条件时不得按无筛选省略")
                .contains("公共计税单元条件的 fieldCode 可省略或传 null，由宿主按公共计税单元解析")
                .doesNotContain("先按用户意图确定条件归属",
                        "同一组值明确共享给所选 TAX_UNIT 配置时不写 defCode",
                        "单配置公共计税单元条件不写 defCode，其他单配置条件可省略 defCode",
                        "多配置中逐配置指定值时，即使 fieldCode=taxCalcCommunityCode，也必须分别写对应 defCode");
    }

    @Test
    void everyRefResolvesAgainstDocumentRootForAllRegisteredTools() throws Exception {
        List<ToolCallback> callbacks = toolRegistry.forContext(
                AiContext.of("tasks", "EXPORT", "EXPORT", 1L, Map.of()));
        assertThat(callbacks)
                .as("全量登记工具（遍历口径必须与 registeredCount 一致，防止空跑假绿）")
                .hasSize(toolRegistry.registeredCount())
                .isNotEmpty();

        Map<String, List<String>> unresolvedByTool = new LinkedHashMap<>();
        for (ToolCallback callback : callbacks) {
            String name = callback.getToolDefinition().name();
            String schema = callback.getToolDefinition().inputSchema();
            List<String> unresolved = unresolvedRefs(name, schema);
            if (!unresolved.isEmpty()) {
                unresolvedByTool.put(name, unresolved);
            }
        }

        assertThat(unresolvedByTool)
                .as("工具 inputSchema 存在无法从文档根解析的 $ref（上游会以 400 拒绝整轮）；"
                        + "修复方向：把参数级 $defs 提升到根，而不是删掉 $ref")
                .isEmpty();
    }

    /**
     * 回归锚点：{@code generative_form} 的 schema 必须自洽 —— 若存在 {@code $defs}，它只能落在文档根，
     * 参数级 {@code properties.form.$defs} 不留死副本；且不再含通用表单的联动/附件/场景定义。
     *
     * <p>
     * 只断言"没有悬空 ref"还不够：把 {@code $ref} 删掉（症状压制）也能让上一条绿。这里把
     * "<b>类型定义被提升并且还能解析</b>"钉成结构事实。
     */
    @Test
    void generativeFormDefsAreHoistedToDocumentRoot() throws Exception {
        ToolCallback callback = toolRegistry.getCallback("generative_form");
        assertThat(callback).as("generative_form 必须已登记").isNotNull();

        String schema = callback.getToolDefinition().inputSchema();
        JsonNode document = MAPPER.readTree(schema);
        assertThat(document.at("/properties/form/$defs").isMissingNode())
                .as("参数级 $defs 已提升，不应在子 schema 里留死副本")
                .isTrue();
        assertThat(unresolvedRefs("generative_form", schema)).isEmpty();

        String flattened = document.toString();
        assertThat(flattened)
                .as("通用表单的联动/附件/场景定义必须已从 schema 消失")
                .doesNotContain("FormCondition")
                .doesNotContain("visibleWhen")
                .doesNotContain("requiredWhen")
                .doesNotContain("disabledWhen")
                .doesNotContain("attachment")
                .doesNotContain("scenario");
        assertThat(document.at("/properties/form/properties/fields/items/properties/key").isObject()).isTrue();
        assertThat(document.at("/properties/form/properties/fields/items/properties/options").isObject()).isTrue();
    }

    private static List<String> fieldNamesOf(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    // ------------------------------------------------------------------
    // 归一化器自身的口径（纯函数行为锁）
    // ------------------------------------------------------------------

    @Test
    void normalizerHoistsNestedDefsAndIsIdempotent() throws Exception {
        String broken = "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"object\","
                + "\"$defs\":{\"X\":{\"type\":\"string\"}},"
                + "\"properties\":{\"r\":{\"$ref\":\"#/$defs/X\"},\"s\":{\"$ref\":\"#/$defs/X\"}}}}}";

        String normalized = ToolSchemaNormalizer.normalize("sample", broken);
        JsonNode document = MAPPER.readTree(normalized);

        assertThat(document.at("/$defs/X/type").asText()).isEqualTo("string");
        assertThat(document.at("/properties/a/$defs").isMissingNode()).isTrue();
        assertThat(unresolvedRefs("sample", normalized)).isEmpty();
        assertThat(ToolSchemaNormalizer.normalize("sample", normalized))
                .as("幂等：已归一化的 schema 第二次不应再变化")
                .isEqualTo(normalized);
    }

    @Test
    void identicalDuplicateDefinitionsAreDedupedInsteadOfFailing() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
                + "\"a\":{\"type\":\"object\",\"$defs\":{\"X\":{\"type\":\"string\"}},\"properties\":{\"r\":{\"$ref\":\"#/$defs/X\"}}},"
                + "\"b\":{\"type\":\"object\",\"$defs\":{\"X\":{\"type\":\"string\"}},\"properties\":{\"r\":{\"$ref\":\"#/$defs/X\"}}}}}";

        JsonNode document = MAPPER.readTree(ToolSchemaNormalizer.normalize("sample", schema));

        assertThat(fieldNamesOf(document.path("$defs"))).containsExactly("X");
        assertThat(document.at("/properties/a/$defs").isMissingNode()).isTrue();
        assertThat(document.at("/properties/b/$defs").isMissingNode()).isTrue();
    }

    @Test
    void conflictingDefinitionsFailFast() {
        String schema = "{\"type\":\"object\",\"$defs\":{\"X\":{\"type\":\"number\"}},\"properties\":{"
                + "\"a\":{\"type\":\"object\",\"$defs\":{\"X\":{\"type\":\"string\"}},\"properties\":{\"r\":{\"$ref\":\"#/$defs/X\"}}}}}";

        assertThatThrownBy(() -> ToolSchemaNormalizer.normalize("sample", schema))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("同名冲突")
                .hasMessageContaining("X");
    }

    @Test
    void schemaWithoutNestedDefsIsReturnedUntouched() {
        String plain = "{ \"type\" : \"object\", \"properties\" : { \"x\" : { \"type\" : \"string\" } } }";

        assertThat(ToolSchemaNormalizer.normalize("sample", plain))
                .as("不重排、不重格式化：其余工具 schema 的字节必须稳定（prompt 缓存）")
                .isSameAs(plain);
    }

    /** 收集一个 schema 里所有 {@code #/...} 形态的 {@code $ref} 中解析失败的那些。 */
    private static List<String> unresolvedRefs(String toolName, String schema) throws Exception {
        List<String> unresolved = new ArrayList<>();
        if (schema == null || schema.isBlank()) {
            return unresolved;
        }
        JsonNode document = MAPPER.readTree(schema);
        collectRefs(document, "", (path, ref) -> {
            if (ref.startsWith("#/") && resolvePointer(document, ref.substring(1)) == null) {
                unresolved.add(path + " -> " + ref);
            }
        });
        return unresolved;
    }

    private interface RefVisitor {
        void visit(String path, String ref);
    }

    private static void collectRefs(JsonNode node, String path, RefVisitor visitor) {
        if (node.isObject()) {
            JsonNode ref = node.get("$ref");
            if (ref != null && ref.isTextual()) {
                visitor.visit(path, ref.asText());
            }
            node.fields().forEachRemaining(e -> collectRefs(e.getValue(), path + "/" + e.getKey(), visitor));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectRefs(node.get(i), path + "/" + i, visitor);
            }
        }
    }

    /**
     * 按 RFC 6901 解析 JSON Pointer（{@code /a/b/0} 形态，不含前导 {@code #}）。
     *
     * @return 命中的节点；任何一段不存在则返回 null
     */
    private static JsonNode resolvePointer(JsonNode document, String pointer) {
        if (pointer.isEmpty()) {
            return document;
        }
        if (!pointer.startsWith("/")) {
            return null;
        }
        JsonNode current = document;
        for (String rawToken : pointer.substring(1).split("/", -1)) {
            String token = rawToken.replace("~1", "/").replace("~0", "~");
            if (current == null || current.isMissingNode()) {
                return null;
            }
            if (current.isArray()) {
                int index;
                try {
                    index = Integer.parseInt(token);
                } catch (NumberFormatException e) {
                    return null;
                }
                current = index >= 0 && index < current.size() ? current.get(index) : null;
            } else {
                current = current.get(token);
            }
        }
        return current;
    }
}
