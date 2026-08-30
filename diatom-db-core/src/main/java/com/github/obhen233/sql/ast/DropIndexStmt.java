package com.github.obhen233.sql.ast;

/**
 * DROP INDEX 语句（P22）：{@code DROP INDEX idx ON t} —— 删除二级索引。
 */
public final class DropIndexStmt extends Statement {

    private final String indexName;
    private final String table;

    public DropIndexStmt(String indexName, String table) {
        if (indexName == null || table == null) {
            throw new IllegalArgumentException("index/table names must be non-null");
        }
        this.indexName = indexName;
        this.table = table;
    }

    public String indexName() {
        return indexName;
    }

    public String table() {
        return table;
    }

    @Override
    public String toString() {
        return "DROP INDEX " + indexName + " ON " + table;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("DropIndexStmt[index=").append(indexName).append(", table=").append(table).append("]\n");
    }
}
