package com.github.obhen233.storage.btree;

import com.github.obhen233.storage.buffer.BufferPool;
import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;

/**
 * B+ 树（磁盘版，变长键/值）：任意长度 byte[] 键值，一节点一页，槽目录 + 底部堆叠数据区布局。
 * <p>
 * 与定长版 {@link DiskBTree} 的算法一致（分裂/借位/合并/最小键传播），但：
 * <ul>
 *   <li>键/值为任意长度 {@code byte[]}，无符号字典序比较（{@link KeyComparator#bytes()}）。</li>
 *   <li>节点解码为 {@link VarNode} 后读-改-写，分裂按字节平衡（左右两半尽量等字节且都能装进一页），
 *       下溢时先借位（带字节容量校验，保证目标页不溢出），否则合并（组合放得进一页时），
 *       否则对两页做字节平衡再分配。</li>
 *   <li>叶子以 {@code prevLeaf}/{@code nextLeaf} 构成双向链表，支撑升序（{@link #rangeScan}）与
 *       降序（{@link #rangeScanDescending}）范围扫描；{@link VarBTreeCursor} 为可双向移动、可定位的游标。</li>
 *   <li>{@code maxKeys} 为节点最大键数（默认 64，受页物理容量约束），元数据页（page 0）持久化
 *       {@code maxKeys}/{@code rootPageId}/{@code size}，重开后复用相同参数。</li>
 *   <li>根变化时立即写元数据；{@code size} 仅内存维护、{@link #flush()}/{@link #close()} 时落盘。</li>
 *   <li>页访问经 {@link BufferPool}（P3）：{@link #read(long)} 取帧后立即解出内存节点并释放 pin，
 *       节点为脱钩副本，跨页访问安全；{@link #write(long, VarNode)} 全量重序列化，故中途被逐出也安全。
 *       单线程使用。</li>
 * </ul>
 */
public final class VarBTree implements AutoCloseable {

    /** 默认最大键数。 */
    public static final int DEFAULT_MAX_KEYS = 64;

    /** 键比较器（P14 决策 3 注入）：默认无符号字节序（{@link KeyComparator#bytes()}）；
     *  可注入 collation 感知比较器使树序与 {@code WHERE/ORDER BY} 一致（主键/索引查找统一）。 */
    private final Comparator<byte[]> cmp;

    private final BufferPool pool;
    private final int pageSize;
    private final int maxKeys;   // 节点最大键数（count 阈值）
    private final int minKeys;   // 非根节点最小键数 = maxKeys/2
    private long rootPageId = -1;
    private long size;
    /** #31 D1 表结构 tag（元数据页持久化）：引擎写入「该树数据所属的表结构」，供快照恢复识别实际 schema。 */
    private byte[] tag;

    // ==================== 构造 / 工厂 ====================

    private VarBTree(BufferPool pool, int maxKeys, Comparator<byte[]> cmp) {
        this.pool = pool;
        this.pageSize = pool.pageSize();
        this.maxKeys = maxKeys;
        this.minKeys = maxKeys / 2;
        this.cmp = cmp != null ? cmp : KeyComparator.bytes();
    }

    private VarBTree(BufferPool pool, int maxKeys, long rootPageId, long size, Comparator<byte[]> cmp) {
        this(pool, maxKeys, cmp);
        this.rootPageId = rootPageId;
        this.size = size;
    }

    /** 新建：默认页大小 8192，默认 maxKeys = min(64, 物理上限)，默认二进制比较器。 */
    public static VarBTree create(Path path) throws IOException {
        return create(path, PageManager.DEFAULT_PAGE_SIZE);
    }

    /** 新建：默认页大小 8192，默认 maxKeys，指定键比较器（P14）。 */
    public static VarBTree create(Path path, Comparator<byte[]> cmp) throws IOException {
        return create(path, PageManager.DEFAULT_PAGE_SIZE, cmp);
    }

    /** 新建：指定页大小，默认 maxKeys = min(64, 物理上限)。 */
    public static VarBTree create(Path path, int pageSize) throws IOException {
        return create(path, pageSize, Math.min(DEFAULT_MAX_KEYS, VarNodeLayout.maxKeys(pageSize)));
    }

    /** 新建：指定页大小，默认 maxKeys，指定键比较器（P14）。 */
    public static VarBTree create(Path path, int pageSize, Comparator<byte[]> cmp) throws IOException {
        return create(path, pageSize, Math.min(DEFAULT_MAX_KEYS, VarNodeLayout.maxKeys(pageSize)), cmp);
    }

