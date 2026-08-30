package com.github.obhen233.sql.ast;

/**
 * IS 判定表达式（F2）：{@code operand IS [NOT] NULL | operand IS [NOT] TRUE | operand IS [NOT] FALSE}。
 * <p>
 * {@code IS NULL / IS TRUE / IS FALSE} 永不返回 NULL（NULL 判断本身就是布尔结论），
 * 与 {@code = NULL}（三值逻辑返回 NULL）不同。
 */
public final class IsExpr extends Expression {

    /** 判定目标：NULL / TRUE / FALSE。 */
    public enum Kind {
        NULL, TRUE, FALSE
    }

    private final Expression operand;
    private final Kind kind;
    private final boolean negated;

    public IsExpr(Expression operand, Kind kind, boolean negated) {
        if (operand == null || kind == null) {
            throw new IllegalArgumentException("operand/kind must be non-null");
        }
        this.operand = operand;
        this.kind = kind;
        this.negated = negated;
    }

    public Expression operand() {
        return operand;
    }

    public Kind kind() {
        return kind;
    }

    public boolean negated() {
        return negated;
    }

    @Override
    public String toString() {
        String kw = kind == Kind.TRUE ? "TRUE" : kind == Kind.FALSE ? "FALSE" : "NULL";
        return operand + (negated ? " IS NOT " : " IS ") + kw;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("IsExpr[kind=").append(kind).append(", negated=").append(negated).append("]\n");
        operand.appendTree(sb, depth + 1);
    }
}
