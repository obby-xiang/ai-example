package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.context.ContextEstimator;
import com.example.configmgr.common.GraphemeText;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * 工具结果回填模型的裁剪器；预算来自 {@code app.ai.result-budget.model.*}。
 *
 * <h2>两条通道分离，但截断判定同源</h2>
 * <ul>
 * <li><b>给模型看的</b>：{@code role:tool} 消息的 {@code responseData} —— 经本类裁剪；
 * 调用点只有两处：{@code gate/SpToolCallingManager}（本轮循环内回填）与
 * {@code run/RecoveryCoordinator}（续跑重建历史时按台账 {@code resultText} 重建），
 * 两处同源，不会出现"续跑后的历史比首轮长/短"的口径分叉；</li>
 * <li><b>给前端看的</b>：SSE {@code tool_result} 帧与 Redis 台账的 {@code resultText} ——
 * 帧里的 {@code result} 仍是<b>全文</b>；但帧必须能回答"模型看到的是不是全文"，
 * 故 {@code SseChatEmitter} 用<b>同一个本类实例/同一份判定</b>在帧上挂同一套截断字段
 * （{@link TruncationContract}）—— 模型侧 {@code truncated=true} 时帧侧绝不为 false。</li>
 * </ul>
 *
 * <h2>预算分档（{@code app.ai.result-budget.model.*}）</h2>
 * 具名工具走 {@code default-max-chars}（20000）；{@code per-tool} 逐工具覆盖；
 * <b>拿不到工具名/未知工具</b>走 {@code fallback-max-chars}（8000 兜底档）。
 * 行数上限 200 仍然先行施加（JSON 转义形态的 {@code \n} 也计行）。
 *
 * <h2>截断必须可被模型看见，且不破坏结构</h2>
 * <ul>
 * <li>普通文本：头部保留 + <b>截断标记</b>（{@link #TRUNCATION_MARKER}），
 * <b>标记长度计入预算</b>（返回总长 ≤ 上限；上限小到装不下正文时只给标记，绝不静默丢弃）；</li>
 * <li>结构化结果（JSON）：<b>绝不按字符切</b>（切完就是非法 JSON，下游整段丢失），
 * 改为整体标记成一份合法 JSON（{@link TruncationContract#jsonMarker}，含 {@code preview} 头部分片）。</li>
 * </ul>
 *
 * <h2>未实现</h2>
 * 超大结果的 <b>spill</b>（模型只拿 handle + 预览，正文落对象存储/本地文件，模型按需分段取回）
 * 与 <b>SSE 帧分片/续帧协议</b>不在本期范围：前者要新存储面与工具协议扩展，后者要前后端同时改
 * 帧消费逻辑，工作量均超出"双通道对齐"本身。本类与 {@code FrameSizeLimiter} 已把"截断"表达成
 * 可替换的决策（{@link Truncation}）与统一字段，后续接 spill 时只需把 {@code text} 换成 handle 引用。
 */
@Component
public class ToolResultLimiter {

    /**
     * 截断标记的固定前缀（测试与排障据此识别，勿改）。
     */
    public static final String TRUNCATION_MARKER = "\n…[结果已截断：";

    /**
     * 人读说明的固定前缀（{@code notice} 与标记正文同一句话）。
     */
    private static final String NOTICE_PREFIX = "结果已截断：";

    private final AiProperties properties;

    /**
     * 已注册工具目录（判"未知工具"用；null = 无注册表，按"具名即已知"处理）。
     *
     * <p>为什么需要它：{@code per-tool} 是显式清单，未列出的工具默认按 20000 处理；
     * 但"具名却从未注册"（历史重放里已被删除的工具）应当收回兜底档 8000 —— 这类结果
     * 通常不是当前工具集的产物，放大它只增加上下文风险。
     *
     * <p><b>为什么延迟取（不是构造器直注入）</b>：{@link ToolRegistry} 在全部单例实例化完成后、
     * Web 服务启动前逐个 {@code getBean} 扫描工具 bean，而工具 bean（如 {@code KbTools}）依赖本类 ——
     * 构造期直注入仍会把这条链闭成环（Registry → KbTools → Limiter → Registry），让容器
     * 在刷新前就无法完成依赖创建。延迟到判档时再取可保持依赖方向单向，且不影响刷新后的
     * 统一扫描、注册及披露一致性校验。
     */
    private final Supplier<ToolRegistry> toolRegistrySupplier;

    /**
     * 无注册表装配（单测/非 Spring）：具名工具一律按默认档。
     */
    public ToolResultLimiter(AiProperties properties) {
        this(properties, (ToolRegistry) null);
    }

    public ToolResultLimiter(AiProperties properties, ToolRegistry toolRegistry) {
        this.properties = properties;
        this.toolRegistrySupplier = () -> toolRegistry;
    }

    @Autowired
    public ToolResultLimiter(AiProperties properties, ObjectProvider<ToolRegistry> toolRegistry) {
        this.properties = properties;
        this.toolRegistrySupplier = toolRegistry::getIfAvailable;
    }

    /**
     * 一次截断判定的完整结果（统一字段契约；帧侧同名复用）。
     *
     * @param truncated     是否截断
     * @param strategy      {@link TruncationContract#STRATEGY_HEAD} 等（未截断为 null）
     * @param originalChars 截断前字符数
     * @param returnedChars 截断后返回的字符数
     * @param notice        人读说明（未截断为 null）
     * @param text          实际返回给模型的文本
     */
    public record Truncation(boolean truncated, String strategy, int originalChars, int returnedChars, String notice,
                             String text) {

        /**
         * 未截断的判定（字段面与截断判定同一套，值为客观事实）。
         */
        public static Truncation untouched(String text) {
            String value = StringUtils.defaultString(text);
            return new Truncation(false, null, StringUtils.length(value), StringUtils.length(value), null, value);
        }
    }

    /**
     * 模型侧的预算快照（行/字符）—— <b>单一事实源</b>仍是 {@code app.ai.result-budget.model.*}，
     * 这里只是把 {@link #forModel} 实际会用到的两个数暴露出来，供"分页类工具"按同一口径
     * 派生页大小（如 {@code kb_read_doc} 的一页必须整页可见，否则截断会丢结构尾巴）。
     *
     * @param maxRows  行数上限（0 = 不限）
     * @param maxChars 字符上限（0 = 不限；已按工具名解析 per-tool/default/fallback 三档）
     */
    public record ModelBudget(int maxRows, int maxChars) {
    }

    /**
     * 按工具名取模型侧预算（判定口径与 {@link #forModel} 逐字一致）。
     */
    public ModelBudget modelBudget(String toolName) {
        AiProperties.ResultBudget.Model model = this.properties.getResultBudget().getModel();
        return new ModelBudget(model.getMaxRows(), maxCharsFor(toolName, model));
    }

    /**
     * 行数口径（与裁剪判定同一实现：真换行与字面 {@code \n} 都算）。
     *
     * <p>公开它是为了让分页类工具能在<b>回填前</b>用同一把尺子复核"这一页塞不塞得下"，
     * 而不是等本类去切。
     */
    public static int rowsOf(String text) {
        return text == null ? 0 : countRows(text);
    }

    /**
     * 剩余窗口（token）折算成<b>字符</b>额度（保守口径）。
     *
     * <p>估算器是"字符 → token"（CJK 1.7 字符/token，其余 4 字符/token）。反算必须取两者中
     * <b>更保守</b>的一侧：{@code tokens × 1.7}。对拉丁文本这会算得比真实容量小（宁可多裁一点，
     * 也不让一个字符计被低估成"装得下"而在下一跳越窗）。
     *
     * @param tokens 剩余窗口（token；{@code <=0} ⇒ 0）
     */
    public static int charsForRemainingTokens(int tokens) {
        if (tokens <= 0) {
            return 0;
        }
        return (int) Math.floor(tokens * ContextEstimator.CJK_CHARS_PER_TOKEN);
    }

    /**
     * 按配置裁剪一份<b>给模型看</b>的工具结果文本。
     *
     * @param toolName 工具名（决定分档；null/空白/未注册 ⇒ 兜底档 8000）
     * @param text     原始结果文本
     */
    public Truncation forModel(String toolName, String text) {
        return forModel(toolName, text, 0);
    }

    /**
     * 按配置<b>且</b>按剩余窗口裁剪一份给模型看的工具结果文本。
     *
     * <h2>为什么要有窗口这一档</h2>
     * 配置档是"单份结果的静态上限"（默认 20000 字符）。它不知道这一轮还剩多少窗口：15000 的模型上
     * 一份 20000 字符的结果自己就把整窗吃掉，而 {@code keep-tool-pairs} 又把最近几对钉住（轮内 L1
     * 清不掉它们）⇒ 下一跳必然撞上游 400。于是模型侧写入口按<b>剩余窗口</b>再收一刀：
     * 取 {@code min(配置档, 剩余窗口)}，两者都保留（配置档仍然是上限，窗口更紧时以窗口为准）。
     *
     * <p>截断字段契约（{@code truncated/strategy/originalChars/returnedChars/notice}）与配置档路径
     * <b>完全同一套</b>：模型因此仍能看见"这份结果不是全部"；帧/台账里的全文不受影响。
     *
     * @param remainingChars 剩余窗口折算的字符额度（{@code <=0} = 没有窗口信息 ⇒ 只按配置档）
     */
    public Truncation forModel(String toolName, String text, int remainingChars) {
        if (StringUtils.isEmpty(text)) {
            return Truncation.untouched(text);
        }
        AiProperties.ResultBudget.Model model = this.properties.getResultBudget().getModel();
        int maxRows = model.getMaxRows();
        int maxChars = maxCharsFor(toolName, model);
        if (remainingChars > 0) {
            maxChars = maxChars <= 0 ? remainingChars : Math.min(maxChars, remainingChars);
        }
        int originalChars = StringUtils.length(text);
        if (TruncationContract.looksStructured(text)) {
            if (maxChars <= 0 || originalChars <= maxChars) {
                return Truncation.untouched(text);
            }
            return structured(text, maxChars);
        }
        return truncatePlainText(text, originalChars, maxRows, maxChars);
    }

    private Truncation truncatePlainText(String text, int originalChars, int maxRows, int maxChars) {
        int totalRows = countRows(text);
        boolean rowsCut = maxRows > 0 && totalRows > maxRows;
        String kept = rowsCut ? firstRows(text, maxRows) : text;
        boolean charsCut = maxChars > 0 && StringUtils.length(kept) > maxChars;
        if (!rowsCut && !charsCut) {
            return Truncation.untouched(text);
        }
        if (maxChars <= 0) {
            String notice = notice(originalChars, totalRows, StringUtils.length(kept), maxRows, 0, rowsCut);
            String visited = kept + marker(notice);
            return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                    StringUtils.length(visited), notice, visited);
        }
        String notice = notice(originalChars, totalRows, StringUtils.length(kept), maxRows, maxChars, rowsCut);
        String marker = marker(notice);
        if (StringUtils.length(marker) > maxChars) {
            return markerOnlyTruncation(originalChars, maxChars);
        }
        kept = cutChars(kept, maxChars - StringUtils.length(marker));
        notice = notice(originalChars, totalRows, StringUtils.length(kept), maxRows, maxChars, rowsCut);
        int second = maxChars - StringUtils.length(marker(notice));
        if (StringUtils.length(kept) > second) {
            kept = cutChars(kept, Math.max(0, second));
            notice = notice(originalChars, totalRows, StringUtils.length(kept), maxRows, maxChars, rowsCut);
        }
        String visited = kept + marker(notice);
        return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                StringUtils.length(visited), notice, visited);
    }

    private Truncation markerOnlyTruncation(int originalChars, int maxChars) {
        String markerOnly = markerOnly(originalChars);
        if (StringUtils.length(markerOnly) > maxChars) {
            String trimmed = cutChars(markerOnly, maxChars);
            return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                    StringUtils.length(trimmed),
                    compactNotice(originalChars, StringUtils.length(trimmed)), trimmed);
        }
        return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                StringUtils.length(markerOnly), compactNotice(originalChars, StringUtils.length(markerOnly)),
                markerOnly);
    }

    /**
     * 是否被裁剪过（判据只认标记，避免"恰好等长"的误判）。
     */
    public boolean isTruncated(String text) {
        return Strings.CS.contains(text, TRUNCATION_MARKER);
    }

    private int maxCharsFor(String toolName, AiProperties.ResultBudget.Model model) {
        if (StringUtils.isBlank(toolName)) {
            return model.getFallbackMaxChars();
        }
        Integer explicit = model.getPerTool() == null ? null : model.getPerTool().get(toolName);
        if (explicit != null) {
            return explicit;
        }
        ToolRegistry registry = this.toolRegistrySupplier.get();
        if (registry != null && registry.getMeta(toolName) == null) {
            return model.getFallbackMaxChars();
        }
        return model.getDefaultMaxChars();
    }

    /**
     * 结构化结果的整体标记（<b>不</b>按字符切 JSON）。
     *
     * <p>标记本身是合法 JSON；{@code preview} 是原文的头部分片（普通字符串字段，转义由
     * Jackson 负责），既让模型能判读"这大概是什么"，又不产生半截 JSON。
     */
    private static Truncation structured(String text, int maxChars) {
        int originalChars = StringUtils.length(text);
        String notice = "结构化结果（JSON）超限：原 " + originalChars + " 字符 > 上限 " + maxChars
                + " 字符，未做字符截断（截断会产生非法 JSON）；已整体标记并保留头部预览，"
                + "完整结果见本轮工具调用记录；非 KB 结果可用 read_tool_result 按 toolCallId+offset 有界回读。如需更多细节，请缩小查询范围或分页获取。";
        String marker = TruncationContract.jsonMarker("", originalChars, notice);
        int previewBudget = maxChars - StringUtils.length(marker);
        String preview = previewBudget > 0 ? cutChars(text, previewBudget) : "";
        for (int i = 0; i < 4; i++) {
            marker = TruncationContract.jsonMarker(preview, originalChars, notice);
            if (StringUtils.length(marker) <= maxChars) {
                return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                        StringUtils.length(marker), notice, marker);
            }
            int over = StringUtils.length(marker) - maxChars;
            preview = cutChars(preview, Math.max(0, StringUtils.length(preview) - over));
        }
        marker = TruncationContract.jsonMarker(preview, originalChars, notice);
        if (StringUtils.length(marker) <= maxChars) {
            return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                    StringUtils.length(marker), notice, marker);
        }
        // I7：额度连"完整契约标记"都装不下 ⇒ 逐级退让，但<b>每一步仍是合法 JSON</b>
        // （绝不按字符切 JSON）。顺序：短说明 → 只留 truncated/originalChars → {"truncated":true} → {}。
        // N2：这一档的说明<b>不写"返回 N 字符"</b>（jsonMarker 里的 returnedChars 才是唯一口径），
        // 否则说明与 returnedChars 会互相矛盾（标记长度随说明长度变化，凑不出稳定值）。
        notice = lengthFreeNotice(originalChars);
        String compactMarker = TruncationContract.jsonMarker("", originalChars, notice);
        if (StringUtils.length(compactMarker) <= maxChars) {
            return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                    StringUtils.length(compactMarker), notice, compactMarker);
        }
        for (String candidate : new String[]{"{\"truncated\":true,\"originalChars\":" + originalChars + "}",
                "{\"truncated\":true}", "{}"}) {
            if (StringUtils.length(candidate) <= maxChars) {
                return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars,
                        StringUtils.length(candidate), notice, candidate);
            }
        }
        // 额度小到连 {} 都放不下：给空串（不给半截 JSON —— 半截 JSON 会被下游整段丢弃）
        return new Truncation(true, TruncationContract.STRATEGY_HEAD, originalChars, 0, notice, "");
    }

    /**
     * "只留标记"形态（N2）：说明里的返回量 = 标记自身长度，用<b>不动点</b>迭代到一致
     * （长度数字的位数会改变标记长度，所以一次算不准）。
     */
    private static String markerOnly(int originalChars) {
        String candidate = marker(compactNotice(originalChars, 0));
        for (int i = 0; i < 5; i++) {
            int length = StringUtils.length(candidate);
            String next = marker(compactNotice(originalChars, length));
            candidate = next;
            if (StringUtils.length(next) == length) {
                break;
            }
        }
        return candidate;
    }

    /**
     * 不带"返回 N 字符"的短说明（N2：结构化退让档用；避免与 returnedChars 打架）。
     */
    private static String lengthFreeNotice(int originalChars) {
        return NOTICE_PREFIX + "原 " + originalChars + " 字符（完整结果见本轮工具调用记录；非 KB 结果可用 read_tool_result 按 toolCallId+offset 有界回读）";
    }

    /**
     * 短说明（完整说明装不下时的退让档；仍以 {@link #NOTICE_PREFIX} 开头，标记可被识别）。
     */
    private static String compactNotice(int originalChars, int returnedChars) {
        return NOTICE_PREFIX + "原 " + originalChars + " 字符，返回 " + returnedChars + " 字符（完整结果见本轮工具调用记录；非 KB 结果可用 read_tool_result 按 toolCallId+offset 有界回读）";
    }

    private static String marker(String notice) {
        String body = Strings.CS.removeStart(notice, NOTICE_PREFIX);
        return TRUNCATION_MARKER + body + "]";
    }

    private static String notice(int originalChars, int totalRows, int returnedChars, int maxRows, int maxChars,
                                 boolean rowsCut) {
        String keptDescription = rowsCut ? "仅前 " + maxRows + " 行" : "共 " + totalRows + " 行";
        return NOTICE_PREFIX + "原 " + totalRows + " 行 / " + originalChars + " 字符，" + keptDescription + "，返回 " + returnedChars
                + " 字符（上限：" + (maxRows > 0 ? maxRows + " 行" : "行数不限") + " / "
                + (maxChars > 0 ? maxChars + " 字符" : "字符不限") + "；strategy="
                + TruncationContract.STRATEGY_HEAD + "）。完整结果见本轮工具调用记录；非 KB 结果可用 read_tool_result 按 toolCallId+offset 有界回读（台账为全文）；"
                + "如需更多细节，请缩小查询范围或分页获取。";
    }

    /**
     * 行数 = 换行符数 + 1。
     *
     * <p>
     * <b>两种换行形态都要数</b>：后端工具（当前端）的结果文本经官方
     * {@code DefaultToolCallResultConverter} 序列化，换行在字符串里成了**字面两字符** {@code \n}
     * （实测：{@code list_config_defs} 的 15 行结果在回填消息里是
     * {@code "- CONFIG_CODE…\\n- DOC_TYPE…"}，直接数 {@code '\n'} 会得到"1 行"，
     * 行数上限形同虚设）。既然"行"的语义就是"分隔的行"，两种形态一并计。
     */
    private static int countRows(String text) {
        return 1 + StringUtils.countMatches(text, '\n') + StringUtils.countMatches(text, "\\n");
    }

    /**
     * 前 rows 行（在"\n"字符或字面 "\n" 两字符处切开）。
     */
    private static String firstRows(String text, int rows) {
        int seen = 0;
        for (int i = 0; i < StringUtils.length(text); i++) {
            if (text.charAt(i) == '\n') {
                seen++;
            } else if (text.charAt(i) == '\\' && i + 1 < StringUtils.length(text)
                    && text.charAt(i + 1) == 'n') {
                seen++;
                i++;
            }
            if (seen == rows) {
                return text.substring(0, i + 1);
            }
        }
        return text;
    }

    /**
     * 按字符截断到 budget（不切断代理对与字素簇，返回值长度 ≤ budget）。
     */
    private static String cutChars(String text, int budget) {
        if (text == null || budget <= 0) {
            return "";
        }
        if (StringUtils.length(text) <= budget) {
            return text;
        }
        return text.substring(0, GraphemeText.precedingBoundary(text, budget));
    }

}
