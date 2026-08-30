package com.github.obhen233.engine.column;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.type.DataType;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 列压缩编码：单列（{@code byte[][]} 值序列）→ 压缩字节，全部手写实现。
 * <ul>
 *   <li>{@code RAW}（0）：{@code [int count][count × field]}，field={@code [int len][bytes]}（len=-1 为 NULL）；</li>
 *   <li>{@code RLE}（1）：连续相同值游程；</li>
 *   <li>{@code DICT}（2）：字典（唯一值 + 每字段索引），低基数列（如 region）压缩；</li>
 *   <li>{@code DELTA}（3）：INT/BIGINT 数值差分（zigzag 变长），相邻值接近时压缩。</li>
 * </ul>
 * 编码时生成全部可行方案取字节最小者；解码按首字节分派。NULL 仅在 RAW/RLE/DICT 中表示。
 */
final class ColumnEncoder {

    static final byte RAW = 0;
    static final byte RLE = 1;
    static final byte DICT = 2;
    static final byte DELTA = 3;

    private ColumnEncoder() {
    }

    // ==================== 编码 ====================

    /** 编码一列（值序列），自动选择最小编码。 */
    static byte[] encode(byte[][] values, DataType type) {
        byte[] raw = encodeRaw(values);
        byte[] rle = encodeRle(values);
        byte[] dict = encodeDict(values);
        byte[] best = raw;
        if (rle.length < best.length) {
            best = rle;
        }
        if (dict.length < best.length) {
            best = dict;
        }
        byte[] delta = encodeDelta(values, type);
        if (delta != null && delta.length < best.length) {
            best = delta;
        }
        return best;
    }

    /** RAW：每字段独立长度前缀。 */
    static byte[] encodeRaw(byte[][] values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(values.length * 8);
        out.write(RAW);
        putInt(out, values.length);
        for (byte[] v : values) {
            putField(out, v);
        }
        return out.toByteArray();
    }

    /** RLE：连续相等值游程 {@code [int runCount][run × field + count]}。 */
    static byte[] encodeRle(byte[][] values) {
        List<int[]> runs = new ArrayList<>();
        for (int i = 0; i < values.length; ) {
            int j = i + 1;
            while (j < values.length && java.util.Arrays.equals(values[i], values[j])) {
                j++;
            }
            runs.add(new int[]{i, j - i});
            i = j;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(values.length * 6);
        out.write(RLE);
        putInt(out, runs.size());
        for (int[] run : runs) {
            putField(out, values[run[0]]);
            putInt(out, run[1]);
        }
        return out.toByteArray();
    }

    /** DICT：唯一值字典 + 每字段索引 {@code [int dictSize][dict entries][int count][count × int index]}。 */
    static byte[] encodeDict(byte[][] values) {
        Map<ByteKey, Integer> dict = new LinkedHashMap<>();
        for (byte[] v : values) {
            ByteKey k = new ByteKey(v);
            if (!dict.containsKey(k)) {
                dict.put(k, dict.size());
            }
        }
        List<byte[]> entries = new ArrayList<>();
        for (ByteKey k : dict.keySet()) {
            entries.add(k.data);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(values.length * 4);
        out.write(DICT);
        putInt(out, entries.size());
        for (byte[] e : entries) {
            putField(out, e);
        }
        putInt(out, values.length);
        for (byte[] v : values) {
            int idx = dict.get(new ByteKey(v));
            putInt(out, idx);
        }
        return out.toByteArray();
    }

    /** DELTA：INT/BIGINT 数值差分（首值按列字节宽度 + 逐差 zigzag 变长）；含 NULL 返回 null。 */
    static byte[] encodeDelta(byte[][] values, DataType type) {
        if (type != DataType.INT && type != DataType.BIGINT) {
            return null;
        }
        if (values.length == 0) {
            return null;
        }
        for (byte[] v : values) {
            if (v == null) {
                return null;
            }
        }
        int width = type == DataType.INT ? 4 : 8;
        ByteArrayOutputStream out = new ByteArrayOutputStream(values.length * 4);
        out.write(DELTA);
        out.write(width); // 字节宽度 4（INT）/ 8（BIGINT），解码据此还原原字节宽度
        putInt(out, values.length);
        long prev = toLong(values[0], type);
        for (int i = 0; i < width; i++) {
            out.write((int) ((prev >>> (8 * i)) & 0xFF));
        }
        for (int i = 1; i < values.length; i++) {
            long cur = toLong(values[i], type);
            putVarLong(out, cur - prev);
            prev = cur;
        }
        return out.toByteArray();
    }

    // ==================== 解码 ====================

    /** 解码一列。 */
    static byte[][] decode(byte[] payload) {
        ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteUtil.DEFAULT_ORDER);
        int enc = buf.get();
        switch (enc) {
            case RLE:
                return decodeRle(buf);
            case DICT:
                return decodeDict(buf);
            case DELTA:
                return decodeDelta(buf);
            default:
                return decodeRaw(buf);
        }
    }

    static byte[][] decodeRaw(ByteBuffer buf) {
        int n = buf.getInt();
        byte[][] out = new byte[n][];
        for (int i = 0; i < n; i++) {
            out[i] = getField(buf);
        }
        return out;
    }

    static byte[][] decodeRle(ByteBuffer buf) {
        int runs = buf.getInt();
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < runs; i++) {
            byte[] v = getField(buf);
            int count = buf.getInt();
            for (int j = 0; j < count; j++) {
                out.add(v);
            }
        }
        return out.toArray(new byte[0][]);
    }

