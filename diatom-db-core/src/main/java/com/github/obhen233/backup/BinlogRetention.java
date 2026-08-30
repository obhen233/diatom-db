package com.github.obhen233.backup;

import com.github.obhen233.common.Config;

/**
 * binlog 默认保留策略（#33 D6）：binlog 除手动 {@code PURGE BINLOG} 外，增加可配置的
 * 后台自动清理 —— 段数/总字节上限 + 时间窗口（保留最近 N 小时）+ 已备份位点窗口。
 * <p>
 * 配置键（{@code Config}，均缺省值即策略关闭/保守）：
 * <ul>
 *   <li>{@code binlog.retain.minlsn}：已备份位点（最后一次全量/增量覆盖到的位点，0=不限）；
 *       低于该位点的段内的记录已全部落在备份里，删除不丢恢复能力；</li>
 *   <li>{@code binlog.retain.segments}：最多保留段数（默认 10；0=不限）；</li>
 *   <li>{@code binlog.retain.bytes}：binlog 总字节上限（默认 0=不限）；</li>
 *   <li>{@code binlog.retain.hours}：保留最近 N 小时的记录（默认 0=不限，按提交 wall-clock
 *       时间戳判定，供「只保留最近 N 天 binlog」）；</li>
 *   <li>{@code binlog.purge.interval.seconds}：后台清理周期（默认 60）。</li>
 * </ul>
 * {@link #enabled()} 任一维度非 0 即启用；禁用时 {@link #DISABLED}（各维度 0）不安排后台任务。
 * <p>
 * 后台执行点：引擎在 {@code EngineContext} 提供 {@code scheduler} 时由 {@link BinlogManager}
 * 按周期调度；无 scheduler（生产 Main/Server/Shell）时退化为 close 时收束一次。
 */
public final class BinlogRetention {

    /** 已备份位点窗口。 */
    public static final String KEY_MIN_RETAIN_LSN = "binlog.retain.minlsn";
    /** 最多保留段数。 */
    public static final String KEY_MAX_SEGMENTS = "binlog.retain.segments";
    /** 总字节上限。 */
    public static final String KEY_MAX_BYTES = "binlog.retain.bytes";
    /** 保留最近 N 小时。 */
    public static final String KEY_RETAIN_HOURS = "binlog.retain.hours";
    /** 后台清理周期（秒）。 */
    public static final String KEY_PURGE_INTERVAL_SECONDS = "binlog.purge.interval.seconds";

    /** 策略关闭（构造器默认；各维度 0，不安排后台任务）。 */
    public static final BinlogRetention DISABLED = new BinlogRetention(0, 0, 0, 0, 60);

    public final long minRetainLsn;
    public final int maxSegments;
    public final long maxBytes;
    public final long retainHours;
    public final long purgeIntervalSeconds;

    public BinlogRetention(long minRetainLsn, int maxSegments, long maxBytes,
                           long retainHours, long purgeIntervalSeconds) {
        this.minRetainLsn = minRetainLsn;
        this.maxSegments = maxSegments;
        this.maxBytes = maxBytes;
        this.retainHours = retainHours;
        this.purgeIntervalSeconds = purgeIntervalSeconds;
    }

    /** 从 {@link Config} 解析（缺省：段数 10，其余 0，周期 60s）。 */
    public static BinlogRetention from(Config config) {
        return new BinlogRetention(
                config.getLong(KEY_MIN_RETAIN_LSN, 0L),
                config.getInt(KEY_MAX_SEGMENTS, 10),
                config.getLong(KEY_MAX_BYTES, 0L),
                config.getLong(KEY_RETAIN_HOURS, 0L),
                config.getLong(KEY_PURGE_INTERVAL_SECONDS, 60L));
    }

    /** 任一保留维度开启？false = 无需后台清理。 */
    public boolean enabled() {
        return maxSegments > 0 || maxBytes > 0 || retainHours > 0;
    }

    @Override
    public String toString() {
        return "BinlogRetention{minRetainLsn=" + minRetainLsn + ", maxSegments=" + maxSegments
                + ", maxBytes=" + maxBytes + ", retainHours=" + retainHours
                + ", purgeIntervalSeconds=" + purgeIntervalSeconds + '}';
    }
}
