package com.github.obhen233.storage.btree;

import org.junit.Test;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * B+ 树内存版测试：与 {@link TreeMap} 随机对照 + 结构不变量校验。
 */
public class BTreeTest {

    private static final Comparator<Integer> INT = KeyComparator.ints();

    // ==================== 基础 ====================

    @Test
    public void testGetMissingReturnsNull() {
        BTree<Integer, Integer> tree = new BTree<>(8, INT);
        assertTrue(tree.isEmpty());
        assertEquals(0, tree.size());
        assertEquals(0, tree.height());
        assertNull(tree.get(1));
    }

    @Test
    public void testInsertAndGetAscending() {
        BTree<Integer, Integer> tree = new BTree<>(4, INT);
        for (int i = 0; i < 200; i++) {
            assertNull(tree.put(i, i * 10));
        }
        assertEquals(200, tree.size());
        for (int i = 0; i < 200; i++) {
            assertEquals(Integer.valueOf(i * 10), tree.get(i));
        }
        assertNull(tree.get(1000));
        assertStructure(tree, INT);
    }

    @Test
    public void testInsertAndGetDescending() {
        BTree<Integer, Integer> tree = new BTree<>(4, INT);
        for (int i = 199; i >= 0; i--) {
            tree.put(i, -i);
        }
        assertEquals(200, tree.size());
        for (int i = 0; i < 200; i++) {
            assertEquals(Integer.valueOf(-i), tree.get(i));
        }
        assertStructure(tree, INT);
    }

    @Test
    public void testDuplicateKeyOverwrites() {
        BTree<Integer, String> tree = new BTree<>(4, INT);
        assertNull(tree.put(5, "a"));
        assertEquals("a", tree.put(5, "b"));
        assertEquals("b", tree.get(5));
        assertEquals(1, tree.size());
        assertStructure(tree, INT);
    }

    // ==================== 与 TreeMap 随机对照 ====================

    @Test
    public void testRandomOpsVsTreeMap() {
        BTree<Integer, Integer> tree = new BTree<>(8, INT);
        TreeMap<Integer, Integer> map = new TreeMap<>();
        Random rnd = new Random(42);
        for (int op = 0; op < 20000; op++) {
            int key = rnd.nextInt(5000);
            switch (rnd.nextInt(3)) {
                case 0: {
                    int value = rnd.nextInt();
                    assertEquals(map.put(key, value), tree.put(key, value));
                    break;
                }
                case 1:
                    assertEquals(map.get(key), tree.get(key));
                    break;
                default:
                    assertEquals(map.remove(key), tree.remove(key));
                    break;
            }
            assertEquals(map.size(), tree.size());
        }
        assertFullScanEquals(tree, map);
        assertStructure(tree, INT);
    }

