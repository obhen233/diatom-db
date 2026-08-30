package com.github.obhen233.backup;

import com.github.obhen233.common.Config;
import com.github.obhen233.common.FileUtil;
import com.github.obhen233.common.Log;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * binlog 管理器：提交后变更流的生命周期 + 段文件轮转 + 位点分配 + 保留策略清理。
 * <p>
 * 位点模型（P20）：
 * <ul>
 *   <li>**binlog 自持单调位点**（{@link AtomicLong}，与引擎 WAL/AOF LSN 独立）——mix 下多子引擎
 *       共享同一 binlog，必须统一位点空间；</li>
 *   <li>每条记录带提交 wall-clock 时间戳（时钟由 {@link LongSupplier} 注入，测试可控）；
 *       {@link #logBatch} 内所有变更共享同一 commitTs（事务原子性）。</li>
 * </ul>
 * 段文件：{@code binlog/<dbPath>/binlog.<seq>.blg}，seq 从 1 递增；活动段超 {@code maxSegmentBytes}
 * 即轮转。重开时扫描各段恢复段索引与位点水位，并截断最后一段的 torn 残尾。
 * <p>
 * 位点语义（PITR/增量备份）：全量备份位置 P = {@link #position()}（备份时刻最大已写位点）；
 * 增量备份 = {@link #readFrom(P)}；越界位置（早于 {@link #oldestAvailableLsn()}，已被
 * {@link #purge} 清理）读取抛明确异常。
 * <p>
 * #33 D6 默认保留策略：经 {@link #BinlogManager(Path, ScheduledExecutorService, Config)} 创建的
 * 管理器按 {@link BinlogRetention} 周期性后台清理旧段（段数/总字节/时间窗口/已备份位点）；
 * 无 scheduler 时退化为 close 收束一次。对已清理旧位点的 PITR 读取仍抛明确异常。
 */
public final class BinlogManager implements AutoCloseable {

    private static final Logger LOG = Log.get(BinlogManager.class);

    /** 段文件前缀/后缀。 */
    private static final String SEGMENT_PREFIX = "binlog.";
    private static final String SEGMENT_SUFFIX = ".blg";

    private final Path dir;
    private final long maxSegmentBytes;
    private LongSupplier clock;
    private final java.util.concurrent.atomic.AtomicLong lsn = new java.util.concurrent.atomic.AtomicLong();
    /** P30：已落盘（fsync）水位 —— 只增不减，force 时推进到当前位点。 */
    private long durableLsn;

    /** 段索引（按 seq 升序；最后一个为活动段）。 */
    private final List<Segment> segments = new ArrayList<>();
    private int nextSeq = 1;
    private BinlogWriter active;

    /** #33 D6 默认保留策略 + 后台调度（无 scheduler 或策略禁用则不调度）。 */
    private final BinlogRetention retention;
    private final ScheduledExecutorService scheduler;
    private ScheduledFuture<?> purgeTask;

    /** 一条待记变更（无位点/时间戳；由 manager 分配）。 */
    public static final class Change {
        public final BinlogEntry.Type type;
        public final String table;
        public final byte[] key;
        public final byte[] value;
        public final byte[] undoValue;

        public Change(BinlogEntry.Type type, String table, byte[] key, byte[] value, byte[] undoValue) {
            this.type = type;
            this.table = table;
            this.key = key;
            this.value = value;
            this.undoValue = undoValue;
        }
    }

    private static final class Segment {
        final int seq;
        final Path file;
        long firstLsn;
        long lastLsn;
        long size;

        Segment(int seq, Path file) {
            this.seq = seq;
            this.file = file;
        }
    }

    public BinlogManager(Path dbPath) throws IOException {
        this(dbPath, 16 * 1024 * 1024, System::currentTimeMillis, null, BinlogRetention.DISABLED);
    }

    public BinlogManager(Path dbPath, long maxSegmentBytes, LongSupplier clock) throws IOException {
        this(dbPath, maxSegmentBytes, clock, null, BinlogRetention.DISABLED);
    }

    /**
     * #33 D6：按 {@link BinlogRetention} 默认保留策略后台清理的构造。
     * 提供 {@code scheduler} 且策略启用时按周期调度；无 scheduler 退化为 close 收束一次。
     */
    public BinlogManager(Path dbPath, ScheduledExecutorService scheduler, Config config) throws IOException {
        this(dbPath, 16 * 1024 * 1024, System::currentTimeMillis, scheduler, BinlogRetention.from(config));
    }

    /** 全参构造（包内测试可直建小段管理器验证轮转/清理）。 */
    BinlogManager(Path dbPath, long maxSegmentBytes, LongSupplier clock,
                  ScheduledExecutorService scheduler, BinlogRetention retention) throws IOException {
        this.dir = dbPath.resolve("binlog");
        this.maxSegmentBytes = maxSegmentBytes;
        this.clock = clock;
        this.scheduler = scheduler;
        this.retention = retention;
        openSegments();
        scheduleRetention();
    }

    /** binlog 目录（{@code dbPath/binlog}）。 */
    public Path dir() {
        return dir;
    }

    // ==================== 打开/关闭 ====================

    private void openSegments() throws IOException {
        FileUtil.ensureDir(dir);
        List<Path> files = new ArrayList<>();
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            s.filter(p -> p.getFileName().toString().startsWith(SEGMENT_PREFIX)
                    && p.getFileName().toString().endsWith(SEGMENT_SUFFIX)).forEach(files::add);
        }
        files.sort((a, b) -> Integer.compare(segmentSeq(a), segmentSeq(b)));
        for (Path f : files) {
            int seq = segmentSeq(f);
            long valid = BinlogReader.validLength(f);
            if (valid < Files.size(f)) {
                // 截断 torn 残尾（重开续写前清掉不完整帧）
                FileUtil.truncate(f, valid);
            }
            Segment seg = new Segment(seq, f);
            for (BinlogEntry e : BinlogReader.readAll(f)) {
                if (seg.firstLsn == 0) {
                    seg.firstLsn = e.lsn();
                }
                seg.lastLsn = e.lsn();
            }
            seg.size = Files.size(f);
            segments.add(seg);
            lsn.set(Math.max(lsn.get(), seg.lastLsn));
            nextSeq = Math.max(nextSeq, seq + 1);
        }
        if (segments.isEmpty()) {
            newSegment();
        } else {
            Segment last = segments.get(segments.size() - 1);
            active = new BinlogWriter(last.file, true);
        }
        durableLsn = lsn.get(); // 重开即文件内已有记录可读，视为已落盘
        LOG.debug("binlog open: dir={}, segments={}, lsn={}", dir, segments.size(), lsn.get());
    }

    private static int segmentSeq(Path file) {
        String name = file.getFileName().toString();
        String num = name.substring(SEGMENT_PREFIX.length(), name.length() - SEGMENT_SUFFIX.length());
        return Integer.parseInt(num);
    }

    private void newSegment() throws IOException {
        int seq = nextSeq++;
        Path file = dir.resolve(SEGMENT_PREFIX + seq + SEGMENT_SUFFIX);
        BinlogWriter w = new BinlogWriter(file, false);
        Segment seg = new Segment(seq, file);
        segments.add(seg);
        active = w;
    }

    private void rotateIfNeeded(int frameLen) throws IOException {
        if (segments.isEmpty() || (active.size() > 0 && active.size() + frameLen > maxSegmentBytes)) {
            // 关掉活动段，开新段（新段 firstLsn 由 logBatch 在首条写入时赋值）
            Segment last = segments.get(segments.size() - 1);
            last.size = active.size();
            last.lastLsn = lsn.get() - 1; // 最后一条已写入旧段的位点（当前位点尚未写入任何段）
            active.close();
            newSegment();
        }
    }

    /** 注入时钟（测试：控制 commitTs）。 */
    public synchronized void setClock(LongSupplier c) {
        this.clock = c;
    }

    @Override
    public synchronized void close() throws IOException {
        if (purgeTask != null) {
            purgeTask.cancel(false);
            purgeTask = null;
        }
        if (retention.enabled()) {
            runRetention(); // #33 D6：无后台调度时也在 close 收束一次到策略内
        }
        if (active != null) {
            Segment last = segments.get(segments.size() - 1);
            last.size = active.size();
            last.lastLsn = lsn.get();
            active.close();
            active = null;
        }
    }

    // ==================== #33 D6 保留策略后台清理 ====================

    private void scheduleRetention() {
        if (scheduler == null || !retention.enabled()) {
            return;
        }
        long interval = retention.purgeIntervalSeconds;
        purgeTask = scheduler.scheduleAtFixedRate(this::runRetentionQuietly, interval, interval, TimeUnit.SECONDS);
        LOG.info("binlog retention scheduled every {}s: {}", interval, retention);
    }

    private void runRetentionQuietly() {
        try {
            runRetention();
        } catch (IOException e) {
            LOG.warn("binlog retention purge failed", e);
        }
    }

    /**
     * 按保留策略清理旧段（scheduled / close 共用，测试可直调）。时间窗口优先
     * （提交时间 &gt; 当前-{@code retainHours}），否则按已备份位点窗口，再以段数/字节收束。
     */
    synchronized void runRetention() throws IOException {
        if (retention.retainHours > 0) {
            BinlogPurger.purgeOlderThan(this, clock.getAsLong() - retention.retainHours * 3600_000L,
                    retention.maxSegments, retention.maxBytes);
        } else {
            purge(retention.minRetainLsn, retention.maxSegments, retention.maxBytes);
        }
    }

    // ==================== 写入 ====================

    /** 记一条已提交变更（自动提交；时钟取 commitTs，位点自增）。 */
    public synchronized void log(BinlogEntry.Type type, String table, byte[] key, byte[] value, byte[] undoValue)
            throws IOException {
        logBatch(java.util.Collections.singletonList(new Change(type, table, key, value, undoValue)));
    }

    /** 记一批已提交变更（同一事务：所有记录共享同一 commitTs，位点连续自增）。 */
    public synchronized void logBatch(List<Change> changes) throws IOException {
        long ts = clock.getAsLong();
        for (Change c : changes) {
            BinlogEntry e = BinlogEntry.of(c.type, lsn.incrementAndGet(), ts, c.table, c.key, c.value, c.undoValue);
            int frameLen = 8 + e.encode().length;
            rotateIfNeeded(frameLen);
            Segment activeSeg = segments.get(segments.size() - 1);
            if (activeSeg.firstLsn == 0) {
                activeSeg.firstLsn = e.lsn(); // 段首条记录位点（供 oldestAvailableLsn）
            }
            activeSeg.lastLsn = e.lsn();      // 段末条记录位点（保留策略/purge 边界）
            active.append(e);
        }
    }

    /** 强制落盘（fsync；提交点调用方负责，保证 binlog 与提交一致）。 */
    public synchronized void force() throws IOException {
        if (active != null) {
            active.force();
        }
        durableLsn = lsn.get();
    }

    /** 当前位点（最大已写 binlog 位点；全量备份位置）。 */
    public synchronized long position() {
        return lsn.get();
    }

    /**
     * 已落盘位点（P30 快吞/慢吐）：{@link #force()} 最后一次成功后推进到的位点。
     * <p>
     * 快吞引擎（row_mem / 批量 fsync 的 row_disk）只在 {@code flush/checkpoint/close/批阈值}
     * 处 force binlog，故此值 ≤ {@link #position()}。SyncEngine 只同步到该水位，
     * 保证批内崩溃丢失的未落盘记录不会被同步（无 phantom/gap）。
     */
    public synchronized long durablePosition() {
        return durableLsn;
    }

    /** 可读取的最早位点（最老段首记录位点；0 = 无段/从未清理）。 */
    public synchronized long oldestAvailableLsn() {
        return segments.isEmpty() ? 0 : segments.get(0).firstLsn;
    }

    // ==================== 读取 ====================

    /** 读取位点严格大于 {@code fromLsn} 的记录（增量备份/PITR 起点）。 */
    public synchronized List<BinlogEntry> readFrom(long fromLsn) throws IOException {
        return readRange(fromLsn, 0, 0, 0);
    }

    /** 读取全部记录。 */
    public synchronized List<BinlogEntry> readAll() throws IOException {
        return readRange(0, 0, 0, 0);
    }

    /**
     * 按位点/时间过滤读取（全为 0 表示不过滤该维度）：
     * <ul>
     *   <li>{@code fromLsn}：位点严格大于（>）；</li>
     *   <li>{@code toLsn}：位点小于等于（≤）；</li>
     *   <li>{@code fromTs}：提交时间严格大于（>）；</li>
     *   <li>{@code toTs}：提交时间小于等于（≤）。</li>
     * </ul>
     * 起点早于已清理窗口抛 {@link IllegalStateException}（PITR 明确报错）。
     */
    public synchronized List<BinlogEntry> readRange(long fromLsn, long toLsn, long fromTs, long toTs)
            throws IOException {
        if (fromLsn > 0 && fromLsn < oldestAvailableLsn()) {
            throw new IllegalStateException(
                    "binlog purged: oldest retained position is " + oldestAvailableLsn()
                            + ", cannot read from " + fromLsn);
        }
        List<BinlogEntry> out = new ArrayList<>();
        for (Segment s : segments) {
            for (BinlogEntry e : BinlogReader.readAll(s.file)) {
                if (fromLsn > 0 && e.lsn() <= fromLsn) {
                    continue;
                }
                if (toLsn > 0 && e.lsn() > toLsn) {
                    continue;
                }
                if (fromTs > 0 && e.commitTs() <= fromTs) {
                    continue;
                }
                if (toTs > 0 && e.commitTs() > toTs) {
                    continue;
                }
                out.add(e);
            }
        }
        return out;
    }

    // ==================== 保留策略清理 ====================

    /**
     * 按保留策略清理旧段：删除全部记录位点 {@code < minRetainLsn} 的段（至少保留 1 段）；
     * 再按 {@code maxSegments}（0=不限）只保留最新段；最后按 {@code maxBytes}（0=不限）总字节
     * 上限删最旧段。清理后 {@link #oldestAvailableLsn()} 前移，早于该点的读取会明确报错。
     * 返回删除的段数。
     */
    public synchronized int purge(long minRetainLsn, int maxSegments, long maxBytes) throws IOException {
        int deleted = 0;
        while (segments.size() > 1 && segments.get(0).lastLsn < minRetainLsn) {
            deleteSegment(0);
            deleted++;
        }
        if (maxSegments > 0) {
            while (segments.size() > maxSegments) {
                deleteSegment(0);
                deleted++;
            }
        }
        if (maxBytes > 0) {
            long total = 0;
            for (Segment s : segments) {
                total += s.size;
            }
            while (segments.size() > 1 && total > maxBytes) {
                total -= segments.get(0).size;
                deleteSegment(0);
                deleted++;
            }
        }
        return deleted;
    }

    private void deleteSegment(int idx) throws IOException {
        Segment s = segments.remove(idx);
        Files.deleteIfExists(s.file);
        LOG.debug("binlog purge segment: {}", s.file);
    }

    // ==================== 测试钩子 ====================

    /** 段文件列表（测试断言段轮转/清理）。 */
    public synchronized List<Path> segmentFiles() {
        List<Path> out = new ArrayList<>();
        for (Segment s : segments) {
            out.add(s.file);
        }
        return out;
    }
}
