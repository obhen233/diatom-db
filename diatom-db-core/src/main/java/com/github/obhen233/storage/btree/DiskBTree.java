package com.github.obhen233.storage.btree;

import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageManager;

import java.io.IOException;
import java.nio.file.Path;

/**
 * B+ 树（磁盘版）：固定 8 字节 long 键/值，一节点一页，元数据页（page 0）持久化树状态。
 * <p>
 * 与内存版 {@link BTree} 的算法一致（分裂/借位/合并、最小键传播），但节点表现为页：
 * <ul>
 *   <li>键/值/孩子均为 8 字节 long（对应 rowid 索引阶段），排序自然按 long。</li>
 *   <li>每个节点占一页（页类型 {@code PAGE_TYPE_INDEX}），槽位由 {@link BTreePageLayout} 编解码。</li>
 *   <li>页 0 为元数据页（{@code PAGE_TYPE_TABLE}），存放 {@code order}/{@code rootPageId}/{@code size}，
 *       保证重开后仍用相同阶数（阶数错误会导致分裂/合并阈值错乱）。</li>
 *   <li>根变化时立即写元数据；{@code size} 仅内存维护、{@link #flush()}/{@link #close()} 时落盘。</li>
 *   <li>本阶段无缓冲池，每次访问直接读写页（P3 再做缓冲池）。单线程使用。</li>
 * </ul>
 */
public final class DiskBTree implements AutoCloseable {

    private final PageManager pm;
    private final int pageSize;
    private final int order;      // 节点最大键数
    private final int minKeys;    // 非根节点最小键数 = order/2
    private long rootPageId = -1; // -1 表示空树
    private long size;
    private Page metaPage;        // 页 0，惰性读取后缓存

    // ==================== 构造 / 工厂 ====================

    private DiskBTree(PageManager pm, int order) {
        this.pm = pm;
        this.pageSize = pm.pageSize();
        this.order = order;
        this.minKeys = order / 2;
    }

    private DiskBTree(PageManager pm, int order, Page metaPage) throws IOException {
        this(pm, order);
        this.metaPage = metaPage;
        this.rootPageId = BTreePageLayout.metaRoot(metaPage.data());
        this.size = BTreePageLayout.metaSize(metaPage.data());
    }

    /** 新建：默认页大小 8192，阶数取物理布局上限。 */
    public static DiskBTree create(Path path) throws IOException {
        return create(path, PageManager.DEFAULT_PAGE_SIZE);
    }

    /** 新建：指定页大小，阶数取物理布局上限。 */
    public static DiskBTree create(Path path, int pageSize) throws IOException {
        return create(path, pageSize, BTreePageLayout.layoutOrder(pageSize));
    }

    /** 新建：指定页大小与阶数（阶数受物理布局约束）。 */
    public static DiskBTree create(Path path, int pageSize, int order) throws IOException {
        if (order < 2 || order > BTreePageLayout.layoutOrder(pageSize)) {
            throw new IllegalArgumentException("order out of range [2, " + BTreePageLayout.layoutOrder(pageSize)
                    + "] for pageSize=" + pageSize + ", got " + order);
        }
        PageManager pm = PageManager.create(path, pageSize);
        DiskBTree tree = new DiskBTree(pm, order);
        try {
            tree.initMeta();
        } catch (IOException e) {
            pm.close();
            throw e;
        }
        return tree;
    }

    /** 打开已有文件；从元数据页读取阶数/根/条目数。 */
    public static DiskBTree open(Path path) throws IOException {
        PageManager pm = PageManager.open(path);
        try {
            Page meta = pm.readPage(0);
            if (!BTreePageLayout.isMetaValid(meta.data())) {
                throw new IOException("Not a btree data file: " + path);
            }
            int order = BTreePageLayout.metaOrder(meta.data());
            if (order < 2 || order > BTreePageLayout.layoutOrder(pm.pageSize())) {
                throw new IOException("Invalid persisted btree order=" + order + ", pageSize=" + pm.pageSize()
                        + " (" + path + ")");
            }
            return new DiskBTree(pm, order, meta);
        } catch (IOException e) {
            pm.close();
            throw e;
        }
    }

