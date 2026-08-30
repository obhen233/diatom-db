package com.github.obhen233.engine;

/**
 * 序列持久化快照（P23）：一个序列的定义 + 当前水位，供 {@link SequenceStore} 落盘/恢复。
 * <p>
 * {@code current} 是**下一条待分配值**（批预取的已持久化水位）——重启后从该值继续分配，
 * 保证已发出的值不被重复分配（不重复分配，允许间隙）。
 */
public final class SequenceData {

    private final String name;
    private final long start;
    private final long increment;
    private final long minValue;
    private final long maxValue;
    private final boolean cycle;
    private final long current;
    /** 是否为表的隐式序列（AUTO_INCREMENT 列），true 时 {@code column} 为自增列名。 */
    private final boolean implicit;
    private final String column;

    public SequenceData(String name, long start, long increment, long minValue, long maxValue,
                        boolean cycle, long current, boolean implicit, String column) {
        if (name == null) {
            throw new IllegalArgumentException("name must be non-null");
        }
        this.name = name;
        this.start = start;
        this.increment = increment;
        this.minValue = minValue;
        this.maxValue = maxValue;
        this.cycle = cycle;
        this.current = current;
        this.implicit = implicit;
        this.column = column;
    }

    public String name() {
        return name;
    }

    public long start() {
        return start;
    }

    public long increment() {
        return increment;
    }

    public long minValue() {
        return minValue;
    }

    public long maxValue() {
        return maxValue;
    }

    public boolean cycle() {
        return cycle;
    }

    public long current() {
        return current;
    }

    public boolean implicit() {
        return implicit;
    }

    public String column() {
        return column;
    }
}
