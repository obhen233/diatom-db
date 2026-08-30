package com.github.obhen233.sql.ast;

import com.github.obhen233.sql.ast.CreateTableStmt.ColumnDef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ALTER TABLE 语句（P22）：{@code ALTER TABLE t ADD [COLUMN] coldef} / {@code DROP [COLUMN] col} /
 * {@code MODIFY [COLUMN] coldef} / {@code RENAME COLUMN a TO b}，可逗号连接多个动作。
 * <p>
 * {@code ALTER TABLE t RENAME TO u} 属表重命名，解析为 {@link RenameTableStmt}（见 Parser）。
 */
public final class AlterTableStmt extends Statement {

    private final String table;
    private final List<Action> actions;

    public AlterTableStmt(String table, List<Action> actions) {
        if (table == null || actions == null || actions.isEmpty()) {
            throw new IllegalArgumentException("table and actions must be non-null/non-empty");
        }
        this.table = table;
        this.actions = new ArrayList<>(actions);
    }

    public String table() {
        return table;
    }

    public List<Action> actions() {
        return Collections.unmodifiableList(actions);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("ALTER TABLE ").append(table);
        for (int i = 0; i < actions.size(); i++) {
            sb.append(i == 0 ? " " : ", ").append(actions.get(i));
        }
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("AlterTableStmt[table=").append(table).append("]\n");
        appendTreeList(sb, depth, actions);
    }

    /** ALTER TABLE 动作基类。 */
    public abstract static class Action extends AstNode {
    }

    /** ADD [COLUMN] coldef。 */
    public static final class AddColumn extends Action {
        private final ColumnDef column;

        public AddColumn(ColumnDef column) {
            if (column == null) {
                throw new IllegalArgumentException("column must be non-null");
            }
            this.column = column;
        }

        public ColumnDef column() {
            return column;
        }

        @Override
        public String toString() {
            return "ADD COLUMN " + column;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("AddColumn\n");
            column.appendTree(sb, depth + 1);
        }
    }

    /** DROP [COLUMN] col。 */
    public static final class DropColumn extends Action {
        private final String column;

        public DropColumn(String column) {
            if (column == null) {
                throw new IllegalArgumentException("column must be non-null");
            }
            this.column = column;
        }

        public String column() {
            return column;
        }

        @Override
        public String toString() {
            return "DROP COLUMN " + column;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("DropColumn[column=").append(column).append("]\n");
        }
    }

    /** MODIFY [COLUMN] coldef —— 替换目标列的定义。 */
    public static final class ModifyColumn extends Action {
        private final ColumnDef column;

        public ModifyColumn(ColumnDef column) {
            if (column == null) {
                throw new IllegalArgumentException("column must be non-null");
            }
            this.column = column;
        }

        /** 目标列名（= 列定义中的 name）。 */
        public String columnName() {
            return column.name();
        }

        public ColumnDef column() {
            return column;
        }

        @Override
        public String toString() {
            return "MODIFY COLUMN " + column;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("ModifyColumn\n");
            column.appendTree(sb, depth + 1);
        }
    }

    /** RENAME COLUMN a TO b。 */
    public static final class RenameColumn extends Action {
        private final String oldName;
        private final String newName;

        public RenameColumn(String oldName, String newName) {
            if (oldName == null || newName == null) {
                throw new IllegalArgumentException("old/new column names must be non-null");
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
            return "RENAME COLUMN " + oldName + " TO " + newName;
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("RenameColumn[from=").append(oldName).append(", to=").append(newName).append("]\n");
        }
    }

    /** ADD UNIQUE (col...) —— P26 添加 UNIQUE 约束。 */
    public static final class AddUnique extends Action {
        private final java.util.List<String> columns;

        public AddUnique(java.util.List<String> columns) {
            if (columns == null || columns.isEmpty()) {
                throw new IllegalArgumentException("unique columns must be non-null/non-empty");
            }
            this.columns = new java.util.ArrayList<>(columns);
        }

        public java.util.List<String> columns() {
            return columns;
        }

        @Override
        public String toString() {
            return "ADD UNIQUE (" + String.join(", ", columns) + ")";
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("AddUnique").append(columns).append('\n');
        }
    }

    /** DROP UNIQUE (col...) —— P26 移除 UNIQUE 约束。 */
    public static final class DropUnique extends Action {
        private final java.util.List<String> columns;

        public DropUnique(java.util.List<String> columns) {
            if (columns == null || columns.isEmpty()) {
                throw new IllegalArgumentException("unique columns must be non-null/non-empty");
            }
            this.columns = new java.util.ArrayList<>(columns);
        }

        public java.util.List<String> columns() {
            return columns;
        }

        @Override
        public String toString() {
            return "DROP UNIQUE (" + String.join(", ", columns) + ")";
        }

        @Override
        protected void appendTree(StringBuilder sb, int depth) {
            pad(sb, depth);
            sb.append("DropUnique").append(columns).append('\n');
        }
    }
}
