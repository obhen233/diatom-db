package com.github.obhen233.sql.ast;

/**
 * LIKE 匹配表达式（P14/P21）：{@code left LIKE right} / {@code left NOT LIKE right} /
 * postgres {@code ILIKE}（大小写不敏感）。
 * <p>
 * 通配符：{@code %} 匹配任意序列（含空）、{@code _} 匹配单个字符；普通 LIKE 字面字符按列
 * collation 的 {@code charEquals} 判定，{@code caseInsensitive}（ILIKE）则先按 ASCII 折叠
 * 大小写再匹配。ESCAPE 本轮不支持。
 */
public final class LikeExpr extends Expression {

    private final Expression left;
    private final Expression right;
    private final boolean negated;
    private final boolean caseInsensitive; // P21 postgres ILIKE

    /** 兼容旧构造：普通 LIKE（大小写按 collation）。 */
    public LikeExpr(Expression left, Expression right, boolean negated) {
        this(left, right, negated, false);
    }

    /** 全参构造（P21）：caseInsensitive=true 表示 ILIKE（折叠大小写后匹配）。 */
    public LikeExpr(Expression left, Expression right, boolean negated, boolean caseInsensitive) {
        if (left == null || right == null) {
            throw new IllegalArgumentException("left/right must be non-null");
        }
        this.left = left;
        this.right = right;
        this.negated = negated;
        this.caseInsensitive = caseInsensitive;
    }

    public Expression left() {
        return left;
    }

    public Expression right() {
        return right;
    }

    public boolean negated() {
        return negated;
    }

    /** P21：是否 ILIKE（大小写不敏感）。 */
    public boolean caseInsensitive() {
        return caseInsensitive;
    }

    @Override
    public String toString() {
        String op = caseInsensitive ? "ILIKE" : (negated ? "NOT LIKE " : "LIKE ");
        if (caseInsensitive) {
            op = negated ? "NOT ILIKE" : "ILIKE";
        }
        return left + " " + op + " " + right;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("LikeExpr[negated=").append(negated)
                .append(caseInsensitive ? ", ilike" : "")
                .append("]\n");
        left.appendTree(sb, depth + 1);
        right.appendTree(sb, depth + 1);
    }
}
