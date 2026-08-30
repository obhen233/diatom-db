package com.github.obhen233.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;

/**
 * P12 Web SQL 工具：Jackson JSON 序列化工具（单一 ObjectMapper，线程安全）。
 * <p>
 * 值编码约定：{@code byte[]} 序列化为 Base64 字符串（Jackson 默认），null 序列化为 JSON null；
 * Long/Double/String/Boolean 直接对应。查询行（{@code Object[]}）由控制器整理成
 * List&lt;List&lt;Object&gt;&gt; 或 List&lt;Map&gt; 后走本工具序列化。
 */
public final class Json {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private Json() {
    }

    /** 对象 → JSON 字节（UTF-8）。 */
    public static byte[] toBytes(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("json serialize failed", e);
        }
    }

    /** JSON 字节（UTF-8）→ 对象。 */
    public static <T> T fromBytes(byte[] bytes, Class<T> type) {
        try {
            return MAPPER.readValue(bytes, type);
        } catch (IOException e) {
            throw new IllegalArgumentException("json parse failed", e);
        }
    }

    /** JSON 流 → 对象。 */
    public static <T> T fromStream(InputStream in, Class<T> type) {
        try {
            return MAPPER.readValue(in, type);
        } catch (IOException e) {
            throw new IllegalArgumentException("json parse failed", e);
        }
    }
}
