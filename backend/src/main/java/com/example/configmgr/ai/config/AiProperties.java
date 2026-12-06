package com.example.configmgr.ai.config;

import com.example.configmgr.common.sse.SseWriteBudget;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI Runtime 运行参数（规格书 S4.2 §4 配置键表，逐键对应）。
 *
 * <p>
 * <b>唯一绑定</b>：{@code app.ai} 前缀只由本类绑定。基座那套
 * {@code AppProperties.Ai}（max-iterations / session-ttl-minutes / hitl-timeout-minutes /
 * thinking-disabled）已删除：{@code thinking-disabled} 在新运行时不再生效；仅 env 种子目标通过
 * {@code seedRequestExtraBody} 显式设置 {@code thinking.type=enabled}，不全局发送该扩展，
 * {@code max-iterations} 由官方循环的退出条件取代，
 * 两个 ttl/timeout 键则被本类的 Duration 形态取代。
 *
 * <p>
 * 模型侧参数不在这里，走官方 {@code spring.ai.openai.*}（DC-01 全配置化）。
 */
@Getter
@Setter
@ToString
@Slf4j
@ConfigurationProperties(prefix = "app.ai")
public class AiProperties {

    public static final Duration SESSION_ACTIVITY_TTL = Duration.ofHours(24);

    /**
     * 会话记忆滑动 TTL（写入刷新；默认 24h）。
     *
     * <p>滑动续期 = 活跃即续；目标为最后真实用户活动起 24 小时。{@link #effectiveSessionTtl}
     * 把所有配置值统一压到 {@link #SESSION_ACTIVITY_TTL}（24h）以内，不存在更长的会话键期限。
     * run 级外置键（快照/待决/台账/帧/序号/心跳）的 TTL 同取本值且每次写/心跳都整额续期。
     */
    private Duration sessionTtl = Duration.ofHours(24);

    public static Duration effectiveSessionTtl(Duration configured) {
        if (configured == null || configured.isZero() || configured.isNegative()) {
            throw new IllegalStateException("app.ai.session-ttl must be > 0 (current = " + configured + ")");
        }
        return configured.compareTo(SESSION_ACTIVITY_TTL) > 0 ? SESSION_ACTIVITY_TTL : configured;
    }

    public Duration getEffectiveSessionTtl() {
        return effectiveSessionTtl(this.sessionTtl);
    }

    public static Duration effectiveModelsCacheTtl(Duration configured) {
        if (configured == null || configured.isZero() || configured.isNegative()) {
            throw new IllegalStateException("app.ai.config.models-cache-ttl must be > 0 (current = " + configured + ")");
        }
        return configured;
    }

    private Memory memory = new Memory();

    private Suspend suspend = new Suspend();

    private Hitl hitl = new Hitl();

    private Resilience resilience = new Resilience();

    private Session session = new Session();

    private Sse sse = new Sse();

    private Resume resume = new Resume();

    /**
     * 人工等待 <b>park</b>（等人/等前端时不驻留线程）。
     */
    private Park park = new Park();

    private Tool tool = new Tool();

    private ResultBudget resultBudget = new ResultBudget();

    /**
     * Redis 事件日志/轮次索引的<b>容量治理</b>（Redis 容量专项 A；{@code app.ai.stream.*}）。
     */
    private Stream stream = new Stream();

    private Lease lease = new Lease();

    private Lock lock = new Lock();

    private Input input = new Input();

    private Config config = new Config();

    /**
     * 表格工具治理开关（AI 表格工具治理方案 2026-10-22 §2；消费方 = {@code SheetSwitches}）。
     *
     * <p>四个键的唯一事实源就在这里：{@code application.yml} 只写注释、不写值（7 键显化纪律）。
     */
    private Sheet sheet = new Sheet();

    private Context context = new Context();

    private Kb kb = new Kb();

    /**
     * 模型配置的读写开关（模型配置专项批①；设计稿 §3.3 / §3.4 / §3.5）。
     *
     * <p>
     * 批①：{@link #seedForce}（strict seed 的显式运维逃生门）与 {@link #reloadInterval}
     * （读路径版本比对的最小间隔）。批②：{@link #allowPrivateEndpoints}（URL 闸的私网开关）、
     * {@link #probeTimeout}（{@code /test} 与拉取模型的超时）、{@link #modelsCacheTtl}（远端模型清单缓存）。
     */
    @Getter
    @Setter
    @ToString
    public static class Config {

        /**
         * 强制重灌 env 种子（默认 false = strict seed：只允许后增列仍为 NULL 的旧模型 extra-only 回填）。
         *
         * <p>
         * 非 NULL（含空对象）视为用户配置，不得覆盖；extra-only 不改 provider、enabled/default 或其他模型字段。
         * 需要完整重灌时显式打开本键并重启 —— 动作本身就是"我知道会覆盖 seed 行"。
         */
        private boolean seedForce = false;

        /**
         * env 种子模型的目标级请求扩展（JSON 对象字符串；{@code null}/空白 = 不追加）。
         *
         * <p>只写入 env 种子模型，不是全局 OpenAI options，也不覆盖其他 provider/model 的配置。
         */
        private String seedRequestExtraBody;

        /**
         * 读路径版本比对的最小间隔（缺省 1s）。
         *
         * <p>
         * 稳态 = 至多 1 次 DB 主键版本比对/秒/实例，<b>不</b>在 chat 热路径上逐轮打表。
         * 设为 0 时每次取用都核对版本。
         */
        private Duration reloadInterval = Duration.ofSeconds(1);

        /**
         * 是否允许把 provider 指向私网/回环地址（默认 <b>false</b>；设计稿 §3.5 URL 闸）。
         *
         * <p>
         * 默认关 = SSRF 面默认关闭：写路径只接受"解析得到公网地址"的 http/https 绝对 URL。
         * 打开它只该发生在两种场景：① E2E/CI 用 {@code http://127.0.0.1:18399} 的桩；② 内网自建的
         * OpenAI 兼容网关。打开等于"允许应用去打内网"，是取舍不是根治（设计稿 §9 最后一条）。
         *
         * <p>
         * <b>种子路径不受本开关约束</b>：env 是受信来源（运维已经在进程环境里写了这个地址），
         * {@code key_ref=ENV} 的种子行探活/拉模型按受信处理 —— 否则 CI 的桩端点会被自己的闸拦掉。
         */
        private boolean allowPrivateEndpoints = false;

        /**
         * {@code /test} 与 {@code /models/fetch} 的单次上游超时（缺省 5s；设计稿 §3.5）。
         *
         * <p>
         * 这两个动作是<b>人点按钮</b>等结果的同步操作，不能按聊天那套 30s/90s 的韧性预算取值；
         * 5s 覆盖"跨公网握手 + /models 列表返回"的常见耗时，超时即给 {@code UNREACHABLE}
         * （"网络不可达/超时"），不无限等。单测把它调到 150ms 以确定性触发超时档。
         */
        private Duration probeTimeout = Duration.ofSeconds(5);

        /**
         * 远端模型清单的缓存 TTL（缺省 10min；设计稿 §3.1「不建表的东西」）。
         *
         * <p>
         * 缓存键 {@code ai:cfg:models:<providerId>}，只缓存"上游实际返回的 id 列表"，<b>不</b>缓存
         * allowlist（allowlist 在 {@code ai_model} 表里）。Redis 不可用 ⇒ 每次真拉（不降级到"假装成功"）。
         */
        private Duration modelsCacheTtl = Duration.ofMinutes(10);
    }

    /**
     * 表格工具治理开关（AI 表格工具治理方案 2026-10-22 §2.1；四键，值唯一事实源 = 本类）。
     *
     * <p>
     * 生效点<b>只有一个</b>：{@code ToolRegistry} 的披露谓词（{@code forContext} 与
     * {@code matchesContext} 共用同一判定，不新增第四道防线）。关闸的语义是"工具不披露"
     * （模型看不见），不是"调用了再拒"；旧缓存调用由执行前复查拦下并回 {@code SHEET_DISABLED}。
     *
     * <p>
     * 两个上界键<b>只能收紧、不能放大</b>：值大于前端硬顶时按硬顶计
     * （有效值 = {@code min(本键, 硬顶)}，由 {@code SheetSwitches} 收敛并经 {@code /health.sheet}
     * 下发前端）—— 硬顶是 R3 的物理边界，不随配置漂移。
     */
    @Getter
    @Setter
    @ToString
    public static class Sheet {

        /**
         * 表格读侧总闸（缺省 <b>true</b>）。
         *
         * <p>覆盖 5 个纯读工具（{@code read_sheet_summary} / {@code aggregate_sheet} /
         * {@code inspect_columns} / {@code review_cells} / {@code find_rows}）。缺省 true = 允许把
         * ≤20 行投影采样送进模型（D2 授权见 {@code docs/evidence} 的授权件）。关掉 = 这 5 个工具
         * 退出披露面，模型看不到也不会被调用；不是"调用了再拒"。
         *
         * <p><b>{@code normalize_column} 不单独归本键</b>：它有 write 档，按"读闸 AND 写闸"披露
         * （见 {@link #writeEnabled}）。改本键需<b>重启</b>（进程内一次绑定，与
         * {@code app.ai.config.seed-force} 同口径）。
         */
        private boolean readEnabled = true;

        /**
         * 表格写侧总闸（缺省 <b>false</b>）。
         *
         * <p>覆盖 {@code replace_values} / {@code update_rows} / {@code undo_last_sheet_edit} 与
         * {@code normalize_column} 的<b>两档</b>。缺省 false：写会改用户眼前的表格，默认必须由管理员
         * 显式打开（与"模型配置写端点默认禁私网""AI 可用性动态判空"同姿态 —— 改状态的通道默认关）。
         * 关掉时这 4 个工具不披露；模型若凭旧缓存调用，回执码 {@code SHEET_DISABLED}
         * （不是 {@code SCOPE_VIOLATION}：那会让用户以为是自己点错了页面）。
         *
         * <p><b>{@code normalize_column} 的双闸规则 = readEnabled AND writeEnabled</b>：它的
         * {@code commit=false} 档虽是只读建议，但与 {@code commit=true} <b>同名同形参</b> ⇒ 若按读闸
         * 开放，模型可直接传 {@code commit=true} 绕过写闸。改本键需重启。
         */
        private boolean writeEnabled = false;

        /**
         * 单次采样行数上界（缺省 20 = 硬顶）。
         *
         * <p><b>只能收紧、不能放大</b>：值 &gt; 20 时按 20 计（硬顶是 R3 的物理边界，不随配置漂移）；
         * 有效值 = {@code min(本键, 20)}，经 {@code /health.sheet.sampleMaxRows} 下发前端。
         * 改本键需重启。
         */
        private int sampleMaxRows = 20;

        /**
         * 单次投影列数上界（缺省 5 = 硬顶；同 {@code columnCodes} 的 5 列硬校）。
         *
         * <p><b>只能收紧</b>：值 &gt; 5 时按 5 计；有效值 = {@code min(本键, 5)}，经
         * {@code /health.sheet.projectionMaxColumns} 下发前端。改本键需重启。
         *
         * <p><b>选区路径不适用</b>：用户亲手框选 = 逐次授权（方案 §8 K-11 / §10 O-9），
         * 故本键只约束 {@code columnCodes} 与缺省投影两条路径。
         */
        private int projectionMaxColumns = 5;
    }

