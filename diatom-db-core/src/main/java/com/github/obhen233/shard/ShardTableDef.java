package com.github.obhen233.shard;

import java.util.Locale;
import java.util.Objects;

/**
 * 分片表定义（P18-B）：{@code {table, shardKey, count}} 不可变 DTO，由 {@link ShardCatalog}
 * 持久化（{@code dbPath/shard-catalog.bin}）。{@code shardKey} 为主键列名（小写），
 * {@code count} 为分片数（≥2，= ShardedEngine 物理分片数）。
 */
public final class ShardTableDef {

    private final String table;
    private final String shardKey;
    private final int count;

    public ShardTableDef(String table, String shardKey, int count) {
        if (table == null || table.isEmpty()) {
            throw new IllegalArgumentException("table must be non-empty");
        }
        if (shardKey == null || shardKey.isEmpty()) {
            throw new IllegalArgumentException("shardKey must be non-empty");
        }
        if (count < 2) {
            throw new IllegalArgumentException("shard count must be >= 2: " + count);
        }
        this.table = table.toLowerCase(Locale.ROOT);
        this.shardKey = shardKey.toLowerCase(Locale.ROOT);
        this.count = count;
    }

    public String table() {
        return table;
    }

    /** 分片键列名（主键列，小写）。 */
    public String shardKey() {
        return shardKey;
    }

    /** 分片数。 */
    public int count() {
        return count;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ShardTableDef)) {
            return false;
        }
        ShardTableDef that = (ShardTableDef) o;
        return count == that.count && table.equals(that.table) && shardKey.equals(that.shardKey);
    }

    @Override
    public int hashCode() {
        return Objects.hash(table, shardKey, count);
    }

    @Override
    public String toString() {
        return "SHARD BY " + shardKey + " SHARDS " + count;
    }
}
