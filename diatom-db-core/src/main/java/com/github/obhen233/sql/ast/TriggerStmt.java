package com.github.obhen233.sql.ast;

import java.util.Locale;

/**
 * 触发器语句（P21）：{@code CREATE TRIGGER name {BEFORE|AFTER} {INSERT|UPDATE|DELETE} ON table
 * FOR EACH ROW body} / {@code DROP TRIGGER name}。
 * <p>
 * 体为复合块（{@code BEGIN...END}，可引用 {@code NEW.col}/{@code OLD.col}）或单语句。
 * BEFORE 触发器可修改 {@code NEW} 行后回写（改列值）；AFTER 触发器在 DML 完成后执行。
 */
public final class TriggerStmt extends Statement {

    /** 操作。 */
    public enum Action { CREATE, DROP }

    /** 触发时机。 */
    public enum Timing { BEFORE, AFTER }

    /** 触发事件。 */
    public enum Event { INSERT, UPDATE, DELETE }

    private final Action action;
    private final String name;
    private final Timing timing;
    private final Event event;
    private final String table;
    private final Statement body; // CREATE 的体（BlockStmt / 单语句）；DROP null

    /** CREATE TRIGGER。 */
    public TriggerStmt(String name, Timing timing, Event event, String table, Statement body) {
        this(Action.CREATE, name, timing, event, table, body);
    }

    /** DROP TRIGGER。 */
    public TriggerStmt(Action action, String name) {
        this(action, name, null, null, null, null);
    }

    private TriggerStmt(Action action, String name, Timing timing, Event event,
                        String table, Statement body) {
        if (action == null || name == null) {
            throw new IllegalArgumentException("action/name must be non-null");
        }
        this.action = action;
        this.name = name.toLowerCase(Locale.ROOT);
        this.timing = timing;
        this.event = event;
        this.table = table == null ? null : table.toLowerCase(Locale.ROOT);
        this.body = body;
    }

    public Action action() {
        return action;
    }

    /** 触发器名（规范化小写）。 */
    public String name() {
        return name;
    }

    public Timing timing() {
        return timing;
    }

    public Event event() {
        return event;
    }

    /** 触发表（规范化小写）；DROP null。 */
    public String table() {
        return table;
    }

    /** 触发器体（BlockStmt / 单语句）；DROP null。 */
    public Statement body() {
        return body;
    }

    @Override
    public String toString() {
        if (action == Action.DROP) {
            return "DROP TRIGGER " + name;
        }
        return "CREATE TRIGGER " + name + " " + timing + " " + event
                + " ON " + table + " FOR EACH ROW " + body;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("TriggerStmt[action=").append(action).append(", name=").append(name);
        if (timing != null) {
            sb.append(", ").append(timing).append(' ').append(event).append(" ON ").append(table);
        }
        sb.append("]\n");
        if (body != null) {
            body.appendTree(sb, depth + 1);
        }
    }
}
