package com.example.configmgr.ai.config;

import com.example.configmgr.ai.memory.IdentityBoundChatMemoryAdvisor;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.PerRunChatMemory;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.memory.RunUpsertChatMemoryRepository;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.api.BaseChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiConnectionProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * AI Runtime 装配：记忆组件、工具超时执行器、续跑/取消收尾调度器与可用性门面。
 *
 * <h2>官方扩展点优先</h2>
 * <ul>
 * <li>记忆：官方 {@link MessageWindowChatMemory}（窗口上限）+ 官方
 * {@link MessageChatMemoryAdvisor}（读写时机，外面套身份绑定装饰器
 * {@link IdentityBoundChatMemoryAdvisor}：读写发生在无线程身份的上游回调上，身份必须随请求显式绑定），
 * 存储层用官方 SPI {@link ChatMemoryRepository} 的自实现 {@link RedisChatMemoryRepository}；
 * 写路径再套一层按轮合并装饰器 {@link PerRunChatMemory}：同一会话允许"挂起轮续跑 + 新开一轮"并存，
 * 官方窗口 {@code add} 的"读整窗 → 整窗覆盖"会删掉另一条 run 的成功轮。</li>
 * <li>模型：官方 {@code OpenAiChatModel} + {@code ReasoningAwareOpenAiChatModel} 补丁，由
 * {@link AiProviderRegistry} 按 provider 装配（{@code SpToolCallingManager} 与记忆 advisor 仍是
 * 这里的单例 bean，跨 provider 复用）。</li>
 * </ul>
 *
 * <h2>无条件装配与动态可用性</h2>
 * 模型侧 bean 无条件装配：{@link AiAvailability} 每次调用现问 {@link AiConfigService}
 * （O(1) 读快照），无可用 provider 时端点仍回 503 同一 code/文案。
 * {@code spring.ai.model.*=none} + {@code spring.ai.chat.client.enabled=false} 保留 ——
 * 官方自动配置在 key 为空时会 Assert 失败并中断启动，这条路必须关掉。
 *
 * <h2>配置文件绑定</h2>
 * {@code spring.ai.openai.*} 是<b>种子来源与缺省参数来源</b>（{@link AiConfigService} 读它合成
 * env 种子行；{@link AiProviderRegistry} 以 {@link OpenAiChatProperties#getOptions()} 作默认选项基底）；
 * DB 建好后 DB 是运行时真相，env 只作首次种子。
 */
@Configuration
@EnableConfigurationProperties({AiProperties.class, OpenAiConnectionProperties.class, OpenAiChatProperties.class})
public class AiModelConfig {

    // ── 记忆（M2）：存储层 → 官方窗口记忆 → 官方记忆 Advisor ──────────────────────

    @Bean
    @ConditionalOnMissingBean
    public MessageJsonCodec messageJsonCodec() {
        return new MessageJsonCodec();
    }

    /**
     * 官方 {@code ChatMemoryAutoConfiguration} 的同类 bean 都是 {@code @ConditionalOnMissingBean}，
     * 这里显式定义后官方自动配置让位，不会产生重复 bean。
     */
    @Bean
    @ConditionalOnMissingBean
    public ChatMemoryRepository chatMemoryRepository(StringRedisTemplate redisTemplate, MessageJsonCodec codec,
                                                     AiProperties properties, ConversationPurgeGuard purgeGuard,
                                                     RunStore runStore) {
        return new RedisChatMemoryRepository(redisTemplate, codec, properties.getEffectiveSessionTtl(), purgeGuard,
                runStore::activeRunIds);
    }

    @Bean
    @ConditionalOnMissingBean
    public ChatMemory chatMemory(ChatMemoryRepository chatMemoryRepository, AiProperties properties) {
        if (!(chatMemoryRepository instanceof RunUpsertChatMemoryRepository runRepository)) {
            String actual = chatMemoryRepository == null ? "null" : chatMemoryRepository.getClass().getName();
            throw new IllegalStateException("chatMemory requires RunUpsertChatMemoryRepository, got " + actual);
        }
        ChatMemory window = MessageWindowChatMemory.builder()
                .chatMemoryRepository(chatMemoryRepository)
                .maxMessages(properties.getMemory().getMaxMessages())
                .build();
        // 按轮 upsert：advisor 的 before/after 是"只带本轮增量"的写，官方窗口的 add 会拿读到的整窗
        // 再 saveAll 覆盖 —— 同一会话的另一条 run（挂起轮续跑 + 新开一轮）会被整轮删掉。
        // 非 RunUpsert 仓储无法保证按轮合并语义，启动即失败，不回退官方整窗覆盖。
        return new PerRunChatMemory(window, runRepository, properties.getMemory().getMaxMessages());
    }

    /**
     * 记忆 advisor：官方 {@link MessageChatMemoryAdvisor} 外面套一层身份绑定装饰器
     * （{@link IdentityBoundChatMemoryAdvisor}）。
     *
     * <p>为什么不能直接挂官方实例：它的读在 {@code boundedElastic}、写在上游发元素的线程 —— 两条线程
     * 都没有请求身份，仓储会按无身份上下文的键形 {@code chat:mem:{<sessionId>}}（非默认身份的独立
     * 命名空间）写入，造成跨身份可读、销毁删不掉的正文。装饰器在请求入口按本轮记录身份显式绑定
     * （见该类文档），读写时机/窗口裁剪仍是官方语义。bean 类型仍是官方 advisor 接口，注入方
     * （{@code AiProviderRegistry}）照旧把它挂成 {@code ChatClient} 的默认 advisor。
     */
    @Bean
    @ConditionalOnMissingBean
    public BaseChatMemoryAdvisor messageChatMemoryAdvisor(ChatMemory chatMemory) {
        return new IdentityBoundChatMemoryAdvisor(chatMemory);
    }

    @Bean("aiToolTimeoutExecutor")
    @ConditionalOnMissingBean(name = "aiToolTimeoutExecutor")
    public ExecutorService aiToolTimeoutExecutor(AiProperties properties) {
        int configured = properties.getSuspend().getPoolSize();
        int threads = configured > 0 ? configured : 20;
        return new ThreadPoolExecutor(0, threads, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Executors.defaultThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean("aiResumeLeaseRetryScheduler")
    @ConditionalOnMissingBean(name = "aiResumeLeaseRetryScheduler")
    public ScheduledExecutorService aiResumeLeaseRetryScheduler() {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, Executors.defaultThreadFactory());
        pool.setKeepAliveTime(60L, TimeUnit.SECONDS);
        pool.allowCoreThreadTimeOut(true);
        pool.setRemoveOnCancelPolicy(true);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return pool;
    }

    @Bean("aiCancelFinalizeRetryScheduler")
    @ConditionalOnMissingBean(name = "aiCancelFinalizeRetryScheduler")
    public ScheduledExecutorService aiCancelFinalizeRetryScheduler() {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, Executors.defaultThreadFactory());
        pool.setKeepAliveTime(60L, TimeUnit.SECONDS);
        pool.allowCoreThreadTimeOut(true);
        pool.setRemoveOnCancelPolicy(true);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return pool;
    }

    // ── 可用性（动态）：无可用 provider 时端点惰性 503 ──────────────────────

    @Bean
    public AiAvailability aiAvailability(AiConfigService aiConfigService) {
        return new AiAvailability(aiConfigService);
    }

}
