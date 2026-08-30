package com.github.obhen233.sql.ast;

/**
 * 库级语句（P28 多库）：{@code CREATE DATABASE [IF NOT EXISTS] name
 * [DEFAULT ENGINE=...] [DB_MODE row|column|mix]} / {@code DROP DATABASE [IF EXISTS] name}。
 * <p>
 * {@code SCHEMA} 是 {@code DATABASE} 的别名（解析器已折叠为 DATABASE）。
 * {@code mode} 以字符串保存（null = 继承默认），由 Executor 经 {@code DbMode.fromName} 解析。
 */
public final class DatabaseStmt extends Statement {

    /** 库级动作。 */
    public enum Action { CREATE, DROP }

    private final Action action;
    private final String name;
    private final boolean ifNotExists; // CREATE [IF NOT EXISTS]
    private final boolean ifExists;    // DROP [IF EXISTS]
    private final String defaultEngine; // CREATE ... DEFAULT ENGINE=...（可为 null）
    private final String mode;          // CREATE ... DB_MODE row|column|mix（可为 null）

    public DatabaseStmt(Action action, String name, boolean ifNotExists, boolean ifExists,
                        String defaultEngine, String mode) {
        if (action == null || name == null) {
            throw new IllegalArgumentException("action/name must be non-null");
        }
        this.action = action;
        this.name = name;
        this.ifNotExists = ifNotExists;
        this.ifExists = ifExists;
        this.defaultEngine = defaultEngine;
        this.mode = mode;
    }

    public Action action() {
        return action;
    }

    public String name() {
        return name;
    }

    public boolean ifNotExists() {
        return ifNotExists;
    }

    public boolean ifExists() {
        return ifExists;
    }

    public String defaultEngine() {
        return defaultEngine;
    }

    public String mode() {
        return mode;
    }

    @Override
    public String toString() {
        if (action == Action.DROP) {
            return "DROP DATABASE " + (ifExists ? "IF EXISTS " : "") + name;
        }
        StringBuilder sb = new StringBuilder("CREATE DATABASE ");
        if (ifNotExists) {
            sb.append("IF NOT EXISTS ");
        }
        sb.append(name);
        if (defaultEngine != null) {
            sb.append(" DEFAULT ENGINE=").append(defaultEngine);
        }
        if (mode != null) {
            sb.append(" DB_MODE ").append(mode);
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("DatabaseStmt ").append(toString()).append('\n');
    }
}
