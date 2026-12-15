package com.example.configmgr.ai.memory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.session.RedisClusterScanSupport;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.tenant.TenantKeyScope;

/**
 * 基于 Spring Data Redis 普通数据结构实现的官方 {@link ChatMemoryRepository} SPI 扩展。
 *
 * <p><b>对话循环、记忆读写时机与窗口上限仍走官方</b>：{@code MessageChatMemoryAdvisor} 决定何时读写、
 * {@code MessageWindowChatMemory} 的 {@code max-messages} 仍是窗口上限；本类只提供存储层，并实现
 * {@link RunUpsertChatMemoryRepository} 的按 run 块合并 + 会话级 CAS 扩展面，避免同一会话多条 run
 * 的整窗写互相覆盖。
 *
 * <h2>存储结构（Cluster 安全）</h2>
 * <ul>
 * <li>{@code chat:mem:<tenantId>:<userId>:{<escapedId>}} — Redis LIST，每个元素是一条 JSON 消息
 * （身份段进键：两个租户/用户用同一个 sessionId 是合法且必然的，键面分开后读/写/删都不必先查归属；
 * 键必须带身份段，无身份不建键）
 * （格式见 {@link MessageJsonCodec}）。花括号内是 Redis hash tag；id 中的 {@code %}/{@code {}/
 * {@code }} 先转义（{@code %}→{@code %25}、{@code {}→{@code %7B}、{@code }}→{@code %7D}），
 * 保证任意非空 id 的 tag 非空且无碰撞。</li>
 * <li>{@code chat:mem:staging:<tenantId>:<userId>:{<escapedId>}:<uuid>} — 非空 {@link #saveAll} 的临时 LIST，
 * 与 final 共享同一个 hash tag，因此 RENAME 同槽；{@code chat:mem:staging:idx:...{<escapedId>}} 是同槽
 * 会话精确索引，写入、RENAME/CAS 与清理均在同一 Lua 中维护成员和 TTL。</li>
 * <li>{@code chat:mem:<tenantId>:<userId>:{<escapedId>}:ver} — <b>按轮合并 CAS 的版本键</b>（STRING）。
 * 与数据键逐字共用同一个 hash tag（Cluster 同槽），{@code MERGE_CAS} 脚本据此"比对版本 → 落盘 → 推进版本"；
 * 随会话 TTL 滑动。</li>
 * <li>{@code chat:mem:<tenantId>:<userId>:{<escapedId>}:gen} — <b>清空代次键</b>（STRING，tombstone）。
 * 同样共用该 hash tag；清空/销毁时 {@code INCR} 它（<b>不删</b>），使"清空前读到代次"的在飞写回
 * 在之后的每一次 CAS（含重试）都被判作废。</li>
 * </ul>
 * <p>{@link #findConversationIds()} 按<b>当前身份的数据键命名空间</b>做有界 SCAN，
 * 返回真实 id；不返回"假空"、不抛"未实现"。</p>
 *
 * <h2>语义与失败安全</h2>
 * <ul>
 * <li><b>按轮合并写（{@link #upsertRun}）= 读窗口 → 合并本 run 的块 → staging → CAS + RENAME</b>：
 * 会话只有一份窗口，而同一会话可以同时有多条 run（挂起轮续跑 + 新开一轮）。合并写只替换/追加
 * <b>本 run 的块</b>，别的 run 的块原样保留，块间按本轮起点有序（见 {@link RunMemoryMerge}）；
 * 读-改-写由会话级版本键做 CAS —— 版本不符就重读重算，<b>不</b>用"拒绝旧写"代替合并；
 * <b>清空代次不符则直接作废且不重试</b>（清空之后不许把旧历史写回来）。
 * 落盘仍是 staging + {@code RENAME}：CAS 成功前旧历史一直可读。</li>
 * <li><b>非空 {@link #saveAll} = staging 原子写入（RPUSH + 索引 SADD + PEXPIRE）+ {@code RENAME}</b>：
 * staging 与精确索引同槽，写入和 TTL 同时生效；RENAME 与索引摘成员也由同一 Lua 原子完成。
 * RENAME 成功前旧历史一直可读；任一步失败只清理 staging，<b>绝不先删旧历史</b>。</li>
 * <li><b>整窗替换（{@link #replaceWindow}）= 压缩/记忆窗口写回的专用面</b>：内容就是压缩算出来的那一份
 * （含别的 run 的块），以调用方读到的 {@link MemoryWindowSnapshot}（版本 + 代次）为 CAS 基线<b>一次</b>
 * 落盘；基线已变 ⇒ <b>放弃</b>（返回 {@code false}，不重试、不重算）。绝不"整窗覆盖 + CAS 重试" ——
 * 重试仍是旧内容，会把并发写者这期间写入的新消息覆盖掉。</li>
 * <li><b>落盘成功即完成</b>：热路径不额外写索引，已提交的新历史不依赖任何索引面。</li>
 * <li><b>清空 = 一条同槽脚本</b>（{@code DEL} 数据键 + {@code INCR :gen} + {@code INCR :ver} + 续 TTL，
 * 三个键同 hash tag ⇒ 不跨槽）。两个计数器<b>不删</b>（删掉就把代次/
 * 版本退回 0，清空前的在飞写又能对上）—— 只续会话 TTL。脚本是刻意的：分开执行会留下"代次已推进、
 * 数据未删"的中间态，那期间启动的写者能把旧历史原样写回来。</li>
 * <li><b>销毁与写回的交错</b>：{@code saveAll} 入口问一次销毁守卫，RENAME 之后<b>再复检一次</b>
 * （复检放在 {@code finally}：RENAME 可能<b>服务端已生效、回包丢失</b>，那时异常虽已抛出，落地仍要撤销）
 * —— 入口通过之后销毁才装守卫的窗口里，复检命中即删掉该会话的记忆键；异常照旧上抛。
 * 复检读失败按"已装守卫"处理（fail-closed），否则销毁后仍可能复活一整窗历史。</li>
 * <li><b>空 / null 列表</b>等价于"清空该会话记忆"，委托 {@link #deleteByConversationId}。</li>
 * <li><b>空白 conversationId 拒绝</b>：空串 / 纯空白 / null 在触碰 Redis 前抛
 * {@link IllegalArgumentException}（空 id 会产生空 hash tag，Cluster 下 staging/final 不同槽）。</li>
 * </ul>
 *
 * <h2>会话枚举（SPI 的 {@link #findConversationIds()}）</h2>
 * <ul>
 * <li>唯一真实来源是<b>数据键本身</b>：按<b>当前身份</b>的命名空间
 * {@code chat:mem:<tenantId>:<userId>:{<escapedId>}} 通过统一有界扫描抽象执行 SCAN，
 * 只接受"以右花括号结尾"的数据键（排除 staging / :ver / :gen），反转义 id 后去重排序。</li>
 * <li><b>为什么不返回空表/抛错</b>：那是 SPI 的调用方（会话列举、诊断）会当成"没有会话"的假事实，
 * 抛 {@code UnsupportedOperationException} 更会让整条调用链失败；而数据键确实携带着 id，
 * 扫描是唯一诚实的答案。</li>
 * <li><b>扫描失败/超限</b>：SCAN 在超大库上是 O(keyspace) 的重操作，本方法只作诊断/低频面
 * （生产主链路不调用它）；失败或预算超限抛 {@code AiStateUnavailableException}，不返回部分集合或假空。</li>
 * </ul>
 *
 * <h2>身份键形</h2>
 * <p>所有键都必须含 {@code <tenantId>:<userId>} 身份段；无身份上下文拼键直接失败。</p>
 *
 * <h2>已知未覆盖</h2>
 * <ul>
 * <li>合并写有<b>有界</b>重试（{@value #MERGE_ATTEMPTS} 次）：并发写密集到每次 CAS 都落空时本次记忆写
 * 失败并计入降级（{@code W1_MEMORY_WRITE}），不无限重试、不改变对话结果；旧历史保持可读。</li>
 * <li>{@link #saveAll}（官方 SPI 的整窗覆盖）仍是能力面：它不参与合并也不看版本键，
 * 生产写入口已全部换到 {@link #upsertRun} / {@link #replaceWindow}；与它们混用时 {@code saveAll}
 * 仍是最后写入者胜。</li>
 * <li>整窗替换（压缩写回）被并发写顶掉时<b>这一轮的压缩结果不落窗口</b>（只进台账/快照）：
 * 下一轮重新压缩；窗口内容因此在两轮之间保持"未压"的旧形态，属预期（不允许覆盖新消息换压缩）。</li>
 * <li>客户端超时但服务端 RENAME 已成功：调用方看到失败，但数据已提交（下一次读取即可见）。</li>
 * <li>会话枚举（{@link #findConversationIds()}）是 O(keyspace) 的 SCAN（见类注释）：只作诊断/低频面，
 * 不适合放进请求热路径；新增会话落盘后即出现在数据键枚举中。</li>
 * <li>销毁与写回的交错只能"事后撤销"：复检命中后那次撤销 DEL 本身失败时仍会留一份带 TTL 的键
 * （WARN 里带键名，由销毁重试对账补删）——不为此引入跨键事务。</li>
 * </ul>
 */
