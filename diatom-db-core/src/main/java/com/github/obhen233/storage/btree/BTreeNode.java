package com.github.obhen233.storage.btree;

/**
 * B+ 树节点（内存对象版）。
 * <p>
 * 内部节点：{@code keys[]}（分隔键）+ {@code children[]}（孩子指针，个数 = 键数 + 1）；
 * 叶子节点：{@code keys[]} + {@code values[]}，并通过 {@link #next} 串成有序链表（范围扫描用）。
 * <p>
 * 固定容量数组 + 显式 {@code count}：预留 1 槽余量，供分裂/合并期间的临时上溢使用；
 * 该布局与未来磁盘版按固定槽位编码的节点结构一致，便于迁移。
 */
final class BTreeNode<K, V> {

    /** 是否叶子节点。 */
    final boolean leaf;
    /** 节点最大键数。 */
    final int maxKeys;
    /** 当前键数；内部节点的孩子数为 {@code count + 1}。 */
    int count;

    /** 键数组，容量 maxKeys+1。 */
    final Object[] keys;
    /** 仅叶子节点使用，与 keys 一一对应。 */
    final Object[] values;
    /** 仅内部节点使用，容量 maxKeys+2，有效范围为 [0, count]。 */
    final BTreeNode<K, V>[] children;
    /** 叶子兄弟指针（范围扫描）。 */
    BTreeNode<K, V> next;
    /** 父节点（删除回退定位兄弟用）。 */
    BTreeNode<K, V> parent;

    @SuppressWarnings("unchecked")
    BTreeNode(boolean leaf, int maxKeys) {
        this.leaf = leaf;
        this.maxKeys = maxKeys;
        this.keys = new Object[maxKeys + 1];
        this.values = leaf ? new Object[maxKeys + 1] : null;
        this.children = leaf ? null : new BTreeNode[maxKeys + 2];
    }

    // ==================== 访问 ====================

    @SuppressWarnings("unchecked")
    K keyAt(int i) {
        return (K) keys[i];
    }

    @SuppressWarnings("unchecked")
    V valueAt(int i) {
        return (V) values[i];
    }

    BTreeNode<K, V> childAt(int i) {
        return children[i];
    }

    void setKey(int i, K key) {
        keys[i] = key;
    }

    void setValue(int i, V value) {
        values[i] = value;
    }

    void setChild(int i, BTreeNode<K, V> child) {
        children[i] = child;
        child.parent = this;
    }

    // ==================== 修改 ====================

    /** 叶子：在位置 i 插入 (key, value)，右侧元素右移。 */
    void insertKeyValue(int i, K key, V value) {
        System.arraycopy(keys, i, keys, i + 1, count - i);
        System.arraycopy(values, i, values, i + 1, count - i);
        keys[i] = key;
        values[i] = value;
        count++;
    }

    /**
     * 内部：插入分隔键 key 与孩子 child。
     *
     * @param keyIndex   键插入位置
     * @param childIndex 孩子插入位置（吸收分裂时为 keyIndex+1，借键时为 keyIndex）
     */
    void insertKeyChild(int keyIndex, int childIndex, K key, BTreeNode<K, V> child) {
        System.arraycopy(keys, keyIndex, keys, keyIndex + 1, count - keyIndex);
        System.arraycopy(children, childIndex, children, childIndex + 1, (count + 1) - childIndex);
        keys[keyIndex] = key;
        children[childIndex] = child;
        if (child != null) {
            child.parent = this;
        }
        count++;
    }

    /** 叶子：移除位置 i 的 (key, value)。 */
    void removeKeyValue(int i) {
        System.arraycopy(keys, i + 1, keys, i, count - i - 1);
        System.arraycopy(values, i + 1, values, i, count - i - 1);
        keys[count - 1] = null;
        values[count - 1] = null;
        count--;
    }

    /** 内部：移除位置 keyIndex 的键与位置 childIndex 的孩子。 */
    void removeInternal(int keyIndex, int childIndex) {
        System.arraycopy(keys, keyIndex + 1, keys, keyIndex, count - keyIndex - 1);
        System.arraycopy(children, childIndex + 1, children, childIndex, (count + 1) - childIndex - 1);
        keys[count - 1] = null;
        children[count] = null;
        count--;
    }

    /** 叶子：末尾追加。 */
    void appendKeyValue(K key, V value) {
        keys[count] = key;
        values[count] = value;
        count++;
    }

    /** 内部：末尾追加键与孩子。 */
    void appendKeyChild(K key, BTreeNode<K, V> child) {
        keys[count] = key;
        children[count + 1] = child;
        if (child != null) {
            child.parent = this;
        }
        count++;
    }
}