    /** 初始化页 0 元数据并落盘。 */
    private void initMeta() throws IOException {
        metaPage = pm.allocatePage();
        BTreePageLayout.initMetaHeader(metaPage.data(), order);
        pm.writePage(metaPage);
    }

    // ==================== 查询 ====================

    /** 等值查询；未命中返回 null（值可为任意 long，以 null 区分未命中）。 */
    public Long get(long key) throws IOException {
        if (rootPageId < 0) {
            return null;
        }
        long leafPageId = findLeaf(key);
        Page leaf = pm.readPage(leafPageId);
        int i = lowerBound(leaf, key);
        if (i < BTreePageLayout.count(leaf.data()) && BTreePageLayout.keyAt(leaf.data(), pageSize, i) == key) {
            return BTreePageLayout.valueAt(leaf.data(), pageSize, i);
        }
        return null;
    }

    public boolean containsKey(long key) throws IOException {
        return get(key) != null;
    }

    // ==================== 插入 ====================

    /** 插入或覆盖；返回旧值（若原先存在），否则 null。 */
    public Long put(long key, long value) throws IOException {
        if (rootPageId < 0) {
            Page root = pm.allocatePage();
            BTreePageLayout.initNodeHeader(root.data(), true, pageSize);
            BTreePageLayout.appendKeyValue(root.data(), pageSize, key, value);
            pm.writePage(root);
            rootPageId = root.pageId();
            size = 1;
            writeMeta();
            return null;
        }
        InsState state = new InsState();
        insertRec(rootPageId, key, value, state);
        if (state.split != null) {
            // 根节点分裂：上提分隔键，新建根
            Split s = state.split;
            Page newRoot = pm.allocatePage();
            BTreePageLayout.initNodeHeader(newRoot.data(), false, pageSize);
            BTreePageLayout.appendKeyChild(newRoot.data(), pageSize, s.key, s.rightPageId);
            BTreePageLayout.setChildAt(newRoot.data(), pageSize, 0, rootPageId);
            pm.writePage(newRoot);
            rootPageId = newRoot.pageId();
            writeMeta();
        }
        if (state.inserted) {
            size++;
        }
        return state.oldValue;
    }

    /** 递归插入；可能沿路径向上分裂，分裂结果暂存于 state.split 由父级吸收。 */
    private void insertRec(long pageId, long key, long value, InsState state) throws IOException {
        Page node = pm.readPage(pageId);
        byte[] d = node.data();
        if (BTreePageLayout.isLeaf(d)) {
            int i = lowerBound(node, key);
            if (i < BTreePageLayout.count(d) && BTreePageLayout.keyAt(d, pageSize, i) == key) {
                // 覆盖
                state.oldValue = BTreePageLayout.valueAt(d, pageSize, i);
                BTreePageLayout.setValueAt(d, pageSize, i, value);
                pm.writePage(node);
                return;
            }
            BTreePageLayout.insertKeyValue(d, pageSize, i, key, value);
            state.inserted = true;
            if (BTreePageLayout.count(d) > order) {
                state.split = splitLeaf(node);
            } else {
                pm.writePage(node);
            }
            return;
        }
        int i = upperBound(node, key);
        insertRec(BTreePageLayout.childAt(d, pageSize, i), key, value, state);
        if (state.split != null) {
            // 吸收子节点分裂：在 i 后插入上提键与新右孩子
            Split s = state.split;
            BTreePageLayout.insertKeyChild(d, pageSize, i, i + 1, s.key, s.rightPageId);
            state.split = null;
            if (BTreePageLayout.count(d) > order) {
                state.split = splitInternal(node);
            } else {
                pm.writePage(node);
            }
        }
    }

