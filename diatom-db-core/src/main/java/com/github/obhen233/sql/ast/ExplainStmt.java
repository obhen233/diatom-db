package com.github.obhen233.sql.ast;

/**
 * EXPLAIN 语句（P17）：{@code EXPLAIN SELECT ...} —— 打印查询优化器的物理计划
 * （不实际执行查询）。
 */
public final class ExplainStmt extends Statement {

    private final SelectStmt select;

    public ExplainStmt(SelectStmt select) {
        if (select == null) {
            throw new IllegalArgumentException("select must be non-null");
        }
        this.select = select;
    }

    /** 被解释的 SELECT 语句。 */
    public SelectStmt select() {
        return select;
    }

    @Override
    public String toString() {
        return "EXPLAIN " + select;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ExplainStmt\n");
        select.appendTree(sb, depth + 1);
    }
}