    /** 新建：指定页大小与 maxKeys（受物理布局约束），默认缓冲池帧数。 */
    public static VarBTree create(Path path, int pageSize, int maxKeys) throws IOException {
        return create(path, pageSize, maxKeys, BufferPool.DEFAULT_CAPACITY);
    }

    /** 新建：指定页大小、maxKeys 与键比较器，默认缓冲池帧数（P14）。 */
    public static VarBTree create(Path path, int pageSize, int maxKeys, Comparator<byte[]> cmp) throws IOException {
        return create(path, pageSize, maxKeys, BufferPool.DEFAULT_CAPACITY, cmp);
    }

    /** 新建：指定页大小、maxKeys 与缓冲池帧数（小帧数用于测试淘汰正确性）。 */
    public static VarBTree create(Path path, int pageSize, int maxKeys, int poolCapacity) throws IOException {
        return create(path, pageSize, maxKeys, poolCapacity, KeyComparator.bytes());
    }

    /** 新建：页大小、maxKeys、缓冲池帧数与键比较器全参（P14）。 */
    public static VarBTree create(Path path, int pageSize, int maxKeys, int poolCapacity,
                                  Comparator<byte[]> cmp) throws IOException {
        int phys = VarNodeLayout.maxKeys(pageSize);
        if (maxKeys < 2 || maxKeys > phys) {
            throw new IllegalArgumentException("maxKeys out of range [2, " + phys + "] for pageSize="
                    + pageSize + ", got " + maxKeys);
        }
        BufferPool pool = BufferPool.create(path, pageSize, poolCapacity);
        VarBTree tree = new VarBTree(pool, maxKeys, cmp);
        try {
            tree.initMeta();
        } catch (IOException e) {
            pool.close();
            throw e;
        }
        return tree;
    }

    /** 打开已有文件；从元数据页读取 maxKeys/根/条目数，默认缓冲池帧数、默认二进制比较器。 */
    public static VarBTree open(Path path) throws IOException {
        return open(path, BufferPool.DEFAULT_CAPACITY);
    }

    /** 打开已有文件，指定键比较器（须与建树时一致，P14；旧文件默认二进制可直接用默认重开）。 */
    public static VarBTree open(Path path, Comparator<byte[]> cmp) throws IOException {
        return open(path, BufferPool.DEFAULT_CAPACITY, cmp);
    }

    /** 打开已有文件，指定缓冲池帧数。 */
    public static VarBTree open(Path path, int poolCapacity) throws IOException {
        return open(path, poolCapacity, KeyComparator.bytes());
    }

    /** 打开已有文件，指定缓冲池帧数与键比较器（P14）。 */
    public static VarBTree open(Path path, int poolCapacity, Comparator<byte[]> cmp) throws IOException {
        BufferPool pool = BufferPool.open(path, poolCapacity);
        try {
            Page meta = pool.fetch(0);
            if (!VarNodeLayout.isMetaValid(meta.data())) {
                throw new IOException("Not a variable btree data file: " + path);
            }
            int maxKeys = VarNodeLayout.metaMaxKeys(meta.data());
            int phys = VarNodeLayout.maxKeys(pool.pageSize());
            if (maxKeys < 2 || maxKeys > phys) {
                throw new IOException("Invalid persisted maxKeys=" + maxKeys + ", pageSize=" + pool.pageSize()
                        + " (" + path + ")");
            }
            long rootPageId = VarNodeLayout.metaRoot(meta.data());
            long size = VarNodeLayout.metaSize(meta.data());
            byte[] tag = VarNodeLayout.metaTag(meta.data());
            pool.unpin(0);
            VarBTree tree = new VarBTree(pool, maxKeys, rootPageId, size, cmp);
            tree.tag = tag;
            return tree;
        } catch (IOException | RuntimeException e) {
            pool.close();
            throw e;
        }
    }

    /** 键比较器（P14；游标复用树序，保证扫描/查找与建树比较器一致）。 */
    public Comparator<byte[]> comparator() {
        return cmp;
    }

    /** 初始化页 0 元数据并落盘。 */
    private void initMeta() throws IOException {
        Page meta = pool.allocatePage();
        VarNodeLayout.initMetaHeader(meta.data(), maxKeys);
        pool.writePage(meta);
    }