    /** 叶子分裂：对半切分，右半最小键上提为分隔键（保留在右叶）。 */
    private Split splitLeaf(Page leftPage) throws IOException {
        int leftCount = (order + 1) / 2;
        byte[] ld = leftPage.data();
        int rightCount = BTreePageLayout.count(ld) - leftCount;

        Page rightPage = pm.allocatePage();
        byte[] rd = rightPage.data();
        BTreePageLayout.initNodeHeader(rd, true, pageSize);
        for (int i = 0; i < rightCount; i++) {
            BTreePageLayout.setKeyAt(rd, pageSize, i, BTreePageLayout.keyAt(ld, pageSize, leftCount + i));
            BTreePageLayout.setValueAt(rd, pageSize, i, BTreePageLayout.valueAt(ld, pageSize, leftCount + i));
        }
        BTreePageLayout.setCount(rd, rightCount);
        BTreePageLayout.setNextLeaf(rd, BTreePageLayout.nextLeaf(ld));
        BTreePageLayout.setNextLeaf(ld, rightPage.pageId());
        BTreePageLayout.setCount(ld, leftCount);

        pm.writePage(leftPage);
        pm.writePage(rightPage);
        return new Split(BTreePageLayout.keyAt(rd, pageSize, 0), rightPage.pageId());
    }

    /** 内部节点分裂：中间键上提，左右各留一半键与孩子。 */
    private Split splitInternal(Page leftPage) throws IOException {
        int mid = order / 2;
        byte[] ld = leftPage.data();
        long promoted = BTreePageLayout.keyAt(ld, pageSize, mid);
        int rightCount = BTreePageLayout.count(ld) - mid - 1;

        Page rightPage = pm.allocatePage();
        byte[] rd = rightPage.data();
        BTreePageLayout.initNodeHeader(rd, false, pageSize);
        for (int i = 0; i < rightCount; i++) {
            BTreePageLayout.setKeyAt(rd, pageSize, i, BTreePageLayout.keyAt(ld, pageSize, mid + 1 + i));
        }
        for (int i = 0; i <= rightCount; i++) {
            BTreePageLayout.setChildAt(rd, pageSize, i, BTreePageLayout.childAt(ld, pageSize, mid + 1 + i));
        }
        BTreePageLayout.setCount(rd, rightCount);
        BTreePageLayout.setCount(ld, mid);

        pm.writePage(leftPage);
        pm.writePage(rightPage);
        return new Split(promoted, rightPage.pageId());
    }

    // ==================== 删除 ====================

    /** 删除键；返回被删除的值（若存在），否则 null。 */
    public Long remove(long key) throws IOException {
        if (rootPageId < 0) {
            return null;
        }
        RemState state = new RemState();
        deleteRec(rootPageId, key, state);
        if (!state.removed) {
            return null;
        }
        size--;
        // 根收缩：空根被释放，内部空根用唯一孩子接管
        Page root = pm.readPage(rootPageId);
        if (BTreePageLayout.count(root.data()) == 0) {
            long newRoot = -1;
            if (!BTreePageLayout.isLeaf(root.data())) {
                newRoot = BTreePageLayout.childAt(root.data(), pageSize, 0);
            }
            pm.freePage(rootPageId);
            rootPageId = newRoot;
            writeMeta();
        }
        return state.old;
    }

