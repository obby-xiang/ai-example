package com.example.configmgr.ai.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.model.ModelOptionsUtils;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型协议 JSON 的只读入口。
 *
 * <p>
 * 以 Spring AI 的 {@link ModelOptionsUtils#OBJECT_MAPPER} 为基准，只派生不可变
 * {@link ObjectReader}/{@link ObjectWriter}；不创建、不复制、不配置 mapper，也不把它注册为
 * Spring Web converter。用户展示与非模型状态继续使用 {@link AiJsonUtils}。
 *
 * <p>
 * 边界：
 * <ul>
 * <li>{@link #READER}/{@link #WRITER}：模型协议文本与树的读写；</li>
 * <li>{@link #MAP_READER}：协议 Map 的读取（数值保持 Spring AI 口径，null 原样保留）；</li>
 * <li>{@link #EXTRA_BODY_READER}：不透明上游扩展，额外要求无尾随 token；</li>
 * <li>{@link MapSerializer}/{@link MapDeserializer}：混合快照中按字段切换协议 Map 的
 * Jackson 转换器，只转调上面的 reader/writer。</li>
 * </ul>
 */
public final class ProtocolJson {

    /**
     * 协议文本读取器。
     */
    public static final ObjectReader READER = ModelOptionsUtils.OBJECT_MAPPER.reader();

    /**
     * 协议文本写出器。
     */
    public static final ObjectWriter WRITER = ModelOptionsUtils.OBJECT_MAPPER.writer();

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    /**
     * 协议 Map 读取器（数值类型与 Spring AI 解析一致）。
     */
    public static final ObjectReader MAP_READER = ModelOptionsUtils.OBJECT_MAPPER.readerFor(MAP_TYPE);

    /**
     * 不透明上游扩展读取器：在协议口径之外要求整个输入没有尾随 token，并保留小数原始位数。
     *
     * <p>
     * 小数按 {@code BigDecimal} 读取是本字段的既有契约：extraBody 是原样发给上游的扩展，
     * 不能因为中间层默认的 {@code Double} 折损精度或尾零。该特性只作用于本派生 reader，
     * 不修改共享 mapper。
     */
    public static final ObjectReader EXTRA_BODY_READER = ModelOptionsUtils.OBJECT_MAPPER.readerFor(MAP_TYPE)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    /**
     * 字段级 extraBody 读取器：与 {@link #EXTRA_BODY_READER} 同数值口径，但不做尾随 token 检查
     * （字段值之后还有外层对象的其它字段）。
     */
    private static final ObjectReader EXTRA_BODY_VALUE_READER = ModelOptionsUtils.OBJECT_MAPPER.readerFor(MAP_TYPE)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private ProtocolJson() {
    }

    /**
     * 创建协议树根节点：使用 Spring AI 既有 mapper 的节点工厂，不另建节点配置。
     *
     * @return 空对象节点
     */
    public static ObjectNode newObjectNode() {
        return ModelOptionsUtils.OBJECT_MAPPER.getNodeFactory().objectNode();
    }

    /**
     * 任意值 → 协议树。
     *
     * @param value 待转换值
     * @return 协议树
     * @throws JsonProcessingException 值无法按协议序列化
     */
    public static JsonNode treeOf(Object value) throws JsonProcessingException {
        return READER.readTree(WRITER.writeValueAsString(value));
    }

    /**
     * 协议文本 → 树。
     *
     * @param json 协议 JSON 文本
     * @return 协议树
     * @throws JsonProcessingException 文本不是合法 JSON
     */
    public static JsonNode readTree(String json) throws JsonProcessingException {
        return READER.readTree(json);
    }

    /**
     * 协议树 → 文本。
     *
     * @param value 协议树
     * @return 协议 JSON 文本
     * @throws JsonProcessingException 序列化失败
     */
    public static String write(Object value) throws JsonProcessingException {
        return WRITER.writeValueAsString(value);
    }

    /**
     * 协议树 → Map。
     *
     * @param node 协议对象节点
     * @return 协议 Map（数值保持 Spring AI 口径）
     * @throws JsonProcessingException 节点不是合法对象
     */
    public static Map<String, Object> toMap(JsonNode node) throws JsonProcessingException {
        return MAP_READER.readValue(node.toString());
    }

    /**
     * 混合快照中的协议 Map 序列化：数值/字符串/null 按 Spring AI 口径输出。
     */
    public static final class MapSerializer extends JsonSerializer<Map<String, Object>> {

        @Override
        public void serialize(Map<String, Object> value, JsonGenerator gen, SerializerProvider serializers)
                throws IOException {
            gen.writeRawValue(WRITER.writeValueAsString(value));
        }
    }

    /**
     * 混合快照中的协议 Map 反序列化：保留数值类型与 null。
     */
    public static final class MapDeserializer extends JsonDeserializer<Map<String, Object>> {

        @Override
        public Map<String, Object> deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            return MAP_READER.readValue(parser);
        }
    }

    /**
     * 混合快照中的 extraBody 反序列化：在协议 Map 之上保留小数原始位数。
     */
    public static final class ExtraBodyMapDeserializer extends JsonDeserializer<Map<String, Object>> {

        @Override
        public Map<String, Object> deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            return EXTRA_BODY_VALUE_READER.readValue(parser);
        }
    }
}