    // ==================== 查询 ====================

    /** 等值查询；未命中返回 null。返回值为拷贝。 */
    public byte[] get(byte[] key) throws IOException {
        if (key == null || rootPageId < 0) {
            return null;
        }
        VarNode leaf = read(findLeaf(key));
        int i = lowerBound(leaf, key);
        if (i < leaf.keys.size() && cmp.compare(leaf.keys.get(i), key) == 0) {
            return leaf.values.get(i);
        }
        return null;
    }

    public boolean containsKey(byte[] key) throws IOException {
        return get(key) != null;
    }

    // ==================== 插入 ====================

    /** 插入或覆盖；返回旧值（若原先存在），否则 null。键/值均做防御性拷贝。 */
    public byte[] put(byte[] key, byte[] value) throws IOException {
        if (key == null || value == null) {
            throw new IllegalArgumentException("key and value must be non-null");
        }
        if (key.length + value.length + VarNodeLayout.NODE_OVERHEAD + VarNodeLayout.SLOT_SIZE > pageSize) {
            throw new IllegalArgumentException("record too large for pageSize=" + pageSize
                    + ": keyLen=" + key.length + ", valueLen=" + value.length);
        }
        if (rootPageId < 0) {
            VarNode root = new VarNode();
            root.leaf = true;
            root.keys.add(key.clone());
            root.values.add(value.clone());
            Page p = pool.allocatePage();
            write(root, p.pageId());
            rootPageId = p.pageId();
            size = 1;
            writeMeta();
            return null;
        }
        InsState st = new InsState();
        insertRec(rootPageId, key, value, st);
        if (st.split != null) {
            // 根节点分裂：上提分隔键，新建根
            Split s = st.split;
            VarNode newRoot = new VarNode();
            newRoot.leaf = false;
            newRoot.keys.add(s.promoted);
            newRoot.children.add(rootPageId);
            newRoot.children.add(s.rightPageId);
            Page np = pool.allocatePage();
            write(newRoot, np.pageId());
            rootPageId = np.pageId();
            writeMeta();
        }
        if (st.inserted) {
            size++;
        }
        return st.oldValue;
    }

    /** 递归插入；可能沿路径向上分裂，分裂结果暂存于 st.split 由父级吸收。 */
    private void insertRec(long pageId, byte[] key, byte[] value, InsState st) throws IOException {
        VarNode node = read(pageId);
        if (node.leaf) {
            int i = lowerBound(node, key);
            if (i < node.keys.size() && cmp.compare(node.keys.get(i), key) == 0) {
                st.oldValue = node.values.get(i);
                node.values.set(i, value.clone());
                // 覆盖值可能使节点字节超页（值变大），同样需要分裂
                if (needsSplit(node)) {
                    st.split = splitLeaf(pageId, node);
                } else {
                    write(node, pageId);
                }
                return;
            }
            node.keys.add(i, key.clone());
            node.values.add(i, value.clone());
            st.inserted = true;
            if (needsSplit(node)) {
                st.split = splitLeaf(pageId, node);
            } else {
                write(node, pageId);
            }
            return;
        }
        int i = upperBound(node, key);
        insertRec(node.children.get(i), key, value, st);
        if (st.split != null) {
            // 吸收子节点分裂：在 i 后插入上提键与新右孩子
            Split s = st.split;
            node.keys.add(i, s.promoted);
            node.children.add(i + 1, s.rightPageId);
            st.split = null;
            if (needsSplit(node)) {
                st.split = splitInternal(pageId, node);
            } else {
                write(node, pageId);
            }
        }
    }

    /** 节点是否需要分裂：count 超阈值，或字节数超页。 */
    private boolean needsSplit(VarNode node) {
        return node.keys.size() > maxKeys || VarNodeLayout.nodeBytes(node, pageSize) > pageSize;
    }