    /**
     * 启动期校验 {@code app.ai.sse.write-timeout} 必须为正（2026-10-10 复核 S3-1 收口：守卫对称化）。
     *
     * <p>
     * {@code SseWriteBudget.on} 对<b>非正</b>预算会<b>静默回落</b>缺省 15s：运维显式配
     * {@code write-timeout: 0s}（意图"取消写预算"）或负值/笔误，都不会有任何告警，运行行为与配置文件
     * 不符 —— 而本键的取值论证（{@link Sse#getWriteTimeout()} 与
     * {@link com.example.configmgr.common.sse.SseWriteBudget} 的类注）全是按"真的有一个 15s 预算"
     * 展开的，静默变值等于让配置面说谎。
     *
     * <p>
     * 读的是<b>绑定后</b>的值（绑定先于 {@code @PostConstruct}），与任务通道
     * {@code app.task.sse.write-timeout} 的守卫（{@code com.example.configmgr.config.AppProperties}）
     * 对称：两条通道都是"非正即启动失败"。这里 <b>fail-fast</b>：
     * 本项配错没有"性能降级"这种解释空间，它只会让配置面与运行面说两套话。
     */
    @PostConstruct
    void verifySseWriteTimeout() {
        Duration writeTimeout = this.sse.getWriteTimeout();
        if (writeTimeout == null || writeTimeout.isZero() || writeTimeout.isNegative()) {
            throw new IllegalStateException("app.ai.sse.write-timeout must be > 0 (current = " + writeTimeout
                    + "); zero/negative values silently fall back to SseWriteBudget's 15s default and misrepresent runtime behavior"
                    + "; configure a smaller positive value to tighten write-side release");
        }
    }

    /**
     * 启动期校验 {@code app.ai.session-ttl} 必须为正。
     *
     * <p>
     * transcript（用户展示历史）把它当唯一 TTL：无效时 store 会<b>拒写</b>以杜绝永久键，
     * 若不在启动期失败，表现就是"展示历史整体静默停写"——直到有人发现刷新后历史不回显。
     * 与 {@link #verifySseWriteTimeout()} 同一姿态：这类配置错没有降级解释空间。
     */
    @PostConstruct
    void verifySessionTtl() {
        if (this.sessionTtl == null || this.sessionTtl.isZero() || this.sessionTtl.isNegative()) {
            throw new IllegalStateException("app.ai.session-ttl must be > 0 (current = " + this.sessionTtl
                    + "); transcript uses it as the display-history TTL, and an invalid value rejects writes and silently stops persistence");
        }
    }

    @PostConstruct
    void verifyModelsCacheTtl() {
        effectiveModelsCacheTtl(this.config.getModelsCacheTtl());
    }

    /**
     * 启动期校验 {@code app.ai.resume.zombie-age} 必须 ≥ "配置允许的合法静默 + 余量"（R1-09 / I-1）。
     *
     * <p>
     * 两类合法静默：工具执行上限 {@code app.ai.tool.exec-timeout}（工具跑着时不出业务帧）与
     * 上游事件间静默上限 {@code app.ai.resilience.inter-event-timeout}。僵尸阈值一旦 ≤ 它们，
     * 长工具 / 慢吐字的<b>活轮</b>会被别的实例判死并接管 —— 同一轮执行两遍，且第二遍是新的模型
     * 请求 + 新的工具副作用（{@code toolCallId} 不同，认领去重救不了）。
     *
     * <p>
     * <b>为什么还要求余量</b>（{@code app.ai.resume.zombie-margin}，缺省 60s）：只做到"大于上限"
     * 时，工具刚好跑满上限、上游静默刚到线，调度延迟/边界抖动/跨节点时钟偏差就会把活轮推进判死窗。
     * 余量把"合法静默上界"与"判死阈值"真正分开。出厂 180s = max(120s, 90s) + 60s。
     *
     * <p>
     * <b>两类超时必须 &gt; 0</b>：{@code SpToolCallingManager} 把 {@code exec-timeout <= 0} 解释为
     * "无超时"，此时"合法静默"没有上界，拿它做僵尸基线没有意义。
     *
     * <p>
     * 与 {@link #verifySseWriteTimeout()} 同一姿态：这不是"性能调参"，配错即语义被静默改写，
     * 故 <b>fail-fast</b> 并点名具体键与当前值。
     */
    @PostConstruct
    void verifyZombieAge() {
        Duration zombieAge = this.resume == null ? null : this.resume.getZombieAge();
        Duration margin = this.resume == null ? null : this.resume.getZombieMargin();
        Duration execTimeout = this.tool == null ? null : this.tool.getExecTimeout();
        Duration interEvent = this.resilience == null ? null : this.resilience.getInterEventTimeout();
        if (zombieAge == null || margin == null || execTimeout == null || interEvent == null) {
            throw new IllegalStateException("app.ai.resume.zombie-age / app.ai.resume.zombie-margin / "
                    + "app.ai.tool.exec-timeout / app.ai.resilience.inter-event-timeout: at least one value is missing;"
                    + " the zombie criterion cannot be aligned with legitimate silence");
        }
        if (execTimeout.isZero() || execTimeout.isNegative() || interEvent.isZero() || interEvent.isNegative()) {
            throw new IllegalStateException("app.ai.tool.exec-timeout (current = " + execTimeout
                    + ") and app.ai.resilience.inter-event-timeout (current = " + interEvent
                    + ") must be > 0; zero/negative values mean no timeout and cannot provide a bounded baseline for zombie detection");
        }
        if (margin.isNegative()) {
            throw new IllegalStateException("app.ai.resume.zombie-margin must be >= 0 (current = " + margin
                    + "); a negative margin places the zombie threshold within legitimate silence");
        }
        Duration legalSilence = execTimeout.compareTo(interEvent) >= 0 ? execTimeout : interEvent;
        Duration required = legalSilence.plus(margin);
        if (zombieAge.compareTo(legalSilence) <= 0 || zombieAge.compareTo(required) < 0) {
            throw new IllegalStateException("app.ai.resume.zombie-age (current = " + zombieAge
                    + ") must be >= max(app.ai.tool.exec-timeout = " + execTimeout
                    + ", app.ai.resilience.inter-event-timeout = " + interEvent
                    + ") + app.ai.resume.zombie-margin (current = " + margin + ", i.e. >= " + required
                    + "); otherwise active runs with long tools or slow output may be taken over as zombies and executed twice");
        }
    }

    /**
     * 启动期校验 {@code app.ai.result-budget.*}（G5 双通道对齐批）。
     *
     * <p>
     * 这里的坏值都不是"性能降级"，而是<b>静默关闸或两侧口径分叉</b>：
     * <ul>
     * <li>{@code ui.max-frame-bytes <= 0} ⇒ {@code FrameSizeLimiter} 把 {@code <= 0} 读成"不限制"，
     * 单帧上限静默失效（一个超大 {@code result} 直接压垮订阅者）；</li>
     * <li>{@code callback.max-chars <= 0} ⇒ 回灌端点把每次回灌都"截成空 + 标记"，
     * 前端工具永远拿不到结果（比拒绝更隐蔽）；</li>
     * <li>{@code default-max-chars / fallback-max-chars < 0} ⇒ 负值在裁剪器里等价于"不限制"，
     * 与"0 = 不限制"的显式口径撞车（写错一个符号就把上下文成本控制关掉）；</li>
     * <li>{@code per-tool} 的负值 ⇒ 只影响单个工具，同样会让该工具的结果整段落进模型上下文。</li>
     * </ul>
     * 故启动即失败，并点名具体键与当前值（{@code per-tool} 还点名工具名）。
     */
    @PostConstruct
    void verifyResultBudget() {
        ResultBudget budget = this.resultBudget;
        if (budget == null) {
            throw new IllegalStateException("app.ai.result-budget section is missing (bound as null); tool result budgeting cannot be assembled");
        }
        ResultBudget.Model model = budget.getModel();
        if (model == null) {
            throw new IllegalStateException("app.ai.result-budget.model section is missing (bound as null)");
        }
        if (model.getMaxRows() < 0) {
            throw new IllegalStateException("app.ai.result-budget.model.max-rows must not be negative (current = "
                    + model.getMaxRows() + "); 0 means unlimited, while a negative value silently disables the row limit");
        }
        if (model.getDefaultMaxChars() < 0) {
            throw new IllegalStateException("app.ai.result-budget.model.default-max-chars must not be negative (current = "
                    + model.getDefaultMaxChars() + "); 0 means unlimited, and negative values also disable the limit in the trimmer");
        }
        if (model.getFallbackMaxChars() < 0) {
            throw new IllegalStateException("app.ai.result-budget.model.fallback-max-chars must not be negative (current = "
                    + model.getFallbackMaxChars() + "); 0 means unlimited, and the fallback for unknown tools must not silently disable the limit");
        }
        if (model.getPerTool() != null) {
            for (Map.Entry<String, Integer> entry : model.getPerTool().entrySet()) {
                if (entry.getValue() == null || entry.getValue() < 0) {
                    throw new IllegalStateException("app.ai.result-budget.model.per-tool." + entry.getKey()
                            + " must not be negative (current = " + entry.getValue() + "); 0 means unlimited for this tool");
                }
            }
        }
        ResultBudget.Ui ui = budget.getUi();
        if (ui == null || ui.getMaxFrameBytes() < ResultBudget.Ui.MIN_FRAME_BYTES) {
            // 拆帧专项：低于 1KiB 不是"更省"，而是帧数爆炸（一条正文切成成百上千片）或正文被清空
            // （连最小合法帧外壳都装不下）。故下限与 >0 合并成同一条 fail-fast，并点名下限值。
            throw new IllegalStateException("app.ai.result-budget.ui.max-frame-bytes must be >= "
                    + ResultBudget.Ui.MIN_FRAME_BYTES + " (current = "
                    + (ui == null ? "missing section" : ui.getMaxFrameBytes())
                    + "); zero/negative values silently disable the frame limit, and values below 1KiB split too finely"
                    + " or erase content; delta/reasoning use this frame size while result still uses field-level downsampling");
        }
        ResultBudget.Callback callback = budget.getCallback();
        if (callback == null || callback.getMaxChars() <= 0) {
            throw new IllegalStateException("app.ai.result-budget.callback.max-chars must be > 0 (current = "
                    + (callback == null ? "missing section" : callback.getMaxChars())
                    + "); zero/negative values truncate every frontend callback to empty content");
        }
    }

    /**
     * 启动期校验 {@code app.ai.stream.*}（Redis 容量专项 A；与 {@link #verifyResultBudget()} 同一姿态）。
     *
     * <p>两个键的坏值都<b>不是</b>"性能降级"：
     * <ul>
     * <li>{@code byte-budget < 0}：{@code 0} 才是"关闭字节治理"；负值只会让"预算 ÷ 每条上界"
     * 变成负数、窗口静默落到下限 —— 配置面写"按字节"，运行面永远不按字节；</li>
     * <li>{@code index-prune-interval < 0}：{@code 距上次清理 ≥ 间隔} 恒真 ⇒ 每次恢复扫描都做一次
     * 索引对账轮转，后台扫描退化成持续的全索引遍历。</li>
     * </ul>
     * 故启动即失败并点名键与当前值。
     */
    @PostConstruct
    void verifyStream() {
        Stream stream = this.stream;
        if (stream == null) {
            throw new IllegalStateException("app.ai.stream section is missing (bound as null); event-log capacity controls cannot be assembled");
        }
        if (stream.getByteBudget() < 0L) {
            throw new IllegalStateException("app.ai.stream.byte-budget must not be negative (current = "
                    + stream.getByteBudget() + "); 0 disables byte governance and keeps only the count window; negative values are invalid");
        }
        Duration interval = stream.getIndexPruneInterval();
        if (interval == null || interval.isNegative()) {
            throw new IllegalStateException("app.ai.stream.index-prune-interval must not be negative (current = " + interval
                    + "); a negative interval reconciles the recovery index on every scan, while 0 disables opportunistic cleanup");
        }
    }

