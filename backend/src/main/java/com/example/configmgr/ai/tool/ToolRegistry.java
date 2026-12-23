package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.kb.KbService;
import com.example.configmgr.ai.kb.KbTools;
import com.example.configmgr.ai.tools.AiTools;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Registry of all AI tools. Scans @Tool methods on explicitly registered tool objects,
 * enriches with @ToolScope for progressive disclosure.
 *
 * <p>
 * <b>启动失败 vs. 少工具</b>：生产工具由 Spring 构造注入 {@link ObjectProvider#getIfAvailable()}
 * 直接取用，创建失败会使本 bean 构造失败并中止启动，不再扫描全部 Bean 或聚合推断失败 Bean 类型；
 * 无关 Bean 不会因注册表初始化而被创建。
 */
@Slf4j
@Component
public class ToolRegistry implements SmartInitializingSingleton {

    /**
     * 工具定义唯一来源是注解，诊断面 / 日志使用固定版本标识。
     */
    private static final String DEFINITIONS_VERSION = "annotations";

    @Autowired(required = false)
    private KbService kbService;

    private final List<Object> toolObjects;
    private final boolean hasAiTools;
    private final boolean hasKbTools;

    // name -> (meta, callback)
    private final Map<String, ToolMeta> metaMap = new LinkedHashMap<>();
    private final Map<String, ToolCallback> callbackMap = new LinkedHashMap<>();

    @Autowired
    public ToolRegistry(ObjectProvider<AiTools> aiToolsProvider, ObjectProvider<KbTools> kbToolsProvider) {
        AiTools aiTools = aiToolsProvider.getIfAvailable();
        KbTools kbTools = kbToolsProvider.getIfAvailable();
        List<Object> present = new ArrayList<>(2);
        if (aiTools != null) {
            present.add(aiTools);
        }
        if (kbTools != null) {
            present.add(kbTools);
        }
        this.toolObjects = List.copyOf(present);
        this.hasAiTools = aiTools != null;
        this.hasKbTools = kbTools != null;
    }

    public ToolRegistry(Object... toolObjects) {
        this.toolObjects = Arrays.stream(toolObjects)
                .map(toolObject -> Objects.requireNonNull(toolObject, "toolObjects must not contain null"))
                .toList();
        this.hasAiTools = Arrays.stream(toolObjects).anyMatch(AiTools.class::isInstance);
        this.hasKbTools = Arrays.stream(toolObjects).anyMatch(KbTools.class::isInstance);
    }

    @Override
    public void afterSingletonsInstantiated() {
        init();
    }

    public void init() {
        for (Object toolObject : toolObjects) {
            scanBean(toolObject);
        }
        assertDisclosureConsistency();
        assertNameRegistryConsistency();
        log.info("ToolRegistry: registered {} tools (definitions={})", callbackMap.size(), DEFINITIONS_VERSION);
    }

    private void scanBean(Object bean) {
        Class<?> targetClass = AopUtils.getTargetClass(bean);
        boolean hasToolAnnotation = isToolMethodScanned(targetClass);
        try {
            var provider = MethodToolCallbackProvider.builder().toolObjects(bean).build();
            for (ToolCallback tc : provider.getToolCallbacks()) {
                callbackMap.put(tc.getToolDefinition().name(), normalizeSchema(tc));
            }
        } catch (Exception e) {
            if (!hasToolAnnotation) {
                return;
            }
            throw new IllegalStateException("Failed to register callbacks for tool bean " + targetClass.getName(), e);
        }
    }

    private boolean isToolMethodScanned(Class<?> cls) {
        boolean hasToolAnnotation = false;
        for (Method method : cls.getDeclaredMethods()) {
            Tool toolAnn = method.getAnnotation(Tool.class);
            if (toolAnn == null) {
                continue;
            }
            hasToolAnnotation = true;
            String name = StringUtils.defaultIfBlank(toolAnn.name(), method.getName());
            ToolMeta meta = createToolMeta(name, method, toolAnn);
            metaMap.put(name, meta);
            if (log.isDebugEnabled()) {
                log.debug("registered tool name={} scopes={}", name, Arrays.toString(meta.getScopePatterns()));
            }
        }
        return hasToolAnnotation;
    }

    private ToolMeta createToolMeta(String name, Method method, Tool toolAnn) {
        ToolScope scopeAnn = method.getAnnotation(ToolScope.class);
        ToolRisk riskAnn = method.getAnnotation(ToolRisk.class);
        ToolChannel channelAnn = method.getAnnotation(ToolChannel.class);
        ToolCategory categoryAnn = method.getAnnotation(ToolCategory.class);
        ToolMeta meta = new ToolMeta();
        meta.setName(name);
        meta.setTitleKey("tool." + name + ".title");
        meta.setLang("zh");
        meta.setScopePatterns(scopeAnn != null ? scopeAnn.value() : new String[]{"*"});
        meta.setRiskLevel(riskAnn != null ? riskAnn.value() : ToolMeta.RiskLevel.READ);
        meta.setChannel(channelAnn != null ? channelAnn.value() : ToolMeta.Channel.BACKEND);
        meta.setCategory(categoryAnn != null ? categoryAnn.value() : null);
        return meta;
    }

    /**
     * 披露不变量（启动期 fail-fast）：<b>回调表 ⊆ 元数据表</b>，且每个已注册工具都有非空 scope。
     *
     * <p>为什么必须启动失败而不是运行期兜底：没有元数据的回调会被
     * {@link #forContext} 当成"unscoped: always include"、被 {@link #isContextMatched} 直接放行 ——
     * 于是"漏写 {@code @ToolScope}"变成"该工具在所有页面都披露且都能执行"，是静默扩大授权面。
     * 空 scope 数组同理：披露面按"不匹配任何标签"不披露，执行面若按 unscoped 放行，两处就分叉。
     * 本断言把两种分叉在启动期一次性钉死；运行期仍保留同一判据（见两处方法）。
     */
    private void assertDisclosureConsistency() {
        List<String> missingMeta = callbackMap.keySet().stream()
                .filter(name -> !metaMap.containsKey(name))
                .sorted()
                .toList();
        if (CollectionUtils.isNotEmpty(missingMeta)) {
            throw new IllegalStateException("Tool callbacks are missing metadata (callbacks must be a subset of metadata): "
                    + missingMeta + "; startup aborted because missing metadata exposes and executes the tool in every context");
        }
        List<String> emptyScope = metaMap.values().stream()
                .filter(meta -> ArrayUtils.isEmpty(meta.getScopePatterns()))
                .map(ToolMeta::getName)
                .sorted()
                .toList();
        if (CollectionUtils.isNotEmpty(emptyScope)) {
            throw new IllegalStateException("Tool scope is empty (@ToolScope requires at least one tag): " + emptyScope
                    + "; startup aborted because disclosure and execution would reach opposite conclusions");
        }
        assertRiskChannelInvariant();
    }

    /**
     * <b>工具名注册表不变量（启动期 fail-fast）</b>：{@link AiToolNames#ALL} 必须与<b>实际注册的回调集合</b>
     * 完全一致 —— 不允许表里有、注册没有（守卫会拦住一个永远不存在的工具），也不允许注册有、表里没有
     * （守卫/预检/披露按名字查表时把它当成未知或漏掉 KB 开关）。
     *
     * <p>只在 {@code AiTools} 与 {@code KbTools} 两个生产工具对象都存在时校验：
     * 轻装配用例（只传入少量受控替身工具，或只有 {@code AiTools}、无 {@code KbTools}）此时"全集"不成立，
     * 校验跳过；生产装配两者都是无条件 {@code @Component}，因此启动必然执行校验。
     *
     * <p>为什么必须启动失败：副本漂移的运行时表现只是"某些调用静默不生效"或"KB 开关漏过滤"，
     * 启动期点名到具体工具名才能被及时发现。
     */
    void assertNameRegistryConsistency() {
        if (!hasAiTools || !hasKbTools) {
            return;
        }
        Set<String> declared = new HashSet<>(AiToolNames.ALL);
        List<String> missing = declared.stream()
                .filter(name -> !callbackMap.containsKey(name))
                .sorted()
                .toList();
        List<String> undeclared = callbackMap.keySet().stream()
                .filter(name -> !declared.contains(name))
                .sorted()
                .toList();
        if (CollectionUtils.isEmpty(missing) && CollectionUtils.isEmpty(undeclared)) {
            return;
        }
        throw new IllegalStateException("Tool name registry is out of sync with registered tools "
                + "(AiToolNames.ALL must list every @Tool exactly once): missing=" + missing
                + " undeclared=" + undeclared
                + "; startup aborted because guards, disclosure and KB filtering would drift from the actual tools");
    }

    /**
     * <b>风险 / 通道不变量（启动期 fail-fast）</b>：
     * <ul>
     * <li>{@code DANGER ⇒ BACKEND}：需要人工确认的高危工具只能是后端可执行通道。
     *     {@code DANGER + FRONTEND} 会让后端按 {@code kind=CONFIRM} 挂起等确认，前端却按通道把同一次
     *     调用当 {@code FRONTEND} 等回灌 —— 两条路径互相等，直接死卡；</li>
     * <li>{@code BACKEND ⇒ READ 或 DANGER}：后端直执行只承载"纯读"与"确认门之后才跑"的工具。
     *     {@code WRITE + BACKEND} 会被 {@code kindOf} 判成 {@code BACKEND} 直接执行 —— 一次可逆写
     *     静默绕过人工确认，与"写操作要确认"的口径相反（可逆写一律走前端通道）。</li>
     * </ul>
     *
     * <p>为什么必须启动失败：运行期只能二选一（要么死卡、要么绕过确认），没有安全的默认。
     * 启动时点名到工具，比上线后在确认卡上发现"点了没反应"或"没点就写了"容易查得多。
     *
     * <p><b>Excel 写入工具例外</b>：{@code excel_replace}/{@code excel_history} 采用
     * {@code DANGER + FRONTEND}，但不会死锁：确认门先按 {@code kind=CONFIRM} 挂起等人批准，
     * 批准且报告复核通过后由 {@code awaitApprovedFrontend} 原子交接为 {@code FRONTEND + PENDING}，
     * 再复用既有前端回灌通道；风险档保证进入确认门、通道保证由浏览器执行。例外仅按这两个
     * 工具名精确放行，其他 {@code DANGER + FRONTEND} 仍在启动期拒绝。
     */
    private void assertRiskChannelInvariant() {
        List<String> dangerousFrontend = new ArrayList<>();
        List<String> backendWrite = new ArrayList<>();
        for (ToolMeta meta : metaMap.values()) {
            ToolMeta.RiskLevel risk = meta.getRiskLevel();
            ToolMeta.Channel channel = meta.getChannel();
            boolean excelWriteHandoff = AiToolNames.EXCEL_REPLACE.equals(meta.getName())
                    || AiToolNames.EXCEL_EDIT.equals(meta.getName())
                    || AiToolNames.EXCEL_HISTORY.equals(meta.getName());
            if (risk == ToolMeta.RiskLevel.DANGER && channel != ToolMeta.Channel.BACKEND && !excelWriteHandoff) {
                dangerousFrontend.add(meta.getName());
            }
            if (channel == ToolMeta.Channel.BACKEND && risk != ToolMeta.RiskLevel.READ
                    && risk != ToolMeta.RiskLevel.DANGER) {
                backendWrite.add(meta.getName());
            }
        }
        if (dangerousFrontend.isEmpty() && backendWrite.isEmpty()) {
            return;
        }
        StringBuilder message = new StringBuilder("Tool risk/channel invariant violated (DANGER => BACKEND; BACKEND => READ/DANGER)");
        if (CollectionUtils.isNotEmpty(dangerousFrontend)) {
            message.append(": DANGER+FRONTEND tools would deadlock ")
                    .append(dangerousFrontend.stream().sorted().toList());
        }
        if (CollectionUtils.isNotEmpty(backendWrite)) {
            message.append(": backend write tools would bypass confirmation ")
                    .append(backendWrite.stream().sorted().toList());
        }
        throw new IllegalStateException(message + "; startup aborted because runtime behavior would deadlock or bypass confirmation");
    }

    /**
     * 注册期 schema 归一化：{@code MethodToolCallbackProvider} 之后、
     * 入 {@code callbackMap} 之前，把参数级 {@code $defs} 提升到文档根，保证
     * {@code #/$defs/X} 形态的 {@code $ref} 可解析。
     *
     * <p>
     * 不归一化时，victools 把"被多次引用的类型"提级到<b>参数子 schema</b> 的 {@code $defs}，
     * 而 {@code $ref} 从文档根解析 ⇒ 上游对整轮请求 400（见
     * {@code ToolSchemaRefIntegrityTest}）。执行路径不动：只是换 definition，委托沿用
     * {@link OverriddenToolCallback}（两个 {@code call} 重载都正确转发 ToolContext）。
     *
     * <p>
     * schema 未被改动时<b>原样返回同一个回调</b> —— 其余工具的定义字节不变，prompt 缓存不受影响。
     */
    private ToolCallback normalizeSchema(ToolCallback callback) {
        ToolDefinition definition = callback.getToolDefinition();
        String normalized = ToolSchemaNormalizer.normalize(definition.name(), definition.inputSchema());
        if (normalized == null || normalized.equals(definition.inputSchema())) {
            return callback;
        }
        ToolDefinition rebuilt = DefaultToolDefinition.builder()
                .name(definition.name())
                .description(definition.description())
                .inputSchema(normalized)
                .build();
        if (log.isDebugEnabled()) {
            log.debug("tool schema normalized (parameter-level $defs hoisted to document root) tool={}", definition.name());
        }
        return new OverriddenToolCallback(callback, rebuilt);
    }

    /**
     * 定义版本（诊断面 `GET /api/ai/tools` 可观测；唯一来源是注解）。
     */
    public String snapshotVersion() {
        return DEFINITIONS_VERSION;
    }

    /**
     * Returns the list of ToolCallbacks visible in the given context.
     *
     * <p>披露与执行前的 {@link #isContextMatched} 共用 scope、任务绑定、条件交棒和 KB 开关判据；
     * 任务状态通常不在这里特判，能否启动作业由既有预检与作业事实裁决。KB 关闭时三个 KB 工具不披露，
     * 直接伪造调用也会被拒绝。
     *
     * <p>工具级按需披露只过滤回调，不改写其 Schema；generative_form 的 Schema
     * 由当前注册定义决定。
     */
    public List<ToolCallback> forContext(AiContext ctx) {
        Set<String> tags = buildTags(ctx);
        List<ToolCallback> disclosed = callbackMap.entrySet().stream()
                .filter(e -> {
                    if (!isKbAllowed(e.getKey())) {
                        return false;
                    }
                    ToolMeta meta = metaMap.get(e.getKey());
                    if (meta == null) {
                        return true; // unscoped: always include
                    }
                    return isScopeAllowed(meta, tags);
                })
                .map(Map.Entry::getValue)
                .collect(Collectors.toList());
        return disclosed.isEmpty() ? List.of() : disclosed;
    }

    private boolean isKbAllowed(String name) {
        return !AiToolNames.KB_TOOLS.contains(name) || this.kbService == null || this.kbService.isEnabled();
    }

    public ToolCallback getCallback(String name) {
        return callbackMap.get(name);
    }

    /**
     * 已登记工具总数（只读诊断面 {@code GET /api/ai/tools} 的对照值）。
     */
    public int registeredCount() {
        return callbackMap.size();
    }

    /**
     * 渐进披露<b>第三道防线</b>（FR-5.2 的三重防线，DC-14 T1 补齐）：
     * 执行前用<b>同一份</b> scope 元数据复查该工具在当前上下文里是否本就该被披露。
     *
     * <p>
     * 前两道防线是"请求侧"的：防线① {@link #forContext} 按标签裁剪工具子集（不披露即不在
     * 请求的 toolCallbacks 里）、防线② 系统提示词声明"只能使用当前披露的工具"。两者都是
     * <b>上游模型侧</b>的约束 —— 而模型发出的 {@code tool_calls} 是外部输入，
     * 一旦上游返回了子集外的工具名（幻觉、注入、上游缓存了旧工具列表），前两道全部失效。
     * 因此执行前必须再复查一次：<b>不匹配就绝不产生副作用</b>（判据与防线①同源，
     * 不存在"两套口径"的漂移空间）。
     *
     * <p>
     * 未登记元数据的工具名一律放行（与 {@link #forContext} 的"unscoped: always include"
     * 同一口径）：元数据缺失不是"越权"的证据，执行失败由官方循环自己回填。
     *
     * @param name 工具名（模型给的原文）
     * @param ctx  本轮冻结的工作区上下文（与披露时用的是同一份，见 {@code RunSnapshot#getContext()}）
     * @return true = 该工具在当前上下文内本就被披露（可执行）；false = 越 scope（必须拦截）
     */
    public boolean isContextMatched(String name, AiContext ctx) {
        AiContext effective = ObjectUtils.getIfNull(ctx, AiContext::empty);
        ToolMeta meta = metaMap.get(name);
        boolean scopeOk = meta == null || isScopeAllowed(meta, buildTags(effective));
        return scopeOk && isKbAllowed(name);
    }

    /**
     * scope 披露判据（披露面 {@link #forContext} 与执行面 {@link #isContextMatched} 共用）。
     *
     * <p>空数组 = <b>谁都不匹配</b>（与 {@code containsAnyPattern([], tags)} 同结论）：两侧同判、
     * 不存在"披露不出去却在执行时放行"的分叉；启动期另有 {@link #assertDisclosureConsistency}
     * 把空 scope 直接判成启动失败。
     */
    private static boolean isScopeAllowed(ToolMeta meta, Set<String> tags) {
        String[] patterns = meta.getScopePatterns();
        return ArrayUtils.isNotEmpty(patterns) && containsAnyPattern(patterns, tags);
    }

    public ToolMeta getMeta(String name) {
        return metaMap.get(name);
    }

    /**
     * 风险等级（HITL 判定用）。未注册的工具按 READ 处理——与
     * {@code @ToolRisk} 的默认值一致，不因缺元数据而把工具变成"需要人审"。
     */
    public ToolMeta.RiskLevel riskOf(String name) {
        ToolMeta meta = metaMap.get(name);
        return meta == null ? ToolMeta.RiskLevel.READ
                : ObjectUtils.getIfNull(meta.getRiskLevel(), ToolMeta.RiskLevel.READ);
    }

    /**
     * 执行通道（挂起判定用）。未注册的工具按 BACKEND 处理，即回落官方默认执行——
     * 挂起只对<b>已显式声明</b>的通道生效，避免元数据缺失导致工具"卡住不执行"。
     */
    public ToolMeta.Channel channelOf(String name) {
        ToolMeta meta = metaMap.get(name);
        return meta == null ? ToolMeta.Channel.BACKEND
                : ObjectUtils.getIfNull(meta.getChannel(), ToolMeta.Channel.BACKEND);
    }

    /**
     * 执行类别（批策略判定用）。未登记/未声明类别一律返回 null ——
     * 停走只对<b>显式声明</b>的 W/J/P 生效，缺元数据不会让普通工具把整批停掉。
     */
    public ToolMeta.Category categoryOf(String name) {
        ToolMeta meta = metaMap.get(name);
        return meta == null ? null : meta.getCategory();
    }

    private Set<String> buildTags(AiContext ctx) {
        Set<String> tags = new HashSet<>();
        tags.add("*");
        if (StringUtils.isNotBlank(ctx.getPage())) {
            tags.add("page:" + ctx.getPage());
        }
        if (ctx.getTaskType() != null) {
            tags.add("task:*");
            tags.add("task:" + ctx.getTaskType());
            if (ctx.getStep() != null) {
                tags.add("task:" + ctx.getTaskType() + "/" + ctx.getStep());
            }
        }
        if (hasUiRegions(ctx)) {
            tags.add("ui:on");
        }
        return tags;
    }

    /**
     * 批 A（D8-①）：{@code ui:on} 标签的唯一判据 —— 本页是否有已注册的 AI 区域。
     *
     * <p>
     * 语义（前后端同口径）：只有<b>有限数值 {@code > 0}</b> 才视为有 UI；{@code extra.uiRegionCount}
     * 缺失、{@code null}、非数字、NaN/Infinity、{@code <= 0} 一律不产标签。
     *
     * <p>
     * 该标签只用于<b>收窄</b>披露面，永远不能用于授权：伪造 {@code uiRegionCount} 最多让工具
     * 消失，换不来任何未披露的工具（执行兜底 {@link #isContextMatched} 用同一份判定）。
     */
    private static boolean hasUiRegions(AiContext ctx) {
        if (ctx == null || ctx.getExtra() == null) {
            return false;
        }
        Object raw = ctx.getExtra().get("uiRegionCount");
        if (!(raw instanceof Number number)) {
            return false;
        }
        double value = number.doubleValue();
        return Double.isFinite(value) && value > 0d;
    }

    private static boolean containsAnyPattern(String[] patterns, Set<String> tags) {
        return CollectionUtils.containsAny(tags, Arrays.asList(patterns));
    }
}