public class RedisChatMemoryRepository implements RunUpsertChatMemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(RedisChatMemoryRepository.class);

    public static final String KEY_PREFIX = "chat:mem:";

    /**
     * staging 键前缀；与 final 键共享 {@code {<escapedId>}} hash tag。
     */
    static final String STAGING_PREFIX = KEY_PREFIX + "staging:";

    private static final String STAGING_INDEX_PREFIX = KEY_PREFIX + "staging:idx:";

    /**
     * staging 脚本标记（测试替身据此分派；不要改动与脚本正文不一致）。
     */
    static final String STAGE_WRITE_MARK = "STAGE_WRITE";

    private static final RedisScript<Long> STAGE_WRITE = new DefaultRedisScript<>("""
            -- STAGE_WRITE
            local ttl = tonumber(ARGV[1])
            for i = 3, #ARGV do redis.call('RPUSH', KEYS[1], ARGV[i]) end
            redis.call('SADD', KEYS[2], ARGV[2])
            if ttl and ttl > 0 then
              redis.call('PEXPIRE', KEYS[1], ttl)
              redis.call('PEXPIRE', KEYS[2], ttl)
            end
            return #ARGV - 2
            """, Long.class);

    private static final RedisScript<Long> STAGING_COMMIT = new DefaultRedisScript<>("""
            -- STAGING_COMMIT
            redis.call('RENAME', KEYS[1], KEYS[2])
            redis.call('SREM', KEYS[3], ARGV[1])
            local ttl = tonumber(ARGV[2])
            if ttl and ttl > 0 then redis.call('PEXPIRE', KEYS[3], ttl) end
            if redis.call('SCARD', KEYS[3]) == 0 then redis.call('DEL', KEYS[3]) end
            return 1
            """, Long.class);

    private static final RedisScript<Long> STAGING_DISCARD = new DefaultRedisScript<>("""
            -- STAGING_DISCARD
            local deleted = redis.call('DEL', KEYS[1])
            redis.call('SREM', KEYS[2], ARGV[1])
            local ttl = tonumber(ARGV[2])
            if ttl and ttl > 0 then redis.call('PEXPIRE', KEYS[2], ttl) end
            if redis.call('SCARD', KEYS[2]) == 0 then redis.call('DEL', KEYS[2]) end
            return deleted
            """, Long.class);

    /**
     * 合并 CAS 脚本标记（测试替身据此分派；不要改动与脚本正文不一致）。
     */
    static final String MERGE_CAS_MARK = "MERGE_CAS";

    private static final RedisScript<Long> MERGE_CAS = new DefaultRedisScript<>(
            "-- MERGE_CAS\n" + "local expected = ARGV[1]\n" + "local expectedGen = ARGV[2]\n"
                    + "local mode = ARGV[3]\n" + "local ttl = tonumber(ARGV[4])\n"
                    + "local gen = redis.call('GET', KEYS[4])\n" + "if not gen then gen = '0' end\n"
                    + "if gen ~= expectedGen then return -2 end\n"
                    + "local current = redis.call('GET', KEYS[3])\n"
                    + "if not current then current = '0' end\n" + "if current ~= expected then return -1 end\n"
                    + "if mode == 'delete' then\n" + "  redis.call('DEL', KEYS[2])\n" + "else\n"
                    + "  redis.call('RENAME', KEYS[1], KEYS[2])\n" + "end\n"
                    + "redis.call('SREM', KEYS[5], ARGV[5])\n" + "if ttl and ttl > 0 then\n"
                    + "  if mode ~= 'delete' then redis.call('PEXPIRE', KEYS[2], ttl) end\n"
                    + "  redis.call('PEXPIRE', KEYS[3], ttl)\n" + "  redis.call('PEXPIRE', KEYS[4], ttl)\n"
                    + "  redis.call('PEXPIRE', KEYS[5], ttl)\n" + "end\n"
                    + "if redis.call('SCARD', KEYS[5]) == 0 then redis.call('DEL', KEYS[5]) end\n"
                    + "redis.call('INCR', KEYS[3])\n" + "return 1\n",
            Long.class);

    /**
     * 合并 CAS 版本键后缀（同 hash tag ⇒ 同槽）。
     */
    static final String VERSION_SUFFIX = ":ver";

    /**
     * 清空代次键后缀（tombstone；同 hash tag ⇒ 同槽）。
     *
     * <p>清空/销毁时<b>推进</b>这个计数器（不是删除版本键）：写者启动时读到的代次一旦与落地时的
     * 代次不同，就说明"我读完之后历史被清空过"，本次写回（含全部重试）必须作废。
     */
    static final String GENERATION_SUFFIX = ":gen";

    /**
     * {@code MERGE_CAS} 的返回值：代次已变（写回期间被清空）⇒ 放弃本次写回、不重试。
     */
    private static final long CAS_SUPERSEDED = -2L;

    /**
     * 清空脚本标记（测试替身据此分派；不要改动与脚本正文不一致）。
     */
    static final String CLEAR_MARK = "MEMORY_CLEAR";

    /**
     * 原子清空：{@code DEL} 数据键 + 推进代次（tombstone）+ 推进版本 + 续两个计数器的 TTL。
     *
     * <p>三个键 {@code [data, version, generation]} 共用一个 hash tag（Cluster 同槽）。
     *
     * <p>为什么必须是一条脚本而不是三条单键命令：若清空分三步执行，会出现"代次已推进、数据还没删"
     * 的中间态 —— 这期间启动的写者会读到<b>新代次 + 旧窗口</b>，它的 CAS 与清空同时成立，于是把
     * 旧历史原样写回来（清空的原子性缺口）。脚本里"删数据"与"推进代次"同一时刻生效，写者只可能
     * 落在清空<b>之前</b>（代次被推进 ⇒ 作废）或<b>之后</b>（看到空窗与新代次 ⇒ 正常写自己的块）。
     *
     * <p>ARGV[1] = TTL 毫秒（0 = 不续 TTL）。
     */
    private static final RedisScript<Long> MEMORY_CLEAR = new DefaultRedisScript<>(
            "-- MEMORY_CLEAR\n" + "local ttl = tonumber(ARGV[1])\n" + "redis.call('DEL', KEYS[1])\n"
                    + "redis.call('INCR', KEYS[3])\n" + "redis.call('INCR', KEYS[2])\n"
                    + "if ttl and ttl > 0 then\n" + "  redis.call('PEXPIRE', KEYS[2], ttl)\n"
                    + "  redis.call('PEXPIRE', KEYS[3], ttl)\n" + "end\n" + "return 1\n",
            Long.class);

    /**
     * 合并写的最多重试次数（每次重试都重读窗口再合并）。
     */
    static final int MERGE_ATTEMPTS = 5;

    /**
     * 合并写 CAS 落空后的有界指数退避（毫秒，带小抖动错开并发重试）。
     */
    private static final long MERGE_RETRY_BASE_BACKOFF_MS = 10L;

    private static final long MERGE_RETRY_MAX_BACKOFF_MS = 80L;

    /**
     * {@link #findConversationIds()} 的 SCAN 批量（每次往返探测的键数；诊断面不需要更激进）。
     */
    static final int SCAN_COUNT = 256;

    private static final RedisClusterScanSupport.ScanBudget CONVERSATION_SCAN_BUDGET = RedisClusterScanSupport.ScanBudget
            .of(4096, 4096, Duration.ofSeconds(2));

    private final StringRedisTemplate redis;

    private final MessageJsonCodec codec;

    /**
     * 会话销毁守卫（可空）：非空且该会话已销毁时，{@link #saveAll} 拒绝写回。
     *
     * <p>为什么守卫放在写口而不是删口：销毁端点清掉记忆后，在跑轮次的终局仍会整窗
     * {@code saveAll}（{@code ResilientChatService#convergeMemory}）。不拦这一笔，用户刚销毁的
     * 会话会在几秒后“复活”。读/删除不受影响 —— 销毁流程自己必须能删、重复销毁必须幂等。
     * 单测/非 Spring 装配保持三参构造（守卫为 null），语义不变。
     */
    private final ConversationPurgeGuard purgeGuard;

    private volatile Duration ttl;

    private volatile Function<String, Set<String>> activeRunLookup;

    public RedisChatMemoryRepository(StringRedisTemplate redis, MessageJsonCodec codec, Duration ttl) {
        this(redis, codec, ttl, null);
    }

    public RedisChatMemoryRepository(StringRedisTemplate redis, MessageJsonCodec codec, Duration ttl,
                                     ConversationPurgeGuard purgeGuard) {
        this(redis, codec, ttl, purgeGuard, null);
    }

    public RedisChatMemoryRepository(StringRedisTemplate redis, MessageJsonCodec codec, Duration ttl,
                                     ConversationPurgeGuard purgeGuard, Function<String, Set<String>> activeRunLookup) {
        this.redis = redis;
        this.codec = codec;
        this.ttl = AiProperties.effectiveSessionContentTtl(ttl);
        this.purgeGuard = purgeGuard;
        this.activeRunLookup = activeRunLookup;
    }

    public void setActiveRunLookup(Function<String, Set<String>> activeRunLookup) {
        this.activeRunLookup = activeRunLookup;
    }

    public Duration getTtl() {
        return this.ttl;
    }

    /**
     * 暴露内部数据键名，供实验脚本核对键结构。
     *
     * <p>注意键形含身份段与 hash tag：{@code chat:mem:<tenantId>:<userId>:{<escapedId>}}
     * （不是 {@code KEY_PREFIX + id}）。
     */
    public String keyFor(String conversationId) {
        return key(conversationId);
    }

    /**
     * 数据键：{@code chat:mem:<tenantId>:<userId>:{<escapedId>}}（无身份上下文拼键失败）。
     *
     * <p>身份段进键：两个租户/用户用同一个 conversationId（sessionId）是合法且必然的，
     * 键面分开之后读、写、删都不需要先查归属。tag 仍是 {@code {<escapedId>}} —— staging 与 final
     * 逐字同 tag，{@code RENAME} 在 Cluster 下同槽。
     */
    private String key(String conversationId) {
        return KEY_PREFIX + TenantKeyScope.currentSegment() + "{" + escapedId(conversationId) + "}";
    }

    /**
     * staging 键：{@code chat:mem:staging:<tenantId>:<userId>:{<escapedId>}:<uuid>}。
     *
     * <p>hash tag 必须放在 staging 前缀之后、uuid 之前 —— 这样它与 final 键
     * {@code chat:mem:<tenantId>:<userId>:{<escapedId>}} 的 tag 逐字相同，{@code RENAME} 在 Cluster 下同槽。
     */
    static String stagingKey(String conversationId, String token) {
        return stagingKeyPrefix(conversationId) + token;
    }

    public static String stagingKeyPrefix(String conversationId) {
        return STAGING_PREFIX + TenantKeyScope.currentSegment() + "{" + escapedId(conversationId) + "}:";
    }

    public static String stagingIndexKey(String conversationId) {
        return stagingIndexKey(conversationId, TenantKeyScope.currentSegment());
    }

    /**
     * 显式身份版本的 staging 索引键：续期等<b>异步/跨上下文</b>路径不得依赖 ThreadLocal 身份。
     */
    public static String stagingIndexKey(String conversationId, long tenantId, long userId) {
        return stagingIndexKey(conversationId, TenantKeyScope.segmentOf(tenantId, userId));
    }

    private static String stagingIndexKey(String conversationId, String segment) {
        return STAGING_INDEX_PREFIX + segment + "{" + escapedId(conversationId) + "}";
    }

    public List<String> stagingKeys(String conversationId) {
        Set<String> tokens = this.redis.opsForSet().members(stagingIndexKey(conversationId));
        if (CollectionUtils.isEmpty(tokens)) {
            return List.of();
        }
        return tokens.stream().filter(StringUtils::isNotBlank)
                .map(token -> stagingKey(conversationId, token)).toList();
    }

    public List<Long> deleteStagingKeys(String conversationId, List<String> keys) {
        if (CollectionUtils.isEmpty(keys)) {
            return List.of();
        }
        String prefix = stagingKeyPrefix(conversationId);
        byte[] script = STAGING_DISCARD.getScriptAsString().getBytes(StandardCharsets.UTF_8);
        byte[] index = stagingIndexKey(conversationId).getBytes(StandardCharsets.UTF_8);
        byte[] ttl = Long.toString(stagingTtlMillis()).getBytes(StandardCharsets.UTF_8);
        List<Long> out = new ArrayList<>(CollectionUtils.size(keys));
        for (int from = 0; from < CollectionUtils.size(keys); from += 64) {
            List<String> batch = keys.subList(from, Math.min(CollectionUtils.size(keys), from + 64));
            List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
                for (String key : batch) {
                    if (key == null || !Strings.CS.startsWith(key, prefix)) {
                        throw new IllegalArgumentException("staging key does not belong to conversation");
                    }
                    String token = Strings.CS.removeStart(key, prefix);
                    connection.scriptingCommands().eval(script, ReturnType.INTEGER, 2,
                            key.getBytes(StandardCharsets.UTF_8), index, token.getBytes(StandardCharsets.UTF_8), ttl);
                }
                return null;
            });
            if (CollectionUtils.size(results) < CollectionUtils.size(batch)) {
                throw new IllegalStateException("staging delete pipeline result incomplete");
            }
            for (Object result : results) {
                out.add(result instanceof Number number ? number.longValue() : -1L);
            }
        }
        return List.copyOf(out);
    }

    private static String requireId(String conversationId) {
        return SessionKeyCodec.requireId(conversationId);
    }

    /**
     * 无碰撞转义（B2 起共用 {@link SessionKeyCodec}，与 transcript 键同一份实现）。
     *
     * <p>不在这里保留第二份字符串替换：两套转义一旦漂移，同一会话的记忆键与 transcript 键会落到
     * 不同 slot（Cluster 下同会话多键的 RENAME/共槽前提直接失效）。
     */
    private static String escapedId(String conversationId) {
        return SessionKeyCodec.escapedId(conversationId);
    }

    /**
     * 列出<b>当前归属</b>仍存活的会话 id（SPI 契约面，见类注释"会话枚举"）。
     *
     * <p>按<b>当前身份</b>的数据键命名空间调用统一的 {@link RedisClusterScanSupport} 有界原语：
     * <ul>
     * <li>pattern = 数据键前缀 {@code chat:mem:<tenantId>:<userId>:}
     *     加一个通配的 hash tag（以左花括号开头）；</li>
     * <li>只接受以右花括号结尾的键 —— 数据键的 tag 就是这个 id；{@code :ver} / {@code :gen} /
     *     {@code staging:} 三类键因此不会混进来；</li>
     * <li>反转义 hash tag 内的 id，去重、排序后返回（真实 id，不是"假空"）；</li>
     * <li>standalone 与 Cluster 走同一有界扫描抽象，游标关闭、全局去重、结果键数、游标推进和
     *     总工作时间预算一致；零匹配的大 keyspace 也受工作量预算约束；</li>
     * <li>超限或扫描失败都抛出 {@code AiStateUnavailableException}，不返回部分集合。</li>
     * </ul>
     *
     * <p><b>成本与口径</b>：SCAN 是 O(keyspace) 的遍历，本方法因此<b>只服务 SPI/诊断</b>（生产主链路
     * 不调用）。返回的是<b>数据键仍在</b>的会话（租户/用户命名空间由键形保证隔离，不跨身份探测）。
     */
    @Override
    public List<String> findConversationIds() {
        String prefix = KEY_PREFIX + TenantKeyScope.currentSegment();
        ScanOptions options = ScanOptions.scanOptions().match(prefix + "{*").count(SCAN_COUNT).build();
        List<String> keys = RedisClusterScanSupport.scan(this.redis, options, CONVERSATION_SCAN_BUDGET);
        Set<String> ids = new TreeSet<>();
        for (String key : keys) {
            String id = conversationIdOfKey(key, prefix);
            if (id != null) {
                ids.add(id);
            }
        }
        return List.copyOf(ids);
    }

    /**
     * 数据键 → 会话 id：只认 {@code <prefix>{<escapedId>}} 形态（以右花括号结尾、tag 内无花括号）。
     *
     * @return 反转义后的 id；不是数据键返回 {@code null}
     */
    private static String conversationIdOfKey(String key, String prefix) {
        if (key == null || !Strings.CS.startsWith(key, prefix) || !Strings.CS.endsWith(key, "}")) {
            return null;
        }
        String inner = Strings.CS.removeStart(key, prefix);
        if (StringUtils.length(inner) < 3 || inner.charAt(0) != '{' || Strings.CS.indexOf(inner, "{", 1) >= 0
                || Strings.CS.indexOf(inner, "}", 1) != StringUtils.length(inner) - 1) {
            return null;
        }
        return unescapeId(StringUtils.substring(inner, 1, StringUtils.length(inner) - 1));
    }

    /**
     * {@link #escapedId(String)} 的逆操作（顺序相反：先还原花括号，最后还原 {@code %}）。
     */
    private static String unescapeId(String escaped) {
        return StringUtils.replaceEach(escaped,
                new String[]{"%7D", "%7B", "%25"}, new String[]{"}", "{", "%"});
    }

    /**
     * 该会话是否仍有<b>存活</b>的记忆数据键。
     *
     * <p>对外公开是给会话销毁用的"删净判据"：销毁不能只凭枚举/目录（stale、缺成员都见过），
     * 必须看数据键本身是否真的不在了。
     */
    public boolean hasLiveMemory(String conversationId) {
        return BooleanUtils.isTrue(this.redis.hasKey(key(conversationId)));
    }

    /**
     * 读会话历史的当前数据键（不回写、不迁移）。
     */
    @Override
    public List<Message> findByConversationId(String conversationId) {
        String finalKey = key(conversationId);
        List<String> rawMessages = this.redis.opsForList().range(finalKey, 0, -1);
        if (CollectionUtils.isEmpty(rawMessages)) {
            return List.of();
        }
        return this.codec.deserializeAll(rawMessages);
    }

    /**
     * 整窗口覆盖写。
     *
     * <p>非空路径先在<b>单键脚本</b>里把新窗口写入与 final 同槽的 staging 并设置 TTL，再
     * {@code RENAME} 原子覆盖 final —— 任一步失败都只清理 staging，旧历史保持可读。
     * 落盘即完成。
     *
     * <p>空（或 null，防御）列表等价于"清空该会话记忆"：委托 {@link #deleteByConversationId}
     * （同槽脚本删数据）。
     */
    @Override
    public void saveAll(String conversationId, List<Message> messages) {
        String finalKey = key(conversationId); // 先校验 id：空白 id 在序列化/Redis 之前失败
        // 会话销毁后的写回守卫：在跑轮次终局的整窗收敛会走到这里，命中即拒绝（否则刚销毁的会话复活）。
        // 守卫读失败会抛出（fail-closed，见 ConversationPurgeGuard）：宁可本次记忆写失败并 WARN，
        // 也不能在"守卫状态不可知"时把已销毁会话的历史悄悄写回来。
        if (this.purgeGuard != null && this.purgeGuard.isArmed(conversationId)) {
            log.warn("session purged (purge guard active), refusing memory write-back conversationId={} key={} (purged session must not revive)",
                    conversationId, finalKey);
            return;
        }
        if (CollectionUtils.isEmpty(messages)) {
            deleteByConversationId(conversationId);
            return;
        }
        // 先序列化：序列化失败没有任何 Redis 副作用
        List<String> payload = this.codec.serializeAll(messages);
        String stagingToken = UUID.randomUUID().toString();
        String stagingKey = stagingKey(conversationId, stagingToken);
        boolean renamed = false;
        boolean aborted = false;
        try {
            stagePayload(conversationId, stagingKey, stagingToken, payload);
            this.redis.execute(STAGING_COMMIT, List.of(stagingKey, finalKey, stagingIndexKey(conversationId)),
                    stagingToken, Long.toString(stagingTtlMillis()));
            renamed = true;
        } finally {
            if (!renamed) {
                deleteStagingQuietly(conversationId, stagingKey);
            }
            // 复检必须放在 finally：RENAME 可能<b>服务端已生效、回包丢失</b>（Lettuce 超时/断连）——
            // 那时异常从 try 抛出、renamed 仍是 false，但 final 键已经落地。复检放在 try 之后就会
            // 被异常整个跳过，正是"销毁已 complete、写回却复活"的那个窗口。
            // 异常本身照旧向上抛（不吞错误）：这里只负责"若已落地且守卫已装，就撤销它"。
            if (isPurgeArmedAfterWrite(conversationId, finalKey)) {
                // 入口检查通过之后销毁流程才装了守卫（并已删过一次记忆）：这一笔落地就是"复活"。
                discardWrittenMemory(conversationId, finalKey);
                aborted = true;
            }
        }
        if (aborted) {
            return;
        }
        slideCasCounters(finalKey);
    }

    /**
     * 按轮合并写回（{@link RunUpsertChatMemoryRepository} 的唯一实现）。
     *
     * <h2>为什么不是"整窗覆盖"</h2>
     * 同一会话可以同时有多条 run 在写（挂起轮续跑 + 新开一轮是明确允许的规格），每个 run 只持有自己
     * 的快照历史。整窗覆盖会把另一条 run 的成功轮从 {@code /history}（唯一读源）里删掉。这里按
     * {@link MemoryTurn} 只替换/追加<b>本 run 的块</b>，其余块原样保留（见 {@link RunMemoryMerge}）。
     *
     * <h2>读-改-写必须是会话级 CAS</h2>
     * 合并结果依赖"读到的窗口"，多实例下两个写者会读到同一份旧窗。因此：
     * <ol>
     * <li>先读<b>版本键</b> {@code chat:mem:<t>:<u>:{<id>}:ver} 与<b>清空代次</b>
     *     {@code chat:mem:<t>:<u>:{<id>}:gen}（同 hash tag ⇒ 同槽），以及窗口原文；</li>
     * <li>在本地算出合并后的窗口，写入 staging（与 final 同槽，单键脚本带 TTL）；</li>
     * <li>{@code MERGE_CAS} 脚本原子地"比对版本与代次 → RENAME staging 到 final → 推进版本"；
     *     版本不符 = 有人在我们读之后写过 ⇒ <b>清 staging、重读、重算</b>（不丢自己这一块，
     *     也不覆盖别人那一块 —— "只拒绝旧写"仍会丢掉一个成功轮）；</li>
     * <li><b>代次不符 = 本次写回期间历史被清空过 ⇒ 直接放弃、不重试</b>。代次在<b>本次调用开始时
     *     读一次</b>并贯穿所有重试：重试若改用清空后的新代次，就等于把手里那份清空前的历史再写一遍。</li>
     * <li>重试用尽才上抛（调用方按记忆写失败计数，不改变本轮对话结果）。</li>
     * </ol>
     * 两个计数器都随会话 TTL 滑动；{@link #deleteByConversationId} <b>推进</b>它们（tombstone），
     * 而不是删除 —— 删掉版本键会让"清空前读到 0、清空后仍读 0"的写者重新对上版本，历史因此复活。
     *
     * <p><b>失败安全</b>与整窗写同口径：新窗口先落到 staging，CAS 成功前旧历史一直可读；
     * 任一步失败只清理 staging，<b>绝不先删旧历史</b>。销毁守卫（入口 + 落盘后复检）照旧生效。
     */
    @Override
    public boolean upsertRun(String conversationId, MemoryTurn turn, List<Message> messages, int maxMessages,
                             boolean replaceRunBlock) {
        String finalKey = key(conversationId); // 先校验 id：空白 id 在序列化/Redis 之前失败
        if (this.purgeGuard != null && this.purgeGuard.isArmed(conversationId)) {
            log.warn("session purged (purge guard active), refusing per-run memory write-back conversationId={} key={} runId={}",
                    conversationId, finalKey, turn == null ? null : turn.runId());
            return false;
        }
        String versionKey = versionKey(finalKey);
        String generationKey = generationKey(finalKey);
        List<Message> incoming = ObjectUtils.getIfNull(messages, List.of());
        PinnedRuns pinnedRuns = pinnedRunIds(conversationId);
        // 代次只读一次：本次写回启动之后发生的任何清空，都会让下面每一次 CAS（含重试）作废。
        String expectedGeneration = readCounter(generationKey);
        for (int attempt = 1; attempt <= MERGE_ATTEMPTS; attempt++) {
            String expectedVersion = readCounter(versionKey);
            MergeAttempt merge = prepareMerge(conversationId, finalKey, turn, incoming, replaceRunBlock, maxMessages,
                    pinnedRuns.isAvailable() ? pinnedRuns.ids() : null);
            if (isUnchangedWindow(merge, finalKey)) {
                return true;
            }
            merge = stageMerge(conversationId, merge);
            Long applied = executeMergeCas(conversationId, finalKey, versionKey, generationKey, expectedVersion,
                    expectedGeneration, merge);
            MergeOutcome outcome = settleMergeApplied(conversationId, finalKey, turn, applied, merge);
            if (outcome == MergeOutcome.ABANDONED) {
                return false;
            }
            if (outcome == MergeOutcome.LANDED) {
                return true;
            }
            if (log.isDebugEnabled()) {
                log.debug("memory window merge CAS missed (retry {}/{}) conversationId={} runId={}", attempt, MERGE_ATTEMPTS,
                        conversationId, turn == null ? null : turn.runId());
            }
            if (attempt < MERGE_ATTEMPTS) {
                pauseBeforeMergeRetry(attempt);
            }
        }
        throw new IllegalStateException("memory window merge CAS missed " + MERGE_ATTEMPTS
                + " times in a row (concurrent writes too dense) conversationId=" + conversationId);
    }

    /**
     * CAS 落空后的有界退避：并发重试若紧循环会持续相互顶掉；按尝试次数指数退避并叠加小抖动，
     * 保留有界尝试次数与最终失败可观测性（不串行化、不扩大重试上限）。
     */
    private static void pauseBeforeMergeRetry(int attempt) {
        long base = Math.min(MERGE_RETRY_MAX_BACKOFF_MS,
                MERGE_RETRY_BASE_BACKOFF_MS << Math.min(attempt - 1, 3));
        long delayMillis = Math.min(MERGE_RETRY_MAX_BACKOFF_MS,
                base + ThreadLocalRandom.current().nextLong(base / 2 + 1L));
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private enum MergeOutcome {
        LANDED, ABANDONED, RETRY
    }

    private MergeOutcome settleMergeApplied(String conversationId, String finalKey, MemoryTurn turn,
                                            Long applied, MergeAttempt merge) {
        if (applied != null && applied == CAS_SUPERSEDED) {
            discardStaging(conversationId, merge.stagingKey());
            // 写回期间历史被清空：放弃这一笔。重试等于把手里那份清空前的历史再写一遍。
            log.warn("memory cleared during this write-back (generation changed), abandoning write conversationId={} runId={}"
                    + " (pre-clear turns must not resurrect history)", conversationId, turn == null ? null : turn.runId());
            return MergeOutcome.ABANDONED;
        }
        if (applied != null && applied > 0L) {
            afterMergeLanded(conversationId, finalKey);
            return MergeOutcome.LANDED;
        }
        // CAS 落空：另一写者在我们读之后动了窗口 ⇒ 清 staging、重读、重算。
        discardStaging(conversationId, merge.stagingKey());
        return MergeOutcome.RETRY;
    }

    private boolean isUnchangedWindow(MergeAttempt merge, String finalKey) {
        // 逐条比较类型/正文/工具调用/结果/metadata，避免 metadata 键序影响相等判断。
        if (!isSameWindow(merge.merged(), merge.current())) {
            return false;
        }
        // 窗口没变：不写 staging、不推进版本；计数器仍续期，避免在飞写回误判清空代次。
        slideCasCounters(finalKey);
        return true;
    }

    private MergeAttempt prepareMerge(String conversationId, String finalKey, MemoryTurn turn, List<Message> incoming,
                                      boolean replaceRunBlock, int maxMessages, Set<String> pinnedRunIds) {
        List<String> currentRaw = rawWindow(finalKey);
        List<Message> current = CollectionUtils.isEmpty(currentRaw) ? List.of() : this.codec.deserializeAll(currentRaw);
        List<Message> merged = RunMemoryMerge.merge(current, incoming, turn, replaceRunBlock, maxMessages, pinnedRunIds);
        List<String> payload = this.codec.serializeAll(merged);
        return new MergeAttempt(current, merged, payload, "", null);
    }

    private MergeAttempt stageMerge(String conversationId, MergeAttempt merge) {
        if (CollectionUtils.isEmpty(merge.payload())) {
            return merge;
        }
        String stagingToken = UUID.randomUUID().toString();
        String stagingKey = stagingKey(conversationId, stagingToken);
        stagePayload(conversationId, stagingKey, stagingToken, merge.payload());
        return new MergeAttempt(merge.current(), merge.merged(), merge.payload(), stagingToken, stagingKey);
    }

    private Long executeMergeCas(String conversationId, String finalKey, String versionKey, String generationKey,
                                 String expectedVersion, String expectedGeneration, MergeAttempt merge) {
        try {
            return this.redis.execute(MERGE_CAS,
                    List.of(merge.stagingKey() == null ? finalKey : merge.stagingKey(), finalKey, versionKey, generationKey,
                            stagingIndexKey(conversationId)),
                    expectedVersion, expectedGeneration, CollectionUtils.isEmpty(merge.payload()) ? "delete" : "rename",
                    Long.toString(stagingTtlMillis()), merge.stagingToken());
        } catch (RuntimeException ex) {
            discardStaging(conversationId, merge.stagingKey());
            throw ex;
        }
    }

    private void discardStaging(String conversationId, String stagingKey) {
        if (stagingKey != null) {
            deleteStagingQuietly(conversationId, stagingKey);
        }
    }

    private record MergeAttempt(List<Message> current, List<Message> merged, List<String> payload, String stagingToken,
                                String stagingKey) {
    }

    /**
     * 合并结果已落盘：只剩销毁复检。
     */
    private void afterMergeLanded(String conversationId, String finalKey) {
        if (isPurgeArmedAfterWrite(conversationId, finalKey)) {
            discardWrittenMemory(conversationId, finalKey);
        }
    }

    /**
     * 活跃 run 查询的三态结果：{@code available=false}（查询不可用）⇒ 调用方跳过裁剪；
     * {@code available=true} 时 {@code ids} 可为空集（查询成功但没有活跃 run ⇒ 正常裁剪）。
     * 用私有 record 承载，不用 Optional 包集合。
     */
    private record PinnedRuns(boolean available, Set<String> ids) {

        private static PinnedRuns unavailable() {
            return new PinnedRuns(false, Set.of());
        }

        private static PinnedRuns of(Set<String> ids) {
            return new PinnedRuns(true, ObjectUtils.getIfNull(ids, Set.of()));
        }

        private boolean isAvailable() {
            return this.available;
        }
    }

    private PinnedRuns pinnedRunIds(String conversationId) {
        Function<String, Set<String>> lookup = this.activeRunLookup;
        if (lookup == null) {
            return PinnedRuns.of(Set.of());
        }
        try {
            return PinnedRuns.of(lookup.apply(conversationId));
        } catch (RuntimeException ex) {
            log.warn("active run lookup failed, skipping message trim in this merge conversationId={}", conversationId, ex);
            return PinnedRuns.unavailable();
        }
    }

    /**
     * 合并 CAS 的版本键：与数据键同 hash tag（Cluster 同槽，脚本不跨槽）。
     */
    private String versionKey(String dataKey) {
        return dataKey + VERSION_SUFFIX;
    }

    /**
     * 读一次窗口快照（版本 + 清空代次 + 消息）：压缩写回用它当 CAS 基线。
     *
     * <p>计数器<b>先读</b>、窗口<b>后读</b>：这期间任何写者推进版本，写回时的 CAS 必然落空
     * （保守方向：宁可放弃一次压缩写，也不拿旧内容覆盖新消息）。本方法是后台压缩纯读口，
     * 不触发用户活动续期。
     */
    @Override
    public MemoryWindowSnapshot readWindow(String conversationId) {
        String finalKey = key(conversationId);
        long version = counterValue(readCounter(versionKey(finalKey)));
        long generation = counterValue(readCounter(generationKey(finalKey)));
        List<String> raw = rawWindow(finalKey);
        return new MemoryWindowSnapshot(version, generation,
                CollectionUtils.isEmpty(raw) ? List.of() : this.codec.deserializeAll(raw));
    }

    /**
     * 整窗替换（压缩 / 记忆窗口写回专用，见 {@link RunUpsertChatMemoryRepository#replaceWindow}）。
     *
     * <p><b>一次 CAS，不重试</b>：内容就是压缩算出来的那一份；重试等于拿旧内容覆盖别人在这期间写入的
     * 新消息。版本或代次与基线不符 ⇒ 放弃（返回 {@code false}），调用方记 WARN + W1，下一轮重算。
     * 落盘仍是 staging + {@code RENAME}（失败安全与整窗写同口径），并复用同一个 {@code MERGE_CAS}
     * 脚本（比对版本/代次 → 覆盖 → 推进版本），因此清空守卫、TTL、Cluster 同槽都不变。
     */
    @Override
    public boolean replaceWindow(String conversationId, MemoryWindowSnapshot baseline, List<Message> messages) {
        if (baseline == null) {
            throw new IllegalArgumentException("whole-window write-back requires the window snapshot taken during compaction"
                    + " (otherwise concurrent rewrites cannot be detected)");
        }
        String finalKey = key(conversationId); // 先校验 id
        if (this.purgeGuard != null && this.purgeGuard.isArmed(conversationId)) {
            log.warn("session purged (purge guard active), refusing whole-window memory write-back conversationId={} key={}", conversationId, finalKey);
            return false;
        }
        List<String> payload = this.codec.serializeAll(ObjectUtils.getIfNull(messages, List.of()));
        String stagingToken = CollectionUtils.isEmpty(payload) ? "" : UUID.randomUUID().toString();
        String stagingKey = CollectionUtils.isEmpty(payload) ? null : stagingKey(conversationId, stagingToken);
        if (stagingKey != null) {
            stagePayload(conversationId, stagingKey, stagingToken, payload);
        }
        Long applied;
        try {
            applied = this.redis.execute(MERGE_CAS,
                    List.of(stagingKey == null ? finalKey : stagingKey, finalKey, versionKey(finalKey),
                            generationKey(finalKey), stagingIndexKey(conversationId)),
                    Long.toString(baseline.version()), Long.toString(baseline.generation()),
                    CollectionUtils.isEmpty(payload) ? "delete" : "rename", Long.toString(stagingTtlMillis()), stagingToken);
        } catch (RuntimeException ex) {
            if (stagingKey != null) {
                deleteStagingQuietly(conversationId, stagingKey);
            }
            throw ex;
        }
        if (applied != null && applied == CAS_SUPERSEDED) {
            if (stagingKey != null) {
                deleteStagingQuietly(conversationId, stagingKey);
            }
            log.warn("whole-window write-back abandoned: session cleared during compaction conversationId={} (no write, no retry)", conversationId);
            return false;
        }
        if (applied != null && applied > 0L) {
            afterMergeLanded(conversationId, finalKey);
            return true;
        }
        if (stagingKey != null) {
            deleteStagingQuietly(conversationId, stagingKey);
        }
        log.warn("whole-window write-back abandoned: window rewritten by another writer after compaction (expected version={}) conversationId={}"
                + " (no retry, no overwrite with stale content)", baseline.version(), conversationId);
        return false;
    }

    private static long counterValue(String raw) {
        return NumberUtils.toLong(raw, 0L);
    }

    /**
     * 清空代次键（tombstone）：与数据键同 hash tag（Cluster 同槽）。
     */
    private String generationKey(String dataKey) {
        return dataKey + GENERATION_SUFFIX;
    }

    /**
     * 把两个 CAS 计数器与数据键<b>一起续到同一会话 TTL</b>。
     *
     * <p>为什么每条路径都要续：数据键的 TTL 在每次成功写入（以及等值早退/读快照）时被看作"会话还活着"，
     * 而计数器只在合并写与清空时设过 TTL —— 不一起续就会<b>先于数据键过期</b>：{@code :gen} 归 0 之后，
     * 一个"写回期间并没有被清空"的写者会拿到 {@code -2}，被误判成清空而放弃写回（历史静默不落盘）。
     *
     * <p>EXPIRE 不存在的键是空操作（不会凭空造键）；TTL 未配置（{@code <=0}）时整段跳过。
     */
    private void slideCasCounters(String dataKey) {
        long ttlMillis = stagingTtlMillis();
        if (ttlMillis <= 0L) {
            return;
        }
        Duration ttl = Duration.ofMillis(ttlMillis);
        expireQuietly(versionKey(dataKey), ttl);
        expireQuietly(generationKey(dataKey), ttl);
    }

    /**
     * 续 TTL 失败只 WARN：数据本身没变，下一次成功写入会再续。
     */
    private void expireQuietly(String counterKey, Duration ttl) {
        try {
            this.redis.expire(counterKey, ttl);
        } catch (RuntimeException ex) {
            log.warn("conversation memory counter TTL refresh failed (next successful write refreshes again) key={}", counterKey, ex);
        }
    }

    /**
     * 读合并 CAS 的计数器（未写过 = {@code "0"}）。
     *
     * <p>读失败<b>不吞</b>：没有版本/代次就无法参与 CAS，继续写下去等于无保护的整窗覆盖 —— 宁可本次
     * 记忆写失败（调用方计入降级），也不能在"版本未知"时赌一把。
     */
    private String readCounter(String counterKey) {
        String current = this.redis.opsForValue().get(counterKey);
        return StringUtils.isBlank(current) ? "0" : current;
    }

    /**
     * 两份窗口是否<b>语义相等</b>（用于"没有变化就不写"的早退）。
     *
     * <p>逐条比较消息类型、正文、工具调用、工具结果与 metadata（{@link Map#equals} 与键序无关）。
     * 刻意不比较序列化后的 JSON 字符串：metadata 的键序随构造路径（编解码/重建/盖章）变化，
     * 字节比较会让早退几乎不成立 —— 每次收敛都白写一次、白推一次版本。
     */
    private static boolean isSameWindow(List<Message> left, List<Message> right) {
        if (CollectionUtils.size(left) != CollectionUtils.size(right)) {
            return false;
        }
        for (int index = 0; index < CollectionUtils.size(left); index++) {
            if (!isSameMessage(left.get(index), right.get(index))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSameMessage(Message left, Message right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null || left.getMessageType() != right.getMessageType()) {
            return false;
        }
        if (!Objects.equals(left.getText(), right.getText())) {
            return false;
        }
        if (!Objects.equals(left.getMetadata(), right.getMetadata())) {
            return false;
        }
        List<AssistantMessage.ToolCall> leftCalls = left instanceof AssistantMessage assistant
                ? assistant.getToolCalls() : List.of();
        List<AssistantMessage.ToolCall> rightCalls = right instanceof AssistantMessage assistant
                ? assistant.getToolCalls() : List.of();
        if (ObjectUtils.notEqual(leftCalls, rightCalls)) {
            return false;
        }
        List<ToolResponseMessage.ToolResponse> leftResponses = left instanceof ToolResponseMessage toolResponse
                ? toolResponse.getResponses() : List.of();
        List<ToolResponseMessage.ToolResponse> rightResponses = right instanceof ToolResponseMessage toolResponse
                ? toolResponse.getResponses() : List.of();
        return Objects.equals(leftResponses, rightResponses);
    }

    /**
     * 当前窗口原文（与 {@link #findByConversationId} 同口径）。
     */
    private List<String> rawWindow(String finalKey) {
        List<String> raw = this.redis.opsForList().range(finalKey, 0, -1);
        return ObjectUtils.getIfNull(raw, List.of());
    }

    private void stagePayload(String conversationId, String stagingKey, String stagingToken, List<String> payload) {
        Object[] args = new Object[CollectionUtils.size(payload) + 2];
        args[0] = Long.toString(stagingTtlMillis());
        args[1] = stagingToken;
        for (int i = 0; i < CollectionUtils.size(payload); i++) {
            args[i + 2] = payload.get(i);
        }
        this.redis.execute(STAGE_WRITE, List.of(stagingKey, stagingIndexKey(conversationId)), args);
    }

    /**
     * RENAME 之后的守卫<b>复检</b>（销毁与写回的交错窗口）。
     *
     * <p>为什么入口检查不够：{@code saveAll} 的入口检查与 RENAME 之间隔着 staging 写入，
     * 销毁流程完全可以在这个窗口里装守卫并删完记忆 —— 那一笔 RENAME 就把刚销毁的历史写了回来。
     * 复检是这类残留的唯一确定拦点（销毁侧只能事后对账）。
     *
     * <p>读失败按"已装守卫"处理（fail-closed）：与入口检查同一口径 —— 守卫状态不可知时
     * 宁可让本次写回作废，也不能把已销毁会话的历史悄悄写回来。
     */
    private boolean isPurgeArmedAfterWrite(String conversationId, String finalKey) {
        if (this.purgeGuard == null) {
            return false;
        }
        try {
            return this.purgeGuard.isArmed(conversationId);
        } catch (RuntimeException ex) {
            log.warn("post-write purge guard recheck failed (fail-closed: undoing this write-back) conversationId={} key={}", conversationId,
                    finalKey, ex);
            return true;
        }
    }

    /**
     * 撤销一次写回：删掉该会话的记忆数据键。
     *
     * <p>为什么在守卫命中时<b>无条件</b>删（而不是先判断"这一笔是否真的落地"）：守卫已装 = 该会话
     * 正在被销毁 ⇒ 它的记忆键本来就不该留下任何一份。删除成功时键可能装着本笔刚写出的新历史，
     * 也可能装着 RENAME 未生效时的旧历史 —— 两者都属于"已销毁会话的历史"，都不许留。
     * 键带 TTL，删除失败只 WARN 并留键名以便对账/销毁重试补删。
     */
    private void discardWrittenMemory(String conversationId, String finalKey) {
        try {
            this.redis.delete(finalKey);
            log.warn("session purged (purge guard active): deleting conversation memory key conversationId={} key={}"
                    + " (write-back must not survive, landed or not)", conversationId, finalKey);
        } catch (RuntimeException ex) {
            log.warn("undoing memory write-back failed (key has TTL; reconcile/delete by this key) conversationId={} key={}", conversationId,
                    finalKey, ex);
        }
    }

    /**
     * 清空会话历史：<b>一条同槽脚本</b>完成"删数据 + 推进清空代次（tombstone）+ 推进合并版本 + 续 TTL"。
     *
     * <h2>为什么不能只删版本键</h2>
     * 在飞写回的顺序是"读代次/版本 → 读窗口 → 算合并 → CAS"。若清空把版本键<b>删掉</b>（缺失当 0），
     * 一个"清空前读到 0"的写者清空后重新读到 0 仍然对得上 ⇒ CAS 通过、历史复活。因此清空必须让
     * <b>清空前拿到的版本全部失效</b>：
     * <ol>
     * <li>{@code INCR :gen} —— 推进清空代次。在飞写者在本次调用开始时读过代次，此后任何一次 CAS
     *     （含重试）都会拿到 {@code -2} 直接作废，不会再写回旧历史；</li>
     * <li>{@code DEL} 数据键；</li>
     * <li>{@code INCR :ver} —— 即使某个写者没看代次，清空前的 expected 版本也对不上。</li>
     * </ol>
     * 三步在<b>同一条脚本</b>里（三个键同 hash tag ⇒ 同槽，Cluster 安全）：分开执行会出现"代次已推进、
     * 数据未删"的中间态，那期间启动的写者读到"新代次 + 旧窗口"，CAS 与清空同时成立 ⇒ 旧历史照样复活。
     *
     * <p><b>计数器不删</b>（删了就把代次退回 0，旧写者又能对上）：只续会话 TTL，随会话自然过期；
     * 清空之后的新写者读到新代次，照常可写；无需额外索引清理。
     */
    @Override
    public void deleteByConversationId(String conversationId) {
        String finalKey = key(conversationId);
        this.redis.execute(MEMORY_CLEAR, List.of(finalKey, versionKey(finalKey), generationKey(finalKey)),
                Long.toString(stagingTtlMillis()));
    }

    private void deleteStagingQuietly(String conversationId, String stagingKey) {
        try {
            String token = Strings.CS.removeStart(stagingKey, stagingKeyPrefix(conversationId));
            this.redis.execute(STAGING_DISCARD, List.of(stagingKey, stagingIndexKey(conversationId)), token,
                    Long.toString(stagingTtlMillis()));
        } catch (RuntimeException ex) {
            log.warn("staging key cleanup failed (staging still has TTL; reconcile/delete by this key) stagingKey={}", stagingKey, ex);
        }
    }

    private long stagingTtlMillis() {
        Duration current = this.ttl;
        if (current == null || current.isZero() || current.isNegative()) {
            return 0L;
        }
        return Math.max(1L, current.toMillis());
    }

}
