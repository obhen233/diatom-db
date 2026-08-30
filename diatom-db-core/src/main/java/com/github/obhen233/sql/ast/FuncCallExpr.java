package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 函数调用表达式：{@code name(args)}，如 {@code COUNT(*)}, {@code SUM(age)}。
 * <p>
 * P7 仅解析表示；聚合/标量函数语义由后续执行层绑定。
 */
public final class FuncCallExpr extends Expression {

    private final String name;
    private final List<Expression> args;

    public FuncCallExpr(String name, List<Expression> args) {
        if (name == null) {
            throw new IllegalArgumentException("name must be non-null");
        }
        this.name = name;
        this.args = args == null ? Collections.<Expression>emptyList() : new ArrayList<>(args);
    }

    public String name() {
        return name;
    }

    public List<Expression> args() {
        return args;
    }

    @Override
    public String toString() {
        return name + "(" + join(args, ", ") + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("FuncCall ").append(name).append('\n');
        appendTreeList(sb, depth, args);
    }
}
