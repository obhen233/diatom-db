package com.github.obhen233.storage.btree;

import java.util.Comparator;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * B+ 树范围扫描迭代器：[from, to) 半开区间，按键升序沿叶子链表遍历。
 * <p>
 * 实现 {@link java.util.Iterator}；创建后为只读快照（后续修改本树不保证一致性）。
 */
public final class BTreeCursor<K, V> implements Iterator<BTree.Entry<K, V>>, Iterable<BTree.Entry<K, V>> {

    private final Comparator<K> cmp;
    /** 上界（不含）；null 表示无上界。 */
    private final K to;
    private BTreeNode<K, V> leaf;
    private int index;

    BTreeCursor(BTreeNode<K, V> leaf, int index, K to, Comparator<K> cmp) {
        this.leaf = leaf;
        this.index = index;
        this.to = to;
        this.cmp = cmp;
    }

    @Override
    public boolean hasNext() {
        return leaf != null && index < leaf.count
                && (to == null || cmp.compare(leaf.keyAt(index), to) < 0);
    }

    @Override
    public BTree.Entry<K, V> next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        BTree.Entry<K, V> e = new BTree.Entry<>(leaf.keyAt(index), leaf.valueAt(index));
        index++;
        if (index == leaf.count) {
            leaf = leaf.next;
            index = 0;
        }
        return e;
    }

    @Override
    public void remove() {
        throw new UnsupportedOperationException();
    }

    @Override
    public Iterator<BTree.Entry<K, V>> iterator() {
        return this;
    }
}
