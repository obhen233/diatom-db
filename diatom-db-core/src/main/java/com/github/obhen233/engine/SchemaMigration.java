package com.github.obhen233.engine;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import com.github.obhen233.type.constraint.UniqueConstraint;

import java.util.ArrayList;
import java.util.List;

/**
 * 表结构迁移（P22 ALTER TABLE）：由操作序列推导新 schema + 逐行迁移值。
 * <p>
 * 被 {@code row_mem} / {@code row_disk} 共用：先 {@link #applyOps} 得到新 schema（含新主键索引），
 * 再对每行 {@link #migrateRow} 产出新列值序列（新主键 = 新值列表的 {@code primaryKeyIndex}）。
 * 迁移是**纯函数**（不碰存储），由调用方决定如何落盘/换树。
 */
public final class SchemaMigration {

    private SchemaMigration() {
    }

    /** 应用操作序列得到新 schema；校验：主键列不可删、列名冲突。P26：约束（UNIQUE/外键/分区）随迁移携带，ADD/DROP UNIQUE 就地修改。 */
    public static Schema applyOps(Schema old, List<AlterOp> ops) {
        List<Schema.Column> cols = new ArrayList<>(old.columns());
        int pkIdx = old.primaryKeyIndex();
        // P26：携带旧约束；约束操作（ADD/DROP UNIQUE）就地修改
        List<UniqueConstraint> uniques = old.uniques() == null
                ? new ArrayList<>() : new ArrayList<>(old.uniques());
        boolean constraintsTouched = old.uniques() == null;
        for (AlterOp op : ops) {
            switch (op.type()) {
                case ADD_COLUMN: {
                    ensureNoColumn(cols, op.columnDef().name(), "already exists");
                    cols.add(op.columnDef());
                    break;
                }
                case DROP_COLUMN: {
                    int idx = indexOfIgnoreCase(cols, op.column());
                    if (idx < 0) {
                        throw new IllegalArgumentException("no such column: " + op.column());
                    }
                    if (idx == pkIdx) {
                        throw new IllegalArgumentException("cannot drop primary key column: " + op.column());
                    }
                    cols.remove(idx);
                    if (idx < pkIdx) {
                        pkIdx--;
                    }
                    break;
                }
                case MODIFY_COLUMN: {
                    int idx = indexOfIgnoreCase(cols, op.column());
                    if (idx < 0) {
                        throw new IllegalArgumentException("no such column: " + op.column());
                    }
                    cols.set(idx, op.columnDef());
                    break;
                }
                case RENAME_COLUMN: {
                    int idx = indexOfIgnoreCase(cols, op.column());
                    if (idx < 0) {
                        throw new IllegalArgumentException("no such column: " + op.column());
                    }
                    ensureNoColumn(cols, op.newName(), "already exists");
                    cols.set(idx, renamed(cols.get(idx), op.newName()));
                    break;
                }
                case ADD_UNIQUE: {
                    constraintsTouched = true;
                    if (containsUnique(uniques, op.constraintColumns())) {
                        throw new IllegalArgumentException("duplicate UNIQUE constraint on ("
                                + String.join(", ", op.constraintColumns()) + ")");
                    }
                    uniques.add(new UniqueConstraint(op.constraintColumns()));
                    break;
                }
                case DROP_UNIQUE: {
                    constraintsTouched = true;
                    UniqueConstraint found = null;
                    for (UniqueConstraint u : uniques) {
                        if (u.columns().equals(op.constraintColumns())) {
                            found = u;
                            break;
                        }
                    }
                    if (found == null) {
                        throw new IllegalArgumentException("no such UNIQUE constraint on ("
                                + String.join(", ", op.constraintColumns()) + ")");
                    }
                    uniques.remove(found);
                    break;
                }
                default:
                    throw new IllegalStateException("unknown alter op: " + op.type());
            }
        }
        return new Schema(old.tableName(), cols, pkIdx,
                uniques.isEmpty() && !constraintsTouched ? old.uniques() : uniques,
                old.foreignKeys(), old.partition());
    }

