package com.github.obhen233.storage.btree;

import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 变长键值磁盘 B+ 树测试：基础、删空重开、与 {@link TreeMap} 随机对照、变长键、范围扫描、
 * 大记录字节平衡分裂、小页高度上界、非法输入拒绝。
 */
public class VarBTreeTest {

    private static final java.nio.charset.Charset UTF8 = StandardCharsets.UTF_8;

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 基础 ====================

    @Test
    public void testBasicPutGetRemove() throws IOException {
        Path path = temp.newFile("basic.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            assertTrue(tree.isEmpty());
            assertEquals(0, tree.size());
            assertEquals(0, tree.height());
            assertNull(tree.get(key(0)));
            assertFalse(tree.scanAll().hasNext());
            assertFalse(tree.rangeScan(key(0), key(10)).hasNext());

            assertNull(tree.put(key(1), val(10)));
            assertNull(tree.put(key(2), val(20)));
            assertNull(tree.put(key(3), val(30)));
            assertEquals(3, tree.size());
            assertArrayEquals(val(10), tree.get(key(1)));
            assertArrayEquals(val(20), tree.get(key(2)));

            // 覆盖已存在键
            assertArrayEquals(val(10), tree.put(key(1), val(100)));
            assertArrayEquals(val(100), tree.get(key(1)));
            assertEquals(3, tree.size());

            assertNull(tree.get(key(999)));

            assertArrayEquals(val(30), tree.remove(key(3)));
            assertNull(tree.remove(key(3)));
            assertNull(tree.get(key(3)));
            assertEquals(2, tree.size());
            assertStructure(tree);
        }
    }

