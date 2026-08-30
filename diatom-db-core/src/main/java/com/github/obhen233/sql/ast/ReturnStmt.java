package com.github.obhen233.sql.ast;

/**
 * 返回语句（P21）：{@code RETURN expr}。
 * <p>
 * 存储函数体（{@code CREATE FUNCTION ... RETURN expr} 或块内 {@code RETURN expr}）用；
 * 执行时终止函数并回传表达式值（无返回值过程体内使用按 0 处理）。
 */
public final class ReturnStmt extends Statement {

    private final Expression expr;

    public ReturnStmt(Expression expr) {
        if (expr == null) {
            throw new IllegalArgumentException("expr must be non-null");
        }
        this.expr = expr;
    }

    public Expression expr() {
        return expr;
    }

    @Override
    public String toString() {
        return "RETURN " + expr;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("ReturnStmt\n");
        expr.appendTree(sb, depth + 1);
    }
}