    private static boolean containsUnique(List<UniqueConstraint> uniques, List<String> cols) {
        for (UniqueConstraint u : uniques) {
            if (u.columns().equals(cols)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 逐行迁移：从旧 schema 的列值序列（row.get(i)）出发，顺序演算各 op 得到新列值列表。
     * 调用方用 {@code applyOps(...).primaryKeyIndex()} 从返回列表提取新主键。
     */
    public static byte[][] migrateRow(Row row, List<AlterOp> ops, Schema oldSchema) {
        List<byte[]> vals = new ArrayList<>(row.size());
        for (int i = 0; i < row.size(); i++) {
            vals.add(row.get(i));
        }
        List<Schema.Column> cols = new ArrayList<>(oldSchema.columns());
        for (AlterOp op : ops) {
            switch (op.type()) {
                case ADD_COLUMN:
                    vals.add(null);
                    cols.add(op.columnDef());
                    break;
                case DROP_COLUMN: {
                    int idx = indexOfIgnoreCase(cols, op.column());
                    vals.remove(idx);
                    cols.remove(idx);
                    break;
                }
                case MODIFY_COLUMN: {
                    int idx = indexOfIgnoreCase(cols, op.column());
                    vals.set(idx, convert(vals.get(idx), cols.get(idx), op.columnDef()));
                    cols.set(idx, op.columnDef());
                    break;
                }
                case RENAME_COLUMN: {
                    int idx = indexOfIgnoreCase(cols, op.column());
                    cols.set(idx, renamed(cols.get(idx), op.newName()));
                    break;
                }
                case ADD_UNIQUE:
                case DROP_UNIQUE:
                    // P26：约束操作不改列值，行迁移无操作
                    break;
                default:
                    throw new IllegalStateException("unknown alter op: " + op.type());
            }
        }
        return vals.toArray(new byte[0][]);
    }

    /** 迁移后校验：NOT NULL 列值非空（row_mem/row_disk 共用）。 */
    public static void validateAgainst(Schema schema, byte[][] vals) {
        for (int i = 0; i < vals.length; i++) {
            if (!schema.column(i).nullable() && vals[i] == null) {
                throw new IllegalArgumentException("column '" + schema.column(i).name() + "' cannot be null after migration");
            }
        }
    }

    /**
     * 单值转换：同类型直通（VARCHAR 换字符集时按 STRICT 重编码）；INT↔BIGINT 数值转换
     * （BIGINT→INT 越界抛错）；其余组合抛「不支持的类型变更」。
     */
    static byte[] convert(byte[] val, Schema.Column oldC, Schema.Column newC) {
        if (val == null) {
            return null;
        }
        DataType ot = oldC.type();
        DataType nt = newC.type();
        if (ot == nt) {
            if (ot == DataType.VARCHAR && !oldC.charset().equals(newC.charset())) {
                String s = CharsetCodec.decode(val, oldC.charset(), CharsetCodec.Mode.STRICT);
                return CharsetCodec.encode(s, newC.charset(), CharsetCodec.Mode.STRICT);
            }
            return val; // 同类型：字节直通（长度/可空性/collation 是元数据，不改变存储字节）
        }
        if (ot == DataType.INT && nt == DataType.BIGINT) {
            return ByteUtil.longToBytes(ByteUtil.bytesToInt(val));
        }
        if (ot == DataType.BIGINT && nt == DataType.INT) {
            long v = ByteUtil.bytesToLong(val);
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("value " + v + " out of INT range");
            }
            return ByteUtil.intToBytes((int) v);
        }
        throw new IllegalArgumentException("cannot change column type from " + ot + " to " + nt);
    }

    private static int indexOfIgnoreCase(List<Schema.Column> cols, String name) {
        for (int i = 0; i < cols.size(); i++) {
            if (cols.get(i).name().equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    private static void ensureNoColumn(List<Schema.Column> cols, String name, String msg) {
        for (Schema.Column c : cols) {
            if (c.name().equalsIgnoreCase(name)) {
                throw new IllegalArgumentException("column " + name + " " + msg + " in table");
            }
        }
    }

    /** 重命名列：复制全部定义（含 B10 长度）仅换名。 */
    private static Schema.Column renamed(Schema.Column c, String newName) {
        return new Schema.Column(newName, c.type(), c.nullable(), c.charset(), c.collation(), c.length());
    }
}