    /**
     * 启动期校验 {@code app.ai.context.*}（上下文统计与压缩专项批①；与上面两个守卫同一姿态）。
     *
     * <p>
     * 这里的每个坏值都不是"性能降级"，而是<b>判定被静默改写</b>：
     * <ul>
     * <li>{@code reserve <= 0} ⇒ 触发线与上下文上限重合，输出空间被压缩判定吃掉；</li>
     * <li>{@code l1/l2/l3} 非单调 ⇒ 谱系倒挂（L2 比 L1 先到 = 最轻的一级永远不触发）；</li>
     * <li>{@code chunk-tokens >= reserve} ⇒ 摘要请求自身就可能越窗（批③ 的失败路径）；</li>
     * <li>{@code fuse-threshold <= 0} ⇒ 第一次失败即永久熔断（L2/L3 再也不会尝试）。</li>
     * </ul>
     * 因此启动即失败并点名键与值。
     */
    @PostConstruct
    void verifyContext() {
        Context context = this.context;
        if (context == null) {
            throw new IllegalStateException("app.ai.context section is missing (bound as null); context metering cannot be assembled");
        }
        if (context.getReserveTokens() <= 0) {
            throw new IllegalStateException("app.ai.context.reserve-tokens must be > 0 (current = "
                    + context.getReserveTokens() + "); a zero reserve aligns the trigger with the context limit"
                    + " and leaves no output space after compaction");
        }
        checkPercent("l1-percent", context.getL1Percent());
        checkPercent("l2-percent", context.getL2Percent());
        checkPercent("l3-percent", context.getL3Percent());
        checkPercent("hysteresis-percent", context.getHysteresisPercent());
        if (!(context.getL1Percent() < context.getL2Percent() && context.getL2Percent() < context.getL3Percent())) {
            throw new IllegalStateException("app.ai.context l1/l2/l3-percent must be strictly increasing (current = "
                    + context.getL1Percent() + "/" + context.getL2Percent() + "/" + context.getL3Percent()
                    + "); inverted thresholds break the level progression and can prevent lighter levels from triggering");
        }
        if (context.getHysteresisPercent() > context.getL1Percent()) {
            throw new IllegalStateException("app.ai.context.hysteresis-percent (" + context.getHysteresisPercent()
                    + ") must not exceed l1-percent (" + context.getL1Percent()
                    + "); otherwise compaction immediately satisfies the trigger again and causes oscillation");
        }
        if (context.getKeepToolPairs() < 0 || context.getKeepRecentTurns() < 0) {
            throw new IllegalStateException("app.ai.context.keep-tool-pairs / keep-recent-turns must not be negative (current = "
                    + context.getKeepToolPairs() + " / " + context.getKeepRecentTurns() + ")");
        }
        verifyContextSummary(context);
    }

    private void verifyContextSummary(Context context) {
        if (context.getChunkTokens() <= 0) {
            throw new IllegalStateException("app.ai.context.chunk-tokens must be > 0 (current = " + context.getChunkTokens()
                    + "); zero-sized summary chunks cause unbounded recursion");
        }
        if (context.getChunkTokens() >= context.getReserveTokens()) {
            // M-1 收口：类注与 NUMSPEC 都承诺"分块 < 预留"，无闸则承诺与实现不一致。
            // 摘要本身也是一次模型请求：分块 ≥ 预留时，摘要请求会挤掉输出空间（越窗 ⇒ 失败 ⇒ 熔断）。
            throw new IllegalStateException("app.ai.context.chunk-tokens (" + context.getChunkTokens()
                    + ") must be smaller than reserve-tokens (" + context.getReserveTokens()
                    + "); summary input chunks must not consume the output reserve and overflow the context window");
        }
        if (context.getSummaryTimeout() == null || context.getSummaryTimeout().isZero()
                || context.getSummaryTimeout().isNegative()) {
            throw new IllegalStateException("app.ai.context.summary-timeout must be > 0 (current = "
                    + context.getSummaryTimeout() + "); zero/negative values disable summary timeouts and starve the circuit-breaker criterion");
        }
        if (context.getFuseThreshold() <= 0) {
            throw new IllegalStateException("app.ai.context.fuse-threshold must be > 0 (current = " + context.getFuseThreshold()
                    + "); 0 opens the circuit on the first failure and prevents all later L2/L3 attempts");
        }
        if (context.getFuseCooldown() == null || context.getFuseCooldown().isZero()
                || context.getFuseCooldown().isNegative()) {
            throw new IllegalStateException("app.ai.context.fuse-cooldown must be > 0 (current = " + context.getFuseCooldown()
                    + "); a zero cooldown keeps the circuit half-open and defeats the breaker");
        }
    }

    /**
     * 启动期校验 {@code app.ai.memory.*}（记忆窗口批；与 {@link #verifyContext()} 同一姿态）。
     *
     * <p>
     * 这里的每个坏值都不是"性能降级"，而是<b>窗口判定被静默改写</b>：
     * <ul>
     * <li>{@code min-messages > max-messages} ⇒ 两套兜底互相打穿：上限想裁到 40、下限要求留 60，
     * 结果是"配了上限但永远不生效"；</li>
     * <li>{@code token-budget < 0} ⇒ 每一轮都判"越线"，历史被钉死在最近几条上；</li>
     * <li>{@code min-messages <= 0} ⇒ 没有下限，预算可以把窗口压到只剩最后一个 turn（失忆）。</li>
     * </ul>
     * {@code token-budget = 0} 是<b>合法</b>的逃生门：关闭预算、只按条数（回到记忆窗口批之前的语义）。
     */
    @PostConstruct
    void verifyMemory() {
        Memory memory = this.memory;
        if (memory == null) {
            throw new IllegalStateException("app.ai.memory section is missing (bound as null); the memory window cannot be assembled");
        }
        if (memory.getTokenBudget() < 0) {
            throw new IllegalStateException("app.ai.memory.token-budget must not be negative (current = " + memory.getTokenBudget()
                    + "); 0 disables the token budget and uses only message counts, while negative values exceed the budget on every turn");
        }
        if (memory.getMinMessages() <= 0) {
            throw new IllegalStateException("app.ai.memory.min-messages must be > 0 (current = " + memory.getMinMessages()
                    + "); a zero lower bound lets the budget reduce the window to only the last turn");
        }
        if (memory.getMaxMessages() <= 0) {
            throw new IllegalStateException("app.ai.memory.max-messages must be > 0 (current = " + memory.getMaxMessages()
                    + "); a zero message limit leaves the standard window empty");
        }
        if (memory.getMinMessages() > memory.getMaxMessages()) {
            throw new IllegalStateException("app.ai.memory.min-messages (" + memory.getMinMessages()
                    + ") must not exceed max-messages (" + memory.getMaxMessages()
                    + "); conflicting bounds disable the upper limit and leave only the token budget");
        }
        if (memory.getMinMessages() == memory.getMaxMessages()) {
            // A4：默认 min = max = 40 不是坏配置（条数钉死是明确口径），但必须诚实告知它的实际语义：
            // token 预算只能推动工具结果清理（ContextCompactor 的 L1），按 turn 整轮淘汰不可达。
            // 不在这里擅自降低下限（那会改变用户可见工作上下文的轮数，属另一批的展示历史分离）。
            log.warn("app.ai.memory.min-messages == max-messages ({}): message count is pinned, so the token budget can only reach"
                    + " tool-result cleanup (ContextCompactor L1) and whole-turn eviction is unreachable; set min-messages below"
                    + " max-messages to enable turn trimming", memory.getMinMessages());
        }
    }

    private static void checkPercent(String key, int value) {
        if (value < 0 || value > 100) {
            throw new IllegalStateException("app.ai.context." + key + " must be within 0-100 (current = " + value + ")");
        }
    }

    /**
     * 启动期校验 {@code app.ai.sheet.*}（AI 表格工具治理批；与 {@link #verifyResultBudget()} 同一姿态）。
     *
     * <p>
     * 两个上界键的坏值都不是"性能降级"，而是<b>闸门被静默改写</b>：
     * <ul>
     * <li>{@code sample-max-rows <= 0} ⇒ 采样行数上界为 0，{@code capSheetResult} 的
     * {@code Math.max(1, …)} 会把它救成 1 行 —— 配置面写"0 = 不采样"，运行面却仍回 1 行，
     * 两个口径对不上；</li>
     * <li>{@code projection-max-columns <= 0} ⇒ 同上，投影列被救成 1 列，读侧"缺省投影 = 主键列 +
     * 前 4 列"的承诺与实发列数不符。</li>
     * </ul>
     * 故启动即失败并点名键与当前值（与 {@code verifyMemory} 的 {@code min-messages} 同类判据）。
     *
     * <p>
     * <b>大于硬顶不是坏值</b>：口径是"只能收紧、不能放大"（§2.1 / S-04）——
     * 值 &gt; 20 / 5 时按硬顶计（由 {@code SheetSwitches} 收敛并在 {@code /health.sheet} 回显有效值），
     * 不在这里拒绝。理由是"配大了"不会造成静默错误，只会被收敛；拒绝反而会让一次笔误把服务挡在门外。
     */
    @PostConstruct
    void verifySheet() {
        Sheet sheet = this.sheet;
        if (sheet == null) {
            throw new IllegalStateException("app.ai.sheet section is missing (bound as null); sheet tool switches cannot be assembled");
        }
        if (sheet.getSampleMaxRows() <= 0) {
            throw new IllegalStateException("app.ai.sheet.sample-max-rows must be > 0 (current = "
                    + sheet.getSampleMaxRows() + "); zero/negative values are silently converted to one row by capSheetResult,"
                    + " which misrepresents runtime behavior; configure a positive value in 1..20");
        }
        if (sheet.getProjectionMaxColumns() <= 0) {
            throw new IllegalStateException("app.ai.sheet.projection-max-columns must be > 0 (current = "
                    + sheet.getProjectionMaxColumns() + "); zero/negative values are silently converted to one column,"
                    + " violating the default projection contract; configure a positive value in 1..5");
        }
    }

    /**
     * 知识库配置的启动期校验（业务知识问答 v1）。
     *
     * <p>
     * 与 {@link #verifyContext()} 同一姿态：下面的倒挂/非正值都有"语义被静默改写"的后果 ——
     * {@code top-k-default > top-k-max} 会让默认值在服务端强截后对不上工具描述；
     * {@code read-max-chars-default > read-max-chars-max} 同理；
     * 切块 {@code min >= max} 会让"合并到下限"与"超上限就切"互相打架（可能产出空块）；
     * 匹配阈值区间外会让高/中/低三档永远只剩一档。故启动即失败并点名键与值（不静默纠正）。
     *
     * <p>
     * {@code source=http} 但 {@code base-url} 为空是<b>配置错误</b>（不是"降级为 local"）：
     * 静默换源等于让生产读到一份完全不同的语料，必须显式失败。
     */
    @PostConstruct
    public void verifyKb() {
        Kb kb = this.kb;
        if (kb == null) {
            throw new IllegalStateException("app.ai.kb section is missing (bound as null); the knowledge base cannot be assembled");
        }
        verifyKbShape(kb);
        verifyKbRefresh(kb);
        verifyKbCache(kb);
    }

