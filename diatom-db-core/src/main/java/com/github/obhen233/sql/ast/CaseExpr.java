package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * CASE 表达式（F2）：简单 {@code CASE expr WHEN v THEN r ... [ELSE e] END} 与搜索
 * {@code CASE WHEN cond THEN r ... [ELSE e] END}。
 * <p>
 * 简单形态 {@code base != null}：把 base 与各 WHEN 值按相等比较（列 collation），首个命中
 * 返回对应 THEN 结果；搜索形态 {@code base == null}：WHEN 即布尔条件，首个为 TRUE 命中。
 * 无命中时返回 ELSE 表达式结果（无 ELSE → NULL）。
 */
public final class CaseExpr extends Expression {

    /** 单条 WHEN 分支：条件/值与结果。 */
    public static final class When extends AstNode {
        private final Expression when;
        private final Expression then;

        public When(Expression when, Expression then) {
            if (when == null || then == null) {
                throw new IllegalArgumentException("when/then must be non-null");
            }
            this.when = when;
            this.then = then;
        }

        public Expression when() {
            return when;
        }

        public Expression then() {
            return then;
        }

        @Override
        public String toString() {
            return "WHEN " + when + " THEN " + then;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("When\n");
            when.appendTree(sb, depth + 1);
            then.appendTree(sb, depth + 1);
        }
    }

    private final Expression base;          // 简单 CASE 的基准表达式；搜索 CASE 为 null
    private final List<When> whens;
    private final Expression elseExpr;      // 可为 null

    public CaseExpr(Expression base, List<When> whens, Expression elseExpr) {
        if (whens == null || whens.isEmpty()) {
            throw new IllegalArgumentException("CASE requires at least one WHEN");
        }
        this.base = base;
        this.whens = Collections.unmodifiableList(new ArrayList<>(whens));
        this.elseExpr = elseExpr;
    }

    public Expression base() {
        return base;
    }

    public List<When> whens() {
        return whens;
    }

    public Expression elseExpr() {
        return elseExpr;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("CASE");
        if (base != null) {
            sb.append(' ').append(base);
        }
        for (When w : whens) {
            sb.append(' ').append(w);
        }
        if (elseExpr != null) {
            sb.append(" ELSE ").append(elseExpr);
        }
        return sb.append(" END").toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("CaseExpr\n");
        if (base != null) {
            pad(sb, depth + 1);
            sb.append("base\n");
            base.appendTree(sb, depth + 2);
        }
        appendTreeList(sb, depth, whens);
        if (elseExpr != null) {
            pad(sb, depth + 1);
            sb.append("else\n");
            elseExpr.appendTree(sb, depth + 2);
        }
    }
}
