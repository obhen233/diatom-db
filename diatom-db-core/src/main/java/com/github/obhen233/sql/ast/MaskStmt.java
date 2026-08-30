package com.github.obhen233.sql.ast;

import com.github.obhen233.auth.system.Mask;

/**
 * 列脱敏语句（P13）：{@code CREATE MASK ON t(col) AS FULL|PARTIAL|HASH} /
 * {@code DROP MASK ON t(col)}。
 */
public final class MaskStmt extends Statement {

    private final boolean drop;
    private final String table;
    private final String column;
    private final Mask.Type type; // DROP 为 null

    public MaskStmt(boolean drop, String table, String column, Mask.Type type) {
        if (table == null || table.isEmpty() || column == null || column.isEmpty()) {
            throw new IllegalArgumentException("table and column must be non-empty");
        }
        this.drop = drop;
        this.table = table;
        this.column = column;
        this.type = type;
    }

    public boolean drop() {
        return drop;
    }

    public String table() {
        return table;
    }

    public String column() {
        return column;
    }

    /** 掩码类型；DROP 为 null。 */
    public Mask.Type type() {
        return type;
    }

    @Override
    public String toString() {
        if (drop) {
            return "DROP MASK ON " + table + "(" + column + ")";
        }
        return "CREATE MASK ON " + table + "(" + column + ") AS " + type;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("MaskStmt[").append(drop ? "DROP" : "CREATE").append(", table=").append(table)
                .append(", column=").append(column).append(drop ? "" : ", type=" + type).append("]\n");
    }
}
