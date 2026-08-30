package com.github.obhen233.storage.btree;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.storage.page.PageHeader;

/**
 * 变长键值 B+ 树节点页布局（槽目录 + 底部堆叠数据区），手写字节编解码。
 * <p>
 * 页布局（页大小 8192）：
 * <pre>
 *   [0, 24)   通用页头（PageHeader，页类型 = INDEX；本类序列化时自行初始化 DIAT 头）
 *   [24, 64)  节点头：
 *             magic(4) "VBND" | version(1) | flags(1,1=leaf) | count(2) | nextLeafPageId(8)
 *             | dataTop(2，数据区低水位) | leftChildPageId(8，仅内部节点，叶子为 -1)
 *             | prevLeafPageId(8，仅叶子，构成双向链表) | reserved(6)
 *   [64, ..)  槽目录：每槽 12 字节，按 i 递增
 *             叶子： keyOff(2) | keyLen(2) | valOff(2) | valLen(2) | pad(4)
 *             内部： keyOff(2) | keyLen(2) | rightChildPageId(8)
 *   [.., size) 数据区：自页底向上堆叠各条记录的字节，槽记录其偏移
 * </pre>
 * 与定长版不同，槽位数据区按「读-改-写」整体重写：{@link #deserialize} 解码为 {@link VarNode}，
 * 修改后 {@link #serialize} 重排，因此分裂/合并无需在字节数组上做搬移原语。
 * <p>
 * 分裂采用「字节平衡」边界扫描：在所有左右两半都能装入一页的边界里，选使两半键数最接近的；
 * 对路径约束（如父节点分隔键放不下）可通过 {@code maxPromotedLen} 收紧边界。若不存在合法边界
 * （单条记录超页的病态数据）则抛 {@link IllegalStateException}。
 */
final class VarNodeLayout {

    private VarNodeLayout() {
    }

    // ==================== 节点页常量 ====================

    /** 节点头起始偏移（紧跟通用页头）。 */
    static final int NODE_HDR_OFFSET = PageHeader.HEADER_SIZE; // 24
    /** 节点头大小（含 prevLeaf，v2 布局）。 */
    static final int NODE_HDR_SIZE = 40;
    /** 槽目录起始偏移。 */
    static final int SLOT_DIR_OFFSET = NODE_HDR_OFFSET + NODE_HDR_SIZE; // 64
    /** 槽位大小（叶子与内部均为 12 字节）。 */
    static final int SLOT_SIZE = 12;
    static final int MAGIC = 0x56424E44; // "VBND"
    static final int VERSION = 2;

    private static final int OFF_MAGIC = NODE_HDR_OFFSET;        // 24
    private static final int OFF_VERSION = OFF_MAGIC + 4;        // 28
    private static final int OFF_FLAGS = OFF_VERSION + 1;        // 29
    private static final int OFF_COUNT = OFF_FLAGS + 1;          // 30
    private static final int OFF_NEXT_LEAF = OFF_COUNT + 2;      // 32
    private static final int OFF_DATA_TOP = OFF_NEXT_LEAF + 8;   // 40
    private static final int OFF_LEFT_CHILD = OFF_DATA_TOP + 2;  // 42
    private static final int OFF_PREV_LEAF = OFF_LEFT_CHILD + 8; // 50

    /**
     * 节点页固定开销：通用页头（24）+ 节点头（40）= 槽目录起始偏移。
     * 所有「能否装进一页」的字节计算（nodeBytes/分裂边界/合并校验）都以它为基准。
     */
    static final int NODE_OVERHEAD = SLOT_DIR_OFFSET; // 64

    /** 槽目录容量上限：最多可容纳的键数（count 超此值即触发分裂）。 */
    static int maxKeys(int pageSize) {
        return (pageSize - SLOT_DIR_OFFSET) / SLOT_SIZE;
    }

    // ==================== 节点头 ====================

