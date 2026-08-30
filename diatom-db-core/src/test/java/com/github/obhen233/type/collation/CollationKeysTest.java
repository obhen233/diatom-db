package com.github.obhen233.type.collation;

import com.github.obhen233.storage.btree.KeyComparator;
import com.github.obhen233.type.CharsetCodec;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P14 B+ 树键比较器测试：wholeKeyComparator（binary == KeyComparator.bytes；_ci 折叠序）
 * 与 secondaryKeyComparator（复合键：列值段按 collation、主键段按字节 tiebreak）。
 */
public class CollationKeysTest {

    private static final Collation CI = Collations.caseInsensitive(StandardCharsets.UTF_8);

    // ==================== wholeKeyComparator ====================

    @Test
    public void testWholeKeyBinaryEqualsKeyComparator() {
        Comparator<byte[]> cmp = CollationKeys.wholeKeyComparator(StandardCharsets.UTF_8,
                Collations.binary(StandardCharsets.UTF_8));
        assertEquals(0, cmp.compare(enc("abc"), enc("abc")));
        assertTrue(cmp.compare(enc("abc"), enc("abd")) < 0);
        byte[] a = enc("a中文");
        byte[] b = enc("b中文");
        assertEquals(KeyComparator.bytes().compare(a, b), cmp.compare(a, b));
    }

    @Test
    public void testWholeKeyCiFoldsCase() {
        Comparator<byte[]> cmp = CollationKeys.wholeKeyComparator(StandardCharsets.UTF_8, CI);
        assertEquals(0, cmp.compare(enc("alice"), enc("ALICE")));
        assertTrue(cmp.compare(enc("alice"), enc("bob")) < 0);
        assertTrue(cmp.compare(enc("carol"), enc("alice")) > 0);
    }

    // ==================== secondaryKeyComparator ====================

    @Test
    public void testSecondaryKeyComparesColumnThenPk() {
        Comparator<byte[]> cmp = CollationKeys.secondaryKeyComparator(StandardCharsets.UTF_8, CI);
        // [int len][列值][int len][主键]
        byte[] k1 = encIndex("alice", "pk1");
        byte[] k2 = encIndex("ALICE", "pk0");
        byte[] k3 = encIndex("bob", "pk9");
        byte[] k4 = encIndex("ALICE", "pk2");
        assertTrue(cmp.compare(k1, k2) > 0);    // 列值 case-insensitive 相等 → 按主键字节序 pk1 > pk0
        assertTrue(cmp.compare(k2, k1) < 0);    // 对称
        assertTrue(cmp.compare(k1, k3) < 0);    // alice < bob
        assertTrue(cmp.compare(k2, k4) < 0);    // 同列值按主键字节序 pk0 < pk2
        assertEquals(0, cmp.compare(k2, k2));
    }

    // ==================== 工具 ====================

    private static byte[] enc(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] encIndex(String col, String pk) {
        byte[] c = enc(col);
        byte[] p = enc(pk);
        byte[] out = new byte[4 + c.length + 4 + p.length];
        writeLen(out, 0, c.length);
        System.arraycopy(c, 0, out, 4, c.length);
        writeLen(out, 4 + c.length, p.length);
        System.arraycopy(p, 0, out, 8 + c.length, p.length);
        return out;
    }

    private static void writeLen(byte[] b, int off, int len) {
        b[off] = (byte) len;
        b[off + 1] = (byte) (len >>> 8);
        b[off + 2] = (byte) (len >>> 16);
        b[off + 3] = (byte) (len >>> 24);
    }
}
