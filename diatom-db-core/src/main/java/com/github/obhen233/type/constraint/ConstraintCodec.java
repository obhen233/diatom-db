package com.github.obhen233.type.constraint;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 约束定义字节编解码（P26）：{@code Schema} 尾随约束块序列化，随
 * {@code RowCodec.encodeSchema} 持久化（快照 / WAL / catalog / 表目录）。
 * <p>
 * 格式（小端）：
 * <pre>
 *   [int uniqueCount]
 *     per unique: [int colCount] [per col: UTF8 name]
 *   [int fkCount]
 *     per fk: [int childColCount] [per col: UTF8] [UTF8 refTable]
 *             [int refColCount] [per col: UTF8] [byte onDelete][byte onUpdate]
 *   [byte hasPartition]  (0/1)
 *     if 1: [byte typeOrdinal] [UTF8 column] [int count]
 * </pre>
 */
public final class ConstraintCodec {

    private ConstraintCodec() {
    }

    /** 约束集合持有者（decode 返回值）。 */
    public static final class ConstraintSet {
        public final List<UniqueConstraint> uniques;
        public final List<ForeignKeyDef> foreignKeys;
        public final PartitionDef partition;

        public ConstraintSet(List<UniqueConstraint> uniques, List<ForeignKeyDef> foreignKeys,
                             PartitionDef partition) {
            this.uniques = uniques;
            this.foreignKeys = foreignKeys;
            this.partition = partition;
        }
    }

    /** 编码约束块；全部为空时返回空数组（长度 0）。 */
    public static byte[] encode(List<UniqueConstraint> uniques, List<ForeignKeyDef> foreignKeys,
                                PartitionDef partition) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // uniques
        List<UniqueConstraint> uq = uniques == null ? Collections.emptyList() : uniques;
        writeInt(out, uq.size());
        for (UniqueConstraint u : uq) {
            writeInt(out, u.columns().size());
            for (String c : u.columns()) {
                writeString(out, c);
            }
        }
        // foreign keys
        List<ForeignKeyDef> fk = foreignKeys == null ? Collections.emptyList() : foreignKeys;
        writeInt(out, fk.size());
        for (ForeignKeyDef f : fk) {
            writeInt(out, f.childColumns().size());
            for (String c : f.childColumns()) {
                writeString(out, c);
            }
            writeString(out, f.refTable());
            writeInt(out, f.refColumns().size());
            for (String c : f.refColumns()) {
                writeString(out, c);
            }
            out.write(f.onDelete().ordinal());
            out.write(f.onUpdate().ordinal());
        }
        // partition
        if (partition == null) {
            out.write(0);
        } else {
            out.write(1);
            out.write(partition.type().ordinal());
            writeString(out, partition.column());
            writeInt(out, partition.count());
        }
        return out.toByteArray();
    }

    /** 解码约束块；空数组 → 全空集合。 */
    public static ConstraintSet decode(byte[] data) {
        if (data == null || data.length == 0) {
            return new ConstraintSet(Collections.emptyList(), Collections.emptyList(), null);
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        List<UniqueConstraint> uniques = new ArrayList<>();
        int uqCount = buf.getInt();
        for (int i = 0; i < uqCount; i++) {
            int colCount = buf.getInt();
            List<String> cols = new ArrayList<>(colCount);
            for (int j = 0; j < colCount; j++) {
                cols.add(readString(buf));
            }
            uniques.add(new UniqueConstraint(cols));
        }
        List<ForeignKeyDef> fks = new ArrayList<>();
        int fkCount = buf.getInt();
        for (int i = 0; i < fkCount; i++) {
            int childColCount = buf.getInt();
            List<String> childCols = new ArrayList<>(childColCount);
            for (int j = 0; j < childColCount; j++) {
                childCols.add(readString(buf));
            }
            String refTable = readString(buf);
            int refColCount = buf.getInt();
            List<String> refCols = new ArrayList<>(refColCount);
            for (int j = 0; j < refColCount; j++) {
                refCols.add(readString(buf));
            }
            FkAction onDelete = FkAction.values()[buf.get()];
            FkAction onUpdate = FkAction.values()[buf.get()];
            fks.add(new ForeignKeyDef(childCols, refTable, refCols, onDelete, onUpdate));
        }
        PartitionDef partition = null;
        if (buf.get() == 1) {
            PartitionDef.Type type = PartitionDef.Type.values()[buf.get()];
            String column = readString(buf);
            int count = buf.getInt();
            partition = new PartitionDef(type, column, count);
        }
        return new ConstraintSet(Collections.unmodifiableList(uniques),
                Collections.unmodifiableList(fks), partition);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static String readString(ByteBuffer buf) {
        int len = buf.getInt();
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }
}
