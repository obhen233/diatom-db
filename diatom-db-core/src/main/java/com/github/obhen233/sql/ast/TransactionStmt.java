package com.github.obhen233.sql.ast;

/**
 * 事务控制语句（P9）：{@code BEGIN} / {@code COMMIT} / {@code ROLLBACK}。
 */
public final class TransactionStmt extends Statement {

    /** 事务动作。 */
    public enum Action {
        BEGIN, COMMIT, ROLLBACK
    }

    private final Action action;

    public TransactionStmt(Action action) {
        if (action == null) {
            throw new IllegalArgumentException("action must be non-null");
        }
        this.action = action;
    }

    public Action action() {
        return action;
    }

    @Override
    public String toString() {
        return action.name();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("TransactionStmt[action=").append(action).append("]\n");
    }
}
