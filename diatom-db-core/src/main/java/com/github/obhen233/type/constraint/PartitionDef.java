package com.github.obhen233.type.constraint;

import java.util.Arrays;

/**
 * 分区表定义（P26）：{@code PARTITION BY RANGE|LIST|HASH|KEY (col) PARTITIONS n}。
 * <p>
 * 分区函数（确定性、文档化；测试可预测）：
 * <ul>
 *   <li>{@code HASH}/{@code KEY} —— {@code floorMod(hash(value), n)}；</li>
 *   <li>{@code RANGE} —— 数值取 {@code clamp(value, 0, n-1)}，非数值回退 HASH 语义；</li>
 *   <li>{@code LIST} —— 同 HASH（MVP 简化，VALUES IN 列表留待扩展）。</li>
 * </ul>
 * hash：byte[] 用 {@link Arrays#hashCode}，Number 用装箱 hashCode（Long 用其 64 位折叠），
 * 其余用 {@link Object#hashCode}；null → 0。分区分区键为 NULL 时路由到分区 0。
 */
public final class PartitionDef {

    /** 分区类型。 */
    public enum Type {
        RANGE, LIST, HASH, KEY
    }

    private final Type type;
    private final String column;
    private final int count;

    public PartitionDef(Type type, String column, int count) {
        if (type == null || column == null) {
            throw new IllegalArgumentException("partition type/column must be non-null");
        }
        if (count < 1) {
            throw new IllegalArgumentException("partitions count must be >= 1: " + count);
        }
        this.type = type;
        this.column = column.toLowerCase(java.util.Locale.ROOT);
        this.count = count;
    }

    public Type type() {
        return type;
    }

    /** 分区键列名（规范化小写）。 */
    public String column() {
        return column;
    }

    /** 分区数（≥1）。 */
    public int count() {
        return count;
    }

    /** 计算分区 id：{@code [0, count)}。null 值 → 分区 0。 */
    public int partitionOf(Object value) {
        if (count <= 1) {
            return 0;
        }
        switch (type) {
            case RANGE:
                if (value instanceof Number) {
                    long l = ((Number) value).longValue();
                    if (l < 0) {
                        return 0;
                    }
                    return (int) Math.min(l, count - 1L);
                }
                return Math.floorMod(hash(value), count);
            case HASH:
            case KEY:
            case LIST:
            default:
                return Math.floorMod(hash(value), count);
        }
    }

    /** 确定性哈希：byte[] 按内容、Number 按数值、其余按 hashCode；null → 0。 */
    static int hash(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof byte[]) {
            return Arrays.hashCode((byte[]) value);
        }
        return value.hashCode();
    }

    @Override
    public String toString() {
        return "PARTITION BY " + type + " (" + column + ") PARTITIONS " + count;
    }
}