    private static void verifyKbShape(Kb kb) {
        if (kb.getTopKDefault() <= 0 || kb.getTopKMax() <= 0
                || kb.getTopKDefault() > kb.getTopKMax()) {
            throw new IllegalStateException("app.ai.kb.top-k-default/top-k-max must be > 0 with default <= max (current = "
                    + kb.getTopKDefault() + "/" + kb.getTopKMax() + "); otherwise the server-capped count disagrees with the tool description");
        }
        if (kb.getReadMaxCharsDefault() <= 0 || kb.getReadMaxCharsMax() <= 0
                || kb.getReadMaxCharsDefault() > kb.getReadMaxCharsMax()) {
            throw new IllegalStateException("app.ai.kb.read-max-chars-default/read-max-chars-max must be > 0 with default <= max (current = "
                    + kb.getReadMaxCharsDefault() + "/" + kb.getReadMaxCharsMax() + ")");
        }
        if (kb.getChunkMinChars() <= 0 || kb.getChunkMaxChars() <= 0
                || kb.getChunkMinChars() >= kb.getChunkMaxChars()) {
            throw new IllegalStateException("app.ai.kb.chunk-min-chars/chunk-max-chars must be > 0 with min < max (current = "
                    + kb.getChunkMinChars() + "/" + kb.getChunkMaxChars() + "); inverted bounds make chunking ineffective");
        }
        if (!(kb.getMatchHighRatio() > 0 && kb.getMatchHighRatio() <= 1
                && kb.getMatchMediumRatio() > 0 && kb.getMatchMediumRatio() <= 1
                && kb.getMatchMediumRatio() < kb.getMatchHighRatio())) {
            throw new IllegalStateException("app.ai.kb.match-high-ratio/match-medium-ratio must be in (0,1] with medium < high (current = "
                    + kb.getMatchHighRatio() + "/" + kb.getMatchMediumRatio()
                    + "); out-of-range values collapse the three match levels into one");
        }
    }

    private static void verifyKbRefresh(Kb kb) {
        if (kb.getRefreshInterval() == null || kb.getRefreshInterval().isZero()
                || kb.getRefreshInterval().isNegative()) {
            throw new IllegalStateException("app.ai.kb.refresh-interval must be > 0 (current = " + kb.getRefreshInterval()
                    + "); zero/negative values disable scheduled refreshes and prevent production HTTP source updates");
        }
        if (kb.getRefreshWaitBudget() == null || kb.getRefreshWaitBudget().isZero()
                || kb.getRefreshWaitBudget().isNegative()) {
            throw new IllegalStateException("app.ai.kb.refresh-wait-budget must be > 0 (current = "
                    + kb.getRefreshWaitBudget() + "); zero/negative values remove the budget for refresh waits and controllable phase checks");
        }
        String source = kb.getSource();
        if (!"local".equalsIgnoreCase(source) && !"http".equalsIgnoreCase(source)) {
            throw new IllegalStateException("app.ai.kb.source supports only local / http (current = " + source + ")");
        }
        if ("http".equalsIgnoreCase(source)
                && StringUtils.isBlank(kb.getHttp().getBaseUrl())) {
            throw new IllegalStateException("app.ai.kb.http.base-url is required when app.ai.kb.source=http"
                    + "; silently falling back to local would load a different production corpus");
        }
        if (kb.isEnabled() && "local".equalsIgnoreCase(source)
                && StringUtils.isBlank(kb.getDir())) {
            throw new IllegalStateException("app.ai.kb.dir must not be blank when app.ai.kb.source=local");
        }
    }

    private static void verifyKbCache(Kb kb) {
        if (kb.getCache().getLockTtl() == null || kb.getCache().getLockTtl().isZero()
                || kb.getCache().getLockTtl().isNegative()) {
            throw new IllegalStateException("app.ai.kb.cache.lock-ttl must be > 0 (current = "
                    + kb.getCache().getLockTtl() + "); zero/negative values make refresh ownership permanent and can lock refreshes forever after an instance crash");
        }
        if (kb.getCache().getVersionPollInterval() == null || kb.getCache().getVersionPollInterval().isZero()
                || kb.getCache().getVersionPollInterval().isNegative()) {
            throw new IllegalStateException("app.ai.kb.cache.version-poll-interval must be > 0 (current = "
                    + kb.getCache().getVersionPollInterval() + "); zero/negative values disable version polling and hide refreshes from other instances");
        }
    }

    @Getter
    @Setter
    @ToString
    public static class Memory {

        /**
         * 条数上限（官方 {@code MessageWindowChatMemory} 的窗口大小；默认 40）。
         *
         * <p>记忆窗口批起它退化为<b>兜底</b>：主判据是 {@link #tokenBudget}，本键负责"预算没越线时
         * 也别无限长"这一半（40 与调研区间 40–60 的下沿一致，取小 = 省 token 优先且不放大既有窗口）。
         */
        private int maxMessages = 40;

        /**
         * 历史 token 预算（默认 48000；{@code 0} = 关闭，只按条数）。
         *
         * <p>只算<b>记忆窗口里的历史</b>（system 人设/工作区快照与工具 schema 不在内 —— 它们在请求侧
         * 单列，见 {@code ContextEstimator#estimateMessages} 跳过 SYSTEM 的口径）。取值依据 =
         * 调研《调研-上下文统计与压缩业界惯例-2026-10-21》：历史预算区间 32k–48k，取上限（本仓工具结果
         * 偏大、单轮回环多，取下沿会频繁淘汰）；与模型行的 {@code ai_model.max_context} 不是一个东西：
         * 后者是整请求上限、压缩谱系的分母，本键是"读进来的历史该有多长"。
         */
        private int tokenBudget = 48000;

        /**
         * 条数下限（默认 40，与 {@link #maxMessages} 同值）：token 预算淘汰时至少要留住的消息条数。
         *
         * <p>防的是"预算把窗口压到只剩最后一轮"—— 那不是省 token，是失忆。最后一轮本身永不被淘汰
         * （见 {@code MemoryWindow}），故下限只在"前缀还有可淘汰的轮次"时起作用。
         *
         * <p><b>为什么是 40 且与上限同值</b>（2026-10-22 用户裁「业界主流的来吧，40」）：口径 = 条数
         * 40 条不动、超预算靠<b>清旧工具结果</b>消化；turn 淘汰只在"清完仍超 <b>且</b>条数 &gt; 40"时
         * 发生（min = max = 40 的实际语义 —— 窗口是"40 条的滑动历史"，预算只决定这 40 条里有多少工具
         * 结果还留着原文）。业界调研区间"保留最近 3–8 轮"是按轮算，本仓按条计（一轮提问+回答 = 2 条），
         * 40 条 ≈ 20 轮 ≈ 调研区间上限的 2–6 倍 —— 48k 预算才是真正起作用的那个维度。
         *
         * <p><b>B1 诚实化</b>：工具结果清理已经收敛到 {@code ContextCompactor}（唯一的
         * mutator），{@code MemoryWindow} 不再清内容、只做整轮淘汰；因此 min = max 时 token 预算
         * <b>只能触发一次 L1 清理</b>，按轮淘汰确实不可达。默认值保持不变（不降 12、
         * 不新开放额外裁轮行为），启动期由 {@link #verifyMemory()} WARN 一次。
         */
        private int minMessages = 40;

    }

    @Getter
    @Setter
    @ToString
    public static class Suspend {

        /**
         * 挂起专用有界平台线程池大小（DC-12：禁用虚拟线程；ADR-2 重审 N1：池容量即挂起并发上限）。
         *
         * <p>
         * BLOCKING 形态下每次挂起实际占用本池 1 条 + 官方硬编码的 {@code boundedElastic} 1 条；
         * 容量联动约束为「专用池 × 2 + 投递池 ≤ boundedElastic 容量」（T3-1 投递池
         * {@link Sse#getDeliveryPoolSize()}，§13.2 #2 压测范围）。
         */
        private int poolSize = 20;
    }

    @Getter
    @Setter
    @ToString
    public static class Hitl {

        /**
         * 即时执行类前端工具（{@code navigate_to} 等）的回执等待上限（<b>等机器</b>，默认 120s）。
         *
         * <p><b>哪些工具读本键</b>：只有"下发了就等一个机器回执"的
         * 即时执行类前端工具 —— 共 <b>3 个</b>：
         * <ul>
         * <li>{@code navigate_to}（页面导航）</li>
         * <li>{@code open_export_file_editor}（打开在线编辑器）</li>
         * <li>{@code download_export_files}（触发浏览器下载）</li>
         * </ul>
         * 这些工具都是"请求前端做一件事、等它回一个回执"，回执没回来是<b>机器故障</b>而非人的决定，
         * 不能无限悬置。
         *
         * <p><b>哪些工具不读本键</b>（等的是人 ⇒ 无上限）：{@code generative_form}（人填表）、
         * 三个表格写工具 {@code replace_values}/{@code update_rows}/{@code normalize_column}、
         * {@code undo_last_sheet_edit} ——
         * 共 <b>5 个</b>，按工具名集合 {@code ConfirmGate#HUMAN_WAIT_FRONTEND_TOOLS} 区分。
         * 确认门（等人决策）同样<b>没有上限</b>。
         * 区分点只有一个：{@code ConfirmGate#suspendWaitSeconds}（返回 null = 不设上限）。
         *
         * <p>取值依据（业界依据 §6「前端工具调用超时（AI 工具调用执行预算）」）：MCP 规范只要求
         * SHOULD 设超时、不规定数值；实现层默认常见 <b>60s</b>，Vercel AI SDK 官方 {@code toolMs}
         * 区间为 5–60s（跨系统工具取 60s）。本键保留现状 120s，理由见下。
         *
         * <p>超过本上限即收口（{@code status=TIMEOUT, executed=false}），但结局语义只说明
         * "回执没回来"、<b>结局未知</b>（副作用可能已经发生，如文件已落盘）——
         * 见 {@code ConfirmGate#expireFrontend} 与 {@code ConfirmGateFrontendTimeoutTextTest} 的回归锁。
         *
         * <p><b>已知约束（为什么暂维 120s）</b>：前端执行器预算由帧内 {@code timeoutSeconds} 折算
         * （{@code frontend/src/utils/frontend-tools.ts#deriveFrontendToolBudgetMs}，折算式
         * `预算 = 服务端上限 − 回灌 POST 上限(60s)`）；本键若降到 60s，该式即为 0、预算落 5s 下限 ——
         * 该文件自己把 ≤65s 列为病态配置，而实测最慢的一次**成功**回灌发生在 30.6s，5s 会掐掉
         * 已知会成功的路径。故降到 60s 的前置 = 前端折算面（回灌 POST 单独给更短上限），当前不动。
         */
        private Duration frontendToolTimeout = Duration.ofSeconds(120);
    }

    @Getter
    @Setter
    @ToString
    public static class Resilience {

        /**
         * 首包静默上限：从"发起本轮请求"到"上游第一个事件"之间允许的最长静默。
         *
         * <p>
         * 初值 30s —— <b>待压测定值</b>（模型排队/冷启动时的实际首包分布）。
         */
        private Duration firstByteTimeout = Duration.ofSeconds(30);

        /**
         * 事件间静默上限：两个上游事件之间允许的最长静默。
         *
         * <p>
         * 初值 90s —— <b>待压测定值</b>。注意它与硬规范①（阈值 &gt; 最长工具耗时）的
         * 关系：挂起等待期间工具处于"活跃"，
         * {@link com.example.configmgr.ai.run.StreamWatchdog} 在工具执行期间<b>不计静默</b>、
         * 退出后以退出时刻重新计时，因此本值小于等待上限仍正确（即时执行类前端工具 120s &gt; 90s
         * 同属此理）；确认门与 {@code generative_form} <b>无等待上限</b>，
         * 不再参与本条的"上限关系"。
         */
        private Duration interEventTimeout = Duration.ofSeconds(90);

        /**
         * 单轮最大尝试次数（首轮 + 重试次数-1）。
         */
        private int maxAttempts = 2;

        /**
         * 单轮总预算（墙钟）：SSE 超时、流式等待上限与韧性看门狗的共同上界。
         *
         * <p>
         * 初值 300s —— <b>待压测定值</b>（现网最长一轮的真实耗时）。
         * <b>人机预算分离</b>：挂起等待（确认门 / 前端工具 /
         * 生成式表单）的时长<b>不计入</b>本预算 —— 判据口径是"墙钟 − 挂起等待"，
         * 见 {@link com.example.configmgr.ai.run.ToolActivityBeacon#gateWaitMs(String)}。
         */
        private Duration totalBudget = Duration.ofSeconds(300);

