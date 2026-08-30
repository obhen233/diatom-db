package com.github.obhen233.sql.ast;

/**
 * 账户管理语句（P13）：{@code CREATE USER 'u' PASSWORD 'p'} / {@code DROP USER 'u'} /
 * {@code CREATE ROLE 'r'} / {@code DROP ROLE 'r'}。
 */
public final class AccountStmt extends Statement {

    /** 账户操作。 */
    public enum Op { CREATE_USER, DROP_USER, CREATE_ROLE, DROP_ROLE }

    private final Op op;
    private final String name;
    private final String password; // 仅 CREATE_USER 使用，可为 null
    private final String host;     // P28 'user'@'host'；null = '%'（任意主机）

    public AccountStmt(Op op, String name, String password) {
        this(op, name, password, null);
    }

    public AccountStmt(Op op, String name, String password, String host) {
        if (op == null || name == null || name.isEmpty()) {
            throw new IllegalArgumentException("op and name must be non-null");
        }
        this.op = op;
        this.name = name;
        this.password = password;
        this.host = host;
    }

    public Op op() {
        return op;
    }

    /** 用户名或角色名。 */
    public String name() {
        return name;
    }

    /** 明文密码（仅 CREATE_USER 使用；其余为 null）。 */
    public String password() {
        return password;
    }

    /** 连接主机（P28）；null = '%'（任意主机）。 */
    public String host() {
        return host;
    }

    @Override
    public String toString() {
        switch (op) {
            case CREATE_USER:
                return "CREATE USER '" + name + "'"
                        + (host == null ? "" : "@'" + host + "'")
                        + " PASSWORD '" + (password == null ? "" : "***") + "'";
            case DROP_USER:
                return "DROP USER '" + name + "'" + (host == null ? "" : "@'" + host + "'");
            case CREATE_ROLE:
                return "CREATE ROLE '" + name + "'";
            default:
                return "DROP ROLE '" + name + "'";
        }
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("AccountStmt[op=").append(op).append(", name=").append(name).append("]\n");
    }
}
