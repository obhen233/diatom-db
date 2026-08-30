package com.github.obhen233.sql.ast;

/**
 * EXISTS 存在判定表达式（F2）：{@code EXISTS (SELECT ...)}。
 * <p>
 * 子查询返回 ≥1 行 → TRUE，否则 FALSE（永不 NULL）。子查询可为相关子查询
 * （WHERE 内引用外层列，经外层元组回退解析）。{@code NOT EXISTS} 由上层
 * {@code NOT} 一元取反表达（NOT EXISTS 永不 NULL，not3 正确取反）。
 */
public final class ExistsExpr extends Expression {

    private final SelectStmt subquery;

    public ExistsExpr(SelectStmt subquery) {
        if (subquery == null) {
            throw new IllegalArgumentException("subquery must be non-null");
        }
        this.subquery = subquery;
    }

    public SelectStmt subquery() {
        return subquery;
    }

    @Override
    public String toString() {
        return "EXISTS (" + subquery + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ExistsExpr\n");
        subquery.appendTree(sb, depth + 1);
    }
}
