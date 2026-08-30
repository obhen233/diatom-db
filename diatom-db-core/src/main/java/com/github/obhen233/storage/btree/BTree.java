package com.github.obhen233.storage.btree;

import java.util.Comparator;
import java.util.Objects;

/**
 * B+ 树（内存对象版）：支持等值查询、范围扫描，时间复杂度 O(log N)。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>所有键仅存于叶子节点，内部节点只存分隔键；叶子间用 {@code next} 串成有序链表。</li>
 *   <li>分裂：插入满节点时对半分裂、中间键上提；删除下溢时先向兄弟借位、否则合并。</li>
 *   <li>占用率：非根节点键数始终 ≥ {@code minKeys = order/2}，保证树高 O(log N)。</li>
 *   <li>本阶段为单线程内存版（P9 再做精细并发控制）。</li>
 * </ul>
 *
 * @param <K> 键类型（不可为 null）
 * @param <V> 值类型（不可为 null；get 以 null 表示未命中）
 */
public final class BTree<K, V> {

    private final int order;          // 节点最大键数
    private final int minKeys;        // 非根节点最小键数 = order/2
    private final Comparator<K> cmp;
    private BTreeNode<K, V> root;
    private int size;

    public BTree(int order, Comparator<K> comparator) {
        if (order < 2) {
            throw new IllegalArgumentException("order must be >= 2, got " + order);
        }
        Objects.requireNonNull(comparator, "comparator");
        this.order = order;
        this.minKeys = order / 2;
        this.cmp = comparator;
    }

    // ==================== 查询 ====================

    /** 等值查询；未命中返回 null（值为 null 在本树中不被允许）。 */
    public V get(K key) {
        Objects.requireNonNull(key, "key");
        if (root == null) {
            return null;
        }
        BTreeNode<K, V> leaf = findLeaf(key);
        int i = lowerBound(leaf, key);
        if (i < leaf.count && cmp.compare(leaf.keyAt(i), key) == 0) {
            return leaf.valueAt(i);
        }
        return null;
    }

    public boolean containsKey(K key) {
        return get(key) != null;
    }

    // ==================== 插入 ====================

