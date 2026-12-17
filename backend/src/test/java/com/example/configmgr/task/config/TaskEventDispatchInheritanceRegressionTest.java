package com.example.configmgr.task.config;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;

class TaskEventDispatchInheritanceRegressionTest {

    @Test
    void taskEventPoolsAreNativeThreadPoolExecutorsNotSpringWrapperSubclasses() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(TaskEventDispatchConfig.class);
            context.refresh();

            Object dispatch = context.getBean(TaskEventDispatchConfig.DISPATCH_EXECUTOR_BEAN);
            Object subscription = context.getBean(TaskEventDispatchConfig.SUBSCRIPTION_EXECUTOR_BEAN);

            assertThat(dispatch).isInstanceOf(ThreadPoolExecutor.class);
            assertThat(subscription).isInstanceOf(ThreadPoolExecutor.class);
            assertThat(dispatch.getClass())
                    .as("禁止继承 Spring 线程池包装")
                    .isEqualTo(ThreadPoolExecutor.class);
            assertThat(subscription.getClass()).isEqualTo(ThreadPoolExecutor.class);
            assertThat(ThreadPoolTaskExecutor.class.isAssignableFrom(dispatch.getClass())).isFalse();
            assertThat(ThreadPoolTaskExecutor.class.isAssignableFrom(subscription.getClass())).isFalse();
        }
    }

    @Test
    void poolCreationStaysInBeanDeclarationsWithoutPlainFactoryHelpers() {
        List<Method> declaredMethods = Arrays.stream(TaskEventDispatchConfig.class.getDeclaredMethods())
                .filter(method -> !method.isSynthetic())
                .filter(method -> !method.getName().startsWith("$"))
                .toList();
        assertThat(declaredMethods)
                .as("禁止普通辅助方法创建线程池：配置类方法必须都是 @Bean 声明")
                .allSatisfy(method -> assertThat(method.isAnnotationPresent(Bean.class))
                        .as("非 @Bean 普通方法不得存在：" + method.getName())
                        .isTrue());
        assertThat(declaredMethods.stream()
                .filter(method -> method.isAnnotationPresent(Bean.class))
                .filter(method -> ThreadPoolExecutor.class.isAssignableFrom(method.getReturnType()))
                .map(Method::getName)
                .toList())
                .as("两个原生池 Bean 必须由 @Bean 方法直接声明")
                .containsExactlyInAnyOrder("taskEventDispatchExecutor", "taskEventSubscriptionExecutor");
    }
}