    static byte[][] decodeDict(ByteBuffer buf) {
        int dictSize = buf.getInt();
        byte[][] entries = new byte[dictSize][];
        for (int i = 0; i < dictSize; i++) {
            entries[i] = getField(buf);
        }
        int n = buf.getInt();
        byte[][] out = new byte[n][];
        for (int i = 0; i < n; i++) {
            int idx = buf.getInt();
            out[i] = entries[idx]; // 条目可能为 null（NULL 值占一个字典槽）
        }
        return out;
    }

    static byte[][] decodeDelta(ByteBuffer buf) {
        int width = buf.get(); // 4（INT）/ 8（BIGINT）
        int n = buf.getInt();
        long prev = 0;
        for (int i = 0; i < width; i++) {
            prev |= (long) (buf.get() & 0xFF) << (8 * i);
        }
        byte[][] out = new byte[n][];
        out[0] = deltaValue(prev, width);
        for (int i = 1; i < n; i++) {
            prev += getVarLong(buf);
            out[i] = deltaValue(prev, width);
        }
        return out;
    }

    /** 按列字节宽度还原数值字节（INT→4 字节、BIGINT→8 字节，小端）。 */
    private static byte[] deltaValue(long v, int width) {
        byte[] b = new byte[width];
        for (int i = 0; i < width; i++) {
            b[i] = (byte) ((v >>> (8 * i)) & 0xFF);
        }
        return b;
    }

    // ==================== 底层 ====================

    private static long toLong(byte[] v, DataType type) {
        return type == DataType.INT ? ByteUtil.bytesToInt(v) : ByteUtil.bytesToLong(v);
    }

    private static void putField(ByteArrayOutputStream out, byte[] data) {
        if (data == null) {
            putInt(out, -1);
            return;
        }
        putInt(out, data.length);
        out.write(data, 0, data.length);
    }

    private static byte[] getField(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0) {
            return null;
        }
        byte[] v = new byte[len];
        buf.get(v);
        return v;
    }

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    /** zigzag 变长编码（有符号 long → 无符号 varint）。 */
    private static void putVarLong(ByteArrayOutputStream out, long v) {
        long u = (v << 1) ^ (v >> 63);
        while ((u & ~0x7FL) != 0) {
            out.write((int) ((u & 0x7F) | 0x80));
            u >>>= 7;
        }
        out.write((int) u);
    }

    private static long getVarLong(ByteBuffer buf) {
        long u = 0;
        int shift = 0;
        while (true) {
            int b = buf.get();
            u |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        return (u >>> 1) ^ -(u & 1); // 反 zigzag
    }

    /** 字节相等键（HashMap 用；data 可为 null 表示 NULL 值）。 */
    private static final class ByteKey {
        final byte[] data;
        final int hash;

        ByteKey(byte[] data) {
            this.data = data;
            this.hash = data == null ? 0 : java.util.Arrays.hashCode(data);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof ByteKey)) {
                return false;
            }
            return java.util.Arrays.equals(data, ((ByteKey) o).data);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
