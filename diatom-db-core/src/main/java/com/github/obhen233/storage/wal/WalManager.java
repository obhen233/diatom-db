package com.github.obhen233.storage.wal;

import com.github.obhen233.common.Log;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * WAL 管理器：日志生命周期 + LSN/事务号分配 + 事务生命周期（BEGIN/COMMIT/ABORT）。
 * <p>
 * 核心语义（WAL）：
 * <ul>
 *   <li>**先写日志后写数据**：{@link #commit}/{@link #abort} 追加边界记录后立即 {@code force}
 *       落盘才返回 —— 保证「事务提交前日志已落盘」；</li>
 *   <li>LSN 由 {@link AtomicLong} 单调分配，重开既有日志时从已持久化记录恢复水位
 *       （lsn 与 txId 均续号，避免冲突）；</li>
 *   <li>**undo 链**：每个活动事务的变更记录（含 undoValue 前像）按写入顺序入链，
 *       {@link #abort} 返回前向链，数据层反向补偿即可回滚未提交变更；</li>
 *   <li>恢复用**提交集过滤**（见 {@link Recovery}）：只重放已提交事务，未提交/中止自然排除。</li>
 * </ul>
 * 简单的单事务一次 force 模式（计划 P5 允许先保证正确性）。
 */
public final class WalManager implements AutoCloseable {

    private static final Logger LOG = Log.get(WalManager.class);

    private final WalWriter writer;
    private final Path logFile;
    private final AtomicLong lsn = new AtomicLong();
    private final AtomicLong nextTxId = new AtomicLong(1);
    /** 活动事务 → 前向变更链（undo 用）。 */
    private final ConcurrentHashMap<Long, Deque<WalEntry>> undoChains = new ConcurrentHashMap<>();

    public WalManager(Path logFile, boolean append) throws IOException {
        this(logFile, append, 0);
    }

    /**
     * #31 D1：以检查点 LSN 为基水位的构造——恢复截断后的 WAL 时必须传基水位，
     * 否则空日志扫描得 maxLsn=0，重启后新记录从 LSN 1 重编号，会被「lsn <= checkpointLsn」
     * 剪枝误跳过（P22 LSN 重编号数据丢失坑）。基水位取 {@code max(baseLsn, 扫描所得 maxLsn)}。
     */
    public WalManager(Path logFile, boolean append, long baseLsn) throws IOException {
        this(logFile, append, baseLsn, scanWatermark(logFile));
    }

    /**
     * #21 D1：单遍读 WAL 恢复的水位构造——调用方已 {@link WalReader#readAll} 扫描过日志
     * （扫描结果复用于 {@link Recovery} 重放），此处直接以扫描水位构造，跳过第二遍磁盘读。
     * 语义与扫描构造完全一致：{@code lsn = max(baseLsn, scannedMaxLsn)}、
     * {@code nextTxId = max(1, scannedMaxTxId + 1)}。
     */
    public WalManager(Path logFile, boolean append, long baseLsn, long scannedMaxLsn, long scannedMaxTxId) throws IOException {
        this(logFile, append, baseLsn, new long[]{scannedMaxLsn, scannedMaxTxId});
    }

    private WalManager(Path logFile, boolean append, long baseLsn, long[] watermark) throws IOException {
        this.logFile = logFile;
        this.writer = new WalWriter(logFile, append);
        lsn.set(Math.max(baseLsn, watermark[0]));
        nextTxId.set(Math.max(1, watermark[1] + 1));
        LOG.debug("WalManager open: log={}, lsn={}, nextTxId={}, baseLsn={}", logFile, lsn.get(), nextTxId.get(), baseLsn);
    }

    /** 扫描既有日志得 LSN/txId 水位（单遍 readAll）。 */
    private static long[] scanWatermark(Path logFile) throws IOException {
        long maxLsn = 0;
        long maxTxId = 0;
        for (WalEntry e : WalReader.readAll(logFile, 0)) {
            maxLsn = Math.max(maxLsn, e.lsn());
            maxTxId = Math.max(maxTxId, e.txId());
        }
        return new long[]{maxLsn, maxTxId};
    }

    // ==================== 底层 ====================

    /** 当前 LSN 水位（已分配的最大 LSN）。 */
    public long currentLsn() {
        return lsn.get();
    }

    /**
     * 追加一条记录并分配下一个 LSN（覆盖记录自带 lsn）。事务变更同时进入该事务 undo 链。
     *
     * @return 分配的 LSN
     */
    public synchronized long append(WalEntry e) throws IOException {
        long l = lsn.incrementAndGet();
        WalEntry assigned = WalEntry.of(e.type(), e.txId(), l, e.table(), e.key(), e.value(), e.undoValue());
        writer.append(assigned);
        if (assigned.isTransactional() && isMutation(assigned.type())) {
            Deque<WalEntry> chain = undoChains.get(assigned.txId());
            if (chain != null) {
                chain.addLast(assigned);
            }
        }
        return l;
    }

    /** 强制落盘。 */
    public synchronized void force() throws IOException {
        writer.force();
    }

    /** #31 D1 截断日志（检查点后重写）。LSN 计数**不重置**——新记录从当前水位续号，
     *  保证重启按 checkpointLsn 剪枝时不会误跳过截断后的新记录。 */
    public synchronized void truncate() throws IOException {
        writer.truncate();
        undoChains.clear(); // 检查点不在活动事务内；清残留防御
    }

    /** 日志已写字节数。 */
    public long size() {
        return writer.size();
    }

    /** 是否存在活动（未提交/未中止）事务。 */
    public boolean hasActiveTransactions() {
        return !undoChains.isEmpty();
    }

    @Override
    public synchronized void close() throws IOException {
        writer.close();
    }

    // ==================== 事务 ====================

    /** 开启事务，追加 BEGIN，返回新事务号。 */
    public synchronized long beginTx() throws IOException {
        long txId = nextTxId.getAndIncrement();
        undoChains.put(txId, new ArrayDeque<WalEntry>());
        append(WalEntry.begin(txId, 0));
        return txId;
    }

    /** 事务内 INSERT（undo = 删除该键）。返回变更 LSN。 */
    public long insert(long txId, String table, byte[] key, byte[] value) throws IOException {
        return append(WalEntry.txInsert(txId, 0, table, key, value));
    }

    /** 事务内 UPDATE（undoValue = 旧值）。返回变更 LSN。 */
    public long update(long txId, String table, byte[] key, byte[] value, byte[] oldValue) throws IOException {
        return append(WalEntry.txUpdate(txId, 0, table, key, value, oldValue));
    }

    /** 事务内 DELETE（undoValue = 被删旧值）。返回变更 LSN。 */
    public long delete(long txId, String table, byte[] key, byte[] oldValue) throws IOException {
        return append(WalEntry.txDelete(txId, 0, table, key, oldValue));
    }

    /**
     * 提交事务：追加 COMMIT 后**先 force 落盘才返回**（提交前日志必须落盘），
     * 并释放 undo 链。返回 COMMIT 的 LSN。
     */
    public synchronized long commit(long txId) throws IOException {
        long l = append(WalEntry.commit(txId, 0));
        force();
        undoChains.remove(txId);
        return l;
    }

    /**
     * 中止事务：追加 ABORT + force，返回该事务的**前向变更链**（调用方反向补偿即回滚）。
     */
    public synchronized List<WalEntry> abort(long txId) throws IOException {
        Deque<WalEntry> chain = undoChains.remove(txId);
        append(WalEntry.abort(txId, 0));
        force();
        return chain == null ? Collections.<WalEntry>emptyList() : new ArrayList<>(chain);
    }

    /** 事务当前变更链（前向顺序，只读副本）。 */
    public List<WalEntry> undoChain(long txId) {
        Deque<WalEntry> chain = undoChains.get(txId);
        return chain == null ? Collections.<WalEntry>emptyList() : new ArrayList<>(chain);
    }

    private static boolean isMutation(WalEntry.Type type) {
        return type == WalEntry.Type.INSERT || type == WalEntry.Type.UPDATE || type == WalEntry.Type.DELETE;
    }
}
