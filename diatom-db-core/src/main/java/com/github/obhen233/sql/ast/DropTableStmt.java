package com.github.obhen233.sql.ast;

/**
 * DROP TABLE 语句（P22）：{@code DROP TABLE t} —— 删表 = 删 catalog 元数据 + 删聚簇树/索引树文件 + 记 WAL。
 */
public final class DropTableStmt extends Statement {

    private final String table;

    public DropTableStmt(String table) {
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
        return "DROP TABLE " + table;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("DropTableStmt[table=").append(table).append("]\n");
    }
}
