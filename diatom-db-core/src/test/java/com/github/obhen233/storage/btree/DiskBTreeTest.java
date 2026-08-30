package com.github.obhen233.storage.btree;

import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageHeader;
import com.github.obhen233.storage.page.PageManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 磁盘版 B+ 树测试：基础操作、重开持久化、与 {@link TreeMap} 随机对照、范围扫描、
 * 小阶数压力、删空重开、高度上界、非法文件/阶数拒绝。
 */
public class DiskBTreeTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 基础 ====================

    @Test
    public void testBasicPutGetRemove() throws IOException {
        Path path = temp.newFile("basic.dat").toPath();
        try (DiskBTree tree = DiskBTree.create(path, 8192, 8)) {
            assertTrue(tree.isEmpty());
            assertEquals(0, tree.size());
            assertEquals(0, tree.height());
            assertNull(tree.get(1));

            for (int i = 0; i < 100; i++) {
                assertNull(tree.put(i, i * 10L));
            }
            assertEquals(100, tree.size());
            for (int i = 0; i < 100; i++) {
                assertEquals((long) (i * 10), (long) tree.get(i));
            }

            // 覆盖已存在键
            assertEquals(50L, (long) tree.put(5, 60));
            assertEquals(60L, (long) tree.get(5));
            assertEquals(100, tree.size());

            assertNull(tree.get(1000));
            assertStructure(tree);

            assertEquals(90L, (long) tree.remove(9));
            assertNull(tree.remove(9));
            assertNull(tree.get(9));
            assertEquals(99, tree.size());
            assertStructure(tree);
        }
    }

    @Test
    public void testDeleteAllEmptiesTree() throws IOException {
        Path path = temp.newFile("empty.dat").toPath();
        try (DiskBTree tree = DiskBTree.create(path, 8192, 4)) {
            for (int i = 0; i < 100; i++) {
                tree.put(i, i);
            }
            for (int i = 0; i < 100; i++) {
                assertTrue(tree.remove(i) != null);
            }
            assertTrue(tree.isEmpty());
            assertEquals(0, tree.size());
            assertEquals(0, tree.height());
            assertNull(tree.get(0));
            assertStructure(tree);

            // 空树可继续插入
            tree.put(42, 42);
            assertEquals(42L, (long) tree.get(42));
        }
    }

    // ==================== 持久化 ====================

    @Test
    public void testPersistenceAcrossReopen() throws IOException {
        Path path = temp.newFile("persist.dat").toPath();
        long[] keys = {5, 10, 15, 20, 100, 1000, 10000};
        try (DiskBTree tree = DiskBTree.create(path, 8192, 8)) {
            for (long k : keys) {
                tree.put(k, k * 3);
            }
        }
        try (DiskBTree tree = DiskBTree.open(path)) {
            assertEquals(keys.length, tree.size());
            for (long k : keys) {
                assertEquals(k * 3, (long) tree.get(k));
            }
            assertNull(tree.get(7));
            tree.remove(15);
            tree.remove(20);
            tree.put(777, 777);
        }
        try (DiskBTree tree = DiskBTree.open(path)) {
            assertEquals(keys.length - 1, tree.size());
            assertNull(tree.get(15));
            assertNull(tree.get(20));
            assertEquals(777L, (long) tree.get(777));
            for (long k : keys) {
                if (k != 15 && k != 20) {
                    assertEquals(k * 3, (long) tree.get(k));
                }
            }
        }
    }

    // ==================== 与 TreeMap 随机对照 ====================

    @Test
    public void testRandomOpsVsTreeMap() throws IOException {
        Path path = temp.newFile("random.dat").toPath();
        try (DiskBTree tree = DiskBTree.create(path, 8192, 8)) {
            TreeMap<Long, Long> map = new TreeMap<>();
            Random rnd = new Random(42);
            for (int op = 0; op < 20000; op++) {
                long k = rnd.nextInt(5000);
                switch (rnd.nextInt(3)) {
                    case 0: {
                        long v = rnd.nextInt();
                        Long expected = map.put(k, v);
                        assertEquals(expected, tree.put(k, v));
                        break;
                    }
                    case 1:
                        assertEquals(map.get(k), tree.get(k));
                        break;
                    default:
                        assertEquals(map.remove(k), tree.remove(k));
                        break;
                }
                assertEquals(map.size(), tree.size());
            }
            assertFullScanEquals(tree, map);
            assertStructure(tree);
        }
    }

    @Test
    public void testSmallOrderRandomOps() throws IOException {
        // order=4 最小键数 2，频繁触发借位/合并
        Path path = temp.newFile("smallorder.dat").toPath();
        try (DiskBTree tree = DiskBTree.create(path, 8192, 4)) {
            TreeMap<Long, Long> map = new TreeMap<>();
            Random rnd = new Random(3);
            for (int op = 0; op < 30000; op++) {
                long k = rnd.nextInt(3000);
                switch (rnd.nextInt(3)) {
                    case 0: {
                        long v = rnd.nextInt();
                        assertEquals(map.put(k, v), tree.put(k, v));
                        break;
                    }
                    case 1:
                        assertEquals(map.get(k), tree.get(k));
                        break;
                    default:
                        assertEquals(map.remove(k), tree.remove(k));
                        break;
                }
                assertEquals(map.size(), tree.size());
            }
            assertFullScanEquals(tree, map);
            assertStructure(tree);
        }
    }

    // ==================== 范围扫描 ====================

    @Test
    public void testRangeScanVsTreeMap() throws IOException {
        Path path = temp.newFile("range.dat").toPath();
        try (DiskBTree tree = DiskBTree.create(path, 8192, 8)) {
            TreeMap<Long, Long> map = new TreeMap<>();
            Random rnd = new Random(7);
            for (int i = 0; i < 5000; i++) {
                long k = rnd.nextInt(3000);
                long v = rnd.nextInt();
                tree.put(k, v);
                map.put(k, v);
            }
            for (int t = 0; t < 100; t++) {
                long from = rnd.nextInt(3000);
                long to = from + rnd.nextInt(1500);
                assertRangeEquals(tree, map, from, to);
            }
            assertRangeEquals(tree, map, 3000, 4000); // 下界在最大键之后 → 空
            assertRangeEquals(tree, map, 0, 0);        // 空区间
            assertEmptyCursor(tree, 1000, 500);        // from > to → 空
            assertFullScanEquals(tree, map);
        }
    }

    // ==================== 规模 / 高度 ====================

    @Test
    public void testHeightBoundSmallPage() throws IOException {
        // 小页尺寸（256B）→ layoutOrder=11，5 万连续键验证高度上界
        Path path = temp.newFile("height.dat").toPath();
        int pageSize = 256;
        int order = BTreePageLayout.layoutOrder(pageSize);
        assertEquals(11, order);
        int n = 50_000;
        try (DiskBTree tree = DiskBTree.create(path, pageSize, order)) {
            for (int i = 0; i < n; i++) {
                tree.put(i, i);
            }
            assertEquals(n, tree.size());
            int h = tree.height();
            assertTrue("height too large: " + h, h <= 8);
            for (int i = 0; i < n; i += 97) {
                assertEquals((long) i, (long) tree.get(i));
            }
            assertNull(tree.get(-1));
            assertNull(tree.get(n));
            assertStructure(tree);
        }
    }

    // ==================== 非法输入 ====================

    @Test
    public void testOrderValidation() throws IOException {
        Path p1 = temp.newFile("order1.dat").toPath();
        try {
            DiskBTree.create(p1, 8192, 2_000_000);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
        Path p2 = temp.newFile("order2.dat").toPath();
        try {
            DiskBTree.create(p2, 8192, 1);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void testNonBTreeFileRejected() throws IOException {
        Path path = temp.newFile("plain.dat").toPath();
        PageManager pm = PageManager.create(path);
        try {
            Page page = pm.allocatePage(); // page 0 为普通 DATA 页
            pm.writePage(page);
        } finally {
            pm.close();
        }
        try {
            DiskBTree.open(path);
            fail("expected IOException");
        } catch (IOException expected) {
        }
    }

    // ==================== 工具 ====================

    private static void assertRangeEquals(DiskBTree tree, TreeMap<Long, Long> map, long from, long to)
            throws IOException {
        List<Map.Entry<Long, Long>> expected = new ArrayList<>(map.subMap(from, to).entrySet());
        List<Map.Entry<Long, Long>> actual = new ArrayList<>();
        for (DiskBTree.Entry e : tree.rangeScan(from, to)) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertEquals(expected, actual);
    }

    private static void assertEmptyCursor(DiskBTree tree, long from, long to) throws IOException {
        assertFalse(tree.rangeScan(from, to).hasNext());
    }

    private static void assertFullScanEquals(DiskBTree tree, TreeMap<Long, Long> map) throws IOException {
        List<Map.Entry<Long, Long>> expected = new ArrayList<>(map.entrySet());
        List<Map.Entry<Long, Long>> actual = new ArrayList<>();
        for (DiskBTree.Entry e : tree.scanAll()) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertEquals(expected, actual);
    }

    // ==================== 结构不变量 ====================

    private static void assertStructure(DiskBTree tree) throws IOException {
        if (tree.isEmpty()) {
            assertEquals(0, tree.size());
            assertEquals(0, tree.height());
            return;
        }
        List<long[]> leaves = new ArrayList<>();
        List<Long> leafIds = new ArrayList<>();
        checkNode(tree, tree.rootPageId(), true, leaves, leafIds);
        // 叶子链表：前一个.nextLeaf == 后一个，末位 == -1
        for (int i = 0; i + 1 < leafIds.size(); i++) {
            Page a = tree.pageManager().readPage(leafIds.get(i));
            assertEquals(leafIds.get(i + 1).longValue(), BTreePageLayout.nextLeaf(a.data()));
        }
        Page last = tree.pageManager().readPage(leafIds.get(leafIds.size() - 1));
        assertEquals(-1L, BTreePageLayout.nextLeaf(last.data()));
        // 叶子全局严格递增
        for (int i = 0; i + 1 < leaves.size(); i++) {
            long[] a = leaves.get(i);
            long[] b = leaves.get(i + 1);
            assertTrue(a[a.length - 1] < b[0]);
        }
        // 总条目数与 size 一致
        long total = 0;
        for (long[] k : leaves) {
            total += k.length;
        }
        assertEquals(tree.size(), total);
    }

    private static void checkNode(DiskBTree tree, long pageId, boolean isRoot,
                                  List<long[]> leaves, List<Long> leafIds) throws IOException {
        Page page = tree.pageManager().readPage(pageId);
        byte[] d = page.data();
        int n = BTreePageLayout.count(d);
        int order = tree.order();
        int minKeys = tree.minKeys();
        assertTrue("node overflow count=" + n + " order=" + order, n <= order);
        if (isRoot) {
            assertTrue("root must be non-empty", n >= 1);
        } else {
            assertTrue("node underflow count=" + n + " minKeys=" + minKeys, n >= minKeys);
        }
        for (int i = 0; i + 1 < n; i++) {
            assertTrue(BTreePageLayout.keyAt(d, tree.pageSize(), i)
                    < BTreePageLayout.keyAt(d, tree.pageSize(), i + 1));
        }
        if (BTreePageLayout.isLeaf(d)) {
            long[] keys = new long[n];
            for (int i = 0; i < n; i++) {
                keys[i] = BTreePageLayout.keyAt(d, tree.pageSize(), i);
            }
            leaves.add(keys);
            leafIds.add(pageId);
        } else {
            for (int i = 0; i <= n; i++) {
                checkNode(tree, BTreePageLayout.childAt(d, tree.pageSize(), i), false, leaves, leafIds);
            }
        }
    }
}
