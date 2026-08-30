package com.github.obhen233.engine.column;

import com.github.obhen233.common.ByteUtil;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * 单列连续存储：{@code byte[][]} 列优先（每列一个数组，行号即下标）。
 * <p>
 * 扩容翻倍 + {@code System.arraycopy}，减少复制；NULL 用 {@code null} 槽表示。
 * 基数组在合并（merge）间保持不变，扫描按行号线性遍历即列优先缓存友好。
 */
final class ColumnArray {

    private byte[][] data;
    private int size;

    ColumnArray(int initialCapacity) {
        data = new byte[Math.max(8, initialCapacity)][];
    }

    /** 追加一个值到列尾。 */
    void append(byte[] v) {
        ensureCapacity(size + 1);
        data[size++] = v;
    }

    /** 覆盖第 i 行的值（合并 delta 时原地更新）。 */
    void set(int i, byte[] v) {
        data[i] = v;
    }

    /** 取第 i 行值；可能为 null（NULL）。 */
    byte[] get(int i) {
        return data[i];
    }

    /** 当前行数。 */
    int size() {
        return size;
    }

    // ==================== 序列化 ====================

    /** 序列化：{@code [int size][size × field]}，field = {@code [int len][bytes]}（len=-1 为 NULL）。 */
    byte[] serialize() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + size * 8);
        putInt(out, size);
        for (int i = 0; i < size; i++) {
            byte[] v = data[i];
            if (v == null) {
                putInt(out, -1);
            } else {
                putInt(out, v.length);
                out.write(v, 0, v.length);
            }
        }
        return out.toByteArray();
    }

    /** 反序列化（从小端 ByteBuffer 读取）。 */
    static ColumnArray deserialize(ByteBuffer buf) {
        int n = buf.getInt();
        ColumnArray ca = new ColumnArray(n);
        ca.size = n;
        ca.ensureCapacity(n);
        for (int i = 0; i < n; i++) {
            int len = buf.getInt();
            if (len < 0) {
                ca.data[i] = null;
            } else {
                byte[] v = new byte[len];
                buf.get(v);
                ca.data[i] = v;
            }
        }
        return ca;
    }

    // ==================== 内部 ====================

    private void ensureCapacity(int cap) {
        if (cap > data.length) {
            data = Arrays.copyOf(data, Math.max(data.length * 2, cap));
        }
    }

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    /** 测试用：统一小端序包装。 */
    static ByteBuffer wrap(byte[] data) {
        return ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
    }
}
