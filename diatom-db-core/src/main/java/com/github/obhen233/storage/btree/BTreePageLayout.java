package com.github.obhen233.storage.btree;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.storage.page.PageHeader;

/**
 * B+ 树节点页布局与序列化（手写字节编解码，无 Java 序列化）。
 * <p>
 * 本阶段为定长 8 字节键 + 8 字节值（对应 rowid 索引）。页布局（页大小 8192）：
 * <pre>
 *   [0, 24)  通用页头（PageHeader，页类型 = INDEX）
 *   [24, 48) 节点头：
 *             magic(4) "DBTN" | version(1) | flags(1,1=leaf) | count(2) | nextLeafPageId(8) | reserved(8)
 *   [48, ..) 槽位（键区容量 = layoutOrder+1，容纳分裂期间 count+1 的临时上溢）：
 *             叶子：  key_i(8) 区 + value_i(8) 区
 *             内部：  key_i(8) 区 + childPageId_i(8) 区（孩子数 = 键数 + 1）
 * </pre>
 * 元数据页（page 0）存放树根页号、条目数与阶数，支撑跨重开存活。
 */
public final class BTreePageLayout {

    private BTreePageLayout() {
    }

    // ==================== 节点页常量 ====================

    /** 节点头起始偏移（紧跟通用页头）。 */
    static final int NODE_HDR_OFFSET = PageHeader.HEADER_SIZE; // 24
    /** 节点头大小。 */
    static final int NODE_HDR_SIZE = 24;
    /** 槽位数据起始偏移。 */
    static final int DATA_OFFSET = NODE_HDR_OFFSET + NODE_HDR_SIZE; // 48
    static final int MAGIC = 0x4442544E; // "DBTN"
    static final int VERSION = 1;
    static final int SLOT = 8;

    private static final int OFF_MAGIC = NODE_HDR_OFFSET;      // 24
    private static final int OFF_VERSION = OFF_MAGIC + 4;      // 28
    private static final int OFF_FLAGS = OFF_VERSION + 1;      // 29
    private static final int OFF_COUNT = OFF_FLAGS + 1;        // 30
    private static final int OFF_NEXT_LEAF = OFF_COUNT + 2;    // 32

    /**
     * 物理布局容量：页内最多可容纳的键数（分裂期间 count+1 的临时上溢也需容纳）。
     * <p>
     * 键区须留 layoutOrder+1 槽、叶子值区/内部孩子区同样按临时上溢扩容。最紧约束为内部节点
     * （order+1 键 + order+2 孩子）：48 + (L+1)*8 + (L+2)*8 ≤ pageSize → L ≤ (pageSize-72)/16。
     */
    static int layoutOrder(int pageSize) {
        return (pageSize - DATA_OFFSET - 24) / (2 * SLOT);
    }

    // ==================== 节点头 ====================

    static void initNodeHeader(byte[] data, boolean leaf, int pageSize) {
        PageHeader.writePageType(data, PageHeader.PAGE_TYPE_INDEX);
        ByteUtil.writeInt(data, OFF_MAGIC, MAGIC);
        data[OFF_VERSION] = VERSION;
        data[OFF_FLAGS] = leaf ? (byte) 1 : 0;
        ByteUtil.writeShort(data, OFF_COUNT, (short) 0);
        ByteUtil.writeLong(data, OFF_NEXT_LEAF, -1L);
    }

    static boolean isLeaf(byte[] data) {
        return data[OFF_FLAGS] == 1;
    }

    static int count(byte[] data) {
        return ByteUtil.bytesToShort(data, OFF_COUNT) & 0xFFFF;
    }

    static void setCount(byte[] data, int n) {
        ByteUtil.writeShort(data, OFF_COUNT, (short) n);
    }

    static long nextLeaf(byte[] data) {
        return ByteUtil.bytesToLong(data, OFF_NEXT_LEAF);
    }

    static void setNextLeaf(byte[] data, long pageId) {
        ByteUtil.writeLong(data, OFF_NEXT_LEAF, pageId);
    }

    // ==================== 槽位偏移与读写 ====================

    static int keyOffset(int pageSize, int i) {
        return DATA_OFFSET + i * SLOT;
    }

    /**
     * 值区起始 = 键区之后（键区容量 layoutOrder+1 槽）。
     * 注意：若键区只留 layoutOrder 槽，第 layoutOrder 个键（分裂临时上溢）会覆盖值槽 0。
     */
    static int valueOffset(int pageSize, int i) {
        return DATA_OFFSET + (layoutOrder(pageSize) + 1) * SLOT + i * SLOT;
    }

    static int childOffset(int pageSize, int i) {
        return DATA_OFFSET + (layoutOrder(pageSize) + 1) * SLOT + i * SLOT;
    }

    static long keyAt(byte[] data, int pageSize, int i) {
        return ByteUtil.bytesToLong(data, keyOffset(pageSize, i));
    }

    static void setKeyAt(byte[] data, int pageSize, int i, long key) {
        ByteUtil.writeLong(data, keyOffset(pageSize, i), key);
    }

    static long valueAt(byte[] data, int pageSize, int i) {
        return ByteUtil.bytesToLong(data, valueOffset(pageSize, i));
    }

    static void setValueAt(byte[] data, int pageSize, int i, long value) {
        ByteUtil.writeLong(data, valueOffset(pageSize, i), value);
    }