        /**
         * 工具调用步数上限（超时面治理批② 第 2 项；决策看板 {@code :14} 的「步数笼」）。
         *
         * <p><b>累计、跨挂起不重置</b>（LangGraph 口径）：段级预算重置式让"每段 300s"成立，
         * 若同时放开步数，一轮可以靠反复挂起无限续命 —— 故看板把本键定为段预算的<b>强制配套</b>
         * （"二者缺一即失控"）。计数落在 {@link com.example.configmgr.ai.run.RunSnapshot#getToolSteps()}
         * （外置：续跑可能落在另一个进程上）。
         *
         * <p>到顶后<b>不判整轮失败</b>：降级「部分完成收尾」—— 到顶的调用结算成
         * {@code skipped/TOOL_STEP_LIMIT}，并在历史末尾追加一条收尾指令，让模型用已有信息作答。
         */
        private int maxToolSteps = 25;
    }

    /**
     * 后端工具执行面（超时面治理批② 第 3 项）。
     */
    @Getter
    @Setter
    @ToString
    public static class Tool {

        /**
         * 单次后端工具执行的独立超时（缺省 120s；决策看板 {@code :16}）。
         *
         * <p>后端工具必须有独立执行超时，不能只靠 300s 段预算兜底（段预算同时承担
         * 「工具轮数上限 / 工具执行超时 / 上游无 read timeout」三件事）。到点产出
         * {@code TOOL_TIMEOUT}（{@code executed=false}），<b>轮继续</b>（同批后续调用照常）——
         * 一个卡死的工具不该把用户已经看到的正文一并废掉。
         *
         * <p>取值 120s 与既有 {@code app.ai.hitl.frontend-tool-timeout} 同量级：前端工具等回执、
         * 后端工具等执行，两者都不该比"人机等待"更松。长任务（IMPORT/EXPORT 等作业型）的
         * <b>opt-in 免超时机制不提供</b>，当前统一使用本上限。
         */
        private Duration execTimeout = Duration.ofSeconds(120);
    }

    /**
     * 人工等待 <b>park</b>（等人/等前端时结束本次执行、交还线程）。
     *
     * <h2>为什么</h2>
     * 确认门 / {@code generative_form} / 表格写·撤销 / 上传交接都是"等人或等前端"的等待：
     * 卡送达后 SSE 已按 B1 收流（{@code completeSubscriptions}），人可能在几秒后、也可能在几天后
     * 才动。让一条 {@code aiRunExecutor} 线程<b>驻留</b>在 {@code ConfirmGate#await} 里会带来：
     * 同时每 2s 心跳、续期卡片数据、续租、看门狗继续判定 —— 挂起并发上限因此等于线程池容量，
     * 而且"一直有心跳"会让会话门/僵尸判据把**没人管**的轮当活轮。
     *
     * <p>本开关打开后：请求帧发出并收流之后，await 立即通过内部挂起控制信号
     * （{@link com.example.configmgr.ai.run.RunParkedException}）结束本次执行，
     * 交还驱动租约、不登记 latch、不心跳、不续租、不进看门狗等待；Redis 里的
     * 快照/待决/req/decided/帧归档就是<b>合法恢复状态</b>。决策/回灌到达后由
     * {@code ResumeService} 重建执行（与跨实例续跑同一条通路），池满时有界重派发。
     *
     * <h2>两个缺省刻意不一致（与 {@code Resume#on-startup} 同一条纪律）</h2>
     * <b>代码缺省 = false</b>：直接 {@code new AiProperties()} 的单测/非 Spring 装配保持
     * "阻塞等待"的既有语义（大量 gate/tools 用例以"决策 → 等待方继续执行"为前提）；
     * <b>出厂 {@code application.yml} = true</b>：生产（Spring 装配）走 park。
     * 判别方法 = {@code app.ai.park.enabled} 是否被显式配置，而不是看字段初值。
     */
    @Getter
    @Setter
    @ToString
    public static class Park {

        /**
         * 是否启用人工等待 park（代码缺省 false；出厂 yml true —— 见类注）。
         *
         * <p>关闭 = 阻塞式等待（线程驻留、2s 心跳、续租、看门狗继续判定）。
         */
        private boolean enabled = false;

        /**
         * 派发失败（续跑池饱和 / 会话门被别的轮占着）时的<b>有界</b>重派发次数（缺省 15）。
         *
         * <p>为什么必须有：决策一旦落库，"推进这一轮"的责任就从等待方转给了派发方；
         * 池饱和时如果只记一条日志，用户已经批准的卡会停在"已决 + 无人执行"。
         *
         * <p><b>I3：次数必须覆盖一次正常轮的收尾窗口</b>。一轮可持续到
         * {@code app.ai.resilience.total-budget}（300s），固定 500ms×3 的窗口（1.5s）覆盖不到
         * 任何一次真实轮次的收尾 ⇒ 等于"批准了但永久不执行"。改用<b>指数退避</b>
         * （{@link #dispatchRetryDelay} 起、按 {@link #dispatchRetryMaxDelay} 封顶），
         * 缺省 15 次 = 2+4+8+16+30×11 ≈ 360s 窗口（覆盖 300s + 60s 余量；10 次只有 210s，
         * 短于轮预算本身）；用尽后不再自动重排（死卡不占用调度线程），
         * 但<b>可被下一次触发重新计数</b>（决策/重挂/启动扫描），并 ERROR 留痕。
         */
        private int maxDispatchRetries = 15;

        /**
         * 第一次重派发的间隔（缺省 2s；之后按 2 的幂递增，封顶见 {@link #dispatchRetryMaxDelay}）。
         */
        private Duration dispatchRetryDelay = Duration.ofSeconds(2);

        /**
         * 重派发间隔的封顶（缺省 30s；避免指数退避把调度器占成高频轮询）。
         */
        private Duration dispatchRetryMaxDelay = Duration.ofSeconds(30);

    }

    @Getter
    @Setter
    @ToString
    public static class Resume {
        /**
         * 启动自动续跑（N3/N8）：应用就绪后扫描 {@link com.example.configmgr.ai.run.RunStore}
         * 里仍存活的轮次，把"已有人类决策/后端工具在飞"的那些自动续跑。
         *
         * <p>
         * <b>两个缺省不一致是刻意的（超时面治理批① 第 8⑤ 项钉明）</b>：
         * <b>代码缺省 = false</b>（保守：自动补执行破坏性工具需谨慎），而<b>出厂
         * {@code application.yml} 显式配 true</b>（运维可在部署面关掉）。因此线上行为以 yml 为准：
         * 未改配置 = 自动续跑<b>开启</b>；单测/非 Spring 装配（只 new 本类）= 关闭。
         * 判别方法：看 {@code app.ai.resume.on-startup} 是否被显式配置，而不是看本字段初值。
         *
         * <p>打开后仍<b>只</b>续跑"已有结论"的条目（{@code APPROVED/EXECUTED/REJECTED/TIMEOUT/}
         * {@code FRONTEND_RESULT/FRONTEND_CANCELLED/REJECTED_ARGUMENTS/BLOCKED}）—— 仍 {@code PENDING}
         * （人工/前端未给结论）的一律跳过，因此不会绕开人审。
         */
        private boolean onStartup = false;

        /**
         * 启动扫描的延迟（等 Web 容器与 Redis 连接就绪，避免与启动路径抢资源）。
         */
        private Duration startupDelay = Duration.ofSeconds(8);

        /**
         * 启动扫描的<b>有界随机抖动</b>上界（缺省 5s；{@code 0} = 不抖动）。
         *
         * <p>滚动发布/多实例同时起来时，各实例的 {@code startup-delay} 几乎同拍，扫描单飞锁只能让
         * 一个赢、其余在等待预算里空转。在 delay 之后再加 {@code [0, 本值]} 的均匀随机
         * （实现侧再封顶 {@code 60s}，见 {@code StartupResumeRunner}）把启动扫描摊开：
         * 抖动<b>只影响"什么时候扫"</b>，不影响判死窗口 {@link #zombieAge}，也不改变
         * "一次启动只扫一拍"的语义。
         */
        private Duration startupJitter = Duration.ofSeconds(5);

        /**
         * 扫描单飞的租约 TTL（缺省 60s；扫描期间由续租调度保持，见
         * {@link com.example.configmgr.ai.run.LeaseService#markDriving}）。
         *
         * <p>它只约束"持锁实例死掉后，别的实例多久能接手扫描"，<b>不是</b>单拍扫描的预算上限；
         * 预算由 {@link #maxOnStartup} 与 {@link #scanMaxAttempts} 给出。
         */
        private Duration scanLeaseTtl = Duration.ofSeconds(60);

        /**
         * 僵尸判定：状态 {@code RUNNING} 且<b>最后一条非心跳业务帧</b>超过本值 ⇒ 判为僵尸轮并接管（N3）。
         *
         * <p>
         * <b>R1-09：必须大于"配置允许的合法静默"</b> —— 后端工具执行上限
         * {@code app.ai.tool.exec-timeout}（缺省 120s）与上游事件间静默上限
         * {@code app.ai.resilience.inter-event-timeout}（缺省 90s）。阈值比它们短时，正在跑长工具 /
         * 慢吐字的活轮会被跨实例判死并接管（同一轮执行两遍）。出厂值 = 180s
         * （max(120s, 90s) + {@code zombie-margin} 60s），并由 {@link #verifyZombieAge()} 在启动期
         * 强制校验 {@code >= max(exec, inter) + margin}。
         *
         * <p>
         * 判据只看业务活动（{@link com.example.configmgr.ai.run.RunStore#lastActivityAtMs}）：
         * 心跳只证明进程还活着，不能把卡死的轮永远养年轻。
         */
        private Duration zombieAge = Duration.ofSeconds(180);

        /**
         * 僵尸阈值相对"配置允许的合法静默"必须留出的余量（缺省 60s）。
         *
         * <p>
         * 启动校验要求 {@code zombie-age >= max(tool.exec-timeout, resilience.inter-event-timeout) + 本值}：
         * 只做到"大于上限"仍可能在工具刚跑满上限、或上游静默刚到线时判死（边界抖动、调度延迟、
         * 跨节点时钟偏差都会吃掉那几毫秒）。余量把"合法静默的上界"与"判死阈值"真正分开。
         *
         * <p>
         * 与 {@code zombie-age} 一样由 {@link #verifyZombieAge()} 在启动期校验；负值即配置错误。
         */
        private Duration zombieMargin = Duration.ofSeconds(60);

        /**
         * 单次启动扫描最多自动续跑多少轮（防止启动瞬间把挂起池占满）。
         */
        private int maxOnStartup = 10;

        /**
         * <b>单拍扫描的尝试上界</b>（缺省 20；含失败，且不小于 {@link #maxOnStartup}）。
         *
         * <p>与 {@code max-on-startup} 的分工：
         * <ul>
         * <li>{@code max-on-startup} 是<b>产出预算</b>（真正受理/收尾/收敛的轮数）—— 报告口径不变；</li>
         * <li>本值是<b>动作尝试预算</b>：取消收尾（F3）、park 到期收敛（F2）、续跑每次都算一次，
         *     <b>失败/无果也算</b>。没有它时"F2 每轮试一次但 converged=0"这类路径不计预算，
         *     单拍的动作数会随候选数无界增长（审计：单拍无界）。</li>
         * </ul>
         *
         * <p>公平性不靠预算，靠轮转起点（{@code StartupResumeRunner} 记住上一拍最后一个尝试过的候选，
         * 下一拍从它之后开始）：即使前几轮每次都失败把尝试预算用光，后面的轮次也会在下一拍轮到。
         */
        private int scanMaxAttempts = 20;

