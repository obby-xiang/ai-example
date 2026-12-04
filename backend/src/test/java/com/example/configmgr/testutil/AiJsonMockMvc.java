package com.example.configmgr.testutil;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder;

/** standalone MockMvc 统一绑定项目唯一的 {@link AiJsonUtils#OBJECT_MAPPER}。 */
public final class AiJsonMockMvc {

    private AiJsonMockMvc() {
    }

    public static StandaloneMockMvcBuilder standaloneSetup(Object... controllers) {
        return MockMvcBuilders.standaloneSetup(controllers)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(AiJsonUtils.OBJECT_MAPPER));
    }

    public static MockMvc build(Object... controllers) {
        return standaloneSetup(controllers).build();
    }
}