    static long childAt(byte[] data, int pageSize, int i) {
        return ByteUtil.bytesToLong(data, childOffset(pageSize, i));
    }

    static void setChildAt(byte[] data, int pageSize, int i, long childPageId) {
        ByteUtil.writeLong(data, childOffset(pageSize, i), childPageId);
    }

    // ==================== 节点修改（数组移位） ====================

    /** 叶子：位置 i 插入 (key, value)。 */
    static void insertKeyValue(byte[] data, int pageSize, int i, long key, long value) {
        int n = count(data);
        System.arraycopy(data, keyOffset(pageSize, i), data, keyOffset(pageSize, i) + SLOT, (n - i) * SLOT);
        System.arraycopy(data, valueOffset(pageSize, i), data, valueOffset(pageSize, i) + SLOT, (n - i) * SLOT);
        setKeyAt(data, pageSize, i, key);
        setValueAt(data, pageSize, i, value);
        setCount(data, n + 1);
    }

    /** 内部：插入键 key 与孩子 childPageId（吸收分裂时 childIndex=keyIndex+1，借键时相同）。 */
    static void insertKeyChild(byte[] data, int pageSize, int keyIndex, int childIndex, long key, long childPageId) {
        int n = count(data);
        System.arraycopy(data, keyOffset(pageSize, keyIndex), data, keyOffset(pageSize, keyIndex) + SLOT, (n - keyIndex) * SLOT);
        System.arraycopy(data, childOffset(pageSize, childIndex), data, childOffset(pageSize, childIndex) + SLOT, (n + 1 - childIndex) * SLOT);
        setKeyAt(data, pageSize, keyIndex, key);
        setChildAt(data, pageSize, childIndex, childPageId);
        setCount(data, n + 1);
    }

    /** 叶子：移除位置 i 的 (key, value)。 */
    static void removeKeyValue(byte[] data, int pageSize, int i) {
        int n = count(data);
        System.arraycopy(data, keyOffset(pageSize, i) + SLOT, data, keyOffset(pageSize, i), (n - i - 1) * SLOT);
        System.arraycopy(data, valueOffset(pageSize, i) + SLOT, data, valueOffset(pageSize, i), (n - i - 1) * SLOT);
        setCount(data, n - 1);
    }

    /** 内部：移除位置 keyIndex 的键与位置 childIndex 的孩子。 */
    static void removeInternal(byte[] data, int pageSize, int keyIndex, int childIndex) {
        int n = count(data);
        System.arraycopy(data, keyOffset(pageSize, keyIndex) + SLOT, data, keyOffset(pageSize, keyIndex), (n - keyIndex - 1) * SLOT);
        System.arraycopy(data, childOffset(pageSize, childIndex) + SLOT, data, childOffset(pageSize, childIndex), (n + 1 - childIndex - 1) * SLOT);
        setCount(data, n - 1);
    }

    /** 叶子：末尾追加。 */
    static void appendKeyValue(byte[] data, int pageSize, long key, long value) {
        int n = count(data);
        setKeyAt(data, pageSize, n, key);
        setValueAt(data, pageSize, n, value);
        setCount(data, n + 1);
    }

    /** 内部：末尾追加键与孩子。 */
    static void appendKeyChild(byte[] data, int pageSize, long key, long childPageId) {
        int n = count(data);
        setKeyAt(data, pageSize, n, key);
        setChildAt(data, pageSize, n + 1, childPageId);
        setCount(data, n + 1);
    }

    // ==================== 元数据页（page 0） ====================

    static final int META_MAGIC = 0x42544D54; // "BTMT"

    private static final int OFF_META_MAGIC = PageHeader.HEADER_SIZE; // 24
    private static final int OFF_META_ORDER = OFF_META_MAGIC + 4;     // 28
    private static final int OFF_META_ROOT = OFF_META_ORDER + 4;      // 32
    private static final int OFF_META_SIZE = OFF_META_ROOT + 8;       // 40

    static void initMetaHeader(byte[] data, int order) {
        PageHeader.writePageType(data, PageHeader.PAGE_TYPE_TABLE);
        ByteUtil.writeInt(data, OFF_META_MAGIC, META_MAGIC);
        ByteUtil.writeInt(data, OFF_META_ORDER, order);
        ByteUtil.writeLong(data, OFF_META_ROOT, -1L);
        ByteUtil.writeLong(data, OFF_META_SIZE, 0L);
    }

    static boolean isMetaValid(byte[] data) {
        return ByteUtil.bytesToInt(data, OFF_META_MAGIC) == META_MAGIC;
    }

    static int metaOrder(byte[] data) {
        return ByteUtil.bytesToInt(data, OFF_META_ORDER);
    }

    static long metaRoot(byte[] data) {
        return ByteUtil.bytesToLong(data, OFF_META_ROOT);
    }

    static long metaSize(byte[] data) {
        return ByteUtil.bytesToLong(data, OFF_META_SIZE);
    }

    static void setMetaOrder(byte[] data, int order) {
        ByteUtil.writeInt(data, OFF_META_ORDER, order);
    }

    static void setMetaRoot(byte[] data, long rootPageId) {
        ByteUtil.writeLong(data, OFF_META_ROOT, rootPageId);
    }

    static void setMetaSize(byte[] data, long size) {
        ByteUtil.writeLong(data, OFF_META_SIZE, size);
    }
}
