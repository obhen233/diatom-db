package com.github.obhen233.sql.ast;

/**
 * CREATE INDEX 语句（P22）：{@code CREATE INDEX idx ON t (col)} —— 二级索引（单列）。
 */
public final class CreateIndexStmt extends Statement {

    private final String indexName;
    private final String table;
    private final String column;

    public CreateIndexStmt(String indexName, String table, String column) {
        if (indexName == null || table == null || column == null) {
            throw new IllegalArgumentException("index/table/column names must be non-null");
        }
        this.indexName = indexName;
        this.table = table;
        this.column = column;
    }

    public String indexName() {
        return indexName;
    }

    public String table() {
        return table;
    }

    public String column() {
        return column;
    }

    @Override
    public String toString() {
        return "CREATE INDEX " + indexName + " ON " + table + " (" + column + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("CreateIndexStmt[index=").append(indexName)
                .append(", table=").append(table)
                .append(", column=").append(column).append("]\n");
    }
}
