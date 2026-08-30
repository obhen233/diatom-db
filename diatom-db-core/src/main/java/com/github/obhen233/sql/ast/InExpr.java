package com.github.obhen233.sql.ast;

import java.util.Collections;
import java.util.List;

/**
 * IN 表达式（F2）：{@code value [NOT] IN (list)} 或 {@code value [NOT] IN (subquery)}。
 * <p>
 * 值表形态：{@code IN (v1, v2, ...)}；子查询形态：{@code IN (SELECT ...)}（可相关）。
 * 两种形态互斥：{@code subquery != null} 时 {@code list} 为空。
 * NULL 语义走 SQL 三值逻辑（匹配 → TRUE；无匹配但有 NULL 元素/行 → NULL；否则 FALSE）。
 */
public final class InExpr extends Expression {

    private final Expression value;
    private final List<Expression> list;      // 值表形态（子查询形态为空）
    private final SelectStmt subquery;        // 子查询形态（值表形态为 null）
    private final boolean negated;

    /** 值表构造：{@code value IN (v1, v2, ...)}。 */
    public InExpr(Expression value, List<Expression> list, boolean negated) {
        this(value, list, null, negated);
    }

    /** 子查询构造：{@code value IN (SELECT ...)}。 */
    public InExpr(Expression value, SelectStmt subquery, boolean negated) {
        this(value, Collections.<Expression>emptyList(), subquery, negated);
    }

    private InExpr(Expression value, List<Expression> list, SelectStmt subquery, boolean negated) {
        if (value == null) {
            throw new IllegalArgumentException("value must be non-null");
        }
        this.value = value;
        this.list = list == null ? Collections.<Expression>emptyList()
                : Collections.unmodifiableList(new java.util.ArrayList<>(list));
        this.subquery = subquery;
        this.negated = negated;
    }

    public Expression value() {
        return value;
    }

    public List<Expression> list() {
        return list;
    }

    public SelectStmt subquery() {
        return subquery;
    }

    public boolean isSubquery() {
        return subquery != null;
    }

    public boolean negated() {
        return negated;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(value.toString());
        sb.append(negated ? " NOT IN (" : " IN (");
        if (subquery != null) {
            sb.append(subquery).append(')');
        } else {
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(list.get(i));
            }
            sb.append(')');
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("InExpr[negated=").append(negated).append(']').append('\n');
        value.appendTree(sb, depth + 1);
        if (subquery != null) {
            subquery.appendTree(sb, depth + 1);
        } else {
            appendTreeList(sb, depth, list);
        }
    }
}
