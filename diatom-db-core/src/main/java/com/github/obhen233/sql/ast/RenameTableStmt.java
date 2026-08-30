package com.github.obhen233.sql.ast;

/**
 * RENAME TABLE 语句（P22）：{@code RENAME TABLE a TO b} / {@code ALTER TABLE a RENAME TO b}。
 */
public final class RenameTableStmt extends Statement {

    private final String oldName;
    private final String newName;

    public RenameTableStmt(String oldName, String newName) {
        if (oldName == null || newName == null) {
            throw new IllegalArgumentException("old/new table names must be non-null");
        }
        this.oldName = oldName;
        this.newName = newName;
    }

    public String oldName() {
        return oldName;
    }

    public String newName() {
        return newName;
    }

    @Override
    public String toString() {
        return "RENAME TABLE " + oldName + " TO " + newName;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("RenameTableStmt[").append(oldName).append(" -> ").append(newName).append("]\n");
    }
}
