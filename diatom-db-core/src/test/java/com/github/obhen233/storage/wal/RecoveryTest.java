package com.github.obhen233.storage.wal;

import com.github.obhen233.common.ByteUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Recovery 单测：提交集过滤 —— 只重放已提交事务与非事务记录，未提交/中止被排除（等效回滚）。
 */
public class RecoveryTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final byte[] K1 = ByteUtil.longToBytes(1);
    private static final byte[] V1 = ByteUtil.intToBytes(111);

    /** 收集被重放记录的目标。 */
    private static final class Collector implements WalRecoverable {
        final List<WalEntry> redone = new ArrayList<>();

        @Override
        public void redo(WalEntry entry) {
            redone.add(entry);
        }
    }

    /** 用 WalManager 构造一段日志（含已提交/未提交/中止事务）。 */
    private static List<WalEntry> buildLog(Path f, boolean commitTx1, boolean abortTx1) throws IOException {
        try (WalManager m = new WalManager(f, false)) {
            long tx1 = m.beginTx();
            m.insert(tx1, "t", K1, V1);
            m.insert(tx1, "t", ByteUtil.longToBytes(2), V1);
            if (abortTx1) {
                m.abort(tx1);
            } else if (commitTx1) {
                m.commit(tx1);
            }
            // 未提交事务：只写 BEGIN + 变更，不 COMMIT
            long tx2 = m.beginTx();
            m.insert(tx2, "t", ByteUtil.longToBytes(3), V1);
        }
        return WalReader.readAll(f, 0);
    }

    @Test
    public void testCommittedRedoneUncommittedSkipped() throws IOException {
        Path f = temp.newFile("r.wal").toPath();
        buildLog(f, true, false);
        Collector c = new Collector();
        Recovery.Result r = Recovery.recover(f, c);
        assertEquals(6, r.recordsScanned()); // tx1: BEGIN+2INSERT+COMMIT，tx2: BEGIN+INSERT
        assertEquals(2, r.applied());        // 只重放 tx1 的两条 INSERT
        assertEquals(1, r.committedTx().size());
        assertEquals(WalEntry.Type.INSERT, c.redone.get(0).type());
        assertEquals(2, c.redone.size());
    }

    @Test
    public void testAbortedTxSkipped() throws IOException {
        Path f = temp.newFile("r.wal").toPath();
        buildLog(f, false, true);
        Collector c = new Collector();
        Recovery.Result r = Recovery.recover(f, c);
        assertEquals(0, r.applied());
        assertTrue(c.redone.isEmpty());
        assertEquals(1, r.abortedTx().size());
    }

    @Test
    public void testBoundaryRecordsNeverRedone() throws IOException {
        Path f = temp.newFile("r.wal").toPath();
        buildLog(f, true, false);
        Collector c = new Collector();
        Recovery.recover(f, c);
        for (WalEntry e : c.redone) {
            assertTrue("边界记录不应被重放", !e.isBegin() && !e.isCommit() && !e.isAbort());
        }
    }

    @Test
    public void testCheckpointLsnSkipsFlushedRecords() throws IOException {
        Path f = temp.newFile("r.wal").toPath();
        List<WalEntry> es = buildLog(f, true, false);
        long maxLsn = 0;
        for (WalEntry e : es) {
            maxLsn = Math.max(maxLsn, e.lsn());
        }
        // 检查点 LSN = 最大 LSN → 全部记录都已落盘，无需重放
        Collector c = new Collector();
        Recovery.Result r = Recovery.recover(f, c, maxLsn);
        assertEquals(0, r.applied());
        assertTrue(c.redone.isEmpty());
    }

    @Test
    public void testNonTransactionalRecordsAlwaysRedone() throws IOException {
        Path f = temp.newFile("r.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            m.append(WalEntry.createTable(0, "t", new byte[]{1, 2}));
            long tx = m.beginTx();
            m.insert(tx, "t", K1, V1);
            m.commit(tx);
            m.append(WalEntry.insert(0, "t", ByteUtil.longToBytes(9), V1)); // 非事务 DML
        }
        Collector c = new Collector();
        Recovery.Result r = Recovery.recover(f, c);
        assertEquals(3, c.redone.size()); // CREATE_TABLE + tx INSERT + 非事务 INSERT
        assertEquals(WalEntry.Type.CREATE_TABLE, c.redone.get(0).type());
        assertEquals(WalEntry.Type.INSERT, c.redone.get(2).type());
        assertEquals(3, r.applied());
    }

    @Test
    public void testTornTailDoesNotLoseCommittedData() throws IOException {
        Path f = temp.newFile("r.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            long tx = m.beginTx();
            m.insert(tx, "t", K1, V1);
            m.commit(tx);
            // 未提交事务：BEGIN + 一条变更（可能半写）
            long tx2 = m.beginTx();
            m.insert(tx2, "t", ByteUtil.longToBytes(3), V1);
        }
        // 追加 torn 残尾（帧头声明 5000 字节但无载荷）
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.APPEND)) {
            byte[] head = new byte[8];
            ByteUtil.writeInt(head, 0, 5000);
            ByteUtil.writeInt(head, 4, 0);
            ch.write(java.nio.ByteBuffer.wrap(head));
        }
        Collector c = new Collector();
        Recovery.Result r = Recovery.recover(f, c);
        assertEquals("已提交事务不丢", 1, c.redone.size());
        assertEquals(1, r.applied());
    }
}
