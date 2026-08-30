package com.github.obhen233.sql.ast;

/**
 * 切换当前数据库（P28）：{@code USE name}。切换后无前缀表名解析到该库；
 * {@code USE information_schema} 使裸名解析到信息模式虚拟表。
 */
public final class UseStmt extends Statement {

    private final String name;

    public UseStmt(String name) {
        if (name == null) {
            throw new IllegalArgumentException("database name must be non-null");
        }
        this.name = name;
    }

    public String name() {
        return name;
    }

    @Override
    public String toString() {
        return "USE " + name;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("UseStmt ").append(name).append('\n');
    }
}
