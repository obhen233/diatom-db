package com.github.obhen233.sql.ast;

/**
 * 列引用：{@code column} 或 {@code table.column}（限定列）。
 */
public final class ColumnRefExpr extends Expression {

    private final String table; // 可为 null（未限定）
    private final String column;

    public ColumnRefExpr(String table, String column) {
        if (column == null) {
            throw new IllegalArgumentException("column must be non-null");
        }
        this.table = table;
        this.column = column;
    }

    /** 限定表名；未限定返回 null。 */
    public String table() {
        return table;
    }

    public String column() {
        return column;
    }

    @Override
    public String toString() {
        return table == null ? column : table + "." + column;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ColumnRef ").append(toString()).append('\n');
    }
}
