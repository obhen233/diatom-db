package com.github.obhen233.storage.btree;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Comparator;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * 变长键值 B+ 树范围扫描游标：沿叶子双向链表（{@code prevLeaf}/{@code nextLeaf}）按键序遍历。
 * <p>
 * 范围语义与 {@code rangeScan(from, to)} 一致：键集 {@code [from, to)}（半开区间，{@code null} 无界），
 * 升序或降序返回。游标**停靠在当前条目上**（{@link #hasNext()} 即当前条目在范围内）：
 * <ul>
 *   <li>{@link #next()} 返回当前条目并沿扫描方向前进一步；{@link #prev()} 返回前一条目并回退。</li>
 *   <li>{@link #seekGE}/{@link #seekLE}/{@link #seekToFirst}/{@link #seekToLast} 做绝对定位（与扫描方向无关）。</li>
 * </ul>
 * 页读取经 {@link VarBTree#readNode(long)}（缓冲池取帧 → 解码 → 立即释放 pin），游标只持有
 * 脱钩的 {@link VarNode}，跨叶移动安全。创建后为只读快照（后续修改本树不保证一致性）；
 * 空树（root 为 null）直接判空。
 */
public final class VarBTreeCursor implements Iterator<VarBTree.Entry>, Iterable<VarBTree.Entry> {

    private final VarBTree tree;
    /** 键比较器（P14：复用树注入的比较器，保证扫描/查找与建树排序一致）。 */
    private final Comparator<byte[]> cmp;
    private final boolean desc;      // true = 降序（大→小）
    private final boolean hasFrom;
    private final byte[] from;
    private final boolean hasTo;
    private final byte[] to;
    private VarNode node;            // 当前条目所在节点（脱钩副本）；null = 无当前条目
    private int index;

    VarBTreeCursor(VarBTree tree, boolean desc, byte[] from, byte[] to) throws IOException {
        this.tree = tree;
        this.cmp = tree.comparator();
        this.desc = desc;
        this.from = from;
        this.hasFrom = from != null;
        this.to = to;
        this.hasTo = to != null;
        initPosition();
    }

    /** 初始定位到范围边界条目（升序=最小在界键，降序=最大在界键）；范围为空则无当前条目。 */
    private void initPosition() throws IOException {
        if (tree.rootPageId() < 0) {
            node = null;
            return;
        }
        if (desc) {
            if (hasTo) {
                // 定位到最后一个 key < to
                long lp = tree.findLeaf(to);
                node = tree.readNode(lp);
                index = lowerBound(node, to);
                if (index > 0) {
                    index--; // 本叶最后一个 < to
                } else {
                    long p = node.prevLeaf; // 本叶全部 >= to → 回退到上一叶最后一个
                    if (p < 0) {
                        node = null;
                        return;
                    }
                    node = tree.readNode(p);
                    index = node.keys.size() - 1;
                }
            } else {
                long lp = tree.rightmostLeaf();
                node = tree.readNode(lp);
                index = node.keys.size() - 1;
            }
        } else {
            if (hasFrom) {
                long lp = tree.findLeaf(from);
                node = tree.readNode(lp);
                index = lowerBound(node, from);
                while (index >= node.keys.size()) {
                    long p = node.nextLeaf;
                    if (p < 0) {
                        node = null;
                        return;
                    }
                    node = tree.readNode(p);
                    index = 0;
                }
            } else {
                long lp = tree.leftmostLeaf();
                node = tree.readNode(lp);
                index = 0;
            }
        }
        if (node != null && !inRange(node.keys.get(index))) {
            node = null;
        }
    }

    // ==================== 正向遍历（扫描方向） ====================

    @Override
    public boolean hasNext() {
        if (node == null) {
            return false;
        }
        return inRange(node.keys.get(index));
    }

    @Override
    public VarBTree.Entry next() {
        try {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            byte[] k = node.keys.get(index);
            byte[] v = node.values.get(index);
            step();
            return new VarBTree.Entry(k, v);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 沿扫描方向前进一步：升序 index++/nextLeaf，降序 index--/prevLeaf。 */
    private void step() throws IOException {
        if (desc) {
            index--;
            if (index < 0) {
                long p = node.prevLeaf;
                if (p < 0) {
                    node = null;
                    return;
                }
                node = tree.readNode(p);
                index = node.keys.size() - 1;
            }
        } else {
            index++;
            if (index >= node.keys.size()) {
                long p = node.nextLeaf;
                if (p < 0) {
                    node = null;
                    return;
                }
                node = tree.readNode(p);
                index = 0;
            }
        }
    }

    // ==================== 反向遍历（扫描起点方向） ====================

    /** 当前条目之前（扫描起点方向）是否存在在界条目。 */
    public boolean hasPrev() {
        try {
            if (node == null) {
                return false;
            }
            if (desc) {
                if (index + 1 < node.keys.size()) {
                    return inRange(node.keys.get(index + 1));
                }
                long p = node.nextLeaf;
                if (p < 0) {
                    return false;
                }
                VarNode n2 = tree.readNode(p);
                return n2.keys.size() > 0 && inRange(n2.keys.get(0));
            } else {
                if (index > 0) {
                    return inRange(node.keys.get(index - 1));
                }
                long p = node.prevLeaf;
                if (p < 0) {
                    return false;
                }
                VarNode n2 = tree.readNode(p);
                return n2.keys.size() > 0 && inRange(n2.keys.get(n2.keys.size() - 1));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 返回前一条目（扫描起点方向）并回退；无前一条目抛 {@link NoSuchElementException}。 */
    public VarBTree.Entry prev() {
        try {
            if (!hasPrev()) {
                throw new NoSuchElementException();
            }
            stepBackward();
            return new VarBTree.Entry(node.keys.get(index), node.values.get(index));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 向扫描起点方向回退一步（step 的逆）。 */
    private void stepBackward() throws IOException {
        if (desc) {
            index++;
            if (index >= node.keys.size()) {
                long p = node.nextLeaf;
                if (p < 0) {
                    node = null;
                    return;
                }
                node = tree.readNode(p);
                index = 0;
            }
        } else {
            index--;
            if (index < 0) {
                long p = node.prevLeaf;
                if (p < 0) {
                    node = null;
                    return;
                }
                node = tree.readNode(p);
                index = node.keys.size() - 1;
            }
        }
    }

    // ==================== 当前位置查看 ====================

    /** 当前条目键（游标停靠处，即下一个 {@link #next()} 将返回的键）；无当前条目返回 null。 */
    public byte[] peekKey() {
        return (node == null) ? null : node.keys.get(index);
    }

    /** 当前条目值；无当前条目返回 null。 */
    public byte[] peekValue() {
        return (node == null) ? null : node.values.get(index);
    }

    // ==================== 定位 ====================

    /** 定位到「第一个键 >= key 且在范围内」的条目；不存在则无当前条目（{@link #hasNext()} 为 false）。 */
    public void seekGE(byte[] key) throws IOException {
        if (tree.rootPageId() < 0) {
            node = null;
            return;
        }
        long lp = tree.findLeaf(key);
        node = tree.readNode(lp);
        index = lowerBound(node, key);
        while (index >= node.keys.size()) {
            long p = node.nextLeaf;
            if (p < 0) {
                node = null;
                return;
            }
            node = tree.readNode(p);
            index = 0;
        }
        if (!inRange(node.keys.get(index))) {
            node = null;
        }
    }

    /** 定位到「最后一个键 <= key 且在范围内」的条目；不存在则无当前条目。 */
    public void seekLE(byte[] key) throws IOException {
        if (tree.rootPageId() < 0) {
            node = null;
            return;
        }
        long lp = tree.findLeaf(key);
        node = tree.readNode(lp);
        index = lowerBound(node, key);
        if (index < node.keys.size() && cmp.compare(node.keys.get(index), key) == 0) {
            // 精确命中
        } else if (index > 0) {
            index--; // 本叶最后一个 < key（也是 <= key）
        } else {
            long p = node.prevLeaf; // 本叶全部 > key → 上一叶最后一个
            if (p < 0) {
                node = null;
                return;
            }
            node = tree.readNode(p);
            index = node.keys.size() - 1;
        }
        if (!inRange(node.keys.get(index))) {
            node = null;
        }
    }

    /** 定位到范围首条目（最小在界键）。 */
    public void seekToFirst() throws IOException {
        if (tree.rootPageId() < 0) {
            node = null;
            return;
        }
        if (hasFrom) {
            seekGE(from);
        } else {
            long lp = tree.leftmostLeaf();
            node = tree.readNode(lp);
            index = 0;
            if (!inRange(node.keys.get(index))) {
                node = null;
            }
        }
    }

    /** 定位到范围末条目（最大在界键）。 */
    public void seekToLast() throws IOException {
        if (tree.rootPageId() < 0) {
            node = null;
            return;
        }
        if (hasTo) {
            seekLE(to);
            // 上界为开区间 [.., to)：若恰好命中 to，回退到其前一条目
            if (node != null && cmp.compare(node.keys.get(index), to) == 0) {
                stepBackward();
            }
        } else {
            long lp = tree.rightmostLeaf();
            node = tree.readNode(lp);
            index = node.keys.size() - 1;
        }
        if (node != null && !inRange(node.keys.get(index))) {
            node = null;
        }
    }

    // ==================== 内部工具 ====================

    /** 当前条目键是否落在 [from, to) 范围内。 */
    private boolean inRange(byte[] k) {
        if (hasFrom && cmp.compare(k, from) < 0) {
            return false;
        }
        if (hasTo && cmp.compare(k, to) >= 0) {
            return false;
        }
        return true;
    }

    /** 下界：第一个 key >= 目标 的位置。 */
    private int lowerBound(VarNode node, byte[] key) {
        int lo = 0, hi = node.keys.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cmp.compare(node.keys.get(mid), key) < 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    @Override
    public void remove() {
        throw new UnsupportedOperationException();
    }

    @Override
    public Iterator<VarBTree.Entry> iterator() {
        return this;
    }
}
