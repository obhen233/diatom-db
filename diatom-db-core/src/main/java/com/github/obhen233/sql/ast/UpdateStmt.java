package com.github.obhen233.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * UPDATE 语句：{@code UPDATE table SET col = expr [, ...] [WHERE expr]}。
 */
public final class UpdateStmt extends Statement {

    private final String table;
    private final List<Assignment> assignments;
    private final Expression where; // 可为 null

    public UpdateStmt(String table, List<Assignment> assignments, Expression where) {
        if (table == null || assignments == null || assignments.isEmpty()) {
            throw new IllegalArgumentException("table and assignments must be non-null/non-empty");
        }
        this.table = table;
        this.assignments = new ArrayList<>(assignments);
        this.where = where;
    }

    public String table() {
        return table;
    }

    public List<Assignment> assignments() {
        return assignments;
    }

    /** 过滤条件；无 WHERE 返回 null。 */
    public Expression where() {
        return where;
    }

    /** 赋值项：列名 + 值表达式。 */
    public static final class Assignment extends AstNode {
        private final String column;
        private final Expression value;

        public Assignment(String column, Expression value) {
            if (column == null || value == null) {
                throw new IllegalArgumentException("column/value must be non-null");
            }
            this.column = column;
            this.value = value;
        }

        public String column() {
            return column;
        }

        public Expression value() {
            return value;
        }

        @Override
        public String toString() {
            return column + " = " + value;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("Assignment ").append(column).append(" =\n");
            value.appendTree(sb, depth + 1);
        }
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("UPDATE ").append(table).append(" SET ");
        for (int i = 0; i < assignments.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(assignments.get(i));
        }
        if (where != null) {
            sb.append(" WHERE ").append(where);
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("UpdateStmt[table=").append(table).append("]\n");
        appendTreeList(sb, depth, assignments);
        if (where != null) {
            pad(sb, depth + 1);
            sb.append("where\n");
            where.appendTree(sb, depth + 2);
        }
    }
}
