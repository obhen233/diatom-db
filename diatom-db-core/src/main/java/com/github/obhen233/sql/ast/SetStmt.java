package com.github.obhen233.sql.ast;

import java.util.Locale;

/**
 * 变量赋值语句（P21 存储过程/触发器）：{@code SET var = expr} 或触发器内
 * {@code SET NEW.col = expr} / {@code SET OLD.col = expr}。
 * <p>
 * 无 {@link #table()} 时目标为本过程调用帧内声明（DECLARE）或参数名（IN/OUT/INOUT）；
 * 带 {@code NEW./OLD.} 限定（触发器）时目标为行绑定列（BEFORE 触发器可改 NEW 后回写）。
 * 表达式可引用其他变量/参数/行列（经解释器构建的「变量即列」元组求值）。仅过程体内合法。
 */
public final class SetStmt extends Statement {

    private final String table; // 限定表（NEW/OLD，触发器）；过程变量 null
    private final String var;
    private final Expression value;

    public SetStmt(String var, Expression value) {
        this(null, var, value);
    }

    public SetStmt(String table, String var, Expression value) {
        if (var == null || value == null) {
            throw new IllegalArgumentException("var/value must be non-null");
        }
        this.table = table == null ? null : table.toLowerCase(Locale.ROOT);
        this.var = var.toLowerCase(Locale.ROOT);
        this.value = value;
    }

    /** 限定表（NEW/OLD）；过程变量赋值 null。 */
    public String table() {
        return table;
    }

    public String var() {
        return var;
    }

    public Expression value() {
        return value;
    }

    @Override
    public String toString() {
        return "SET " + (table == null ? "" : table + ".") + var + " = " + value;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("SetStmt ").append(table == null ? "" : table + ".").append(var).append('\n');
        value.appendTree(sb, depth + 1);
    }
}
