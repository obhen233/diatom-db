package com.github.obhen233.sql.ast;

/**
 * TRUNCATE TABLE 语句（P22）：{@code TRUNCATE TABLE t} —— 清空数据但保留表结构。
 */
public final class TruncateStmt extends Statement {

    private final String table;

    public TruncateStmt(String table) {
        if (table == null) {
            throw new IllegalArgumentException("table must be non-null");
        }
        this.table = table;
    }

    public String table() {
        return table;
    }

    @Override
    public String toString() {
        return "TRUNCATE TABLE " + table;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("TruncateStmt[table=").append(table).append("]\n");
    }
}