    /** 初始化节点页头（含通用页头 DIAT 与节点头），页其余区域随之覆写。 */
    static void initNodeHeader(byte[] data, boolean leaf, int pageSize) {
        PageHeader.init(data, PageHeader.PAGE_TYPE_INDEX);
        ByteUtil.writeInt(data, OFF_MAGIC, MAGIC);
        data[OFF_VERSION] = VERSION;
        data[OFF_FLAGS] = leaf ? (byte) 1 : 0;
        ByteUtil.writeShort(data, OFF_COUNT, (short) 0);
        ByteUtil.writeLong(data, OFF_NEXT_LEAF, -1L);
        ByteUtil.writeShort(data, OFF_DATA_TOP, (short) pageSize);
        ByteUtil.writeLong(data, OFF_LEFT_CHILD, -1L);
        ByteUtil.writeLong(data, OFF_PREV_LEAF, -1L);
    }

    static boolean isLeaf(byte[] data) {
        return data[OFF_FLAGS] == 1;
    }

    static int count(byte[] data) {
        return ByteUtil.bytesToShort(data, OFF_COUNT) & 0xFFFF;
    }

    static long nextLeaf(byte[] data) {
        return ByteUtil.bytesToLong(data, OFF_NEXT_LEAF);
    }

    static long prevLeaf(byte[] data) {
        return ByteUtil.bytesToLong(data, OFF_PREV_LEAF);
    }

    // ==================== 序列化 / 反序列化 ====================

    /**
     * 将节点整体序列化到页字节数组：槽目录从 56 递增、数据区自页底向上堆叠。
     * 序列化是自包含的（先初始化 DIAT 页头），可对任意已分配页号调用。
     */
    static void serialize(byte[] data, int pageSize, VarNode node) {
        initNodeHeader(data, node.leaf, pageSize);
        int n = node.keys.size();
        ByteUtil.writeShort(data, OFF_COUNT, (short) n);
        ByteUtil.writeLong(data, OFF_NEXT_LEAF, node.nextLeaf);
        ByteUtil.writeLong(data, OFF_PREV_LEAF, node.prevLeaf);
        if (!node.leaf) {
            ByteUtil.writeLong(data, OFF_LEFT_CHILD, node.children.get(0));
        }
        int top = pageSize;
        for (int i = n - 1; i >= 0; i--) {
            byte[] key = node.keys.get(i);
            top -= key.length;
            System.arraycopy(key, 0, data, top, key.length);
            int keyOff = top;
            int slot = SLOT_DIR_OFFSET + i * SLOT_SIZE;
            if (node.leaf) {
                byte[] val = node.values.get(i);
                top -= val.length;
                System.arraycopy(val, 0, data, top, val.length);
                ByteUtil.writeShort(data, slot, (short) keyOff);
                ByteUtil.writeShort(data, slot + 2, (short) key.length);
                ByteUtil.writeShort(data, slot + 4, (short) top);
                ByteUtil.writeShort(data, slot + 6, (short) val.length);
            } else {
                ByteUtil.writeShort(data, slot, (short) keyOff);
                ByteUtil.writeShort(data, slot + 2, (short) key.length);
                ByteUtil.writeLong(data, slot + 4, node.children.get(i + 1));
            }
        }
        ByteUtil.writeShort(data, OFF_DATA_TOP, (short) top);
    }

    /** 解码页字节为内存节点。内部节点 children[0] = 节点头 leftChild。 */
    static VarNode deserialize(byte[] data, int pageSize) {
        VarNode node = new VarNode();
        node.leaf = isLeaf(data);
        node.nextLeaf = nextLeaf(data);
        node.prevLeaf = prevLeaf(data);
        int n = count(data);
        for (int i = 0; i < n; i++) {
            int slot = SLOT_DIR_OFFSET + i * SLOT_SIZE;
            int keyOff = ByteUtil.bytesToShort(data, slot) & 0xFFFF;
            int keyLen = ByteUtil.bytesToShort(data, slot + 2) & 0xFFFF;
            byte[] key = new byte[keyLen];
            System.arraycopy(data, keyOff, key, 0, keyLen);
            node.keys.add(key);
            if (node.leaf) {
                int valOff = ByteUtil.bytesToShort(data, slot + 4) & 0xFFFF;
                int valLen = ByteUtil.bytesToShort(data, slot + 6) & 0xFFFF;
                byte[] val = new byte[valLen];
                System.arraycopy(data, valOff, val, 0, valLen);
                node.values.add(val);
            } else {
                node.children.add(ByteUtil.bytesToLong(data, slot + 4));
            }
        }
        if (!node.leaf) {
            node.children.add(0, ByteUtil.bytesToLong(data, OFF_LEFT_CHILD));
        }
        return node;
    }