    /** 叶子分裂：字节平衡切分，右半最小键上提（保留在右叶）。写左页与新建右页。维护叶子双向链表。 */
    private Split splitLeaf(long leftPageId, VarNode node) throws IOException {
        VarNodeLayout.SplitResult sr = VarNodeLayout.splitLeaf(node, pageSize, -1);
        long rightPageId = pool.allocatePage().pageId();
        // 左半前驱不变、后继 = 右页；右半前驱 = 左页、后继 = 原后继
        sr.left.prevLeaf = node.prevLeaf;
        sr.left.nextLeaf = rightPageId;
        sr.right.prevLeaf = leftPageId;
        sr.right.nextLeaf = node.nextLeaf;
        if (node.nextLeaf >= 0) {
            // 原后继叶的前驱改为右页
            VarNode nextNode = read(node.nextLeaf);
            nextNode.prevLeaf = rightPageId;
            write(nextNode, node.nextLeaf);
        }
        write(sr.left, leftPageId);
        write(sr.right, rightPageId);
        return new Split(sr.promoted, rightPageId);
    }

    /** 内部节点分裂：中间键上提，左右各留一半键与孩子。写左页与新建右页。 */
    private Split splitInternal(long leftPageId, VarNode node) throws IOException {
        VarNodeLayout.SplitResult sr = VarNodeLayout.splitInternal(node, pageSize, -1);
        long rightPageId = pool.allocatePage().pageId();
        write(sr.left, leftPageId);
        write(sr.right, rightPageId);
        return new Split(sr.promoted, rightPageId);
    }

    // ==================== 删除 ====================

    /** 删除键；返回被删除的值（若存在），否则 null。 */
    public byte[] remove(byte[] key) throws IOException {
        if (key == null || rootPageId < 0) {
            return null;
        }
        DelState st = new DelState();
        deleteRec(rootPageId, key, st);
        if (!st.removed) {
            return null;
        }
        size--;
        // 根收缩：空根被释放，内部空根用唯一孩子接管
        VarNode root = read(rootPageId);
        if (root.keys.size() == 0) {
            long newRoot = root.leaf ? -1 : root.children.get(0);
            pool.freePage(rootPageId);
            rootPageId = newRoot;
            writeMeta();
        }
        return st.old;
    }

    /**
     * 递归删除，返回子树新最小键（若因删除而变化）到 {@code st.childNewMin}。
     * <p>最小键沿路径上传播，供父节点维护分隔键（B+ 树分隔键 = 右子树最小键）。
     */
    private void deleteRec(long pageId, byte[] key, DelState st) throws IOException {
        VarNode node = read(pageId);
        if (node.leaf) {
            int i = lowerBound(node, key);
            if (i < node.keys.size() && cmp.compare(node.keys.get(i), key) == 0) {
                st.removed = true;
                st.old = node.values.get(i);
                boolean wasMin = i == 0;
                node.keys.remove(i);
                node.values.remove(i);
                if (wasMin && !node.keys.isEmpty()) {
                    st.childNewMin = node.keys.get(0);
                }
                write(node, pageId);
            }
            return;
        }
        int i = upperBound(node, key);
        long childId = node.children.get(i);
        deleteRec(childId, key, st);
        if (!st.removed) {
            return;
        }
        VarNode child = read(childId);
        if (child.keys.size() < minKeys) {
            rebalance(node, pageId, i, child, childId, st);
        } else {
            if (st.childNewMin != null && i > 0) {
                node.keys.set(i - 1, st.childNewMin);
            }
            write(node, pageId);
        }
        if (i > 0) {
            st.childNewMin = null;
        }
    }