    @Test
    public void testDeleteAllEmptiesTree() throws IOException {
        Path path = temp.newFile("empty.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            for (int i = 0; i < 100; i++) {
                tree.put(key(i), val(i));
            }
            for (int i = 0; i < 100; i++) {
                assertNotNull(tree.remove(key(i)));
            }
            assertTrue(tree.isEmpty());
            assertEquals(0, tree.size());
            assertEquals(0, tree.height());
            assertNull(tree.get(key(0)));
            assertStructure(tree);

            // 空树可继续插入
            tree.put(key(42), val(42));
            assertArrayEquals(val(42), tree.get(key(42)));
        }
    }

    // ==================== 持久化 ====================

    @Test
    public void testPersistenceAcrossReopen() throws IOException {
        Path path = temp.newFile("persist.dat").toPath();
        String[] keys = {"a", "b", "c", "hello", "world", "zzz"};
        try (VarBTree tree = VarBTree.create(path)) {
            for (int i = 0; i < keys.length; i++) {
                tree.put(bytes(keys[i]), val(i));
            }
        }
        try (VarBTree tree = VarBTree.open(path)) {
            assertEquals(keys.length, tree.size());
            for (int i = 0; i < keys.length; i++) {
                assertArrayEquals(val(i), tree.get(bytes(keys[i])));
            }
            assertNull(tree.get(bytes("nope")));
            tree.remove(bytes("c"));
            tree.remove(bytes("hello"));
            tree.put(bytes("new"), val(7));
        }
        try (VarBTree tree = VarBTree.open(path)) {
            assertEquals(keys.length - 1, tree.size());
            assertNull(tree.get(bytes("c")));
            assertNull(tree.get(bytes("hello")));
            assertArrayEquals(val(7), tree.get(bytes("new")));
            for (int i = 0; i < keys.length; i++) {
                if (!"c".equals(keys[i]) && !"hello".equals(keys[i])) {
                    assertArrayEquals(val(i), tree.get(bytes(keys[i])));
                }
            }
        }
    }

    // ==================== 与 TreeMap 随机对照 ====================

    @Test
    public void testRandomOpsVsTreeMap() throws IOException {
        Path path = temp.newFile("random.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(42);
            for (int op = 0; op < 20000; op++) {
                byte[] k = key(rnd.nextInt(5000));
                switch (rnd.nextInt(3)) {
                    case 0: {
                        byte[] v = valueBytes(rnd);
                        assertByteEq(map.put(k, v), tree.put(k, v));
                        break;
                    }
                    case 1:
                        assertByteEq(map.get(k), tree.get(k));
                        break;
                    default:
                        assertByteEq(map.remove(k), tree.remove(k));
                        break;
                }
                assertEquals(map.size(), tree.size());
            }
            assertFullScanEquals(tree, map);
            assertStructure(tree);
        }
    }

    @Test
    public void testSmallMaxKeysStress() throws IOException {
        // maxKeys=4 最小键数 2，频繁触发借位/合并/再分配
        Path path = temp.newFile("smallorder.dat").toPath();
        try (VarBTree tree = VarBTree.create(path, 8192, 4)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(3);
            for (int op = 0; op < 30000; op++) {
                byte[] k = key(rnd.nextInt(1000));
                switch (rnd.nextInt(3)) {
                    case 0: {
                        byte[] v = valueBytes(rnd);
                        assertByteEq(map.put(k, v), tree.put(k, v));
                        break;
                    }
                    case 1:
                        assertByteEq(map.get(k), tree.get(k));
                        break;
                    default:
                        assertByteEq(map.remove(k), tree.remove(k));
                        break;
                }
                assertEquals(map.size(), tree.size());
            }
            assertFullScanEquals(tree, map);
            assertStructure(tree);
        }
    }

    @Test
    public void testVariableLengthKeys() throws IOException {
        // 键/值长度随机 1..32 / 1..16，覆盖不同字节序比较
        Path path = temp.newFile("varlen.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(5);
            for (int op = 0; op < 10000; op++) {
                byte[] k = rndBytes(rnd, 1 + rnd.nextInt(32));
                switch (rnd.nextInt(3)) {
                    case 0: {
                        byte[] v = rndBytes(rnd, 1 + rnd.nextInt(16));
                        assertByteEq(map.put(k, v), tree.put(k, v));
                        break;
                    }
                    case 1:
                        assertByteEq(map.get(k), tree.get(k));
                        break;
                    default:
                        assertByteEq(map.remove(k), tree.remove(k));
                        break;
                }
                assertEquals(map.size(), tree.size());
            }
            assertFullScanEquals(tree, map);
            assertStructure(tree);
        }
    }

    @Test
    public void testLargeRecordSpaceSplit() throws IOException {
        // 大记录（值 500..1500B）强制字节超页触发分裂/合并/再分配
        Path path = temp.newFile("largerec.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(11);
            for (int op = 0; op < 4000; op++) {
                byte[] k = key(rnd.nextInt(1200));
                switch (rnd.nextInt(3)) {
                    case 0: {
                        byte[] v = rndBytes(rnd, 500 + rnd.nextInt(1001));
                        assertByteEq(map.put(k, v), tree.put(k, v));
                        break;
                    }
                    case 1:
                        assertByteEq(map.get(k), tree.get(k));
                        break;
                    default:
                        assertByteEq(map.remove(k), tree.remove(k));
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
        try (VarBTree tree = VarBTree.create(path)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(7);
            for (int i = 0; i < 5000; i++) {
                byte[] k = key(rnd.nextInt(3000));
                byte[] v = valueBytes(rnd);
                tree.put(k, v);
                map.put(k, v);
            }
            for (int t = 0; t < 100; t++) {
                byte[] from = key(rnd.nextInt(3000));
                byte[] to = key(rnd.nextInt(3000) + rnd.nextInt(1500));
                assertRangeEquals(tree, map, from, to);
            }
            assertRangeEquals(tree, map, key(3000), key(4000)); // 下界在最大键之后 → 空
            assertRangeEquals(tree, map, key(0), key(0));       // 空区间
            assertEmptyCursor(tree, bytes("zzz"), bytes("aaa")); // from > to → 空
            assertRangeEquals(tree, map, null, null);           // 无界 → 全量
            assertFullScanEquals(tree, map);
        }
    }

    @Test
    public void testDescendingVsTreeMap() throws IOException {
        Path path = temp.newFile("desc.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(7);
            for (int i = 0; i < 5000; i++) {
                byte[] k = key(rnd.nextInt(3000));
                byte[] v = valueBytes(rnd);
                tree.put(k, v);
                map.put(k, v);
            }
            for (int t = 0; t < 100; t++) {
                byte[] from = key(rnd.nextInt(3000));
                byte[] to = key(rnd.nextInt(3000) + rnd.nextInt(1500));
                assertRangeDescendingEquals(tree, map, from, to);
            }
            // 边界：下界越界、空区间、from > to、无界、只限一端
            assertRangeDescendingEquals(tree, map, key(3000), key(4000));
            assertRangeDescendingEquals(tree, map, key(0), key(0));
            assertEmptyCursorDescending(tree, bytes("zzz"), bytes("aaa"));
            assertRangeDescendingEquals(tree, map, null, null);
            assertRangeDescendingEquals(tree, map, null, key(1000));
            assertRangeDescendingEquals(tree, map, key(1000), null);
            // 降序全量
            assertDescendingScanEquals(tree, map);
        }
    }

    @Test
    public void testBidirectionalCursor() throws IOException {
        Path path = temp.newFile("bi.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            // key(i)="k"+i 的字典序 ≠ 数值序（"k400" < "k40"），用 TreeMap 作排序基准
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            for (int i = 0; i < 1000; i++) {
                byte[] k = key(i);
                tree.put(k, val(i));
                map.put(k, val(i));
            }
            List<byte[]> sorted = new ArrayList<>(map.keySet());
            VarBTreeCursor c = tree.scanAll();
            int pos = 0;
            for (int i = 0; i < 500; i++) {
                assertTrue(c.hasNext());
                assertArrayEquals(sorted.get(pos), c.next().key());
                pos++;
            }
            // 回退 100 个
            for (int i = 0; i < 100; i++) {
                assertTrue(c.hasPrev());
                pos--;
                assertArrayEquals(sorted.get(pos), c.prev().key());
            }
            // 再前进 50 个
            for (int i = 0; i < 50; i++) {
                assertTrue(c.hasNext());
                assertArrayEquals(sorted.get(pos), c.next().key());
                pos++;
            }
            assertEquals(450, pos);
            // seek 后双向移动："k400" 的前驱是 "k40"（'4'>'3'，"k399" < "k40"）
            c.seekGE(key(400));
            assertArrayEquals(key(400), c.peekKey());
            assertArrayEquals(key(40), c.prev().key());    // 回退到 k40
            assertArrayEquals(key(40), c.peekKey());
            assertArrayEquals(key(40), c.next().key());    // 前进返回 k40
            assertArrayEquals(key(400), c.next().key());   // 前进返回 k400
            assertArrayEquals(key(401), c.next().key());   // 前进返回 k401
        }
    }

    @Test
    public void testCursorSeek() throws IOException {
        Path path = temp.newFile("seek.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(21);
            for (int i = 0; i < 3000; i++) {
                byte[] k = key(rnd.nextInt(4000));
                byte[] v = valueBytes(rnd);
                tree.put(k, v);
                map.put(k, v);
            }
            VarBTreeCursor c = tree.rangeScan(null, null);
            for (int t = 0; t < 200; t++) {
                byte[] q = key(rnd.nextInt(4500));
                byte[] ceil = map.ceilingKey(q);
                c.seekGE(q);
                if (ceil == null) {
                    assertFalse("seekGE " + Arrays.toString(q), c.hasNext());
                } else {
                    assertTrue("seekGE " + Arrays.toString(q), c.hasNext());
                    assertArrayEquals(ceil, c.peekKey());
                }
                byte[] floor = map.floorKey(q);
                c.seekLE(q);
                if (floor == null) {
                    assertFalse("seekLE " + Arrays.toString(q), c.hasNext());
                } else {
                    assertTrue("seekLE " + Arrays.toString(q), c.hasNext());
                    assertArrayEquals(floor, c.peekKey());
                }
            }
            // 首/末定位
            c.seekToFirst();
            assertArrayEquals(map.firstKey(), c.peekKey());
            c.seekToLast();
            assertArrayEquals(map.lastKey(), c.peekKey());
        }
    }

    @Test
    public void testDescendingAndSeekMultiLeaf() throws IOException {
        // maxKeys=4 强制多叶 + 频繁分裂/合并/借位，覆盖跨叶降序与 seek
        Path path = temp.newFile("descml.dat").toPath();
        try (VarBTree tree = VarBTree.create(path, 8192, 4)) {
            TreeMap<byte[], byte[]> map = new TreeMap<>(KeyComparator.bytes());
            Random rnd = new Random(9);
            for (int op = 0; op < 8000; op++) {
                byte[] k = key(rnd.nextInt(800));
                byte[] v = valueBytes(rnd);
                tree.put(k, v);
                map.put(k, v);
            }
            assertDescendingScanEquals(tree, map);
            for (int t = 0; t < 80; t++) {
                byte[] from = key(rnd.nextInt(800));
                byte[] to = key(rnd.nextInt(800) + rnd.nextInt(400));
                assertRangeDescendingEquals(tree, map, from, to);
            }
            VarBTreeCursor c = tree.scanAll();
            for (int t = 0; t < 80; t++) {
                byte[] q = key(rnd.nextInt(1200));
                byte[] ceil = map.ceilingKey(q);
                c.seekGE(q);
                if (ceil == null) {
                    assertFalse(c.hasNext());
                } else {
                    assertTrue(c.hasNext());
                    assertArrayEquals(ceil, c.peekKey());
                }
                byte[] floor = map.floorKey(q);
                c.seekLE(q);
                if (floor == null) {
                    assertFalse(c.hasNext());
                } else {
                    assertTrue(c.hasNext());
                    assertArrayEquals(floor, c.peekKey());
                }
            }
            assertStructure(tree);
        }
    }

    @Test
    public void testDescendingPersistence() throws IOException {
        Path path = temp.newFile("descpersist.dat").toPath();
        String[] keys = {"a", "b", "c", "hello", "world", "zzz", "m", "n", "o", "p", "q"};
        try (VarBTree tree = VarBTree.create(path)) {
            for (int i = 0; i < keys.length; i++) {
                tree.put(bytes(keys[i]), val(i));
            }
        }
        try (VarBTree tree = VarBTree.open(path)) {
            // 重开后的降序全量
            List<byte[]> desc = new ArrayList<>();
            for (VarBTree.Entry e : tree.scanAllDescending()) {
                desc.add(e.key());
            }
            List<String> sorted = new ArrayList<>(java.util.Arrays.asList(keys));
            java.util.Collections.sort(sorted, (a, b) ->
                    KeyComparator.bytes().compare(a.getBytes(UTF8), b.getBytes(UTF8)));
            assertEquals(sorted.size(), desc.size());
            for (int i = 0; i < sorted.size(); i++) {
                assertArrayEquals(bytes(sorted.get(sorted.size() - 1 - i)), desc.get(i));
            }
            // 降序游标双向移动
            VarBTreeCursor c = tree.scanAllDescending();
            assertTrue(c.hasNext());
            byte[] first = c.next().key(); // 最大键
            if (c.hasNext()) {
                byte[] second = c.next().key();
                assertArrayEquals(second, c.prev().key());  // 回退到 second
                assertArrayEquals(first, c.prev().key());   // 再回退到 first
            }
            assertStructure(tree);
        }
    }

    // ==================== 规模 / 高度 ====================

    @Test
    public void testHeightBoundSmallPage() throws IOException {
        // 小页尺寸（256B）→ 物理 maxKeys=16，5 万连续键验证高度上界
        Path path = temp.newFile("height.dat").toPath();
        int pageSize = 256;
        assertEquals(16, VarNodeLayout.maxKeys(pageSize));
        int n = 50_000;
        try (VarBTree tree = VarBTree.create(path, pageSize)) {
            for (int i = 0; i < n; i++) {
                tree.put(key(i), val(i));
            }
            assertEquals(n, tree.size());
            int h = tree.height();
            assertTrue("height too large: " + h, h <= 8);
            for (int i = 0; i < n; i += 97) {
                assertArrayEquals(val(i), tree.get(key(i)));
            }
            assertNull(tree.get(key(-1)));
            assertNull(tree.get(key(n)));
            assertStructure(tree);
        }
    }

    // ==================== 缓冲池 ====================

    /** 极小缓冲池（4 帧）强制持续淘汰：数据不能丢、结构保持正确、重开一致。 */
    @Test
    public void testSmallPoolEvictionCorrectness() throws IOException {
        Path path = temp.newFile("smallpool.dat").toPath();
        int n = 2000;
        try (VarBTree tree = VarBTree.create(path, 8192, 8, 4)) { // maxKeys=8, 帧数=4
            for (int i = 0; i < n; i++) {
                tree.put(key(i), val(i));
            }
            assertEquals(n, tree.size());
            for (int i = 0; i < n; i += 97) {
                assertArrayEquals(val(i), tree.get(key(i)));
            }
            assertStructure(tree);
            // 删除一部分再验证：i = 0, 199, ..., 共 ceil(n/199) 个
            int removed = (n + 198) / 199;
            for (int i = 0; i < n; i += 199) {
                assertNotNull(tree.remove(key(i)));
            }
            assertEquals(n - removed, tree.size());
            assertStructure(tree);
        }
        // 重开（同样小池）验证持久化
        try (VarBTree tree = VarBTree.open(path, 4)) {
            for (int i = 0; i < n; i++) {
                byte[] expect = (i % 199 == 0) ? null : val(i);
                assertByteEq(expect, tree.get(key(i)));
            }
            assertStructure(tree);
        }
    }

    /** P3 验收：全表扫描预热后再次扫描，若页数 ≤ 帧数则未命中数不增长（缓存全命中）。 */
    @Test
    public void testWarmScanMissCountStable() throws IOException {
        Path path = temp.newFile("warmtree.dat").toPath();
        int n = 500;
        try (VarBTree tree = VarBTree.create(path, 8192, 8, 128)) {
            for (int i = 0; i < n; i++) {
                tree.put(key(i), val(i));
            }
            // 第一次全量扫描（预热）
            for (VarBTree.Entry e : tree.scanAll()) {
                // no-op
            }
            long missesAfterWarm = tree.pool().misses();
            // 第二次全量扫描：页数 < 帧数，应全部命中
            long hitBefore = tree.pool().hits();
            for (VarBTree.Entry e : tree.scanAll()) {
                // no-op
            }
            assertEquals(missesAfterWarm, tree.pool().misses());
            assertTrue(tree.pool().hits() > hitBefore);
        }
    }

    // ==================== 非法输入 ====================

    @Test
    public void testMaxKeysValidation() throws IOException {
        Path p1 = temp.newFile("mk0.dat").toPath();
        try {
            VarBTree.create(p1, 8192, 0);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
        Path p2 = temp.newFile("mk1.dat").toPath();
        try {
            VarBTree.create(p2, 8192, 1);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
        Path p3 = temp.newFile("mk2.dat").toPath();
        try {
            VarBTree.create(p3, 8192, 1_000_000);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void testOversizedRecordRejected() throws IOException {
        Path path = temp.newFile("big.dat").toPath();
        try (VarBTree tree = VarBTree.create(path)) {
            byte[] big = new byte[9000];
            try {
                tree.put(new byte[]{1}, big);
                fail("expected IllegalArgumentException");
            } catch (IllegalArgumentException expected) {
            }
            assertTrue(tree.isEmpty());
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
            VarBTree.open(path);
            fail("expected IOException");
        } catch (IOException expected) {
        }
    }

    // ==================== 工具 ====================

    private static byte[] bytes(String s) {
        return s.getBytes(UTF8);
    }

    private static byte[] key(int n) {
        return ("k" + n).getBytes(UTF8);
    }

    private static byte[] val(int n) {
        return ("v" + n).getBytes(UTF8);
    }

    private static byte[] valueBytes(Random rnd) {
        return rndBytes(rnd, 8);
    }

    private static byte[] rndBytes(Random rnd, int len) {
        byte[] b = new byte[len];
        rnd.nextBytes(b);
        return b;
    }

    private static void assertByteEq(byte[] expected, byte[] actual) {
        if (expected == null || actual == null) {
            assertEquals(expected, actual);
        } else {
            assertArrayEquals(expected, actual);
        }
    }

    private static void assertByteEntryListEquals(List<Map.Entry<byte[], byte[]>> expected,
                                                  List<Map.Entry<byte[], byte[]>> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            Map.Entry<byte[], byte[]> e = expected.get(i);
            Map.Entry<byte[], byte[]> a = actual.get(i);
            assertArrayEquals(e.getKey(), a.getKey());
            assertArrayEquals(e.getValue(), a.getValue());
        }
    }

    private static void assertRangeEquals(VarBTree tree, TreeMap<byte[], byte[]> map,
                                          byte[] from, byte[] to) throws IOException {
        List<Map.Entry<byte[], byte[]>> expected = new ArrayList<>();
        if (from != null && to != null && KeyComparator.bytes().compare(from, to) <= 0) {
            expected = new ArrayList<>(map.subMap(from, to).entrySet());
        } else if (from == null && to == null) {
            expected = new ArrayList<>(map.entrySet());
        }
        List<Map.Entry<byte[], byte[]>> actual = new ArrayList<>();
        for (VarBTree.Entry e : tree.rangeScan(from, to)) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertByteEntryListEquals(expected, actual);
    }

    private static void assertEmptyCursor(VarBTree tree, byte[] from, byte[] to) throws IOException {
        assertFalse(tree.rangeScan(from, to).hasNext());
    }

    private static void assertEmptyCursorDescending(VarBTree tree, byte[] from, byte[] to) throws IOException {
        assertFalse(tree.rangeScanDescending(from, to).hasNext());
    }

    private static void assertFullScanEquals(VarBTree tree, TreeMap<byte[], byte[]> map) throws IOException {
        List<Map.Entry<byte[], byte[]>> expected = new ArrayList<>(map.entrySet());
        List<Map.Entry<byte[], byte[]>> actual = new ArrayList<>();
        for (VarBTree.Entry e : tree.scanAll()) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertByteEntryListEquals(expected, actual);
    }

    /** 期望范围键集（与 {@code [from, to)} 语义一致，desc=true 时降序）。按 entrySet 过滤，避免 NavigableMap API。 */
    private static List<Map.Entry<byte[], byte[]>> expectedRange(TreeMap<byte[], byte[]> map,
                                                                 byte[] from, byte[] to, boolean desc) {
        List<Map.Entry<byte[], byte[]>> out = new ArrayList<>();
        if (from != null && to != null && KeyComparator.bytes().compare(from, to) > 0) {
            return out;
        }
        for (Map.Entry<byte[], byte[]> e : map.entrySet()) {
            byte[] k = e.getKey();
            if (from != null && KeyComparator.bytes().compare(k, from) < 0) {
                continue;
            }
            if (to != null && KeyComparator.bytes().compare(k, to) >= 0) {
                continue;
            }
            out.add(new AbstractMap.SimpleEntry<>(k, e.getValue()));
        }
        if (desc) {
            java.util.Collections.reverse(out);
        }
        return out;
    }

    private static void assertRangeDescendingEquals(VarBTree tree, TreeMap<byte[], byte[]> map,
                                                    byte[] from, byte[] to) throws IOException {
        List<Map.Entry<byte[], byte[]>> expected = expectedRange(map, from, to, true);
        List<Map.Entry<byte[], byte[]>> actual = new ArrayList<>();
        for (VarBTree.Entry e : tree.rangeScanDescending(from, to)) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertByteEntryListEquals(expected, actual);
    }

    private static void assertDescendingScanEquals(VarBTree tree, TreeMap<byte[], byte[]> map) throws IOException {
        List<Map.Entry<byte[], byte[]>> expected = expectedRange(map, null, null, true);
        List<Map.Entry<byte[], byte[]>> actual = new ArrayList<>();
        for (VarBTree.Entry e : tree.scanAllDescending()) {
            actual.add(new AbstractMap.SimpleEntry<>(e.key(), e.value()));
        }
        assertByteEntryListEquals(expected, actual);
    }

    // ==================== 结构不变量 ====================

    private static VarNode readNode(VarBTree tree, long pageId) throws IOException {
        return tree.readNode(pageId);
    }

    private static void assertStructure(VarBTree tree) throws IOException {
        if (tree.isEmpty()) {
            assertEquals(0, tree.size());
            assertEquals(0, tree.height());
            return;
        }
        List<byte[]> allKeys = new ArrayList<>();
        List<Long> leafIds = new ArrayList<>();
        checkNode(tree, tree.rootPageId(), true, allKeys, leafIds);
        // 叶子双向链表：前一个.nextLeaf == 后一个，后一个.prevLeaf == 前一个，首/末 == -1
        for (int i = 0; i + 1 < leafIds.size(); i++) {
            VarNode a = readNode(tree, leafIds.get(i));
            assertEquals(leafIds.get(i + 1).longValue(), a.nextLeaf);
            VarNode b = readNode(tree, leafIds.get(i + 1));
            assertEquals(leafIds.get(i).longValue(), b.prevLeaf);
        }
        VarNode first = readNode(tree, leafIds.get(0));
        assertEquals(-1L, first.prevLeaf);
        VarNode last = readNode(tree, leafIds.get(leafIds.size() - 1));
        assertEquals(-1L, last.nextLeaf);
        // 叶子全局严格递增
        for (int i = 0; i + 1 < allKeys.size(); i++) {
            assertTrue(KeyComparator.bytes().compare(allKeys.get(i), allKeys.get(i + 1)) < 0);
        }
        // 总条目数与 size 一致
        assertEquals(tree.size(), allKeys.size());
    }

    private static void checkNode(VarBTree tree, long pageId, boolean isRoot,
                                  List<byte[]> allKeys, List<Long> leafIds) throws IOException {
        VarNode node = readNode(tree, pageId);
        int n = node.keys.size();
        assertTrue("node overflow count=" + n + " maxKeys=" + tree.maxKeys(), n <= tree.maxKeys());
        assertTrue("node byte overflow=" + VarNodeLayout.nodeBytes(node, tree.pageSize()),
                VarNodeLayout.nodeBytes(node, tree.pageSize()) <= tree.pageSize());
        if (isRoot) {
            assertTrue("root must be non-empty", n >= 1);
        }
        for (int i = 0; i + 1 < n; i++) {
            assertTrue(KeyComparator.bytes().compare(node.keys.get(i), node.keys.get(i + 1)) < 0);
        }
        if (node.leaf) {
            for (int i = 0; i < n; i++) {
                assertNotNull(node.values.get(i));
                allKeys.add(node.keys.get(i));
            }
            leafIds.add(pageId);
        } else {
            assertEquals(n + 1, node.children.size());
            for (int i = 0; i <= n; i++) {
                checkNode(tree, node.children.get(i), false, allKeys, leafIds);
            }
        }
    }
}
