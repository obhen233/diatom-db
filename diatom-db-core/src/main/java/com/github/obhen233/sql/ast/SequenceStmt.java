package com.github.obhen233.sql.ast;

/**
 * 序列语句（P23）：{@code CREATE SEQUENCE name [START WITH n] [INCREMENT BY n]
 * [MINVALUE n] [MAXVALUE n] [CYCLE|NOCYCLE]} 与 {@code DROP SEQUENCE name}。
 */
public final class SequenceStmt extends Statement {

    /** 动作：CREATE / DROP。 */
    public enum Action { CREATE, DROP }

    private final Action action;
    private final String name;
    private final Long start;     // START WITH；null = 默认 1
    private final Long increment; // INCREMENT BY；null = 默认 1
    private final Long minValue;  // null = 默认 1
    private final Long maxValue;  // null = 默认 Long.MAX_VALUE
    private final boolean cycle;  // 默认 false（NOCYCLE）

    /** DROP SEQUENCE name。 */
    public SequenceStmt(String name) {
        this(Action.DROP, name, null, null, null, null, false);
    }

    /** CREATE SEQUENCE name …。 */
    public SequenceStmt(String name, Long start, Long increment, Long minValue, Long maxValue, boolean cycle) {
        this(Action.CREATE, name, start, increment, minValue, maxValue, cycle);
    }

    private SequenceStmt(Action action, String name, Long start, Long increment, Long minValue,
                         Long maxValue, boolean cycle) {
        if (action == null || name == null) {
            throw new IllegalArgumentException("action/name must be non-null");
        }
        this.action = action;
        this.name = name;
        this.start = start;
        this.increment = increment;
        this.minValue = minValue;
        this.maxValue = maxValue;
        this.cycle = cycle;
    }

    public Action action() {
        return action;
    }

    public String name() {
        return name;
    }

    public Long start() {
        return start;
    }

    public Long increment() {
        return increment;
    }

    public Long minValue() {
        return minValue;
    }

    public Long maxValue() {
        return maxValue;
    }

    public boolean cycle() {
        return cycle;
    }

    @Override
    public String toString() {
        if (action == Action.DROP) {
            return "DROP SEQUENCE " + name;
        }
        StringBuilder sb = new StringBuilder("CREATE SEQUENCE ").append(name);
        if (start != null) {
            sb.append(" START WITH ").append(start);
        }
        if (increment != null) {
            sb.append(" INCREMENT BY ").append(increment);
        }
        if (minValue != null) {
            sb.append(" MINVALUE ").append(minValue);
        }
        if (maxValue != null) {
            sb.append(" MAXVALUE ").append(maxValue);
        }
        sb.append(cycle ? " CYCLE" : " NOCYCLE");
        return sb.toString();
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append(toString()).append('\n');
    }
}