    /**
     * 递归删除，返回子树的新最小键（若因删除而变化），否则 null。
     * <p>最小键沿路径上传播，供父节点维护分隔键（B+ 树分隔键 = 右子树最小键）。
     */
    private Long deleteRec(long pageId, long key, RemState state) throws IOException {
        Page node = pm.readPage(pageId);
        byte[] d = node.data();
        if (BTreePageLayout.isLeaf(d)) {
            int i = lowerBound(node, key);
            if (i < BTreePageLayout.count(d) && BTreePageLayout.keyAt(d, pageSize, i) == key) {
                state.removed = true;
                state.old = BTreePageLayout.valueAt(d, pageSize, i);
                boolean wasMin = i == 0;
                BTreePageLayout.removeKeyValue(d, pageSize, i);
                pm.writePage(node);
                return wasMin && BTreePageLayout.count(d) > 0 ? BTreePageLayout.keyAt(d, pageSize, 0) : null;
            }
            return null;
        }
        int i = upperBound(node, key);
        Long childNewMin = deleteRec(BTreePageLayout.childAt(d, pageSize, i), key, state);
        if (!state.removed) {
            return null;
        }
        if (childNewMin != null && i > 0) {
            BTreePageLayout.setKeyAt(d, pageSize, i - 1, childNewMin);
        }
        Page child = pm.readPage(BTreePageLayout.childAt(d, pageSize, i));
        if (BTreePageLayout.count(child.data()) < minKeys) {
            rebalance(node, i, child);
        } else {
            pm.writePage(node);
        }
        if (childNewMin != null && i == 0) {
            return childNewMin;
        }
        return null;
    }

    /** 孩子下溢处理：先向兄弟借位，否则合并；借位/合并自行维护分隔键。 */
    private void rebalance(Page node, int i, Page child) throws IOException {
        byte[] nd = node.data();
        long leftPageId = i > 0 ? BTreePageLayout.childAt(nd, pageSize, i - 1) : -1;
        long rightPageId = i < BTreePageLayout.count(nd) ? BTreePageLayout.childAt(nd, pageSize, i + 1) : -1;
        if (leftPageId >= 0) {
            Page left = pm.readPage(leftPageId);
            if (BTreePageLayout.count(left.data()) > minKeys) {
                borrowFromLeft(node, i, left, child);
                return;
            }
        }
        if (rightPageId >= 0) {
            Page right = pm.readPage(rightPageId);
            if (BTreePageLayout.count(right.data()) > minKeys) {
                borrowFromRight(node, i, child, right);
                return;
            }
        }
        if (leftPageId >= 0) {
            mergeIntoLeft(node, i, pm.readPage(leftPageId), child);
        } else {
            mergeIntoRight(node, i, child, pm.readPage(rightPageId));
        }
    }

    /** 借左兄弟最右键：左兄弟的键/孩子移到 child 最前，原分隔键下移。 */
    private void borrowFromLeft(Page node, int i, Page left, Page child) throws IOException {
        byte[] nd = node.data(), ld = left.data(), cd = child.data();
        if (BTreePageLayout.isLeaf(cd)) {
            long k = BTreePageLayout.keyAt(ld, pageSize, BTreePageLayout.count(ld) - 1);
            long v = BTreePageLayout.valueAt(ld, pageSize, BTreePageLayout.count(ld) - 1);
            BTreePageLayout.setCount(ld, BTreePageLayout.count(ld) - 1);
            BTreePageLayout.insertKeyValue(cd, pageSize, 0, k, v);
            BTreePageLayout.setKeyAt(nd, pageSize, i - 1, BTreePageLayout.keyAt(cd, pageSize, 0));
        } else {
            long c = BTreePageLayout.childAt(ld, pageSize, BTreePageLayout.count(ld));
            long sep = BTreePageLayout.keyAt(nd, pageSize, i - 1);
            long movedKey = BTreePageLayout.keyAt(ld, pageSize, BTreePageLayout.count(ld) - 1);
            BTreePageLayout.setCount(ld, BTreePageLayout.count(ld) - 1);
            BTreePageLayout.insertKeyChild(cd, pageSize, 0, 0, sep, c);
            BTreePageLayout.setKeyAt(nd, pageSize, i - 1, movedKey);
        }
        pm.writePage(left);
        pm.writePage(child);
        pm.writePage(node);
    }

