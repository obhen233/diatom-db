package com.github.obhen233.sql.ast;

/**
 * 事件调度语句（P26）：{@code CREATE EVENT name ON SCHEDULE EVERY n [SECOND|MINUTE|HOUR|DAY|WEEK]
 * DO stmt} / {@code DROP EVENT name} / {@code ALTER EVENT name ENABLE|DISABLE}。
 * <p>
 * 事件体 {@link #body()} 为 DO 后语句的规范化文本（可重解析执行）；调度周期为
 * {@code every} × {@code unit}。MVP：ALTER 仅支持 ENABLE/DISABLE（不改调度/体）。
 */
public final class EventStmt extends Statement {

    /** 事件操作。 */
    public enum Action {
        CREATE, DROP, ALTER
    }

    /** 调度时间单位。 */
    public enum Unit {
        SECOND, MINUTE, HOUR, DAY, WEEK
    }

    private final Action action;
    private final String name;
    private final int every;
    private final Unit unit;
    private final String body;
    private final boolean enabled;

    /** CREATE：name + EVERY n unit + body。 */
    public EventStmt(String name, int every, Unit unit, String body) {
        this(Action.CREATE, name, every, unit, body, true);
    }

    /** DROP：name。 */
    public EventStmt(Action action, String name) {
        this(action, name, 0, null, null, true);
    }

    /** ALTER ENABLE/DISABLE：name + enabled。 */
    public EventStmt(Action action, String name, boolean enabled) {
        this(action, name, 0, null, null, enabled);
    }

    private EventStmt(Action action, String name, int every, Unit unit, String body, boolean enabled) {
        if (action == null || name == null) {
            throw new IllegalArgumentException("action/name must be non-null");
        }
        this.action = action;
        this.name = name.toLowerCase(java.util.Locale.ROOT);
        this.every = every;
        this.unit = unit;
        this.body = body;
        this.enabled = enabled;
    }

    public Action action() {
        return action;
    }

    /** 事件名（规范化小写）。 */
    public String name() {
        return name;
    }

    /** 调度周期数值（EVERY n）；仅 CREATE 有效。 */
    public int every() {
        return every;
    }

    /** 调度时间单位；仅 CREATE 有效。 */
    public Unit unit() {
        return unit;
    }

    /** 事件体 SQL（DO 后语句的规范化文本）；仅 CREATE 有效。 */
    public String body() {
        return body;
    }

    /** 启用状态（CREATE=true；ALTER ENABLE=true / DISABLE=false）。 */
    public boolean enabled() {
        return enabled;
    }

    /** 周期毫秒数；非法（0/负）返回 -1。 */
    public long periodMillis() {
        long base;
        switch (unit) {
            case SECOND: base = 1000L; break;
            case MINUTE: base = 60_000L; break;
            case HOUR: base = 3_600_000L; break;
            case DAY: base = 86_400_000L; break;
            case WEEK: base = 604_800_000L; break;
            default: return -1;
        }
        return every > 0 ? every * base : -1;
    }

    @Override
    public String toString() {
        switch (action) {
            case CREATE:
                return "CREATE EVENT " + name + " ON SCHEDULE EVERY " + every + " " + unit + " DO " + body;
            case DROP:
                return "DROP EVENT " + name;
            case ALTER:
                return "ALTER EVENT " + name + (enabled ? " ENABLE" : " DISABLE");
            default:
                return action.name() + " EVENT " + name;
        }
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("EventStmt[action=").append(action).append(", name=").append(name)
                .append(action == Action.CREATE ? ", every=" + every + " " + unit : "")
                .append("]\n");
        if (body != null) {
            pad(sb, depth + 1);
            sb.append("Body: ").append(body).append('\n');
        }
    }
}
