package com.github.obhen233.sql.ast;

/**
 * BETWEEN 范围表达式（F2）：{@code value BETWEEN low AND high} / {@code value NOT BETWEEN low AND high}。
 * <p>
 * 语义等价于 {@code value >= low AND value <= high}（含边界）；{@code NOT BETWEEN} 取反。
 * 边界表达式在比较层解析（不降入布尔 AND），故 {@code a AND b} 的 {@code AND} 不会被误吞。
 */
public final class BetweenExpr extends Expression {

    private final Expression value;
    private final Expression low;
    private final Expression high;
    private final boolean negated;

    public BetweenExpr(Expression value, Expression low, Expression high, boolean negated) {
        if (value == null || low == null || high == null) {
            throw new IllegalArgumentException("value/low/high must be non-null");
        }
        this.value = value;
        this.low = low;
        this.high = high;
        this.negated = negated;
    }

    public Expression value() {
        return value;
    }

    public Expression low() {
        return low;
    }

    public Expression high() {
        return high;
    }

    public boolean negated() {
        return negated;
    }

    @Override
    public String toString() {
        return value + (negated ? " NOT BETWEEN " : " BETWEEN ") + low + " AND " + high;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("BetweenExpr[negated=").append(negated).append("]\n");
        value.appendTree(sb, depth + 1);
        low.appendTree(sb, depth + 1);
        high.appendTree(sb, depth + 1);
    }
}