    /** 借右兄弟最左键：右兄弟的键/孩子移到 child 最末，原分隔键下移。 */
    private void borrowFromRight(Page node, int i, Page child, Page right) throws IOException {
        byte[] nd = node.data(), cd = child.data(), rd = right.data();
        if (BTreePageLayout.isLeaf(cd)) {
            long k = BTreePageLayout.keyAt(rd, pageSize, 0);
            long v = BTreePageLayout.valueAt(rd, pageSize, 0);
            BTreePageLayout.removeKeyValue(rd, pageSize, 0);
            BTreePageLayout.appendKeyValue(cd, pageSize, k, v);
            BTreePageLayout.setKeyAt(nd, pageSize, i, BTreePageLayout.keyAt(rd, pageSize, 0));
        } else {
            long c = BTreePageLayout.childAt(rd, pageSize, 0);
            long sep = BTreePageLayout.keyAt(nd, pageSize, i);
            long movedKey = BTreePageLayout.keyAt(rd, pageSize, 0);
            BTreePageLayout.removeInternal(rd, pageSize, 0, 0);
            BTreePageLayout.appendKeyChild(cd, pageSize, sep, c);
            BTreePageLayout.setKeyAt(nd, pageSize, i, movedKey);
        }
        pm.writePage(node);
        pm.writePage(child);
        pm.writePage(right);
    }

    /** 将 child 并入左兄弟；分隔键 k(i-1) 与 child 指针从 node 移除。 */
    private void mergeIntoLeft(Page node, int i, Page left, Page child) throws IOException {
        byte[] nd = node.data(), ld = left.data(), cd = child.data();
        if (BTreePageLayout.isLeaf(cd)) {
            for (int j = 0; j < BTreePageLayout.count(cd); j++) {
                BTreePageLayout.appendKeyValue(ld, pageSize,
                        BTreePageLayout.keyAt(cd, pageSize, j), BTreePageLayout.valueAt(cd, pageSize, j));
            }
            BTreePageLayout.setNextLeaf(ld, BTreePageLayout.nextLeaf(cd));
        } else {
            BTreePageLayout.appendKeyChild(ld, pageSize, BTreePageLayout.keyAt(nd, pageSize, i - 1),
                    BTreePageLayout.childAt(cd, pageSize, 0));
            for (int j = 1; j <= BTreePageLayout.count(cd); j++) {
                BTreePageLayout.appendKeyChild(ld, pageSize, BTreePageLayout.keyAt(cd, pageSize, j - 1),
                        BTreePageLayout.childAt(cd, pageSize, j));
            }
        }
        BTreePageLayout.removeInternal(nd, pageSize, i - 1, i);
        pm.writePage(left);
        pm.writePage(node);
        pm.freePage(child.pageId());
    }

    /** 将右兄弟并入 child；分隔键 k(i) 与右兄弟指针从 node 移除。 */
    private void mergeIntoRight(Page node, int i, Page child, Page right) throws IOException {
        byte[] nd = node.data(), cd = child.data(), rd = right.data();
        if (BTreePageLayout.isLeaf(cd)) {
            for (int j = 0; j < BTreePageLayout.count(rd); j++) {
                BTreePageLayout.appendKeyValue(cd, pageSize,
                        BTreePageLayout.keyAt(rd, pageSize, j), BTreePageLayout.valueAt(rd, pageSize, j));
            }
            BTreePageLayout.setNextLeaf(cd, BTreePageLayout.nextLeaf(rd));
        } else {
            BTreePageLayout.appendKeyChild(cd, pageSize, BTreePageLayout.keyAt(nd, pageSize, i),
                    BTreePageLayout.childAt(rd, pageSize, 0));
            for (int j = 1; j <= BTreePageLayout.count(rd); j++) {
                BTreePageLayout.appendKeyChild(cd, pageSize, BTreePageLayout.keyAt(rd, pageSize, j - 1),
                        BTreePageLayout.childAt(rd, pageSize, j));
            }
        }
        BTreePageLayout.removeInternal(nd, pageSize, i, i + 1);
        pm.writePage(child);
        pm.writePage(node);
        pm.freePage(right.pageId());
    }

    // ==================== 范围扫描 ====================

    /** 范围扫描迭代器：[from, to) 半开区间。 */
    public DiskBTreeCursor rangeScan(long from, long to) throws IOException {
        Page leaf = findLeafPage(from);
        int index = lowerBound(leaf, from);
        return new DiskBTreeCursor(pm, leaf, index, true, to);
    }