    @Test
    public void testSmallOrderRandomOps() {
        // order=4 最小键数 2，频繁触发借位/合并
        BTree<Integer, Integer> tree = new BTree<>(4, INT);
        TreeMap<Integer, Integer> map = new TreeMap<>();
        Random rnd = new Random(3);
        for (int op = 0; op < 30000; op++) {
            int k = rnd.nextInt(3000);
            switch (rnd.nextInt(3)) {
                case 0: {
                    int v = rnd.nextInt();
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
        assertStructure(tree, INT);
    }

    @Test
    public void testOrder2Stress() {
        // order=2 最小键数 1，最极端的分裂/合并路径
        BTree<Integer, Integer> tree = new BTree<>(2, INT);
        TreeMap<Integer, Integer> map = new TreeMap<>();
        Random rnd = new Random(1);
        for (int op = 0; op < 10000; op++) {
            int k = rnd.nextInt(2000);
            if (rnd.nextBoolean()) {
                int v = rnd.nextInt();
                assertEquals(map.put(k, v), tree.put(k, v));
            } else {
                assertEquals(map.remove(k), tree.remove(k));
            }
            assertEquals(map.size(), tree.size());
        }
        assertFullScanEquals(tree, map);
        assertStructure(tree, INT);
    }

    @Test
    public void testDeleteAllEmptiesTree() {
        BTree<Integer, Integer> tree = new BTree<>(4, INT);
        for (int i = 0; i < 100; i++) {
            tree.put(i, i);
        }
        for (int i = 0; i < 100; i++) {
            assertNotNull(tree.remove(i));
        }
        assertTrue(tree.isEmpty());
        assertEquals(0, tree.size());
        assertEquals(0, tree.height());
        assertNull(tree.get(0));
        assertStructure(tree, INT);
    }

    // ==================== 范围扫描 ====================

    @Test
    public void testRangeScanVsTreeMap() {
        BTree<Integer, Integer> tree = new BTree<>(8, INT);
        TreeMap<Integer, Integer> map = new TreeMap<>();
        Random rnd = new Random(7);
        for (int i = 0; i < 5000; i++) {
            int k = rnd.nextInt(3000);
            int v = rnd.nextInt();
            tree.put(k, v);
            map.put(k, v);
        }
        for (int t = 0; t < 100; t++) {
            int from = rnd.nextInt(3000);
            int to = from + rnd.nextInt(1500);
            assertRangeEquals(tree, map, from, to);
        }
        // 边界
        assertRangeEquals(tree, map, 0, 0);        // 空区间
        assertRangeEquals(tree, map, 3000, 4000);  // 下界在最大键之后 → 空
        assertRangeEquals(tree, map, -100, 100);   // 下界在最小键之前
        assertEmptyCursor(tree, 1000, 500);        // from > to → 空
        assertFullScanEquals(tree, map);
    }

    private void assertRangeEquals(BTree<Integer, Integer> tree, TreeMap<Integer, Integer> map,
                                   int from, int to) {
        List<Map.Entry<Integer, Integer>> expected = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : map.subMap(from, to).entrySet()) {
            expected.add(e);
        }
        List<Map.Entry<Integer, Integer>> actual = new ArrayList<>();
        for (BTree.Entry<Integer, Integer> e : tree.rangeScan(from, to)) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertEquals(expected, actual);
    }

    private void assertEmptyCursor(BTree<Integer, Integer> tree, int from, int to) {
        assertFalse(tree.rangeScan(from, to).hasNext());
    }

    private static void assertFullScanEquals(BTree<Integer, Integer> tree, TreeMap<Integer, Integer> map) {
        List<Map.Entry<Integer, Integer>> expected = new ArrayList<>(map.entrySet());
        List<Map.Entry<Integer, Integer>> actual = new ArrayList<>();
        for (BTree.Entry<Integer, Integer> e : tree.rangeScan(null, null)) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), actual.get(i));
        }
    }

    // ==================== 其他键类型 ====================

    @Test
    public void testStringKeys() {
        BTree<String, Integer> tree = new BTree<>(4, KeyComparator.strings());
        TreeMap<String, Integer> map = new TreeMap<>();
        Random rnd = new Random(5);
        for (int i = 0; i < 3000; i++) {
            String k = "key" + rnd.nextInt(2000);
            if (rnd.nextBoolean()) {
                int v = rnd.nextInt();
                assertEquals(map.put(k, v), tree.put(k, v));
            } else {
                assertEquals(map.remove(k), tree.remove(k));
            }
            assertEquals(map.size(), tree.size());
        }
        List<Map.Entry<String, Integer>> expected = new ArrayList<>(map.entrySet());
        List<Map.Entry<String, Integer>> actual = new ArrayList<>();
        for (BTree.Entry<String, Integer> e : tree.rangeScan(null, null)) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertEquals(expected, actual);
    }

    @Test
    public void testByteArrayKeys() {
        BTree<byte[], Integer> tree = new BTree<>(4, KeyComparator.bytes());
        TreeMap<byte[], Integer> map = new TreeMap<>(KeyComparator.bytes());
        Random rnd = new Random(11);
        for (int i = 0; i < 2000; i++) {
            byte[] k = new byte[4];
            rnd.nextBytes(k);
            int v = rnd.nextInt();
            map.put(k, v);
            tree.put(k, v);
        }
        assertEquals(map.size(), tree.size());
        List<Map.Entry<byte[], Integer>> expected = new ArrayList<>(map.entrySet());
        List<Map.Entry<byte[], Integer>> actual = new ArrayList<>();
        for (BTree.Entry<byte[], Integer> e : tree.rangeScan(null, null)) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i).getKey(), actual.get(i).getKey());
            assertEquals(expected.get(i).getValue(), actual.get(i).getValue());
        }
    }

    // ==================== 规模 / 高度 ====================

    @Test
    public void testHeightAndOccupancyLarge() {
        // 100 万连续键：order=16 时最坏树高应远小于数据量
        int order = 16;
        int n = 1_000_000;
        BTree<Integer, Integer> tree = new BTree<>(order, INT);
        for (int i = 0; i < n; i++) {
            tree.put(i, i);
        }
        assertEquals(n, tree.size());
        int h = tree.height();
        assertTrue("height too large: " + h, h <= 8);
        for (int i = 0; i < n; i += 97) {
            assertEquals(Integer.valueOf(i), tree.get(i));
        }
        assertNull(tree.get(-1));
        assertNull(tree.get(n));
    }

    // ==================== 结构不变量 ====================

    private static <K, V> void assertStructure(BTree<K, V> tree, Comparator<K> cmp) {
        BTreeNode<K, V> root = tree.root();
        if (root == null) {
            assertEquals(0, tree.size());
            return;
        }
        List<BTreeNode<K, V>> leaves = new ArrayList<>();
        checkNode(root, tree.minKeys(), tree.order(), true, leaves, cmp);
        // 叶子链表：前一个.next == 后一个，末位.next == null
        for (int i = 0; i + 1 < leaves.size(); i++) {
            assertSame(leaves.get(i).next, leaves.get(i + 1));
        }
        assertNull(leaves.get(leaves.size() - 1).next);
        // 叶子全局严格递增
        for (int i = 0; i + 1 < leaves.size(); i++) {
            BTreeNode<K, V> a = leaves.get(i);
            BTreeNode<K, V> b = leaves.get(i + 1);
            assertTrue(cmp.compare(a.keyAt(a.count - 1), b.keyAt(0)) < 0);
        }
    }

    private static <K, V> void checkNode(BTreeNode<K, V> node, int minKeys, int order,
                                         boolean isRoot, List<BTreeNode<K, V>> leaves,
                                         Comparator<K> cmp) {
        assertTrue("node overflow count=" + node.count + " order=" + order, node.count <= order);
        if (isRoot) {
            assertTrue("root must be non-empty", node.count >= 1);
        } else {
            assertTrue("node underflow count=" + node.count + " minKeys=" + minKeys,
                    node.count >= minKeys);
        }
        for (int i = 0; i + 1 < node.count; i++) {
            assertTrue(cmp.compare(node.keyAt(i), node.keyAt(i + 1)) < 0);
        }
        if (node.leaf) {
            for (int i = 0; i < node.count; i++) {
                assertNotNull(node.valueAt(i));
            }
            leaves.add(node);
        } else {
            for (int i = 0; i <= node.count; i++) {
                assertNotNull(node.childAt(i));
                assertSame(node, node.childAt(i).parent);
                checkNode(node.childAt(i), minKeys, order, false, leaves, cmp);
            }
        }
    }
}
