package com.github.obhen233.engine;

import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 引擎层 ALTER 操作描述（解耦引擎与 sql.ast）。
 * <p>
 * 由执行器从 {@code AlterTableStmt.Action} 映射而来；{@code RowCodec} 负责
 * {@link com.github.obhen233.engine.row.RowCodec#encodeAlterOps}/{@code decodeAlterOps}
 * 序列化进 WAL 记录。
 */
public final class AlterOp {

    /** 动作类型。 */
    public enum Type {
        ADD_COLUMN, DROP_COLUMN, MODIFY_COLUMN, RENAME_COLUMN,
        /** P26：ADD/DROP UNIQUE 约束（约束列集合）。 */
        ADD_UNIQUE, DROP_UNIQUE
    }

    private final Type type;
    /** DROP_COLUMN 目标列名 / RENAME_COLUMN 旧列名；其余为 null。 */
    private final String column;
    /** RENAME_COLUMN 新列名；其余为 null。 */
    private final String newName;
    /** ADD_COLUMN/MODIFY_COLUMN 的新列定义；其余为 null。 */
    private final Schema.Column columnDef;
    /** ADD_UNIQUE/DROP_UNIQUE 的约束列集合；其余为 null。 */
    private final List<String> constraintColumns;

    private AlterOp(Type type, String column, String newName, Schema.Column columnDef,
                    List<String> constraintColumns) {
        this.type = type;
        this.column = column;
        this.newName = newName;
        this.columnDef = columnDef;
        this.constraintColumns = constraintColumns == null ? null
                : Collections.unmodifiableList(new ArrayList<>(constraintColumns));
    }

    public static AlterOp addColumn(Schema.Column columnDef) {
        return new AlterOp(Type.ADD_COLUMN, null, null, columnDef, null);
    }

    public static AlterOp dropColumn(String column) {
        return new AlterOp(Type.DROP_COLUMN, column, null, null, null);
    }

    public static AlterOp modifyColumn(Schema.Column columnDef) {
        return new AlterOp(Type.MODIFY_COLUMN, columnDef.name(), null, columnDef, null);
    }

    public static AlterOp renameColumn(String oldName, String newName) {
        return new AlterOp(Type.RENAME_COLUMN, oldName, newName, null, null);
    }

    /** P26：ADD UNIQUE（列集合）。 */
    public static AlterOp addUnique(List<String> columns) {
        return new AlterOp(Type.ADD_UNIQUE, null, null, null, columns);
    }

    /** P26：DROP UNIQUE（列集合）。 */
    public static AlterOp dropUnique(List<String> columns) {
        return new AlterOp(Type.DROP_UNIQUE, null, null, null, columns);
    }

    public Type type() {
        return type;
    }

    public String column() {
        return column;
    }

    public String newName() {
        return newName;
    }

    public Schema.Column columnDef() {
        return columnDef;
    }

    /** P26 约束操作的目标列集合（ADD_UNIQUE/DROP_UNIQUE）。 */
    public List<String> constraintColumns() {
        return constraintColumns;
    }

    @Override
    public String toString() {
        switch (type) {
            case ADD_COLUMN:
                return "ADD COLUMN " + columnDef;
            case DROP_COLUMN:
                return "DROP COLUMN " + column;
            case MODIFY_COLUMN:
                return "MODIFY COLUMN " + columnDef;
            case RENAME_COLUMN:
                return "RENAME COLUMN " + column + " TO " + newName;
            case ADD_UNIQUE:
                return "ADD UNIQUE (" + String.join(", ", constraintColumns) + ")";
            case DROP_UNIQUE:
                return "DROP UNIQUE (" + String.join(", ", constraintColumns) + ")";
            default:
                return type.name();
        }
    }
}
