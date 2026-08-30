package com.github.obhen233.sql.ast;

/**
 * binlog 清理语句（P20）：{@code PURGE BINLOG TO LSN n | PURGE BINLOG BEFORE TIME 'ts'}。
 * <p>
 * 按保留窗口清理旧段：{@code TO LSN n} = 删除记录位点 {@code < n} 的段（n 通常取最后一次
 * 备份位点）；{@code BEFORE TIME 'ts'} = 删除提交时间 {@code <= ts} 的段。对已清理旧位点的
 * PITR/增量读取会明确报错（{@link com.github.obhen233.backup.BinlogManager#readRange}）。
 */
public final class PurgeBinlogStmt extends Statement {

    private final long minRetainLsn;
    private final long cutoffTs;

    public PurgeBinlogStmt(long minRetainLsn, long cutoffTs) {
        this.minRetainLsn = minRetainLsn;
        this.cutoffTs = cutoffTs;
    }

    /** TO LSN 变体：清理低于该位点的段；非时间变体时 &gt; 0。 */
    public long minRetainLsn() {
        return minRetainLsn;
    }

    /** BEFORE TIME 变体：清理提交时间不晚于该时刻的段；非 LSN 变体时 &gt; 0。 */
    public long cutoffTs() {
        return cutoffTs;
    }

    /** 是否时间变体。 */
    public boolean byTime() {
        return cutoffTs > 0;
    }

    @Override
    public String toString() {
        return byTime()
                ? "PURGE BINLOG BEFORE TIME '" + new java.util.Date(cutoffTs) + '\''
                : "PURGE BINLOG TO LSN " + minRetainLsn;
    }

    @Override
    protected void appendTree(StringBuilder sb, int depth) {
        pad(sb, depth);
        sb.append("PurgeBinlogStmt[minRetainLsn=").append(minRetainLsn)
                .append(", cutoffTs=").append(cutoffTs).append("]\n");
    }
}
