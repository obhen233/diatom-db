package com.github.obhen233.common;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * {@link ByteBuffer} 读写封装：统一字节序，提供变长 {@code byte[]} 与 UTF-8 字符串的读写。
 * <p>
 * 变长编码规则：4 字节长度 + 数据。
 */
public final class BufferHelper {

    private BufferHelper() {
    }

    /** 写入变长 byte[]：4 字节长度 + 数据。 */
    public static void putBytes(ByteBuffer buf, byte[] data) {
        buf.putInt(data.length);
        buf.put(data);
    }

    /** 读取变长 byte[]。 */
    public static byte[] getBytes(ByteBuffer buf) {
        int len = buf.getInt();
        byte[] data = new byte[len];
        buf.get(data);
        return data;
    }

    /** 写入 String：按 UTF-8 编码为变长 byte[]。 */
    public static void putString(ByteBuffer buf, String s) {
        putBytes(buf, s.getBytes(StandardCharsets.UTF_8));
    }

    /** 读取 String（UTF-8）。 */
    public static String getString(ByteBuffer buf) {
        return new String(getBytes(buf), StandardCharsets.UTF_8);
    }
}
