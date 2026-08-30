package com.github.obhen233.sql.ast;

import com.github.obhen233.sql.dialect.Dialect;

import java.util.Locale;

/**
 * 设置会话 SQL 方言（P21）：{@code SET DIALECT [=] mysql|postgres|diatom}。
 * <p>
 * 方言影响后续语句的词法/语法微调（postgres 的 {@code ||}/{@code ILIKE}/{@code ::}、
 * mysql/postgres 的 {@code LIMIT}）；会话级状态存于 {@code SessionState}。
 */
public final class SetDialectStmt extends Statement {

    private final Dialect dialect;

    public SetDialectStmt(Dialect dialect) {
        if (dialect == null) {
            throw new IllegalArgumentException("dialect must be non-null");
        }
        this.dialect = dialect;
    }

    public Dialect dialect() {
        return dialect;
    }

    @Override
    public String toString() {
        return "SET DIALECT = " + dialect.name().toLowerCase(Locale.ROOT);
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("SetDialectStmt ").append(toString()).append('\n');
    }
}