    /** 节点落盘字节数（通用页头 + 节点头 + 槽目录 + 数据区）。 */
    static int nodeBytes(VarNode node, int pageSize) {
        int bytes = NODE_OVERHEAD + node.keys.size() * SLOT_SIZE;
        for (byte[] k : node.keys) {
            bytes += k.length;
        }
        if (node.leaf) {
            for (byte[] v : node.values) {
                bytes += v.length;
            }
        }
        return bytes;
    }

    // ==================== 分裂 ====================

    /** 分裂结果：左/右两个内存节点 + 上提分隔键。 */
    static final class SplitResult {
        final VarNode left;
        final VarNode right;
        final byte[] promoted;

        SplitResult(VarNode left, VarNode right, byte[] promoted) {
            this.left = left;
            this.right = right;
            this.promoted = promoted;
        }
    }

    /**
     * 叶子分裂：按字节平衡把 n 条记录切成左右两半，上提右半第一条键为分隔键。
     *
     * @param maxPromotedLen 上提键允许的最大字节数（父节点放不下时为收紧约束），-1 表示不限
     */
    static SplitResult splitLeaf(VarNode node, int pageSize, int maxPromotedLen) {
        int n = node.keys.size();
        int[] prefix = new int[n + 1];
        for (int i = 0; i < n; i++) {
            prefix[i + 1] = prefix[i] + node.keys.get(i).length + node.values.get(i).length;
        }
        int total = prefix[n];
        int best = -1;
        int bestScore = Integer.MAX_VALUE;
        for (int m = 1; m <= n - 1; m++) {
            int leftBytes = NODE_OVERHEAD + m * SLOT_SIZE + prefix[m];
            int rightBytes = NODE_OVERHEAD + (n - m) * SLOT_SIZE + (total - prefix[m]);
            int promotedLen = node.keys.get(m).length;
            if (leftBytes <= pageSize && rightBytes <= pageSize
                    && (maxPromotedLen < 0 || promotedLen <= maxPromotedLen)) {
                int score = Math.abs(2 * m - n);
                if (score < bestScore) {
                    bestScore = score;
                    best = m;
                }
            }
        }
        if (best < 0) {
            throw new IllegalStateException("No valid leaf split boundary for pageSize=" + pageSize);
        }
        VarNode left = new VarNode();
        left.leaf = true;
        VarNode right = new VarNode();
        right.leaf = true;
        for (int i = 0; i < best; i++) {
            left.keys.add(node.keys.get(i));
            left.values.add(node.values.get(i));
        }
        for (int i = best; i < n; i++) {
            right.keys.add(node.keys.get(i));
            right.values.add(node.values.get(i));
        }
        // 左半前驱与原叶相同；右半前驱 = 左页（页号未知，由调用方 VarBTree 回填）
        left.prevLeaf = node.prevLeaf;
        right.nextLeaf = node.nextLeaf;
        return new SplitResult(left, right, node.keys.get(best));
    }

    /**
     * 内部节点分裂：键 best 上提，左半含 children[0..best]、键 [0, best)，
     * 右半含 children[best+1..n]、键 (best, n)。
     */
    static SplitResult splitInternal(VarNode node, int pageSize, int maxPromotedLen) {
        int n = node.keys.size();
        int[] prefix = new int[n + 1];
        for (int i = 0; i < n; i++) {
            prefix[i + 1] = prefix[i] + node.keys.get(i).length;
        }
        int total = prefix[n];
        int best = -1;
        int bestScore = Integer.MAX_VALUE;
        for (int m = 1; m <= n - 2; m++) {
            int leftBytes = NODE_OVERHEAD + m * SLOT_SIZE + prefix[m];
            int rightBytes = NODE_OVERHEAD + (n - m - 1) * SLOT_SIZE + (total - prefix[m + 1]);
            int promotedLen = node.keys.get(m).length;
            if (leftBytes <= pageSize && rightBytes <= pageSize
                    && (maxPromotedLen < 0 || promotedLen <= maxPromotedLen)) {
                int score = Math.abs(2 * (m + 1) - (n + 1)); // 按孩子数平衡
                if (score < bestScore) {
                    bestScore = score;
                    best = m;
                }
            }
        }
        if (best < 0) {
            throw new IllegalStateException("No valid internal split boundary for pageSize=" + pageSize);
        }
        VarNode left = new VarNode();
        left.leaf = false;
        VarNode right = new VarNode();
        right.leaf = false;
        for (int i = 0; i < best; i++) {
            left.keys.add(node.keys.get(i));
            left.children.add(node.children.get(i));
        }
        left.children.add(node.children.get(best));
        right.children.add(node.children.get(best + 1)); // 右半最左孩子
        for (int i = best + 1; i < n; i++) {
            right.keys.add(node.keys.get(i));
            right.children.add(node.children.get(i + 1));
        }
        return new SplitResult(left, right, node.keys.get(best));
    }

