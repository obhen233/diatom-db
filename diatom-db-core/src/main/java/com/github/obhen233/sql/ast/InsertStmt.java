package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * INSERT 语句：{@code INSERT INTO table [(cols)] VALUES (expr,...), (expr,...)}。
 * <p>
 * 列名列表可为空（等价全列）；行至少一条，每行为与列数对齐的表达式元组。
 */
public final class InsertStmt extends Statement {

    private final String table;
    private final List<String> columns; // 可为空 → 全列
    private final List<List<Expression>> rows; // 至少一行

    public InsertStmt(String table, List<String> columns, List<List<Expression>> rows) {
        if (table == null || rows == null || rows.isEmpty()) {
            throw new IllegalArgumentException("table and rows must be non-null/non-empty");
        }
        this.table = table;
        this.columns = columns == null ? Collections.<String>emptyList() : new ArrayList<>(columns);
        this.rows = rows;
    }

    public String table() {
        return table;
    }

    public List<String> columns() {
        return columns;
    }

    public List<List<Expression>> rows() {
        return rows;
    }

    /** 单行 VALUES 的行数。 */
    public int rowCount() {
        return rows.size();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(table);
        if (!columns.isEmpty()) {
            sb.append(" (").append(joinCols(columns, ", ")).append(')');
        }
        sb.append(" VALUES ");
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('(').append(join(rows.get(i), ", ")).append(')');
        }
        return sb.toString();
    }

    private static String joinCols(List<String> cols, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(cols.get(i));
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("InsertStmt[table=").append(table).append(", columns=").append(columns).append("]\n");
        for (List<Expression> row : rows) {
            pad(sb, depth + 1);
            sb.append("Row\n");
            appendTreeList(sb, depth + 1, row);
        }
    }
}
