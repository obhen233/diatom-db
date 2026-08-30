package com.github.obhen233.storage.btree;

import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * 磁盘 B+ 树范围扫描迭代器：[from, to) 半开区间，沿叶子链表（nextLeaf）按键升序遍历。
 * <p>
 * 实现 {@link java.util.Iterator} + {@link java.util.Iterable}（for-each 可用）。
 * 创建后为只读快照（后续修改本树不保证一致性）；页读取的 {@link IOException} 包装为
 * {@link UncheckedIOException}，满足 Iterator 签名约束。
 */
public final class DiskBTreeCursor implements Iterator<DiskBTree.Entry>, Iterable<DiskBTree.Entry> {

    private final PageManager pm;
    private final int pageSize;
    private final boolean hasTo;
    private final long to;
    private Page leaf;
    private int index;

    DiskBTreeCursor(PageManager pm, Page leaf, int index, boolean hasTo, long to) {
        this.pm = pm;
        this.pageSize = pm.pageSize();
        this.leaf = leaf;
        this.index = index;
        this.hasTo = hasTo;
        this.to = to;
    }

    @Override
    public boolean hasNext() {
        try {
            while (true) {
                if (leaf == null) {
                    return false;
                }
                byte[] d = leaf.data();
                int n = BTreePageLayout.count(d);
                if (index < n) {
                    long k = BTreePageLayout.keyAt(d, pageSize, index);
                    if (hasTo && k >= to) {
                        return false;
                    }
                    return true;
                }
                // 当前叶耗尽：沿 nextLeaf 前进
                long next = BTreePageLayout.nextLeaf(d);
                if (next < 0) {
                    leaf = null;
                    return false;
                }
                leaf = pm.readPage(next);
                index = 0;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public DiskBTree.Entry next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        byte[] d = leaf.data();
        long k = BTreePageLayout.keyAt(d, pageSize, index);
        long v = BTreePageLayout.valueAt(d, pageSize, index);
        index++;
        return new DiskBTree.Entry(k, v);
    }

    @Override
    public void remove() {
        throw new UnsupportedOperationException();
    }

    @Override
    public Iterator<DiskBTree.Entry> iterator() {
        return this;
    }
}
