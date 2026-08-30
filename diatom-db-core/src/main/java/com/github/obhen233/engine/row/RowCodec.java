package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.AlterOp;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.constraint.ConstraintCodec;
import com.github.obhen233.type.constraint.ForeignKeyDef;
import com.github.obhen233.type.constraint.PartitionDef;
import com.github.obhen233.type.constraint.UniqueConstraint;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.CollationRegistry;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 行存储格式编解码 —— 全部手写字节操作，禁用 Java 原生序列化。
 * <p>
 * 统一小端字节序（{@link ByteUtil#DEFAULT_ORDER}）。字段编码规则：{@code [int len][data]}，
 * 其中 {@code len = -1} 表示 NULL。
 * <ul>
 *   <li>{@link #encodeRow} 行编码：{@code [int colCount][pk field][col0 field]...[colN field]}</li>
 *   <li>{@link #encodeWalEntry} WAL/AOF 记录载荷：{@code [byte type][long lsn][long txId][UTF8 table][key field][value field][undoValue field]}</li>
 *   <li>{@link #encodeSchema} 表结构编码（快照用）。</li>
 * </ul>
 */
public final class RowCodec {

    private static final Charset UTF8 = StandardCharsets.UTF_8;

    private RowCodec() {
    }

    // ==================== 行 ====================

    /** 编码整行（pk + 各列）。 */
    public static byte[] encodeRow(Row row) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        putInt(out, row.size());
        putField(out, row.pk().bytes());
        for (int i = 0; i < row.size(); i++) {
            putField(out, row.get(i));
        }
        return out.toByteArray();
    }

    /** 解码整行（pk + 各列）。 */
    public static Row decodeRow(byte[] data) {
        ByteBuffer buf = wrap(data);
        int n = buf.getInt();
        byte[] pk = getField(buf);
        byte[][] vals = new byte[n][];
        for (int i = 0; i < n; i++) {
            vals[i] = getField(buf);
        }
        return new Row(new PK(pk), vals);
    }

    // ==================== 日志记录 ====================

    /** 编码日志记录载荷（不含帧头/校验和，帧由 {@code AofLog}/{@code WalWriter} 负责）。 */
    public static byte[] encodeWalEntry(WalEntry e) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write(e.type().ordinal());
        putLong(out, e.lsn());
        putLong(out, e.txId());
        putField(out, e.table() == null ? null : e.table().getBytes(UTF8)); // 表名可为 null（事务边界记录）
        putField(out, e.key());
        putField(out, e.value());
        putField(out, e.undoValue());
        return out.toByteArray();
    }

    /** 解码日志记录载荷（帧已校验通过，payload 恰好一条记录）。 */
    public static WalEntry decodeWalEntry(byte[] payload) {
        ByteBuffer buf = wrap(payload);
        WalEntry.Type type = WalEntry.Type.values()[buf.get()];
        long lsn = buf.getLong();
        long txId = buf.getLong();
        byte[] tableBytes = getField(buf);
        String table = tableBytes == null ? null : new String(tableBytes, UTF8);
        byte[] key = getField(buf);
        byte[] value = getField(buf);
        byte[] undoValue = getField(buf);
        return WalEntry.of(type, txId, lsn, table, key, value, undoValue);
    }

    // ==================== 表结构 ====================

    /** 表结构编码版本：1=旧（无 length），2=当前（每条列后追加 [int length]，0=null）。 */
    private static final int SCHEMA_FORMAT = 2;

    /** 编码表结构（快照用；P14 在 charset 后追加 collation 名，P26 尾部追加约束块，B10 加 length）。 */
    public static byte[] encodeSchema(Schema schema) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write(SCHEMA_FORMAT);
        putString(out, schema.tableName());
        putInt(out, schema.primaryKeyIndex());
        putInt(out, schema.columnCount());
        for (Schema.Column c : schema.columns()) {
            putString(out, c.name());
            putInt(out, c.type().ordinal());
            out.write(c.nullable() ? 1 : 0);
            putString(out, c.charset().name());
            putString(out, c.collation().name());
            putInt(out, c.length() == null ? 0 : c.length()); // B10
        }
        // P26：尾部追加 [int blockLen][constraintBytes]（无约束时 blockLen=0；旧格式无此尾段）
        byte[] constraintBlock = ConstraintCodec.encode(schema.uniques(), schema.foreignKeys(), schema.partition());
        putInt(out, constraintBlock.length);
        out.write(constraintBlock, 0, constraintBlock.length);
        return out.toByteArray();
    }

    /** 解码表结构（兼容 P14 前旧格式：无 collation 尾段 → 默认二进制；P26 尾部约束块可选）。 */
    public static Schema decodeSchema(byte[] data) {
        ByteBuffer buf = wrap(data);
        int fmt = buf.get(); // B10 前导版本字节
        if (fmt != 1 && fmt != SCHEMA_FORMAT) {
            throw new IllegalArgumentException("unknown schema format: " + fmt);
        }
        String tableName = getString(buf);
        int pkIndex = buf.getInt();
        int colCount = buf.getInt();
        List<Schema.Column> cols = new ArrayList<>(colCount);
        for (int i = 0; i < colCount; i++) {
            String name = getString(buf);
            DataType type = DataType.values()[buf.getInt()];
            boolean nullable = buf.get() != 0;
            Charset charset = Charset.forName(getString(buf));
            Collation collation = null;
            if (buf.remaining() >= 4) { // 新格式：每条列后追加 collation 名
                collation = CollationRegistry.resolve(getString(buf), charset);
            }
            Integer length = null;
            if (fmt >= 2) { // B10：版本 2 起每条列后追加 [int length]（0 = 未指定）
                int len = buf.getInt();
                length = len == 0 ? null : len;
            }
            cols.add(new Schema.Column(name, type, nullable, charset, collation, length));
        }
        List<UniqueConstraint> uniques = null;
        List<ForeignKeyDef> foreignKeys = null;
        PartitionDef partition = null;
        if (buf.remaining() >= 4) { // P26 新格式：尾部 [int blockLen][constraintBytes]
            int blockLen = buf.getInt();
            if (blockLen > 0) {
                byte[] block = new byte[blockLen];
                buf.get(block);
                ConstraintCodec.ConstraintSet cs = ConstraintCodec.decode(block);
                uniques = cs.uniques.isEmpty() ? null : cs.uniques;
                foreignKeys = cs.foreignKeys.isEmpty() ? null : cs.foreignKeys;
                partition = cs.partition;
            }
        }
        return new Schema(tableName, cols, pkIndex, uniques, foreignKeys, partition);
    }

    // ==================== ALTER 操作 / 索引定义（P22） ====================

    /** 编码单个列定义（encodeSchema 的列段复用；供 ALTER 的 ADD/MODIFY 定义编码，B10 加 length）。 */
    static byte[] encodeColumn(Schema.Column c) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32);
        out.write(SCHEMA_FORMAT);
        putString(out, c.name());
        putInt(out, c.type().ordinal());
        out.write(c.nullable() ? 1 : 0);
        putString(out, c.charset().name());
        putString(out, c.collation().name());
        putInt(out, c.length() == null ? 0 : c.length());
        return out.toByteArray();
    }

    /** 解码单个列定义（独立字节数组）。 */
    static Schema.Column decodeColumn(byte[] data) {
        return decodeColumn(wrap(data));
    }

    private static Schema.Column decodeColumn(ByteBuffer buf) {
        int fmt = buf.get();
        if (fmt != 1 && fmt != SCHEMA_FORMAT) {
            throw new IllegalArgumentException("unknown column format: " + fmt);
        }
        String name = getString(buf);
        DataType type = DataType.values()[buf.getInt()];
        boolean nullable = buf.get() != 0;
        Charset charset = Charset.forName(getString(buf));
        Collation collation = CollationRegistry.resolve(getString(buf), charset);
        Integer length = null;
        if (fmt >= 2) {
            int len = buf.getInt();
            length = len == 0 ? null : len;
        }
        return new Schema.Column(name, type, nullable, charset, collation, length);
    }

    /** 编码 ALTER 操作列表：{@code [int count][per op: byte type, field(column), field(newName), field(colDef)]}。 */
    public static byte[] encodeAlterOps(List<AlterOp> ops) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32);
        putInt(out, ops.size());
        for (AlterOp op : ops) {
            out.write(op.type().ordinal());
            putField(out, op.column() == null ? null : op.column().getBytes(UTF8));
            putField(out, op.newName() == null ? null : op.newName().getBytes(UTF8));
            if (op.type() == AlterOp.Type.ADD_UNIQUE || op.type() == AlterOp.Type.DROP_UNIQUE) {
                // P26：约束操作在 colDef 字段携带 ConstraintCodec 编码的 UNIQUE（列集合）
                byte[] cb = ConstraintCodec.encode(
                        java.util.Collections.singletonList(new UniqueConstraint(op.constraintColumns())),
                        null, null);
                putField(out, cb);
            } else {
                putField(out, op.columnDef() == null ? null : encodeColumn(op.columnDef()));
            }
        }
        return out.toByteArray();
    }

    /** 解码 ALTER 操作列表。 */
    public static List<AlterOp> decodeAlterOps(byte[] data) {
        ByteBuffer buf = wrap(data);
        int n = buf.getInt();
        List<AlterOp> ops = new ArrayList<>(n);
        AlterOp.Type[] types = AlterOp.Type.values();
        for (int i = 0; i < n; i++) {
            AlterOp.Type t = types[buf.get()];
            byte[] col = getField(buf);
            byte[] newName = getField(buf);
            byte[] colDef = getField(buf);
            String column = col == null ? null : new String(col, UTF8);
            String nn = newName == null ? null : new String(newName, UTF8);
            Schema.Column cd = colDef == null ? null : decodeColumn(colDef);
            List<String> uqCols = null;
            if (t == AlterOp.Type.ADD_UNIQUE || t == AlterOp.Type.DROP_UNIQUE) {
                // P26：colDef 字段携带 ConstraintCodec 编码的 UNIQUE 约束（列集合）
                ConstraintCodec.ConstraintSet cs = ConstraintCodec.decode(colDef);
                uqCols = cs.uniques.get(0).columns();
            }
            switch (t) {
                case ADD_COLUMN:
                    ops.add(AlterOp.addColumn(cd));
                    break;
                case DROP_COLUMN:
                    ops.add(AlterOp.dropColumn(column));
                    break;
                case MODIFY_COLUMN:
                    ops.add(AlterOp.modifyColumn(cd));
                    break;
                case RENAME_COLUMN:
                    ops.add(AlterOp.renameColumn(column, nn));
                    break;
                case ADD_UNIQUE:
                    ops.add(AlterOp.addUnique(uqCols));
                    break;
                case DROP_UNIQUE:
                    ops.add(AlterOp.dropUnique(uqCols));
                    break;
                default:
                    throw new IllegalStateException("unknown alter op type: " + t);
            }
        }
        return ops;
    }

    /** 编码索引定义：{@code [UTF8 indexName][UTF8 column]}（供 CREATE INDEX 的 WAL 记录）。 */
    public static byte[] encodeIndexDef(String indexName, String column) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32);
        putString(out, indexName);
        putString(out, column);
        return out.toByteArray();
    }

    /** 解码索引定义 → {@code [name, column]}。 */
    public static String[] decodeIndexDef(byte[] data) {
        ByteBuffer buf = wrap(data);
        return new String[]{getString(buf), getString(buf)};
    }

    // ==================== 底层字段编码 ====================
    // 包内可见：Snapshot / AofLog 复用同一套手写编码（统一字节序与字段规则）。

    /** 编码器：int（4B LE）。 */
    static void putInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    /** 编码器：long（8B LE）。 */
    static void putLong(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) ((v >>> (8 * i)) & 0xFF));
        }
    }

    /** 编码器：变长字段（{@code [int len][data]}；null → len=-1）。 */
    private static void putField(ByteArrayOutputStream out, byte[] data) {
        if (data == null) {
            putInt(out, -1);
            return;
        }
        putInt(out, data.length);
        out.write(data, 0, data.length);
    }

    /** 编码器：UTF-8 字符串（变长前缀）。 */
    private static void putString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(UTF8);
        putInt(out, b.length);
        out.write(b, 0, b.length);
    }

    /** 解码器：小端包装。 */
    private static ByteBuffer wrap(byte[] data) {
        return ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
    }

    /** 解码器：变长字段；len=-1 返回 null。 */
    private static byte[] getField(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0) {
            return null;
        }
        byte[] data = new byte[len];
        buf.get(data);
        return data;
    }

    /** 解码器：UTF-8 字符串。 */
    private static String getString(ByteBuffer buf) {
        byte[] b = getField(buf);
        return new String(b, UTF8);
    }
}
