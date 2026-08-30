package com.github.obhen233.exec.trigger;

import com.github.obhen233.sql.ast.Statement;
import com.github.obhen233.sql.ast.TriggerStmt;

/**
 * 触发器定义（P21）：从 {@code TriggerStmt}（CREATE）提取的可执行定义。
 * <p>
 * 体为复合块（BEGIN...END，可引用 NEW./OLD.）或单语句；BEFORE 触发器可改 NEW 行后回写。
 * 持久化于 {@code triggers.bin}（以 CREATE 语句文本存储，重启重解析重建）。
 */
public final class Trigger {

    private final String name;
    private final TriggerStmt.Timing timing;
    private final TriggerStmt.Event event;
    private final String table;
    private final Statement body;

    public Trigger(TriggerStmt stmt) {
        this.name = stmt.name();
        this.timing = stmt.timing();
        this.event = stmt.event();
        this.table = stmt.table();
        this.body = stmt.body();
    }

    public String name() {
        return name;
    }

    public TriggerStmt.Timing timing() {
        return timing;
    }

    public TriggerStmt.Event event() {
        return event;
    }

    public String table() {
        return table;
    }

    public Statement body() {
        return body;
    }

    /** 重建可再解析的 CREATE 语句文本（供 triggers.bin 持久化，重启后 Parser.parse 重建）。 */
    public String toCreateSql() {
        return "CREATE TRIGGER " + name + " " + timing + " " + event
                + " ON " + table + " FOR EACH ROW " + body;
    }

    @Override
    public String toString() {
        return toCreateSql();
    }
}
