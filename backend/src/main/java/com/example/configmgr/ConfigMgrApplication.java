package com.example.configmgr;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

@SpringBootApplication
@EnableAsync
public class ConfigMgrApplication {

    static final String REACTOR_BOUNDED_ELASTIC_SIZE_PROPERTY = "reactor.schedulers.defaultBoundedElasticSize";

    static final String REACTOR_BOUNDED_ELASTIC_QUEUE_SIZE_PROPERTY = "reactor.schedulers.defaultBoundedElasticQueueSize";

    static final String REACTOR_BOUNDED_ELASTIC_SIZE = "50";

    static final String REACTOR_BOUNDED_ELASTIC_QUEUE_SIZE = "100";

    public static void main(String[] args) {
        configureThreadCaps();
        SpringApplication.run(ConfigMgrApplication.class, args);
    }

    /**
     * 在任何 Spring/Reactor 调度器初始化之前，用 Reactor 官方系统属性固定全局 {@code boundedElastic}
     * 上限：50 条工作线程、每线程队列 100。属性必须在 {@code Schedulers} 静态初始化前写入。
     */
    static void configureThreadCaps() {
        System.setProperty(REACTOR_BOUNDED_ELASTIC_SIZE_PROPERTY, REACTOR_BOUNDED_ELASTIC_SIZE);
        System.setProperty(REACTOR_BOUNDED_ELASTIC_QUEUE_SIZE_PROPERTY, REACTOR_BOUNDED_ELASTIC_QUEUE_SIZE);
    }
}
