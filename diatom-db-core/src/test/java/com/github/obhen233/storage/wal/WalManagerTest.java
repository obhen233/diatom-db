package com.github.obhen233.storage.wal;

import com.github.obhen233.common.ByteUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * WalManager 单测：LSN/txId 单调分配、事务生命周期（BEGIN/COMMIT/ABORT）、
 * undo 链语义、重开日志续号恢复。
 */
public class WalManagerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final byte[] K1 = ByteUtil.longToBytes(1);
    private static final byte[] V1 = ByteUtil.intToBytes(111);

    @Test
    public void testLsnMonotonicAcrossRecords() throws IOException {
        Path f = temp.newFile("m.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            long a = m.append(WalEntry.insert(0, "t", K1, V1));
            long b = m.append(WalEntry.insert(0, "t", ByteUtil.longToBytes(2), V1));
            assertEquals(a + 1, b);
            assertEquals(b, m.currentLsn());
            m.force();
        }
    }

    @Test
    public void testTxLifecycleCommit() throws IOException {
        Path f = temp.newFile("m.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            assertFalse(m.hasActiveTransactions());
            long tx = m.beginTx();
            assertTrue(m.hasActiveTransactions());
            m.insert(tx, "t", K1, V1);
            m.update(tx, "t", K1, V1, ByteUtil.intToBytes(222));
            assertEquals(2, m.undoChain(tx).size());
            m.commit(tx);
            assertFalse(m.hasActiveTransactions());
            assertTrue(m.undoChain(tx).isEmpty());
        }
    }

    @Test
    public void testAbortReturnsForwardChainAndRemoves() throws IOException {
        Path f = temp.newFile("m.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            long tx = m.beginTx();
            m.insert(tx, "t", K1, V1);
            m.update(tx, "t", K1, V1, ByteUtil.intToBytes(222));
            m.delete(tx, "t", K1, ByteUtil.intToBytes(222));
            List<WalEntry> chain = m.abort(tx);
            assertEquals(3, chain.size());
            assertEquals(WalEntry.Type.INSERT, chain.get(0).type());
            assertEquals(WalEntry.Type.UPDATE, chain.get(1).type());
            assertEquals(WalEntry.Type.DELETE, chain.get(2).type());
            assertFalse(m.hasActiveTransactions());
            assertTrue(m.undoChain(tx).isEmpty());
        }
    }

    @Test
    public void testAbortUndoValues() throws IOException {
        Path f = temp.newFile("m.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            long tx = m.beginTx();
            m.insert(tx, "t", K1, V1);
            m.update(tx, "t", K1, V1, ByteUtil.intToBytes(222));
            List<WalEntry> chain = m.abort(tx);
            // INSERT undo=null（回滚=删键）；UPDATE undo=旧值
            assertEquals(null, chain.get(0).undoValue());
            assertEquals(222, ByteUtil.bytesToInt(chain.get(1).undoValue()));
        }
    }

    @Test
    public void testCommitWritesLogBeforeReturn() throws IOException {
        Path f = temp.newFile("m.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            long tx = m.beginTx();
            m.insert(tx, "t", K1, V1);
            m.commit(tx); // commit 内先 force 落盘才返回
        }
        // 提交返回后，日志（含 COMMIT 边界）必须已在磁盘上可读
        List<WalEntry> es = WalReader.readAll(f, 0);
        assertEquals(3, es.size());
        assertEquals(WalEntry.Type.BEGIN, es.get(0).type());
        assertEquals(WalEntry.Type.INSERT, es.get(1).type());
        assertEquals(WalEntry.Type.COMMIT, es.get(2).type());
    }

    @Test
    public void testReopenRestoresLsnAndTxId() throws IOException {
        Path f = temp.newFile("m.wal").toPath();
        try (WalManager m = new WalManager(f, false)) {
            long tx = m.beginTx();
            m.insert(tx, "t", K1, V1);
            m.commit(tx);
        }
        try (WalManager m = new WalManager(f, true)) {
            assertEquals("lsn 续号", 3, m.currentLsn()); // BEGIN/INSERT/COMMIT 三条
            long tx2 = m.beginTx();
            assertTrue("txId 续号（避开已用事务号）", tx2 > 1);
            m.insert(tx2, "t", K1, V1);
            m.commit(tx2);
        }
        List<WalEntry> es = WalReader.readAll(f, 0);
        assertEquals(6, es.size()); // 两个事务各 3 条（BEGIN/INSERT/COMMIT）
        assertEquals(4, es.get(3).lsn());
        assertEquals(WalEntry.Type.BEGIN, es.get(3).type());
    }
}