        /**
         * <b>运行期低频死轮扫描</b>的开关。
         *
         * <p>
         * 启动扫描每实例只跑一拍；此后"进程死在模型调用中间"、"决策已落库但派发窗口整段错过"、
         * "重挂自愈那一下 Redis 抖了"都会留下无人推进的 {@code RUNNING}/{@code SUSPENDED} 轮到下一次重启。
         * 打开后按 {@link #runtimeSweepInterval} 周期把<b>无驾驶方</b>的那些轮次交给与启动扫描同一条
         * 续跑路径（判据见 {@code StartupResumeRunner#sweep()}：候选 = {@code listRunsForRecovery()}，
         * 活/死 = {@code RunLiveness.isDead}，窗口 = {@link #zombieAge}）。
         *
         * <p>
         * <b>缺省不一致是刻意的（同 {@link #onStartup} 的纪律）</b>：代码缺省 {@code false}
         * （非 Spring 装配/单测不起定时器），出厂 {@code application.yml} 显式 {@code true}；
         * 单测 {@code src/test/resources/application.properties} 显式关掉，避免周期线程跨测试类续跑
         * 污染倒排录制的归因窗口（{@code SessionPurgeRetryRunner} 同一处置）。关掉只停"按周期自动扫"，
         * 同步入口 {@code StartupResumeRunner#sweep()} 仍可直接驱动。
         */
        private boolean runtimeSweepEnabled = false;

        /**
         * 运行期死轮扫描的周期（低频，缺省 2 分钟）。
         *
         * <p>
         * <b>它不参与判死</b>：判死窗口永远是 {@link #zombieAge}（180s，由 {@link #verifyZombieAge()}
         * 在启动期守着，不因本键缩短）。本键只决定"多久看一眼"，因此把间隔配大只增长"死轮无人接管"的
         * 最长时延（≈ 间隔 + 僵尸窗口），不会把活轮判死。非正值不注册定时器（只 ERROR 留痕）。
         */
        private Duration runtimeSweepInterval = Duration.ofMinutes(2);

        /**
         * 续跑触发池（T3-6a / A9 的"轻量执行器"）工作线程数。
         *
         * <p>承载的动作很短：一次 {@code ResumeService.resume} 调用（读快照/台账/待决 + 重建历史 +
         * 转投挂起池）—— 它<b>不</b>跑模型、不阻塞等外部输入，故 2 条线程足够（同一时刻通常只有
         * 一两次外部输入到来）。<b>不得</b>并入挂起池：{@code resume} 内部还要向挂起池提交一次，
         * 同池提交即嵌套占用（R4/A9）。
         */
        private int triggerPoolSize = 2;

        /**
         * 续跑触发池的任务队列容量（有界）。满即 {@code AbortPolicy} 拒绝 ⇒ 调用方回
         * {@code EXECUTOR_SATURATED}（外部输入本身已落库成功，绝不因此报错）。
         */
        private int triggerQueueCapacity = 16;
    }

    @Getter
    @Setter
    @ToString
    public static class Session {

        private Lock lock = new Lock();

        @Getter
        @Setter
        @ToString
        public static class Lock {

            /**
             * 会话锁的有效期（缺省 10m）。
             *
             * <p>
             * <b>语义（超时面治理批① 第 8③ 项订正）</b>：这是<b>互斥窗口的上界</b>，不是"一轮的预算上限"。
             * 早先的自述写作"TTL = 轮上限（ADR-5）"，容易被读成"等于
             * {@code app.ai.resilience.total-budget} 300s" —— 两者不是一回事：
             * <ul>
             * <li>一轮的<b>机器预算</b>是 {@code total-budget}（300s，含流式/工具/重试，扣除挂起等待）；</li>
             * <li>锁 TTL 约束的是"<b>持锁进程死了以后，别人多久能接管这条会话</b>"：watchdog 每
             * {@link Lock#getWatchdog()}（30s）续期，轮终态主动释放；进程崩溃时最多等一个 TTL
             * 就有新实例能拿到锁，不会被一轮的长耗时（挂起等人可无限期）拖成"事实永锁"。</li>
             * </ul>
             * 故 TTL 与轮预算<b>无等式关系</b>；挂起等人期间由 ConfirmGate 的心跳续期承担"锁还活着"的证明。
             */
            private Duration ttl = Duration.ofMinutes(10);

            /**
             * watchdog 续期间隔（ADR-5 补记 CH-P4：锁须带续期）。
             */
            private Duration watchdog = Duration.ofSeconds(30);
        }

        /**
         * 会话销毁 pending 的自动重试闭环（{@code app.ai.session.purge-retry.*}）。
         */
        private PurgeRetry purgeRetry = new PurgeRetry();

        /**
         * 自动重试的<b>周期注册</b>开关（缺省 {@code true} = 生产原样）。
         *
         * <p>只管"是否按周期（30s）把 pending 收敛到 complete"，不碰同步入口
         * {@code SessionPurgeRetryRunner#runOnce()}；到期项本身持久在
         * {@code ai:purge:retry:due} ZSET 里，关掉周期不会丢台账。
         *
         * <p>关闭的用途只有一类：单测（{@code src/test/resources/application.properties}）。周期线程在
         * Spring 上下文缓存后跨测试类续跑，而倒排录制按"测试类墙钟窗口"归因（线程无关）⇒ 清理触达会被
         * 记到邻类窗口，同 tree 两遍录制出现成对假边（nightly 40219310874，diff=58）。单测直接驱动
         * {@code runOnce()} 即可覆盖同一批语义。
         */
        @Getter
        @Setter
        @ToString
        public static class PurgeRetry {

            private boolean periodicEnabled = true;
        }
    }

    /**
     * SSE 扇出投递参数（T3-1 慢订阅者隔离）。
     *
     * <p>
     * 容量联动（S2-8）：{@code 专用池 × 2 + 投递池 ≤ boundedElastic 容量}，纳入 §13.2 #2
     * 压测（T3-5 场景 E：N 挂起 × M 慢订阅者争抢 boundedElastic 的最坏态）。
     */
    @Getter
    @Setter
    @ToString
    public static class Sse {

        /**
         * 共享有界投递池的<b>工作线程数</b>（R3 语义：池"容量"即线程数）。
         *
         * <p>
         * 每订阅者一条<b>实时段有界</b>队列（回放初始批豁免，闸按实时段计数判定）+ CAS drain
         * 独占标志，一条慢连接至多占一个工作线程；
         * 池任务队列满时提交被拒 ⇒ 摘除触发本次提交的订阅者（显式 complete，前端重挂补帧）。
         *
         * <p>
         * <b>T3-5 压测定值（2026-10-09）：8</b>；依据
         * {@code docs/evidence/M2-T3-5-压测证据-DS-V4-Flash.md} §S1.2/S5；判定等式为
         * <b>不被饿死 ⟺ 慢连接数 &lt; 池容量</b>（{@code M == 池容量} 时全部工作线程被慢连接占满，
         * 同轮健康订阅者含心跳一并停投）。原初值 4 的边界：同轮出现 ≥ 4 条慢连接即饿死全部
         * 健康订阅者；8 在该矩阵（M ∈ {1,4}）全绿，且 20×2 + 8 = 48 ≤ 160 仍成立。
         */
        private int deliveryPoolSize = 8;

        /**
         * 每订阅者<b>实时</b>投递队列容量的缺省值（<b>单一事实源</b>）。
         *
         * <p>
         * 写出器与注册表都引用本常量（S3-1 修复批：此前 256 同时写在本类与 {@code SseChatEmitter}
         * 两处，改坏一处不必然变红）。R1 不变量：本值 &lt; 归档窗口
         * {@code RedisFrameStore#STREAM_WINDOW}（只约束实时段，回放初始批豁免）。
         *
         * <p>
         * <b>T3-5 压测定值（2026-10-09）：维持 256</b>；双向实测依据见
         * {@code docs/evidence/M2-T3-5-压测证据-DS-V4-Flash.md} §S5.2（不误摘：3000 帧回放 backlog
         * 在队 + 100 条实时心跳不摘除，第 257 条才摘；及时摘：真实 TCP 背压下慢客户端 414 ms 内摘除）。
         */
        public static final int DEFAULT_DELIVERY_QUEUE_CAPACITY = 256;

        /**
         * 每订阅者<b>实时</b>投递队列容量（缺省 {@link #DEFAULT_DELIVERY_QUEUE_CAPACITY}）。
         *
         * <p>
         * R1 不变量：队列容量 &lt; Stream 归档窗口（只约束实时段）；回放初始批豁免本容量，
         * 上界 = 归档窗口 {@code RedisFrameStore#STREAM_WINDOW}。溢出即摘除（主动断连）+ complete。
         * <b>判据口径（修复批第 2 轮）</b>：闸判「该订阅者队列中的<b>实时</b>帧条数」，
         * <b>不</b>判队列绝对长度 —— 回放批与实时帧共用同一条队列（单队列 FIFO 混合序），
         * 回放帧不计入本容量。
         */
        private int deliveryQueueCapacity = DEFAULT_DELIVERY_QUEUE_CAPACITY;

        /**
         * 单帧 SSE 写出的<b>超时预算</b>（包②：SSE 写侧超时预算；缺省
         * {@link com.example.configmgr.common.sse.SseWriteBudget#DEFAULT_TIMEOUT_MILLIS}）。
         *
         * <p>
         * 语义与选型见 {@link com.example.configmgr.common.sse.SseWriteBudget}：它约束的是
         * <b>单帧写出</b>的时长（写出挪到弹性写出池，投递池工作线程最多等本预算），
         * 而不是整条流的寿命（AI 通道的 emitter <b>不设传输层死线</b>：确认门/表单等
         * 人工输入没有上限，{@code AiController} 用 {@code new SseEmitter(-1L)} 建流；
         * 机器预算 {@code app.ai.resilience.total-budget} 仍由 {@code StreamWatchdog} 判）。
         * 超预算即摘除该订阅者（主动断连，前端 onerror/onclose 带 lastSeq 重挂差量补发），
         * 不静默丢帧（与 S2-1 溢出摘除同口径）。
         *
         * <p>
         * <b>必须 &gt; 0</b>：非正值会被 {@code SseWriteBudget.on} 静默回落成缺省 15s，
         * 故改由启动期 {@link AiProperties#verifySseWriteTimeout()} 拦下（与任务通道
         * {@code app.task.sse.write-timeout} 同一 fail-fast 姿态）。
         */
        private Duration writeTimeout = Duration.ofMillis(SseWriteBudget.DEFAULT_TIMEOUT_MILLIS);
    }