    /**
     * 插入或覆盖；返回旧值（若原先存在），否则 null。
     */
    public V put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        if (root == null) {
            root = new BTreeNode<>(true, order);
            root.appendKeyValue(key, value);
            size = 1;
            return null;
        }
        InsertState<K, V> state = new InsertState<>();
        insertRec(root, key, value, state);
        if (state.split != null) {
            // 根节点分裂：上提中间键，新建根
            K promoted = state.split.key;
            BTreeNode<K, V> right = state.split.right;
            BTreeNode<K, V> newRoot = new BTreeNode<>(false, order);
            newRoot.appendKeyChild(promoted, right);
            newRoot.setChild(0, root);
            root.parent = newRoot;
            root = newRoot;
        }
        if (state.inserted) {
            size++;
        }
        return state.oldValue;
    }

    /** 递归插入。可能沿路径向上分裂；分裂结果暂存在 state.split 中，由父级吸收。 */
    private void insertRec(BTreeNode<K, V> node, K key, V value, InsertState<K, V> state) {
        if (node.leaf) {
            int i = lowerBound(node, key);
            if (i < node.count && cmp.compare(node.keyAt(i), key) == 0) {
                // 覆盖
                state.oldValue = node.valueAt(i);
                node.setValue(i, value);
                return;
            }
            node.insertKeyValue(i, key, value);
            state.inserted = true;
            if (node.count > order) {
                state.split = splitLeaf(node);
            }
            return;
        }
        int i = upperBound(node, key);
        insertRec(node.childAt(i), key, value, state);
        if (state.split != null) {
            // 吸收子节点分裂：在 i 后插入上提键与新右孩子
            Split<K, V> s = state.split;
            node.insertKeyChild(i, i + 1, s.key, s.right);
            state.split = null;
            if (node.count > order) {
                state.split = splitInternal(node);
            }
        }
    }

    // ==================== 删除 ====================

    /**
     * 删除键；返回被删除的值（若存在），否则 null。
     */
    public V remove(K key) {
        Objects.requireNonNull(key, "key");
        if (root == null) {
            return null;
        }
        RemoveState<V> state = new RemoveState<>();
        deleteRec(root, key, state);
        if (!state.removed) {
            return null;
        }
        size--;
        if (root.count == 0) {
            root = root.leaf ? null : root.childAt(0);
            if (root != null) {
                root.parent = null;
            }
        }
        return state.old;
    }

    /**
     * 递归删除，返回子树的新最小键（若因删除而变化），否则 null。
     * <p>
     * 最小键沿路径上传播，供父节点维护分隔键（B+ 树分隔键 = 右子树最小键）。
     */
    private K deleteRec(BTreeNode<K, V> node, K key, RemoveState<V> state) {
        if (node.leaf) {
            int i = lowerBound(node, key);
            if (i < node.count && cmp.compare(node.keyAt(i), key) == 0) {
                state.removed = true;
                state.old = node.valueAt(i);
                boolean wasMin = i == 0;
                node.removeKeyValue(i);
                return wasMin && node.count > 0 ? node.keyAt(0) : null;
            }
            return null;
        }
        int i = upperBound(node, key);
        BTreeNode<K, V> child = node.childAt(i);
        K childNewMin = deleteRec(child, key, state);
        if (!state.removed) {
            return null;
        }
        if (childNewMin != null && i > 0) {
            node.setKey(i - 1, childNewMin);
        }
        if (child.count < minKeys) {
            rebalance(node, i);
        }
        if (childNewMin != null && i == 0) {
            return childNewMin;
        }
        return null;
    }

    /** 孩子下溢处理：先向兄弟借位，否则合并；兄弟借位/合并会自行维护分隔键。 */
    private void rebalance(BTreeNode<K, V> node, int i) {
        BTreeNode<K, V> child = node.childAt(i);
        if (i > 0 && node.childAt(i - 1).count > minKeys) {
            borrowFromLeft(node, i, node.childAt(i - 1), child);
            return;
        }
        if (i < node.count && node.childAt(i + 1).count > minKeys) {
            borrowFromRight(node, i, child, node.childAt(i + 1));
            return;
        }
        if (i > 0) {
            mergeIntoLeft(node, i, node.childAt(i - 1), child);
        } else {
            mergeIntoRight(node, i, child, node.childAt(i + 1));
        }
    }

    /** 借左兄弟最右键：左兄弟的键/孩子移到 child 最前，原分隔键下移。 */
    private void borrowFromLeft(BTreeNode<K, V> node, int i, BTreeNode<K, V> left, BTreeNode<K, V> child) {
        if (child.leaf) {
            K k = left.keyAt(left.count - 1);
            V v = left.valueAt(left.count - 1);
            left.count--;
            child.insertKeyValue(0, k, v);
            node.setKey(i - 1, child.keyAt(0));
        } else {
            BTreeNode<K, V> c = left.childAt(left.count);
            K sep = node.keyAt(i - 1);
            K movedKey = left.keyAt(left.count - 1);
            left.count--;
            child.insertKeyChild(0, 0, sep, c);
            node.setKey(i - 1, movedKey);
        }
    }

    /** 借右兄弟最左键：右兄弟的键/孩子移到 child 最末，原分隔键下移。 */
    private void borrowFromRight(BTreeNode<K, V> node, int i, BTreeNode<K, V> child, BTreeNode<K, V> right) {
        if (child.leaf) {
            K k = right.keyAt(0);
            V v = right.valueAt(0);
            right.removeKeyValue(0);
            child.appendKeyValue(k, v);
            node.setKey(i, right.keyAt(0));
        } else {
            BTreeNode<K, V> c = right.childAt(0);
            K sep = node.keyAt(i);
            K movedKey = right.keyAt(0);
            right.removeInternal(0, 0);
            child.appendKeyChild(sep, c);
            node.setKey(i, movedKey);
        }
    }

    /** 将 child 并入左兄弟；分隔键 k(i-1) 与 child 指针从 node 移除。 */
    private void mergeIntoLeft(BTreeNode<K, V> node, int i, BTreeNode<K, V> left, BTreeNode<K, V> child) {
        if (left.leaf) {
            for (int j = 0; j < child.count; j++) {
                left.appendKeyValue(child.keyAt(j), child.valueAt(j));
            }
            left.next = child.next;
        } else {
            left.appendKeyChild(node.keyAt(i - 1), child.childAt(0));
            for (int j = 1; j <= child.count; j++) {
                left.appendKeyChild(child.keyAt(j - 1), child.childAt(j));
            }
        }
        node.removeInternal(i - 1, i);
    }

    /** 将右兄弟并入 child；分隔键 k(i) 与右兄弟指针从 node 移除。 */
    private void mergeIntoRight(BTreeNode<K, V> node, int i, BTreeNode<K, V> child, BTreeNode<K, V> right) {
        if (child.leaf) {
            for (int j = 0; j < right.count; j++) {
                child.appendKeyValue(right.keyAt(j), right.valueAt(j));
            }
            child.next = right.next;
        } else {
            child.appendKeyChild(node.keyAt(i), right.childAt(0));
            for (int j = 1; j <= right.count; j++) {
                child.appendKeyChild(right.keyAt(j - 1), right.childAt(j));
            }
        }
        node.removeInternal(i, i + 1);
    }

    // ==================== 范围扫描 ====================

    /**
     * 范围扫描迭代器：[from, to) 半开区间。from 或 to 为 null 表示无下界/无上界。
     */
    public BTreeCursor<K, V> rangeScan(K from, K to) {
        if (root == null) {
            return new BTreeCursor<>(null, 0, to, cmp);
        }
        BTreeNode<K, V> leaf;
        int index;
        if (from == null) {
            leaf = leftmostLeaf();
            index = 0;
        } else {
            leaf = findLeaf(from);
            index = lowerBound(leaf, from);
            while (index == leaf.count && leaf.next != null) {
                leaf = leaf.next;
                index = 0;
            }
        }
        return new BTreeCursor<>(leaf, index, to, cmp);
    }

    // ==================== 元信息 ====================

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    /** 树高：根到叶子的层数；空树为 0。 */
    public int height() {
        int h = 0;
        for (BTreeNode<K, V> n = root; n != null; n = n.leaf ? null : n.childAt(0)) {
            h++;
        }
        return h;
    }

    // ==================== 内部工具 ====================

    /** 下界：第一个 key >= 目标 的位置。 */
    private int lowerBound(BTreeNode<K, V> node, K key) {
        int lo = 0, hi = node.count;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cmp.compare(node.keyAt(mid), key) < 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** 上界：第一个 key > 目标 的位置。 */
    private int upperBound(BTreeNode<K, V> node, K key) {
        int lo = 0, hi = node.count;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cmp.compare(node.keyAt(mid), key) <= 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** 从根下潜到 key 所属的叶子。 */
    private BTreeNode<K, V> findLeaf(K key) {
        BTreeNode<K, V> node = root;
        while (!node.leaf) {
            node = node.childAt(upperBound(node, key));
        }
        return node;
    }

    private BTreeNode<K, V> leftmostLeaf() {
        BTreeNode<K, V> node = root;
        while (!node.leaf) {
            node = node.childAt(0);
        }
        return node;
    }

    /** 叶子分裂：对半切分，把右半最小键上提为分隔键（保留在右叶）。 */
    private Split<K, V> splitLeaf(BTreeNode<K, V> node) {
        int leftCount = (order + 1) / 2;
        BTreeNode<K, V> right = new BTreeNode<>(true, order);
        right.count = node.count - leftCount;
        for (int i = 0; i < right.count; i++) {
            right.setKey(i, node.keyAt(leftCount + i));
            right.setValue(i, node.valueAt(leftCount + i));
        }
        right.next = node.next;
        right.parent = node.parent;
        node.next = right;
        node.count = leftCount;
        return new Split<>(right.keyAt(0), right);
    }

    /** 内部节点分裂：中间键上提，左右各留一半键与孩子。 */
    private Split<K, V> splitInternal(BTreeNode<K, V> node) {
        int mid = order / 2;
        K promoted = node.keyAt(mid);
        BTreeNode<K, V> right = new BTreeNode<>(false, order);
        right.count = node.count - mid - 1;
        for (int i = 0; i < right.count; i++) {
            right.setKey(i, node.keyAt(mid + 1 + i));
        }
        for (int i = 0; i < right.count + 1; i++) {
            right.setChild(i, node.childAt(mid + 1 + i));
        }
        right.parent = node.parent;
        node.count = mid;
        // 清理残留引用，避免内存泄漏
        for (int i = mid + 1; i < node.keys.length; i++) {
            node.keys[i] = null;
            node.children[i + 1] = null;
        }
        return new Split<>(promoted, right);
    }

    // ==================== 内部数据结构 ====================

    /** 分裂结果：上提键 + 新右节点。 */
    static final class Split<K, V> {
        final K key;
        final BTreeNode<K, V> right;

        Split(K key, BTreeNode<K, V> right) {
            this.key = key;
            this.right = right;
        }
    }

    private static final class InsertState<K, V> {
        boolean inserted;
        V oldValue;
        Split<K, V> split;
    }

    private static final class RemoveState<V> {
        boolean removed;
        V old;
    }

    /** 键值对（供迭代器返回）。 */
    public static final class Entry<K, V> {
        private final K key;
        private final V value;

        Entry(K key, V value) {
            this.key = key;
            this.value = value;
        }

        public K key() {
            return key;
        }

        public V value() {
            return value;
        }
    }

    // ==================== 包内测试钩子 ====================

    final BTreeNode<K, V> root() {
        return root;
    }

    final int order() {
        return order;
    }

    final int minKeys() {
        return minKeys;
    }
}
