package com.github.obhen233.storage.btree;

import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.CollationKeys;
import com.github.obhen233.type.collation.Collations;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * P14 B+ 树比较器注入测试：以 {@code _ci} 折叠序比较器建树，验证 get/scanAll/覆盖/
 * 重开（相同比较器）在 collation 序下行为一致。
 */
public class VarBTreeCollationTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final Collation CI = Collations.caseInsensitive(StandardCharsets.UTF_8);

    private byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String s(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test
    public void testGetIsCaseInsensitive() throws Exception {
        Path f = temp.newFile().toPath();
        try (VarBTree tree = VarBTree.create(f, CollationKeys.wholeKeyComparator(StandardCharsets.UTF_8, CI))) {
            tree.put(b("alice"), b("v1"));
            tree.put(b("bob"), b("v2"));
            assertArrayEquals(b("v1"), tree.get(b("ALICE")));
            assertArrayEquals(b("v2"), tree.get(b("BOB")));
            assertNull(tree.get(b("carol")));
        }
    }

    @Test
    public void testScanAllInFoldOrder() throws Exception {
        Path f = temp.newFile().toPath();
        try (VarBTree tree = VarBTree.create(f, CollationKeys.wholeKeyComparator(StandardCharsets.UTF_8, CI))) {
            tree.put(b("dave"), b("1"));
            tree.put(b("Carol"), b("2"));
            tree.put(b("alice"), b("3"));
            tree.put(b("BOB"), b("4"));
            List<String> keys = new ArrayList<>();
            VarBTreeCursor c = tree.scanAll();
            while (c.hasNext()) {
                keys.add(s(c.next().key()));
            }
            assertEquals(java.util.Arrays.asList("alice", "BOB", "Carol", "dave"), keys);
            assertEquals(4, tree.size());
        }
    }

    @Test
    public void testPutCaseVariantOverwrites() throws Exception {
        Path f = temp.newFile().toPath();
        try (VarBTree tree = VarBTree.create(f, CollationKeys.wholeKeyComparator(StandardCharsets.UTF_8, CI))) {
            assertNull(tree.put(b("alice"), b("v1")));
            byte[] old = tree.put(b("ALICE"), b("v2"));
            assertArrayEquals(b("v1"), old);   // 折叠序相同 → 覆盖
            assertEquals(1, tree.size());
            assertArrayEquals(b("v2"), tree.get(b("alice")));
            assertArrayEquals(b("v2"), tree.get(b("ALICE")));
        }
    }

    @Test
    public void testReopenWithSameComparatorPreservesData() throws Exception {
        Path f = temp.newFile().toPath();
        try (VarBTree tree = VarBTree.create(f, CollationKeys.wholeKeyComparator(StandardCharsets.UTF_8, CI))) {
            tree.put(b("alice"), b("v1"));
            tree.put(b("bob"), b("v2"));
        }
        try (VarBTree tree = VarBTree.open(f, CollationKeys.wholeKeyComparator(StandardCharsets.UTF_8, CI))) {
            assertEquals(2, tree.size());
            assertArrayEquals(b("v1"), tree.get(b("ALICE")));
            assertArrayEquals(b("v2"), tree.get(b("Bob")));
            List<String> keys = new ArrayList<>();
            VarBTreeCursor c = tree.scanAll();
            while (c.hasNext()) {
                keys.add(s(c.next().key()));
            }
            assertEquals(java.util.Arrays.asList("alice", "bob"), keys);
        }
    }
}