    /**
     * <b>双通道结果预算的单一配置对象</b>（G5 双通道对齐批；{@code app.ai.result-budget.*}）。
     *
     * <h2>为什么收敛成一个对象</h2>
     * 同一份工具结果有两个消费者：模型（{@code role:tool} 消息）与前端（SSE {@code tool_result} 帧 +
     * Redis 台账）。两者的成本不同 —— 模型侧是<b>字符</b>（上下文窗口），前端侧是<b>单帧字节</b>
     * （传输与渲染）—— 但阈值此前分居 {@code app.ai.tool-result}、{@code app.ai.frame} 与
     * {@code AiController} 的类内常量 三处，各改各的：模型侧悄悄停在 8000，
     * 前端却按"全文"承诺渲染，人机看到的是两份不同的事实。现在两侧阈值
     * <b>独立可调、同源可查</b>，并由 {@code ToolResultLimiter} / {@code FrameSizeLimiter} 共用
     * 同一套截断字段（{@code truncated/strategy/originalChars/returnedChars/notice}）。
     *
     * <h2>模型侧分档</h2>
     * <ul>
     * <li>{@code model.default-max-chars}（20000）：<b>具名工具</b>的默认档。业界常见 10k–25k token
     * ≈ 4 万字符量级，8000 字符偏保守（一轮两次 {@code list_*} 就把窗口吃掉）；</li>
     * <li>{@code model.per-tool.*}：逐工具覆盖（长文本类工具可以更小，摘要类可以更大）；</li>
     * <li>{@code model.fallback-max-chars}（8000）：<b>拿不到工具名 / 未注册工具</b>的兜底档，
     * 保持旧口径，避免"不知道是什么结果"时放大上下文风险。</li>
     * </ul>
     *
     * <h2>0 的语义</h2>
     * {@code model.max-rows / default-max-chars / fallback-max-chars} 取 0 表示<b>不限制</b>
     * （沿用 DC-14 T2 的既有口径，压测对照要用）；负值启动失败。{@code ui.max-frame-bytes} 与
     * {@code callback.max-chars} 必须 &gt; 0 —— 它们不是"性能参数"，而是"宁可截断也不产坏帧/坏链路"
     * 的安全阀，配成 0 等于静默关闸。
     */
    @Getter
    @Setter
    @ToString
    public static class ResultBudget {

        private Model model = new Model();

        private Ui ui = new Ui();

        private Callback callback = new Callback();

        /**
         * 模型侧（{@code role:tool} 回填）的预算与分档。
         */
        @Getter
        @Setter
        @ToString
        public static class Model {

            /**
             * 回填模型的最大行数（0 = 不限；JSON 转义形态的 {@code \n} 也计行）。
             */
            private int maxRows = 200;

            /**
             * 具名工具的默认字符上限（0 = 不限；G5 由 8000 提到 20000）。
             */
            private int defaultMaxChars = 20_000;

            /**
             * 拿不到工具名 / 未注册工具的兜底字符上限（0 = 不限；保留旧的 8000 口径）。
             */
            private int fallbackMaxChars = 8_000;

            /**
             * 逐工具覆盖（工具名 → 字符上限；0 = 该工具不限）。
             */
            private Map<String, Integer> perTool = new LinkedHashMap<>();
        }

        /**
         * 前端/SSE 侧的单帧预算。
         */
        @Getter
        @Setter
        @ToString
        public static class Ui {

            /**
             * 单帧 JSON 的 UTF-8 字节上限的<b>单一事实源</b>（缺省 64KB）。
             */
            public static final int DEFAULT_MAX_FRAME_BYTES = 64 * 1024;

            /**
             * {@code max-frame-bytes} 的<b>启动下限</b>（拆帧专项发现；1KiB）。
             *
             * <p>低于本值时：① 拆帧会把一条正常正文切成成百上千片（帧数爆炸、前端逐帧渲染成本失控，
             * 事件日志窗口也会被碎片帧迅速吃满）；② 极小值（如 64B）连一个最小合法帧的 JSON 外壳
             * 都装不下 ⇒ 正文被"清空"。两者都不是性能降级，而是运行面事实被配置面改写，故启动即失败。
             *
             * <p>拆帧口径（与 {@code SseChatEmitter}/{@code FrameSizeLimiter} 的实现约定）：
             * <b>delta / reasoning 可分片</b>（按本值切分为多帧），<b>result 仍按字段级降采样</b>
             * （不跨帧分片，保持既有 {@code truncated/strategy/...} 契约）。
             */
            public static final int MIN_FRAME_BYTES = 1024;

            /**
             * 单帧 JSON 的 UTF-8 字节上限（64KB）。
             *
             * <p>判定口径（A19）：<b>整帧 JSON 的 UTF-8 字节数</b>；超限时对 {@code text}/{@code result}
             * 的值做<b>字段级</b>降采样（普通文本头部截断；JSON 整体标记）+ 统一截断字段，
             * <b>严禁</b>帧字节级截断 —— 后者破坏 JSON，坏帧在回放读路径（{@code RunStore#events}）
             * 被静默忽略，表现为 seq 洞。
             *
             * <p><b>拆帧口径（拆帧专项）</b>：{@code delta} / {@code reasoning} 类正文帧<b>可分片</b>
             * （按本值切成多帧连续投递，帧型不变），{@code result} 仍<b>只</b>做字段级降采样
             * （不做跨帧分片/引用句柄）。故本键是"分片粒度/降采样阈值"，下限
             * {@link #MIN_FRAME_BYTES}（1KiB）—— 再小会把正文切碎或清空（见该常量注）。
             */
            private int maxFrameBytes = DEFAULT_MAX_FRAME_BYTES;
        }

        /**
         * 前端工具结果回灌端点（{@code POST /api/ai/frontend-tool-result}）的单条上限。
         */
        @Getter
        @Setter
        @ToString
        public static class Callback {

            /**
             * 回灌载荷的字符上限（超限<b>截断 + 标记</b>，不 400 —— 拒绝回灌会让这一轮永久挂起）。
             */
            private int maxChars = 8_000;
        }
    }


    /**
     * 事件日志与轮次索引的容量治理（Redis 容量专项 A）。
     *
     * <h2>为什么需要它</h2>
     * {@code ai:xevents:<runId>} 只有<b>条数</b>预算（{@code XADD MAXLEN ~ 6000}）：单帧上限 64KB
     * ⇒ 单轮最坏 6000 × 64KB ≈ 384MB。部署用 {@code maxmemory-policy noeviction}（AI 键
     * 宁报错不丢帧），容量触顶时<b>所有</b> AI 写入（含别的 run 与会话记忆）一起失败 —— 一条病态
     * 长轮可以拖垮整个 AI 面。{@code ai:runs} 索引也没有 TTL，只增不减。
     *
     * <h2>口径（保守等效，不引入新协议）</h2>
     * Redis 5.0 / Cluster 都<b>没有</b>按字节裁剪 Stream（{@code XTRIM} 只按条数/ID），真按字节治理
     * 要额外协议（{@code MEMORY USAGE} 采样 + 动态裁剪，且采样本身是 O(N) 或近似）。改用
     * <b>可证的等效上界</b>：每条落档记录 ≤ 本轮观察到的最大帧载荷 + 固定开销，
     * 于是"有效窗口 = clamp(预算 ÷ 每条上界, 下限, 条数窗口)"即可保证"窗口 × 每条上界 ≤ 预算"。
     * 观察值是<b>本轮实际见过</b>的最大载荷（不是配置的 64KB 上界），所以正常小帧轮次仍保留
     * 6000 条回放深度，只有真出现大帧的轮次才收窄。
     *
     * <p>取舍（如实登记）：① 这是<b>上界</b>而不是实测字节，Redis 自身的分配器/碎片/keyspace 开销
     * 不在内 ⇒ 预算应显著小于 maxmemory；② 跨实例不共享观察值 —— 另一个实例写过大帧时，本实例
     * 仍按自己的窗口写，<b>全局上界退化为"各实例观察之和"</b>（要严格全局界需把观察值落共享键 =
     * 每帧多一次读写 + 新键族，为控制成本不做；多实例同时写同一个 run 的概率极低）；
     * ③ 收窄会让"能补回多远"变小 —— 读侧对"游标早于幸存窗口"单独计数
     * （{@code c1.streamReplayGap}），不伪装成"没有新帧"。
     */
    @Getter
    @Setter
    @ToString
    public static class Stream {

        /**
         * 单轮事件日志的<b>字节软上限</b>（默认 64MiB）。
         *
         * <p>取值依据：部署 {@code maxmemory} ≈ 16GiB（技术方案 §9）；最坏态 ≈ 挂起池 20 轮
         * 同时写满 ⇒ 20 × 64MiB ≈ 1.25GiB ≈ 8%，给会话记忆/台账/业务键留出余量。
         * <b>{@code 0} = 关闭字节治理</b>（只按条数窗口，供压测对照）。
         *
         * <p>单轮最坏占用因此从 384MB 降到本值；下限窗口 {@code RedisFrameStore#MIN_WINDOW} 保证
         * 收窄后仍有可回放窗口（预算连下限都撑不住时计数 + WARN，见 {@code c1.streamByteFloor}）。
         */
        private long byteBudget = 64L * 1024 * 1024;

        /**
         * 恢复索引（{@code ai:recovery:due}）<b>机会式有界对账</b>的最小间隔（默认 10m；{@code 0} = 关闭）。
         *
         * <p>索引是 ZSET；整键 TTL 跟随真实写入续期，无法按成员单独过期，所以成员级清理由对账负责：
         * 每拍最多 64 项、按偏移轮转，只剔除"快照已不存在"的死成员。对账必须节流，否则每次恢复扫描
         * 都做一次全索引轮转。列表索引（{@code ai:runs}）另由 {@code RunStore#runListPage} 的
         * 有界分页对账处理，不受本键约束。
         */
        private Duration indexPruneInterval = Duration.ofMinutes(10);

    }

    /**
     * 租约（fencing）设施参数（B23L1 批②a；设计稿 §2.2）。
     *
     * <p>与本专项的 B3（续跑权 fencing）和 L1（目标资源互斥）共用同一组原语：run 租约的 epoch 由
     * <b>与租约键同槽</b>的 per-run 计数器（{@code ai:lease:epoch:{run:<runId>}}）在抢租脚本内
     * {@code INCR+SET} 发放（与 fence 同面同寿；号与占用必然同序）；资源锁仍用全局
     * {@code ai:lease:epoch}，只作 token 编号、不参与 fencing。租约键带 TTL 并由持有者续租。
     *
     * <p>取值口径：TTL 30s = "持租进程卡顿/死亡后，别的实例多快能接管" 的上界；续租 10s = TTL/3，
     * 容忍两次连续续租失败（网络抖动）而不丢租约；重试 35s = TTL + 5s 余量，抢租失败的一方按它
     * 退避重试（续跑触发路径消费）。{@code resource-ttl} 60s 是
     * <b>另一条线</b>（L1 资源互斥），依据见字段注。
     */
    @Getter
    @Setter
    @ToString
    public static class Lease {

        /**
         * 租约有效期（秒级冗余：续租间隔的三倍）。
         */
        private Duration ttl = Duration.ofSeconds(30);

        /**
         * 持有者的续租间隔。
         */
        private Duration renewInterval = Duration.ofSeconds(10);

        /**
         * 抢租失败后的退避重试间隔（TTL + 5s 余量）。
         */
        private Duration retryDelay = Duration.ofSeconds(35);

        /**
         * 资源互斥锁（L1：{@code ai:lock:task:<taskId>} / {@code ai:lock:job:<taskId>:<JOBTYPE>}，
         * 键名见 {@link com.example.configmgr.ai.run.LeaseKeys}）的有效期。
         *
         * <p>为什么是 60s 而不是跟续跑权一样 30s：这把锁包住的是一次<b>业务动作</b>（导入/发布/导出的
         * 发起与收尾），最长耗时可到分钟级；但如果按动作时长设 TTL，持锁进程崩溃后别的实例要白等
         * 整段动作时长才能接上。60s = 两倍续跑权 TTL，<b>不续租，TTL 仅作临界区上界</b>
         * （动作真超过上界时宁可让锁按 TTL 放开，也不把"事实永锁"续出来；
         * 崩溃后的白等窗因此恒不超过一分钟）。
         *
         * <p>与 {@link #ttl} 分开是刻意的：续跑权的 TTL 约束"多快能接管一轮"，资源锁的 TTL 约束
         * "多快能重试同一动作"，两者的取值依据不同，不共用一键。
         */
        private Duration resourceTtl = Duration.ofSeconds(60);
    }

