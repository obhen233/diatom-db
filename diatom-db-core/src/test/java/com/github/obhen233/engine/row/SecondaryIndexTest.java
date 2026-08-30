package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.storage.btree.VarBTree;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * SecondaryIndex 单测：索引键编码、等值点查（含非唯一列多行）、NULL 不入索引、增删维护。
 */
public class SecondaryIndexTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    // ==================== 工具 ====================

    /** 两列行：col0 = id（主键）、col1 = 可空 city。 */
    private static Row row(long id, String city) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 2);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, city == null ? null : city.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static byte[] encodeRow(long id, String city) {
        return RowCodec.encodeRow(row(id, city));
    }

    private static byte[] cityBytes(String city) {
        return city.getBytes(StandardCharsets.UTF_8);
    }

    private static Set<Long> pkIds(List<PK> pks) {
        Set<Long> out = new HashSet<>();
        for (PK pk : pks) {
            out.add(ByteUtil.bytesToLong(pk.bytes()));
        }
        return out;
    }

    private SecondaryIndex newIndex(Path dir, int col) throws IOException {
        VarBTree tree = VarBTree.create(dir.resolve("ix.tree"));
        return new SecondaryIndex("ix", col, tree);
    }

    // ==================== 编码 ====================

    @Test
    public void testEncodeDecodeKey() throws IOException {
        byte[] col = cityBytes("beijing");
        byte[] pk = ByteUtil.longToBytes(42L);
        byte[] key = SecondaryIndex.encode(col, pk);

        // 布局：[int len][col][int len][pk]，小端
        int colLen = ByteUtil.bytesToInt(key, 0);
        assertEquals(col.length, colLen);
        byte[] colBack = Arrays.copyOfRange(key, 4, 4 + colLen);
        assertArrayEquals(col, colBack);
        int pkLen = ByteUtil.bytesToInt(key, 4 + colLen);
        assertEquals(pk.length, pkLen);
        byte[] pkBack = Arrays.copyOfRange(key, 4 + colLen + 4, 4 + colLen + 4 + pkLen);
        assertArrayEquals(pk, pkBack);
    }

    /** 同列值 + 不同主键 → 不同索引键（非唯一列不互相覆盖）。 */
    @Test
    public void testKeysUniqueByPk() throws IOException {
        byte[] col = cityBytes("beijing");
        byte[] k1 = SecondaryIndex.encode(col, ByteUtil.longToBytes(1));
        byte[] k2 = SecondaryIndex.encode(col, ByteUtil.longToBytes(2));
        assertFalse("不同主键的索引键必须不同", Arrays.equals(k1, k2));
    }

    // ==================== 点查 ====================

    @Test
    public void testLookupEmpty() throws IOException {
        SecondaryIndex ix = newIndex(temp.newFolder("empty").toPath(), 1);
        assertTrue(ix.lookup(cityBytes("beijing")).isEmpty());
    }

    @Test
    public void testAddLookupSingle() throws IOException {
        SecondaryIndex ix = newIndex(temp.newFolder("single").toPath(), 1);
        ix.add(new PK(ByteUtil.longToBytes(1)), encodeRow(1, "beijing"));
        assertEquals(new HashSet<>(Arrays.asList(1L)), pkIds(ix.lookup(cityBytes("beijing"))));
        assertTrue(ix.lookup(cityBytes("shanghai")).isEmpty());
    }

    /** 非唯一列：同值多行全部返回。 */
    @Test
    public void testAddLookupNonUnique() throws IOException {
        SecondaryIndex ix = newIndex(temp.newFolder("multi").toPath(), 1);
        ix.add(new PK(ByteUtil.longToBytes(1)), encodeRow(1, "beijing"));
        ix.add(new PK(ByteUtil.longToBytes(2)), encodeRow(2, "shanghai"));
        ix.add(new PK(ByteUtil.longToBytes(3)), encodeRow(3, "beijing"));
        assertEquals(new HashSet<>(Arrays.asList(1L, 3L)), pkIds(ix.lookup(cityBytes("beijing"))));
        assertEquals(new HashSet<>(Arrays.asList(2L)), pkIds(ix.lookup(cityBytes("shanghai"))));
    }

    /** NULL 列值不入索引（对齐 MySQL）。 */
    @Test
    public void testNullColumnNotIndexed() throws IOException {
        SecondaryIndex ix = newIndex(temp.newFolder("null").toPath(), 1);
        ix.add(new PK(ByteUtil.longToBytes(1)), encodeRow(1, null));
        ix.add(new PK(ByteUtil.longToBytes(2)), encodeRow(2, "beijing"));
        // NULL 没有索引项；等值点查只命中非 NULL 行（NULL 行 id=1 永不出现在结果）
        assertEquals(new HashSet<>(Arrays.asList(2L)), pkIds(ix.lookup(cityBytes("beijing"))));
        assertEquals(1, ix.tree().size()); // 仅一条非 NULL 索引项
    }

    @Test
    public void testRemove() throws IOException {
        SecondaryIndex ix = newIndex(temp.newFolder("remove").toPath(), 1);
        ix.add(new PK(ByteUtil.longToBytes(1)), encodeRow(1, "beijing"));
        ix.add(new PK(ByteUtil.longToBytes(3)), encodeRow(3, "beijing"));
        ix.remove(new PK(ByteUtil.longToBytes(1)), encodeRow(1, "beijing"));
        assertEquals(new HashSet<>(Arrays.asList(3L)), pkIds(ix.lookup(cityBytes("beijing"))));
    }
}
