package com.github.obhen233.auth.system;

import java.util.Locale;
import java.util.Objects;

/**
 * 权限（P13）：对象粒度（库级 / 表级 / 列级）× 动作（SELECT/INSERT/UPDATE/DELETE）。
 * <p>
 * 覆盖判定 {@link #covers}：库级（GLOBAL）覆盖全部表列；表级（TABLE）覆盖该表全部列；
 * 列级（COLUMN）覆盖该表指定列（{@code column == null} 判定时视为「该表任意列」，供写权限判定）。
 * {@code ALL} 动作覆盖同对象上全部动作。表名/列名统一规范化小写存储。
 */
public final class Privilege {

    /** 权限动作。 */
    public enum Action { SELECT, INSERT, UPDATE, DELETE, ALL }

    /** 对象粒度。 */
    public enum Scope { GLOBAL, TABLE, COLUMN }

    private final Scope scope;
    private final Action action;
    private final String table;   // null = GLOBAL
    private final String column;  // null = 非列级

    private Privilege(Scope scope, Action action, String table, String column) {
        this.scope = scope;
        this.action = action;
        this.table = table;
        this.column = column;
    }

    /** 库级权限：覆盖所有表/列。 */
    public static Privilege global(Action action) {
        return new Privilege(Scope.GLOBAL, action, null, null);
    }

    /** 表级权限：覆盖该表全部列。 */
    public static Privilege table(Action action, String table) {
        if (table == null || table.isEmpty()) {
            throw new IllegalArgumentException("table must be non-empty");
        }
        return new Privilege(Scope.TABLE, action, normalize(table), null);
    }

    /** 列级权限：覆盖该表指定列。 */
    public static Privilege column(Action action, String table, String column) {
        if (table == null || table.isEmpty() || column == null || column.isEmpty()) {
            throw new IllegalArgumentException("table and column must be non-empty");
        }
        return new Privilege(Scope.COLUMN, action, normalize(table), normalize(column));
    }

    public Scope scope() {
        return scope;
    }

    public Action action() {
        return action;
    }

    /** 对象表名（规范化小写；GLOBAL 为 null）。 */
    public String table() {
        return table;
    }

    /** 对象列名（规范化小写；非列级为 null）。 */
    public String column() {
        return column;
    }

    /**
     * 该权限是否覆盖「对 table.column 的 action 操作」。
     *
     * @param column 判定的列（null = 只看表级：只要该表任意列被覆盖即算通过）
     */
    public boolean covers(Action action, String table, String column) {
        if (!actionCovers(action)) {
            return false;
        }
        switch (scope) {
            case GLOBAL:
                return true;
            case TABLE:
                return this.table.equalsIgnoreCase(table);
            case COLUMN:
                return this.table.equalsIgnoreCase(table)
                        && (column == null || this.column.equalsIgnoreCase(column));
            default:
                return false;
        }
    }

    private boolean actionCovers(Action a) {
        return action == Action.ALL || action == a;
    }

    static String normalize(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Privilege)) {
            return false;
        }
        Privilege p = (Privilege) o;
        return scope == p.scope && action == p.action
                && Objects.equals(table, p.table) && Objects.equals(column, p.column);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, action, table, column);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(action.name());
        switch (scope) {
            case GLOBAL:
                sb.append(" ON *");
                break;
            case TABLE:
                sb.append(" ON ").append(table);
                break;
            case COLUMN:
                sb.append(" ON ").append(table).append('(').append(column).append(')');
                break;
            default:
                break;
        }
        return sb.toString();
    }
}
