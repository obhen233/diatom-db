package com.github.obhen233.sql.ast;

/**
 * {@code NEXT VALUE FOR s} 表达式（P23）：取序列 s 的下一个值。
 * <p>
 * 求值时分配一个值并记录本会话 CURRVAL（{@code ExecContext} 提供执行上下文）。
 * 与函数形式 {@code NEXTVAL('s')} 等价。
 */
public final class NextValueForExpr extends Expression {

    private final String sequenceName;

    public NextValueForExpr(String sequenceName) {
        if (sequenceName == null) {
            throw new IllegalArgumentException("sequenceName must be non-null");
        }
        this.sequenceName = sequenceName;
    }

    public String sequenceName() {
        return sequenceName;
    }

    @Override
    public String toString() {
        return "NEXT VALUE FOR " + sequenceName;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("NextValueFor ").append(sequenceName).append('\n');
    }
}
