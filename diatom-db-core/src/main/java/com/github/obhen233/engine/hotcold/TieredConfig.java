package com.github.obhen233.engine.hotcold;

import com.github.obhen233.common.Config;

/**
 * 热冷分离配置（P27）：{@code hot.enabled=true} 时内存引擎表拆「热区（LRU+TTL）+ 冷区（per-table
 * VarBTree）」。不可变配置，引擎 open 时经 {@link #from(Config)} 一次性读取。
 * <p>
 * 键（默认值见常量）：
 * <ul>
 *   <li>{@code hot.enabled}：总开关（默认 false —— 关闭时行为与现状逐字节一致）；</li>
 *   <li>{@code hot.max.rows}：热区行数上限（col_mem 换算块数 = maxRows / blockRows）；</li>
 *   <li>{@code hot.ttl.seconds}：TTL 保鲜；0 = 不按 TTL 逐出（LRU 仍生效）；</li>
 *   <li>{@code hot.interval.seconds}：后台降级扫描间隔；scheduler 为 null 时由 get/put 机会性触发；</li>
 *   <li>{@code hot.block.rows}：col_mem 块行数（下限 64）。</li>
 * </ul>
 */
public final class TieredConfig {

    public static final String KEY_ENABLED = "hot.enabled";
    public static final String KEY_MAX_ROWS = "hot.max.rows";
    public static final String KEY_TTL_SECONDS = "hot.ttl.seconds";
    public static final String KEY_INTERVAL_SECONDS = "hot.interval.seconds";
    public static final String KEY_BLOCK_ROWS = "hot.block.rows";

    public static final int DEFAULT_MAX_ROWS = 10000;
    public static final int DEFAULT_TTL_SECONDS = 300;
    public static final int DEFAULT_INTERVAL_SECONDS = 60;
    public static final int DEFAULT_BLOCK_ROWS = 1024;
    public static final int MIN_BLOCK_ROWS = 64;

    /** 关闭态单例（enabled=false）。 */
    public static final TieredConfig DISABLED = new TieredConfig(false, DEFAULT_MAX_ROWS, 0, 0, DEFAULT_BLOCK_ROWS);

    /** 总开关。 */
    public final boolean enabled;
    /** 热区行数上限。 */
    public final int maxRows;
    /** TTL 纳秒；0 = 无 TTL。 */
    public final long ttlNanos;
    /** 后台降级扫描间隔（秒）；&lt;=0 = 不调度，由 get/put 机会性触发。 */
    public final int intervalSeconds;
    /** col_mem 块行数。 */
    public final int blockRows;

    private TieredConfig(boolean enabled, int maxRows, long ttlNanos, int intervalSeconds, int blockRows) {
        this.enabled = enabled;
        this.maxRows = maxRows;
        this.ttlNanos = ttlNanos;
        this.intervalSeconds = intervalSeconds;
        this.blockRows = blockRows;
    }

    /** 从配置读取；{@code hot.enabled} 未开返回 {@link #DISABLED}（enabled=false）。 */
    public static TieredConfig from(Config config) {
        if (config == null || !config.getBoolean(KEY_ENABLED, false)) {
            return DISABLED;
        }
        int maxRows = config.getInt(KEY_MAX_ROWS, DEFAULT_MAX_ROWS);
        if (maxRows <= 0) {
            maxRows = DEFAULT_MAX_ROWS;
        }
        int ttlSeconds = config.getInt(KEY_TTL_SECONDS, DEFAULT_TTL_SECONDS);
        long ttlNanos = ttlSeconds <= 0 ? 0 : ttlSeconds * 1_000_000_000L;
        int intervalSeconds = config.getInt(KEY_INTERVAL_SECONDS, DEFAULT_INTERVAL_SECONDS);
        int blockRows = config.getInt(KEY_BLOCK_ROWS, DEFAULT_BLOCK_ROWS);
        if (blockRows < MIN_BLOCK_ROWS) {
            blockRows = MIN_BLOCK_ROWS;
        }
        return new TieredConfig(true, maxRows, ttlNanos, intervalSeconds, blockRows);
    }

    /** 热区容量（col_mem 块数）：maxRows / blockRows，至少 1。 */
    public int blockCapacity() {
        return Math.max(1, maxRows / blockRows);
    }

    @Override
    public String toString() {
        return "TieredConfig{enabled=" + enabled + ", maxRows=" + maxRows + ", ttlSeconds="
                + (ttlNanos == 0 ? 0 : ttlNanos / 1_000_000_000L) + ", intervalSeconds=" + intervalSeconds
                + ", blockRows=" + blockRows + '}';
    }
}
