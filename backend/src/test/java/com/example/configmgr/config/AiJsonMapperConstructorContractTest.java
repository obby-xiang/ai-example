package com.example.configmgr.config;

import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 唯一 ObjectMapper 装配契约：Lombok 服务不得把 ObjectMapper 暴露成构造器参数。
 *
 * <p>字段直接初始化 {@link com.example.configmgr.ai.config.AiJsonUtils#OBJECT_MAPPER}；一旦有人把初始化删掉，Lombok 会把它重新纳入
 * {@code @RequiredArgsConstructor}，Spring/Mockito 又可从外部塞入第二个实例。
 */
class AiJsonMapperConstructorContractTest {

    @Test
    void lombokServicesDoNotRequireObjectMapperInConstructor() {
        assertThat(TaskService.class.getConstructors())
                .allSatisfy(constructor -> assertThat(constructor.getParameterTypes())
                        .noneMatch(type -> type.equals(ObjectMapper.class)));
        assertThat(ContextBuilder.class.getConstructors())
                .allSatisfy(constructor -> assertThat(constructor.getParameterTypes())
                        .noneMatch(type -> type.equals(ObjectMapper.class)));
    }
}
