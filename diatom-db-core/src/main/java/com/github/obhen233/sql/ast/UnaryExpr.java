package com.github.obhen233.sql.ast;

import com.github.obhen233.sql.TokenType;

/**
 * 一元运算表达式：逻辑非（NOT）、正负号（+ -）。
 */
public final class UnaryExpr extends Expression {

    private final TokenType op; // NOT / PLUS / MINUS
    private final Expression operand;

    public UnaryExpr(TokenType op, Expression operand) {
        if (op == null || operand == null) {
            throw new IllegalArgumentException("op/operand must be non-null");
        }
        this.op = op;
        this.operand = operand;
    }

    public TokenType op() {
        return op;
    }

    public Expression operand() {
        return operand;
    }

    @Override
    public String toString() {
        return op + "(" + operand + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("UnaryExpr[").append(op).append("]\n");
        operand.appendTree(sb, depth + 1);
    }
}
