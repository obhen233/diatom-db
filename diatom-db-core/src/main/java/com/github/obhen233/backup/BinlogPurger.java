package com.github.obhen233.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * binlog 保留策略清理（P20）：按「已备份位点窗口 / 段数 / 总字节 / 时间」清理旧段。
 * <p>
 * 安全性：{@code minRetainLsn} 应取**最后一次备份覆盖到的位点**（全量/增量），
 * 低于该点的段内的记录已全部落在备份里，删除不丢恢复能力；高于该点的段被保留，
 * 未来增量恢复从该点接续。对已清理旧位点的 PITR/增量读取，
 * {@link BinlogManager#readRange} 抛明确错误。
 * <p>
 * 时间清理（{@link #purgeOlderThan}）：删除全部记录 commitTs {@code <= cutoffTs} 的段
 * （至少保留 1 段），按记录的提交 wall-clock 时间戳判定，供「只保留最近 N 天 binlog」。
 */
public final class BinlogPurger {

    /** 保留策略。 */
    public static final class Policy {
        public final long minRetainLsn; // 已备份位点（最后一次全量/增量覆盖到的位点）
        public final int maxSegments;   // 0=不限
        public final long maxBytes;     // 0=不限

        public Policy(long minRetainLsn, int maxSegments, long maxBytes) {
            this.minRetainLsn = minRetainLsn;
            this.maxSegments = maxSegments;
            this.maxBytes = maxBytes;
        }
    }

    private BinlogPurger() {
    }

    /** 按策略清理：删除记录位点 {@code < minRetainLsn} 的段 + 段数/字节上限。返回删除段数。 */
    public static int purge(BinlogManager binlog, Policy policy) throws IOException {
        return binlog.purge(policy.minRetainLsn, policy.maxSegments, policy.maxBytes);
    }

    /**
     * 时间窗口清理：删除全部记录 {@code commitTs <= cutoffTs} 的段（至少保留 1 段），
     * 再按 {@code maxSegments}/{@code maxBytes} 收束。返回删除段数。
     */
    public static int purgeOlderThan(BinlogManager binlog, long cutoffTs,
                                     int maxSegments, long maxBytes) throws IOException {
        List<Path> files = binlog.segmentFiles();
        if (files.isEmpty()) {
            return 0;
        }
        long retainLsn = -1; // -1 = 全部段都过期，仅保留最新段
        for (Path f : files) {
            List<BinlogEntry> recs = BinlogReader.readAll(f);
            long maxTs = 0;
            for (BinlogEntry e : recs) {
                maxTs = Math.max(maxTs, e.commitTs());
            }
            if (maxTs > cutoffTs) {
                // 该段含 cutoff 之后记录：其段首 LSN 即需保留的最低位点
                retainLsn = recs.isEmpty() ? Long.MAX_VALUE : recs.get(0).lsn();
                break;
            }
        }
        if (retainLsn < 0) {
            List<BinlogEntry> last = BinlogReader.readAll(files.get(files.size() - 1));
            retainLsn = last.isEmpty() ? 0 : last.get(0).lsn();
        }
        return binlog.purge(retainLsn, maxSegments, maxBytes);
    }
}
