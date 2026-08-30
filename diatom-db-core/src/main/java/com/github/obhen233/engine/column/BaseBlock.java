package com.github.obhen233.engine.column;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 稳定列块（col_disk 的 Base Block）：不可变的列式数据块。
 * <p>
 * 块内每列独立压缩编码（{@link ColumnEncoder}），块头携带主键 Zone Map（min/max，
 * 无符号字节序）供扫描裁剪。文件格式：
 * <pre>
 * [int magic "CBLK"][int version=1][long blockId][int rowCount][int colCount]
 *  每列：[int len][ColumnEncoder 编码字节]
 * [int pkMinLen][pkMin][int pkMaxLen][pkMax]
 * </pre>
 * Schema 不随块携带（Catalog 为权威）；加载后解码为内存列数组（{@code byte[][][]}）。
 */
final class BaseBlock {

    static final int MAGIC = 0x43424C4B; // "CBLK"
    static final int VERSION = 1;

    final long blockId;
    final int rowCount;
    /** 解码后的列数据：{@code columns[colIdx][rowIdx]}。 */
    final byte[][][] columns;
    final byte[] pkMin;
    final byte[] pkMax;

    BaseBlock(long blockId, byte[][][] columns, byte[] pkMin, byte[] pkMax) {
        this.blockId = blockId;
        this.columns = columns;
        this.rowCount = columns.length == 0 ? 0 : columns[0].length;
        this.pkMin = pkMin;
        this.pkMax = pkMax;
    }

    /** 取第 {@code ordinal} 行的主键字节。 */
    byte[] pkAt(int ordinal) {
        return columns[0][ordinal]; // 调用方负责把主键列放首位
    }

    /** 由行序构建整行（schema 提供主键列索引）。 */
    Row rowAt(Schema schema, int ordinal) {
        int n = schema.columnCount();
        byte[][] vals = new byte[n][];
        for (int i = 0; i < n; i++) {
            vals[i] = columns[i][ordinal];
        }
        return new Row(new PK(columns[schema.primaryKeyIndex()][ordinal]), vals);
    }

    // ==================== 序列化 ====================

    static byte[] serialize(BaseBlock b, Schema schema) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        putInt(out, MAGIC);
        putInt(out, VERSION);
        putLong(out, b.blockId);
        putInt(out, b.rowCount);
        putInt(out, schema.columnCount());
        for (int i = 0; i < schema.columnCount(); i++) {
            DataType type = schema.column(i).type();
            byte[] enc = ColumnEncoder.encode(b.columns[i], type);
            putInt(out, enc.length);
            out.write(enc, 0, enc.length);
        }
        putField(out, b.pkMin);
        putField(out, b.pkMax);
        return out.toByteArray();
    }

    static BaseBlock deserialize(byte[] data, Schema schema) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
        if (buf.getInt() != MAGIC || buf.getInt() != VERSION) {
            throw new IOException("corrupt column block header");
        }
        long blockId = buf.getLong();
        int rowCount = buf.getInt();
        int colCount = buf.getInt();
        if (colCount != schema.columnCount()) {
            throw new IOException("block column count " + colCount + " != schema " + schema.columnCount());
        }
        byte[][][] columns = new byte[colCount][][];
        for (int i = 0; i < colCount; i++) {
            int len = buf.getInt();
            byte[] enc = new byte[len];
            buf.get(enc);
            byte[][] col = ColumnEncoder.decode(enc);
            if (col.length != rowCount) {
                throw new IOException("decoded column row count " + col.length + " != header " + rowCount);
            }
            columns[i] = col;
        }
        byte[] pkMin = getField(buf);
        byte[] pkMax = getField(buf);
        return new BaseBlock(blockId, columns, pkMin, pkMax);
    }

    /** 无符号字节序比较。 */
    static int compareUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF;
            int y = b[i] & 0xFF;
            if (x != y) {
                return x - y;
            }
        }
        return a.length - b.length;
    }

    // ==================== 文件 ====================

    static void writeFile(Path file, BaseBlock b, Schema schema) throws IOException {
        Files.write(file, serialize(b, schema));
    }

    static BaseBlock readFile(Path file, Schema schema) throws IOException {
        return deserialize(Files.readAllBytes(file), schema);
    }

    // ==================== 底层 ====================

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void putLong(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) ((v >>> (8 * i)) & 0xFF));
        }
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
}
