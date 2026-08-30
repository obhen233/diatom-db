package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 窗口函数调用（SQL99）：{@code func(args) OVER (windowSpec)}，如
 * {@code ROW_NUMBER() OVER (PARTITION BY dept ORDER BY salary DESC)}。
 * <p>
 * P31：仅允许出现在 SELECT 投影与 ORDER BY；出现在 WHERE/GROUP BY 由执行器报错。
 */
public final class WindowCallExpr extends Expression {

    private final String name;
    private final List<Expression> args;
    private final WindowSpec spec;

    public WindowCallExpr(String name, List<Expression> args, WindowSpec spec) {
        if (name == null || spec == null) {
            throw new IllegalArgumentException("name and spec must be non-null");
        }
        this.name = name;
        this.args = args == null ? Collections.<Expression>emptyList() : new ArrayList<>(args);
        this.spec = spec;
    }

    public String name() {
        return name;
    }

    public List<Expression> args() {
        return args;
    }

    public WindowSpec spec() {
        return spec;
    }

    @Override
    public String toString() {
        return name + "(" + join(args, ", ") + ") OVER (" + spec + ")";
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("WindowCall ").append(name).append('\n');
        appendTreeList(sb, depth, args);
        spec.appendTree(sb, depth + 1);
    }
}
