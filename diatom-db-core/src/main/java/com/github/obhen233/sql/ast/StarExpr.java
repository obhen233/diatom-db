package com.github.obhen233.sql.ast;

/**
 * 星号表达式：{@code SELECT *}（不限表）或 {@code SELECT t.*}（限定表）。
 */
public final class StarExpr extends Expression {

    private final String qualifier; // 可为 null：`*` 或 `t.*`

    public StarExpr() {
        this(null);
    }

    public StarExpr(String qualifier) {
        this.qualifier = qualifier;
    }

    /** 限定表名；未限定返回 null。 */
    public String qualifier() {
        return qualifier;
    }

    @Override
    public String toString() {
        return qualifier == null ? "*" : qualifier + ".*";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("Star ").append(toString()).append('\n');
    }
}