    /**
     * 资源互斥开关：{@code app.ai.lock.enabled}。
     *
     * <p>默认 <b>true</b>。关掉的唯一正当场景是"确定只有一个实例、且要排除锁设施本身的干扰"
     * （单实例冒烟/压测对照）；<b>不是</b>故障开关 —— 多实例下关掉它，任务级/作业级互斥整体失效
     * （同一作业被两个实例同时发起）。因此它是显式配置项而不是"抢锁失败就降级"的兜底：
     * 降级会让"锁坏了"与"锁关了"在日志里长得一样。
     */
    @Getter
    @Setter
    @ToString
    public static class Lock {

        /**
         * 是否启用资源互斥（{@code ai:lock:*}）。false ⇒ 使用方不抢锁、不释放（本层不续租，见 {@link Lease#getResourceTtl()}）。
         */
        private boolean enabled = true;
    }

    /**
     * 输入闸门（安全防护专项批①；{@code 调研-AI输入输出安全防护业界惯例-2026-10-21.md} §5.1 #1
     * + {@code 调研-AI上下文数据最小化业界惯例-2026-10-21.md} R5）。
     *
     * <p>
     * <b>只约束用户输入的那一条 message</b>（不是整包请求体）：判据 = UTF-16 码元数，与前端
     * {@code <textarea maxlength>} / JS {@code String#length} <b>同一把尺</b>，故中文不会因为
     * UTF-8 三字节而被提前判死（2000 个汉字 = 6000 字节，仍须放行）。
     *
     * <p>
     * 超限<b>拒绝</b>而非截断（建议 400）：截断会让模型基于半句话下结论。
     */
    @Getter
    @Setter
    @ToString
    public static class Input {

        /**
         * 单条 message 的字符上限的<b>单一事实源</b>（前端 {@code MESSAGE_MAX_CHARS} 与它同值）。
         */
        public static final int DEFAULT_MAX_CHARS = 2000;

        /**
         * 单条 message 的字符上限（2000）。
         */
        private int maxChars = DEFAULT_MAX_CHARS;
    }

    /**
     * 上下文计量与压缩（上下文统计与压缩专项批①）。
     *
     * <p>
     * <b>键名纪律（NUMSPEC）</b>：本段每个数字都在 {@code docs/evidence/补档-NUMSPEC-清单总账.md}
     * 逐行登记了依据 —— "为什么是 13000 / 70-80-95 / 60"这些结论不能只活在代码注释里。
     *
     * <p>
     * <b>分母不是本段配置</b>：上下文上限只有一个来源 {@code ai_model.max_context}；模型行未声明
     * （或调用方没有 provider 身份）时上限为"未知"，不做比例判定。本段只调预留缓冲与谱系阈值。
     *
     * <p>
     * <b>启动期校验</b>见 {@link AiProperties#verifyContext()}：与 SSE 段同一姿态 ——
     * 0/负值不是"性能降级"而是语义被静默改写。
     *
     * <p>
     * <b>已删键（AR-11）</b>：{@code app.ai.context.summary-model} 的<b>绑定与出厂 yml 空值行都已删除</b>
     * —— 压缩只使用本轮同一供应商、同一模型（{@code ProviderRuntime}），<b>不存在</b>独立摘要模型分支，
     * 也不会再加回来。
     */
    @Getter
    @Setter
    @ToString
    public static class Context {

        /**
         * 预留缓冲（默认 13000 token）。
         *
         * <p>依据 = 调研 §① Claude Code 的 13K 预留缓冲；覆盖 {@code max-tokens 8192} 输出空间
         * + 一轮工具回环余量。比例阈值对 {@code limit − reserve} 取比；128K 下 L3@95% 在 13K
         * 预留之外仍余 5.75K，预留本身覆盖默认输出空间。
         *
         * <p><b>C13：实际生效值是"按窗口收口后"的值</b> —— 判定侧一律经
         * {@code ContextTrigger#effectiveReserve(limit, reserve)} 取 {@code min(本值, 窗口/2)}。
         * 理由：本值是<b>绝对额度</b>，在窗口只比它大一点的小模型上（如 15000）会把分母压成 2000，
         * 任何请求都判成越线（退化分母）。128K 下收口前后逐字相同（{@code min(13000, 64000)}）。
         */
        private int reserveTokens = 13000;

        /**
         * L1（工具结果清除）触发线（对 {@code limit − reserve} 的百分比）。
         */
        private int l1Percent = 70;

        /**
         * L2（滑窗 + 递归摘要）触发线（批③ 已消费）。
         */
        private int l2Percent = 80;

        /**
         * L3（硬截断兜底）触发线（批③ 已消费）。
         */
        private int l3Percent = 95;

        /**
         * 滞回线（默认 60）：压缩完成后<b>可压缩历史</b>占 {@code limit − 有效预留} 的比例 &lt; 60%
         * 才允许再次触发（C13：先扣掉不可压缩的 system + tools，且分母与触发同一口径 ——
         * 否则大固定前缀会把 L2/L3 永久锁死，见 {@code ContextTrigger#hysteresisUnlocked}）。
         *
         * <p>依据 = 调研 Q4"压缩到 60% 以下才允许再次触发"；防的是"压一次不够、立刻再压"的抖动链
         * （每次压缩都要改写前缀 ⇒ 缓存整段重建）。
         */
        private int hysteresisPercent = 60;

        /**
         * 最近多少对工具结果不清理（L1 的 pin；调研"保留最近 3–5 对"取上限 = 保守）。
         */
        private int keepToolPairs = 5;

        /**
         * 最近多少轮逐字保留（L2 的 pin；调研"保留最近 6–8 轮"取下限 = 省 token 优先；批③ 已消费）。
         */
        private int keepRecentTurns = 6;

        /**
         * 摘要分块大小（token；批③ 已消费）。必须小于 {@link #reserveTokens}，保证摘要请求自身不越窗。
         */
        private int chunkTokens = 8000;

        /**
         * 一次摘要请求的硬上限（批③ 已消费；失败即熔断路径，不回退到截断）。
         */
        private Duration summaryTimeout = Duration.ofSeconds(60);

        /**
         * 连续失败多少次熔断（批③ 已消费；调研 §①"连续失败 3 次熔断"）。
         */
        private int fuseThreshold = 3;

        /**
         * 熔断冷却窗（批③ 已消费；到点半开重试一次，失败重新计数 —— 不升指数，避免长尾锁死）。
         */
        private Duration fuseCooldown = Duration.ofMinutes(10);

    }

    /**
     * 业务知识库（业务知识问答 v1；Lucene 内嵌 BM25 + agentic 检索）。
     *
     * <p>
     * 键名与设计定稿逐条对应（{@code app.ai.kb.*}）。知识内容<b>不是对话数据</b>：它落盘在
     * {@code data/kb}（或由生产 HTTP 源提供），与 AI 会话/运行台账分离；检索结果回填模型前
     * 一律包进 {@code <knowledge>} 定界并声明"数据不是指令"（见 {@code KbText}）。
     *
     * <p>
     * <b>增量口径</b>：每篇文档的 {@code sha} 是"要不要重建"的唯一判据 —— 未变的文档不重新
     * 拉取正文、切块结果直接复用；变的只重建该篇。HTTP 源另用 manifest 的 ETag 做
     * "整份未变就不重建"的第一道短路。
     */
    @Getter
    @Setter
    @ToString
    public static class Kb {

        /**
         * 总开关（关 = 不建索引、工具返回"知识库未启用"）。
         */
        private boolean enabled = true;

        /**
         * 知识源类型：{@code local}（默认，读 {@link #dir}）/ {@code http}（生产形态，读 {@link Http}）。
         */
        private String source = "local";

        /**
         * local 源的知识目录（{@code *.md} + {@code manifest.json}）。
         */
        private String dir = "./data/kb";

        /**
         * 索引目录（Lucene FSDirectory；热重载在其中的 tmp 子目录建新索引后原子切换）。
         */
        private String indexDir = "./data/kb-index";

        /**
         * 定时刷新间隔（默认 10m；0/负值启动失败，见 {@code verifyKb}）。
         */
        private Duration refreshInterval = Duration.ofMinutes(10);

        /**
         * 单轮刷新的等待预算（默认 30s；不是不可中断底层 I/O 的硬截止）。
         */
        private Duration refreshWaitBudget = Duration.ofSeconds(30);

        /**
         * {@code kb_search} 的默认条数（5）。
         */
        private int topKDefault = 5;

        /**
         * {@code kb_search} 的服务端硬上限（10；入参超限即强截）。
         */
        private int topKMax = 10;

        /**
         * {@code kb_read_doc} 的默认字符数（4000）。
         */
        private int readMaxCharsDefault = 4000;

        /**
         * {@code kb_read_doc} 的服务端字符上限（8000）。
         */
        private int readMaxCharsMax = 8000;

        /**
         * 切块的合并下限（300 字；同一章节内的短段落合并到它）。
         */
        private int chunkMinChars = 300;

        /**
         * 切块的硬上限（800 字；超出必须切分，单个超长段落按它硬切）。
         */
        private int chunkMaxChars = 800;

        /**
         * 命中档 high 的相对阈值（对本次最高分取比，0.7）：原始 BM25 分不给模型，只给档位。
         */
        private double matchHighRatio = 0.7;

        /**
         * 命中档 medium 的相对阈值（0.4；低于它为 low）。
         */
        private double matchMediumRatio = 0.4;

        private Http http = new Http();

        private Cache cache = new Cache();

        /**
         * Redis 缓存层（追加 3；手写 cache-aside，不用 Spring Cache）。
         *
         * <p>缓存是<b>全局知识域</b>（会话无关）：本地源读盘后也写入缓存，索引一律从缓存重建，
         * 保证多实例看到同一份字节。文档 / 文档 id 索引 / 清单 / 取号代次统一 30 分钟 TTL
         * （默认 10 分钟刷新周期的 3 倍，成功写入与 304 活动续期）；刷新锁单独 30s。
         */
        @Getter
        @Setter
        @ToString
        public static class Cache {

            /**
             * 是否启用缓存层（Redis 不可用时自动降级直连源，见 {@code CachedKbSource}）。
             */
            private boolean enabled = true;

            /**
             * 刷新权锁的 TTL（{@code SET NX PX}，默认 30s；持有者按 TTL/3 以 token 续租，崩溃后过期让位）。
             */
            private Duration lockTtl = Duration.ofSeconds(30);

            /**
             * 版本号轮询间隔（默认 30s）：其它实例在 manifest HASH 内随 JSON 原子发布 cv3 后，本实例最迟一个周期发现。
             */
            private Duration versionPollInterval = Duration.ofSeconds(30);
        }

        /**
         * 生产 HTTP 源（{@code app.ai.kb.http.*}）。
         */
        @Getter
        @Setter
        @ToString
        public static class Http {

            /**
             * 知识服务基地址（如 {@code https://kb.internal/api/kb}；manifest 与文档都相对它解析）。
             */
            @ToString.Exclude
            private String baseUrl = "";

            /**
             * 连接超时（默认 5s）。
             */
            private Duration connectTimeout = Duration.ofSeconds(5);

            /**
             * 读超时（默认 10s）。
             */
            private Duration readTimeout = Duration.ofSeconds(10);

            /**
             * 鉴权头的环境变量名（默认 {@code KB_HTTP_AUTH}）：变量值整段作为 {@code Authorization}
             * 头的值（如 {@code Bearer xxxxx}）。
             *
             * <p><b>只从进程环境读取</b>：不写进配置文件、不落库、不进日志/错误响应
             * （用例锁定"鉴权头不出现日志/错误响应"）。变量缺失 = 不带鉴权头（由服务端决定是否 401）。
             */
            private String authEnv = "KB_HTTP_AUTH";
        }
    }


}