    /** 孩子下溢处理：先向兄弟借位（带字节容量校验），否则合并，否则字节平衡再分配。 */
    private void rebalance(VarNode node, long nodePageId, int i, VarNode child, long childId, DelState st)
            throws IOException {
        long leftId = i > 0 ? node.children.get(i - 1) : -1;
        long rightId = i < node.keys.size() ? node.children.get(i + 1) : -1;
        byte[] sepLeft = i > 0 ? node.keys.get(i - 1) : null;
        byte[] sepRight = i < node.keys.size() ? node.keys.get(i) : null;
        int parentBytes = VarNodeLayout.nodeBytes(node, pageSize);

        if (leftId >= 0) {
            VarNode left = read(leftId);
            if (left.keys.size() > minKeys) {
                int nl = left.keys.size();
                byte[] moved = left.keys.get(nl - 1); // 新分隔键 = left 的最后键
                int addBytes = child.leaf
                        ? VarNodeLayout.SLOT_SIZE + moved.length + left.values.get(nl - 1).length
                        : VarNodeLayout.SLOT_SIZE + sepLeft.length;
                boolean childFits = VarNodeLayout.nodeBytes(child, pageSize) + addBytes <= pageSize;
                boolean parentFits = parentBytes - sepLeft.length + moved.length <= pageSize;
                if (childFits && parentFits) {
                    borrowFromLeft(node, i, left, child, sepLeft);
                    write(node, nodePageId);
                    write(left, leftId);
                    write(child, childId);
                    return;
                }
            }
        }
        if (rightId >= 0) {
            VarNode right = read(rightId);
            if (right.keys.size() > minKeys) {
                // 叶子：新分隔键 = right 移除首键后的新首键（原 index 1）；
                // 内部：新分隔键 = 从 right 移除的那个键（原 index 0，即 right 新最左子树的最小键）
                byte[] moved = child.leaf ? right.keys.get(1) : right.keys.get(0);
                int addBytes = child.leaf
                        ? VarNodeLayout.SLOT_SIZE + right.keys.get(0).length + right.values.get(0).length
                        : VarNodeLayout.SLOT_SIZE + sepRight.length;
                boolean childFits = VarNodeLayout.nodeBytes(child, pageSize) + addBytes <= pageSize;
                boolean parentFits = parentBytes - sepRight.length + moved.length <= pageSize;
                if (childFits && parentFits) {
                    borrowFromRight(node, i, child, right, sepRight);
                    write(node, nodePageId);
                    write(child, childId);
                    write(right, rightId);
                    return;
                }
            }
        }
        if (leftId >= 0) {
            VarNode left = read(leftId);
            if (combinedFits(left, child, sepLeft)) {
                mergeIntoLeft(node, i, left, leftId, child, sepLeft);
                write(node, nodePageId);
                write(left, leftId);
                pool.freePage(childId);
                return;
            }
            int maxPromoted = pageSize - (parentBytes - sepLeft.length);
            redistribute(node, nodePageId, i - 1, left, leftId, child, childId, sepLeft, maxPromoted);
            return;
        }
        VarNode right = read(rightId);
        if (combinedFits(child, right, sepRight)) {
            mergeIntoRight(node, i, child, childId, right, sepRight);
            write(node, nodePageId);
            write(child, childId);
            pool.freePage(rightId);
            return;
        }
        int maxPromoted = pageSize - (parentBytes - sepRight.length);
        redistribute(node, nodePageId, i, child, childId, right, rightId, sepRight, maxPromoted);
    }

    /** 组合 a+b 的字节数是否放得进一页（内部节点含分隔键 sep）。 */
    private boolean combinedFits(VarNode a, VarNode b, byte[] sep) {
        int bytes = VarNodeLayout.nodeBytes(a, pageSize) + VarNodeLayout.nodeBytes(b, pageSize)
                - VarNodeLayout.NODE_OVERHEAD;
        if (!a.leaf) {
            bytes += VarNodeLayout.SLOT_SIZE + sep.length;
        }
        return bytes <= pageSize;
    }

    /** 借左兄弟最右键：左兄弟的键/孩子移到 child 最前，left 最后键成为新分隔键。 */
    private void borrowFromLeft(VarNode node, int i, VarNode left, VarNode child, byte[] sep) {
        if (child.leaf) {
            byte[] k = left.keys.remove(left.keys.size() - 1);
            byte[] v = left.values.remove(left.values.size() - 1);
            child.keys.add(0, k);
            child.values.add(0, v);
            node.keys.set(i - 1, k);
        } else {
            long c = left.children.remove(left.children.size() - 1); // left 的最后一个孩子
            byte[] movedKey = left.keys.remove(left.keys.size() - 1); // left 的最后键 = 新分隔键
            child.keys.add(0, sep);
            child.children.add(0, c);
            node.keys.set(i - 1, movedKey);
        }
    }

    /** 借右兄弟最左键：右兄弟的键/孩子移到 child 最末，right 新首键成为新分隔键。 */
    private void borrowFromRight(VarNode node, int i, VarNode child, VarNode right, byte[] sep) {
        if (child.leaf) {
            byte[] k = right.keys.remove(0);
            byte[] v = right.values.remove(0);
            child.keys.add(k);
            child.values.add(v);
            node.keys.set(i, right.keys.get(0));
        } else {
            long c = right.children.remove(0); // right 的第一个孩子
            byte[] r0 = right.keys.remove(0);  // 移除键 = right 新最左子树的最小键 = 新分隔键
            child.keys.add(sep);
            child.children.add(c);
            node.keys.set(i, r0);
        }
    }