    /** 全量扫描迭代器（升序）。 */
    public DiskBTreeCursor scanAll() throws IOException {
        long leafPageId = leftmostLeaf();
        Page leaf = pm.readPage(leafPageId);
        return new DiskBTreeCursor(pm, leaf, 0, false, 0);
    }

    // ==================== 元信息 ====================

    public long size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public int pageSize() {
        return pageSize;
    }

    public int order() {
        return order;
    }

    /** 树高：根到叶子的层数；空树为 0。 */
    public int height() throws IOException {
        int h = 0;
        long p = rootPageId;
        while (p >= 0) {
            h++;
            Page n = pm.readPage(p);
            if (BTreePageLayout.isLeaf(n.data())) {
                break;
            }
            p = BTreePageLayout.childAt(n.data(), pageSize, 0);
        }
        return h;
    }

    // ==================== 持久化 ====================

    /** 将根页号与条目数写入元数据页并落盘。 */
    private void writeMeta() throws IOException {
        if (metaPage == null) {
            metaPage = pm.readPage(0);
        }
        BTreePageLayout.setMetaRoot(metaPage.data(), rootPageId);
        BTreePageLayout.setMetaSize(metaPage.data(), size);
        pm.writePage(metaPage);
    }

    public void flush() throws IOException {
        writeMeta();
        pm.flush();
    }

    @Override
    public void close() throws IOException {
        try {
            writeMeta();
        } finally {
            pm.close();
        }
    }

    // ==================== 内部工具 ====================

    /** 下界：第一个 key >= 目标 的位置。 */
    private int lowerBound(Page node, long key) {
        byte[] d = node.data();
        int n = BTreePageLayout.count(d);
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (BTreePageLayout.keyAt(d, pageSize, mid) < key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** 上界：第一个 key > 目标 的位置。 */
    private int upperBound(Page node, long key) {
        byte[] d = node.data();
        int n = BTreePageLayout.count(d);
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (BTreePageLayout.keyAt(d, pageSize, mid) <= key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** 从根下潜到 key 所属的叶子页。 */
    private long findLeaf(long key) throws IOException {
        long pageId = rootPageId;
        Page node = pm.readPage(pageId);
        while (!BTreePageLayout.isLeaf(node.data())) {
            pageId = BTreePageLayout.childAt(node.data(), pageSize, upperBound(node, key));
            node = pm.readPage(pageId);
        }
        return pageId;
    }

    /** 返回 key 所属的叶子页对象（供游标起点定位）。 */
    private Page findLeafPage(long key) throws IOException {
        long pageId = findLeaf(key);
        return pm.readPage(pageId);
    }

    private long leftmostLeaf() throws IOException {
        long pageId = rootPageId;
        Page node = pm.readPage(pageId);
        while (!BTreePageLayout.isLeaf(node.data())) {
            pageId = BTreePageLayout.childAt(node.data(), pageSize, 0);
            node = pm.readPage(pageId);
        }
        return pageId;
    }

    // ==================== 内部数据结构 ====================

    /** 分裂结果：上提键 + 新右节点页号。 */
    private static final class Split {
        final long key;
        final long rightPageId;

        Split(long key, long rightPageId) {
            this.key = key;
            this.rightPageId = rightPageId;
        }
    }

    private static final class InsState {
        boolean inserted;
        Long oldValue;
        Split split;
    }

    private static final class RemState {
        boolean removed;
        Long old;
    }

    /** 键值对（供迭代器返回）。 */
    public static final class Entry {
        private final long key;
        private final long value;

        Entry(long key, long value) {
            this.key = key;
            this.value = value;
        }

        public long key() {
            return key;
        }

        public long value() {
            return value;
        }
    }

    // ==================== 包内测试钩子 ====================

    final long rootPageId() {
        return rootPageId;
    }

    final int minKeys() {
        return minKeys;
    }

    final PageManager pageManager() {
        return pm;
    }
}
