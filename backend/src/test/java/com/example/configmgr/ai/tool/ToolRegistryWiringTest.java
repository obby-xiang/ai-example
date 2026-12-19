package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.kb.KbTools;
import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具注册入口的构造与AOP代理边界：生产工具创建失败必须向外传播、无关 Lazy Bean 不被初始化、
 * AOP 代理工具仍能同时保留元数据与回调。
 */
class ToolRegistryWiringTest {

    @Test
    void aiToolsProviderFailurePropagatesFromProductionConstructor() {
        ObjectProvider<AiTools> aiTools = mock(ObjectProvider.class);
        when(aiTools.getIfAvailable()).thenThrow(new IllegalStateException("aiTools creation failed"));
        ObjectProvider<KbTools> kbTools = mock(ObjectProvider.class);

        assertThatThrownBy(() -> new ToolRegistry(aiTools, kbTools))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("aiTools creation failed");
    }

    @Test
    void kbToolsProviderFailurePropagatesFromProductionConstructor() {
        ObjectProvider<AiTools> aiTools = mock(ObjectProvider.class);
        ObjectProvider<KbTools> kbTools = mock(ObjectProvider.class);
        when(kbTools.getIfAvailable()).thenThrow(new IllegalStateException("kbTools creation failed"));

        assertThatThrownBy(() -> new ToolRegistry(aiTools, kbTools))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("kbTools creation failed");
    }

    @Test
    void unrelatedLazyBeanIsNotInitializedByToolRegistry() {
        AtomicInteger creations = new AtomicInteger();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(UnrelatedLazyConfig.class, () -> new UnrelatedLazyConfig(creations));
            context.registerBean(ToolRegistry.class);
            context.refresh();
            ToolRegistry registry = context.getBean(ToolRegistry.class);

            registry.init();

            assertThat(creations).hasValue(0);
            context.getBean(UnrelatedClient.class);
            assertThat(creations).hasValue(1);
        }
    }

    @Test
    void aopProxyToolKeepsMetadataAndCallbacksInSync() {
        ProxyFactory proxyFactory = new ProxyFactory(new ProxiedTool());
        proxyFactory.setProxyTargetClass(true);
        ProxiedTool proxy = (ProxiedTool) proxyFactory.getProxy();
        assertThat(AopUtils.isAopProxy(proxy)).isTrue();

        ToolRegistry registry = new ToolRegistry(proxy);
        registry.init();

        ToolMeta meta = registry.getMeta("proxied_tool");
        assertThat(meta).isNotNull();
        assertThat(meta.getScopePatterns()).containsExactly("task:EXPORT/EXPORT");
        assertThat(meta.getRiskLevel()).isEqualTo(ToolMeta.RiskLevel.DANGER);
        assertThat(meta.getChannel()).isEqualTo(ToolMeta.Channel.BACKEND);
        List<String> callbackNames = registry.forContext(
                        AiContext.of("tasks", "EXPORT", "EXPORT", 1L, Map.of())).stream()
                .map(callback -> callback.getToolDefinition().name())
                .toList();
        assertThat(callbackNames).containsExactly("proxied_tool");
        assertThat(callbackNames).allSatisfy(name -> assertThat(registry.getMeta(name)).isNotNull());
    }

    @Configuration(proxyBeanMethods = false)
    static class UnrelatedLazyConfig {

        private final AtomicInteger creations;

        UnrelatedLazyConfig(AtomicInteger creations) {
            this.creations = creations;
        }

        @Bean
        @Lazy
        UnrelatedClient unrelatedClient() {
            this.creations.incrementAndGet();
            return new UnrelatedClient();
        }
    }

    static class UnrelatedClient {

        String call() {
            return "unrelated";
        }
    }

    static class ProxiedTool {

        @Tool(name = "proxied_tool", description = "受控替身：经 Spring AOP 代理注册的工具")
        @ToolScope({ "task:EXPORT/EXPORT" })
        @ToolRisk(ToolMeta.RiskLevel.DANGER)
        @ToolChannel(ToolMeta.Channel.BACKEND)
        public String run(@ToolParam(description = "任务ID") Long taskId) {
            return "ok";
        }
    }
}