    /** 将 child 并入左兄弟；分隔键 k(i-1) 与 child 指针从 node 移除。合并后 child 的后继叶前驱改为左页。 */
    private void mergeIntoLeft(VarNode node, int i, VarNode left, long leftId, VarNode child, byte[] sep)
            throws IOException {
        if (child.leaf) {
            left.keys.addAll(child.keys);
            left.values.addAll(child.values);
            left.nextLeaf = child.nextLeaf;
            if (child.nextLeaf >= 0) {
                VarNode nextNode = read(child.nextLeaf);
                nextNode.prevLeaf = leftId;
                write(nextNode, child.nextLeaf);
            }
        } else {
            left.keys.add(sep);
            left.keys.addAll(child.keys);
            left.children.addAll(child.children);
        }
        node.keys.remove(i - 1);
        node.children.remove(i);
    }

    /** 将右兄弟并入 child；分隔键 k(i) 与右兄弟指针从 node 移除。合并后右兄弟的后继叶前驱改为 child 页。 */
    private void mergeIntoRight(VarNode node, int i, VarNode child, long childId, VarNode right, byte[] sep)
            throws IOException {
        if (child.leaf) {
            child.keys.addAll(right.keys);
            child.values.addAll(right.values);
            child.nextLeaf = right.nextLeaf;
            if (right.nextLeaf >= 0) {
                VarNode nextNode = read(right.nextLeaf);
                nextNode.prevLeaf = childId;
                write(nextNode, right.nextLeaf);
            }
        } else {
            child.keys.add(sep);
            child.keys.addAll(right.keys);
            child.children.addAll(right.children);
        }
        node.keys.remove(i);
        node.children.remove(i + 1);
    }

    /**
     * 合并放不进一页时，对 a、b 两页内容做字节平衡再分配，分隔键上移到 node。
     *
     * @param sepIndex a、b 之间在 node 中分隔键的位置：左分支为 i-1，右分支为 i（i 可为 0）
     */
    private void redistribute(VarNode node, long nodePageId, int sepIndex, VarNode a, long aId,
                              VarNode b, long bId, byte[] sep, int maxPromoted) throws IOException {
        VarNode combined = new VarNode();
        combined.leaf = a.leaf;
        if (a.leaf) {
            combined.keys.addAll(a.keys);
            combined.keys.addAll(b.keys);
            combined.values.addAll(a.values);
            combined.values.addAll(b.values);
        } else {
            combined.keys.addAll(a.keys);
            combined.keys.add(sep);
            combined.keys.addAll(b.keys);
            combined.children.addAll(a.children);
            combined.children.addAll(b.children);
        }
        VarNodeLayout.SplitResult sr = a.leaf
                ? VarNodeLayout.splitLeaf(combined, pageSize, maxPromoted)
                : VarNodeLayout.splitInternal(combined, pageSize, maxPromoted);
        if (a.leaf) {
            // a、b 两页本就相邻，重排后邻接不变：左半前驱 = a 前驱，右半前驱 = aId
            sr.left.prevLeaf = a.prevLeaf;
            sr.left.nextLeaf = bId;
            sr.right.prevLeaf = aId;
            sr.right.nextLeaf = b.nextLeaf;
        }
        write(sr.left, aId);
        write(sr.right, bId);
        node.keys.set(sepIndex, sr.promoted);
        write(node, nodePageId);
    }

    // ==================== 范围扫描 ====================

    /** 范围扫描游标：[from, to) 半开区间、升序，from/to 可为 null（无界）。 */
    public VarBTreeCursor rangeScan(byte[] from, byte[] to) throws IOException {
        return new VarBTreeCursor(this, false, from, to);
    }

    /** 全量扫描游标（升序）。 */
    public VarBTreeCursor scanAll() throws IOException {
        return new VarBTreeCursor(this, false, null, null);
    }

    /** 范围扫描游标：[from, to) 半开区间、降序（与 {@link #rangeScan} 同一键集，反向返回）。 */
    public VarBTreeCursor rangeScanDescending(byte[] from, byte[] to) throws IOException {
        return new VarBTreeCursor(this, true, from, to);
    }

