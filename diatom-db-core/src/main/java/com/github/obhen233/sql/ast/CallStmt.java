package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 调用存储过程（P21）：{@code CALL name(arg, ...)}。
 * <p>
 * 顶层可执行（经 {@code Executor} 查找过程并运行解释器），过程体内亦可嵌套调用
 * （嵌套帧新变量作用域）。实参为表达式，按 IN/OUT/INOUT 语义绑定/回写。
 */
public final class CallStmt extends Statement {

    private final String name;
    private final List<Expression> args;

    public CallStmt(String name, List<Expression> args) {
        if (name == null) {
            throw new IllegalArgumentException("name must be non-null");
        }
        this.name = name.toLowerCase(Locale.ROOT);
        this.args = args == null ? Collections.<Expression>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(args));
    }

    public String name() {
        return name;
    }

    public List<Expression> args() {
        return args;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("CALL ").append(name).append('(');
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(args.get(i));
        }
        return sb.append(')').toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("CallStmt ").append(name).append('\n');
        for (Expression a : args) {
            a.appendTree(sb, depth + 1);
        }
    }
}