    // ==================== 元数据页（page 0） ====================

    static final int META_MAGIC = 0x5642544D; // "VBTM"

    private static final int OFF_META_MAGIC = PageHeader.HEADER_SIZE; // 24
    private static final int OFF_META_MAXKEYS = OFF_META_MAGIC + 4;   // 28
    private static final int OFF_META_ROOT = OFF_META_MAXKEYS + 4;    // 32
    private static final int OFF_META_SIZE = OFF_META_ROOT + 8;       // 40
    // #31 D1 表结构 tag：记录该树数据所属的表结构（引擎编码 schema），供快照恢复识别实际 schema。
    private static final int OFF_META_TAG_LEN = OFF_META_SIZE + 8;    // 48
    private static final int OFF_META_TAG = OFF_META_TAG_LEN + 4;     // 52

    static void initMetaHeader(byte[] data, int maxKeys) {
        PageHeader.init(data, PageHeader.PAGE_TYPE_TABLE);
        ByteUtil.writeInt(data, OFF_META_MAGIC, META_MAGIC);
        ByteUtil.writeInt(data, OFF_META_MAXKEYS, maxKeys);
        ByteUtil.writeLong(data, OFF_META_ROOT, -1L);
        ByteUtil.writeLong(data, OFF_META_SIZE, 0L);
        ByteUtil.writeInt(data, OFF_META_TAG_LEN, 0); // 旧文件无 tag 段：len=0 → tag() 返回 null
    }

    static boolean isMetaValid(byte[] data) {
        return ByteUtil.bytesToInt(data, OFF_META_MAGIC) == META_MAGIC;
    }

    static int metaMaxKeys(byte[] data) {
        return ByteUtil.bytesToInt(data, OFF_META_MAXKEYS);
    }

    static long metaRoot(byte[] data) {
        return ByteUtil.bytesToLong(data, OFF_META_ROOT);
    }

    static long metaSize(byte[] data) {
        return ByteUtil.bytesToLong(data, OFF_META_SIZE);
    }

    static void setMetaRoot(byte[] data, long rootPageId) {
        ByteUtil.writeLong(data, OFF_META_ROOT, rootPageId);
    }

    static void setMetaSize(byte[] data, long size) {
        ByteUtil.writeLong(data, OFF_META_SIZE, size);
    }

    // ---- #31 D1 表结构 tag ----

    /** 读 tag 字节长度；0 或越界表示无 tag（旧文件）。 */
    static int metaTagLen(byte[] data) {
        return ByteUtil.bytesToInt(data, OFF_META_TAG_LEN);
    }

    /** 读 tag（元数据页内拷贝）；无 tag/越界返回 null。 */
    static byte[] metaTag(byte[] data) {
        int len = metaTagLen(data);
        if (len <= 0 || len > data.length - OFF_META_TAG) {
            return null;
        }
        byte[] tag = new byte[len];
        System.arraycopy(data, OFF_META_TAG, tag, 0, len);
        return tag;
    }

    /** 写 tag（tag 为 null 时清空 len=0）。 */
    static void setMetaTag(byte[] data, byte[] tag) {
        if (tag == null) {
            ByteUtil.writeInt(data, OFF_META_TAG_LEN, 0);
            return;
        }
        ByteUtil.writeInt(data, OFF_META_TAG_LEN, tag.length);
        System.arraycopy(tag, 0, data, OFF_META_TAG, tag.length);
    }
}
