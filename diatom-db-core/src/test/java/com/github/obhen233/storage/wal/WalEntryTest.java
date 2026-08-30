package com.github.obhen233.storage.wal;

import com.github.obhen233.engine.row.RowCodec;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WalEntry 单测：事务工厂、undoValue 前像语义、事务边界判定、编码 round-trip。
 */
public class WalEntryTest {

    private static final byte[] K = new byte[]{1, 2, 3};
    private static final byte[] V = new byte[]{9, 9};

    @Test
    public void testNonTxFactoryIsNotTransactional() {
        WalEntry e = WalEntry.insert(5, "t", K, V);
        assertEquals(WalEntry.Type.INSERT, e.type());
        assertEquals(5, e.lsn());
        assertEquals(-1, e.txId());
        assertFalse(e.isTransactional());
        assertNull(e.undoValue());
    }

    @Test
    public void testTxFactoriesCarryTxIdAndUndo() {
        WalEntry ins = WalEntry.txInsert(7, 1, "t", K, V);
        assertEquals(7, ins.txId());
        assertTrue(ins.isTransactional());
        assertNull(ins.undoValue());

        WalEntry upd = WalEntry.txUpdate(7, 2, "t", K, V, new byte[]{0});
        assertEquals(2, upd.lsn());
        assertEquals(1, upd.undoValue().length);

        WalEntry del = WalEntry.txDelete(7, 3, "t", K, new byte[]{4, 4});
        assertNull(del.value());
        assertEquals(2, del.undoValue().length);
    }

    @Test
    public void testBoundaryRecords() {
        WalEntry b = WalEntry.begin(11, 1);
        assertTrue(b.isBegin());
        assertTrue(b.isTransactional());
        assertNull(b.table());

        WalEntry c = WalEntry.commit(11, 2);
        assertTrue(c.isCommit());

        WalEntry a = WalEntry.abort(12, 3);
        assertTrue(a.isAbort());
    }

    @Test
    public void testEncodeDecodeRoundTrip() {
        WalEntry orig = WalEntry.txUpdate(42, 100, "users", K, V, new byte[]{7, 8, 9});
        WalEntry e = RowCodec.decodeWalEntry(RowCodec.encodeWalEntry(orig));
        assertEquals(WalEntry.Type.UPDATE, e.type());
        assertEquals(42, e.txId());
        assertEquals(100, e.lsn());
        assertEquals("users", e.table());
        assertEquals(3, e.key().length);
        assertEquals(2, e.value().length);
        assertEquals(3, e.undoValue().length);
    }

    @Test
    public void testEncodeDecodeNullFields() {
        WalEntry orig = WalEntry.begin(5, 1); // table/key/value/undo 全 null
        WalEntry e = RowCodec.decodeWalEntry(RowCodec.encodeWalEntry(orig));
        assertEquals(WalEntry.Type.BEGIN, e.type());
        assertEquals(5, e.txId());
        assertNull(e.table());
        assertNull(e.key());
        assertNull(e.value());
        assertNull(e.undoValue());
    }
}
