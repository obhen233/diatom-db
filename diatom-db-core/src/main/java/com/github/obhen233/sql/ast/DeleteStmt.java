package com.github.obhen233.sql.ast;

/**
 * DELETE 语句：{@code DELETE FROM table [WHERE expr]}。
 */
public final class DeleteStmt extends Statement {

    private final String table;
    private final Expression where; // 可为 null

    public DeleteStmt(String table, Expression where) {
        if (table == null) {
            throw new IllegalArgumentException("table must be non-null");
        }
        this.table = table;
        this.where = where;
    }

    public String table() {
        return table;
    }

    /** 过滤条件；无 WHERE 返回 null。 */
    public Expression where() {
        return where;
    }

    @Override
    public String toString() {
        return "DELETE FROM " + table + (where == null ? "" : " WHERE " + where);
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("DeleteStmt[table=").append(table).append("]\n");
        if (where != null) {
            pad(sb, depth + 1);
            sb.append("where\n");
            where.appendTree(sb, depth + 2);
        }
    }
}