    /** 全量扫描游标（降序）。 */
    public VarBTreeCursor scanAllDescending() throws IOException {
        return new VarBTreeCursor(this, true, null, null);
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

    public int maxKeys() {
        return maxKeys;
    }

    /** 树高：根到叶子的层数；空树为 0。 */
    public int height() throws IOException {
        if (rootPageId < 0) {
            return 0;
        }
        int h = 0;
        long p = rootPageId;
        while (p >= 0) {
            h++;
            VarNode n = read(p);
            if (n.leaf) {
                break;
            }
            p = n.children.get(0);
        }
        return h;
    }

    // ==================== 持久化 ====================

    /** 将根页号与条目数写入元数据页（page 0）并标记脏。 */
    private void writeMeta() throws IOException {
        Page meta = pool.fetch(0);
        VarNodeLayout.setMetaRoot(meta.data(), rootPageId);
        VarNodeLayout.setMetaSize(meta.data(), size);
        VarNodeLayout.setMetaTag(meta.data(), tag);
        pool.writePage(meta);
    }

    // ==================== #31 D1 表结构 tag ====================

    /** 当前 tag（该树数据所属的表结构编码）；无 tag 返回 null。 */
    public byte[] tag() {
        return tag;
    }

    /** 设置 tag（随下次元数据写持久化；建树/换树后须调用以在快照恢复时识别 schema）。 */
    public void setTag(byte[] tag) {
        this.tag = tag;
    }

    public void flush() throws IOException {
        writeMeta();
        pool.flush();
    }

    @Override
    public void close() throws IOException {
        try {
            writeMeta();
        } finally {
            pool.close();
        }
    }

    // ==================== 内部工具 ====================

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

    /** 上界：第一个 key > 目标 的位置。 */
    private int upperBound(VarNode node, byte[] key) {
        int lo = 0, hi = node.keys.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cmp.compare(node.keys.get(mid), key) <= 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** 从根下潜到 key 所属的叶子页号（供游标定位复用）。 */
    final long findLeaf(byte[] key) throws IOException {
        long pageId = rootPageId;
        VarNode node = read(pageId);
        while (!node.leaf) {
            pageId = node.children.get(upperBound(node, key));
            node = read(pageId);
        }
        return pageId;
    }

    /** 最左叶子页号（供游标定位复用）。 */
    final long leftmostLeaf() throws IOException {
        long pageId = rootPageId;
        VarNode node = read(pageId);
        while (!node.leaf) {
            pageId = node.children.get(0);
            node = read(pageId);
        }
        return pageId;
    }

    /** 最右叶子页号。 */
    final long rightmostLeaf() throws IOException {
        long pageId = rootPageId;
        VarNode node = read(pageId);
        while (!node.leaf) {
            pageId = node.children.get(node.children.size() - 1);
            node = read(pageId);
        }
        return pageId;
    }

    /** 读页并解码：取帧 → 解码为脱钩 VarNode → 立即释放 pin。 */
    private VarNode read(long pageId) throws IOException {
        Page page = pool.fetch(pageId);
        try {
            return VarNodeLayout.deserialize(page.data(), pageSize);
        } finally {
            pool.unpin(pageId);
        }
    }

    /** 将节点全量序列化写回页（serialize 自含页头初始化；全量重写，中途被逐出也安全）。 */
    private void write(VarNode node, long pageId) throws IOException {
        Page page = pool.fetch(pageId);
        VarNodeLayout.serialize(page.data(), pageSize, node);
        pool.writePage(page);
    }

    // ==================== 内部数据结构 ====================

    /** 分裂结果：上提键 + 新右节点页号。 */
    private static final class Split {
        final byte[] promoted;
        final long rightPageId;

        Split(byte[] promoted, long rightPageId) {
            this.promoted = promoted;
            this.rightPageId = rightPageId;
        }
    }

    private static final class InsState {
        boolean inserted;
        byte[] oldValue;
        Split split;
    }

    private static final class DelState {
        boolean removed;
        byte[] old;
        byte[] childNewMin;
    }

    /** 键值对（供迭代器返回）。 */
    public static final class Entry {
        private final byte[] key;
        private final byte[] value;

        Entry(byte[] key, byte[] value) {
            this.key = key;
            this.value = value;
        }

        public byte[] key() {
            return key;
        }

        public byte[] value() {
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

    /** 包内测试钩子：读页并解码（游标与断言复用）。 */
    final VarNode readNode(long pageId) throws IOException {
        return read(pageId);
    }

    /** 包内测试钩子：底层缓冲池（P3 命中率验收）。 */
    final BufferPool pool() {
        return pool;
    }
}
