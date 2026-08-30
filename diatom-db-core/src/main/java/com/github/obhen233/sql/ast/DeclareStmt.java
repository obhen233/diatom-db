package com.github.obhen233.sql.ast;

import com.github.obhen233.type.DataType;

import java.util.Locale;

/**
 * 局部变量声明（P21）：{@code DECLARE name type [DEFAULT expr]}。
 * <p>
 * 仅过程/函数/触发器体内合法；变量在调用帧内以默认值（或 DEFAULT 表达式值）初始化，
 * 供后续 SET / 表达式引用。
 */
public final class DeclareStmt extends Statement {

    private final String var;
    private final DataType type;
    private final Expression defaultExpr; // 可为 null

    public DeclareStmt(String var, DataType type, Expression defaultExpr) {
        if (var == null || type == null) {
            throw new IllegalArgumentException("var/type must be non-null");
        }
        this.var = var.toLowerCase(Locale.ROOT);
        this.type = type;
        this.defaultExpr = defaultExpr;
    }

    public String var() {
        return var;
    }

    public DataType type() {
        return type;
    }

    public Expression defaultExpr() {
        return defaultExpr;
    }

    @Override
    public String toString() {
        return "DECLARE " + var + " " + type + (defaultExpr == null ? "" : " DEFAULT " + defaultExpr);
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("DeclareStmt ").append(var).append(' ').append(type).append('\n');
        if (defaultExpr != null) {
            defaultExpr.appendTree(sb, depth + 1);
        }
    }
}
