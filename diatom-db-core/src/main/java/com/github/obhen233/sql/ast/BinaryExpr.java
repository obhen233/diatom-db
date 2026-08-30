package com.github.obhen233.sql.ast;

import com.github.obhen233.sql.TokenType;

/**
 * 二元运算表达式：算术（+ - * /）、比较（= != &lt; &gt; &lt;= &gt;=）、逻辑（AND OR）。
 */
public final class BinaryExpr extends Expression {

    private final TokenType op;
    private final Expression left;
    private final Expression right;

    public BinaryExpr(TokenType op, Expression left, Expression right) {
        if (op == null || left == null || right == null) {
            throw new IllegalArgumentException("op/left/right must be non-null");
        }
        this.op = op;
        this.left = left;
        this.right = right;
    }

    /** 运算符 token（EQ/NEQ/LT/GT/LE/GE/PLUS/MINUS/STAR/SLASH/AND/OR）。 */
    public TokenType op() {
        return op;
    }

    public Expression left() {
        return left;
    }

    public Expression right() {
        return right;
    }

    @Override
    public String toString() {
        return "(" + left + " " + op.symbol() + " " + right + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("BinaryExpr[").append(op).append("]\n");
        left.appendTree(sb, depth + 1);
        right.appendTree(sb, depth + 1);
    }
}
