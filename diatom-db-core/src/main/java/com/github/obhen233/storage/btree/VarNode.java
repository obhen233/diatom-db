package com.github.obhen233.storage.btree;

import java.util.ArrayList;
import java.util.List;

/**
 * 变长键值 B+ 树节点（解码后的内存表示），配合 {@link VarNodeLayout} 实现读-改-写。
 * <p>
 * 每个节点对应一页。采用「读页 → 解码为 VarNode → 修改列表 → 重新序列化回页」的
 * 简化策略，避免在页字节数组上做槽位搬移原语（定长版 {@link BTreePageLayout} 那种）。
 * <ul>
 *   <li>键为任意长度 {@code byte[]}（无符号字典序比较），叶子值为任意长度 {@code byte[]}。</li>
 *   <li>叶子：{@code keys}/{@code values} 等长，按 key 严格递增；{@code prevLeaf}/{@code nextLeaf}
 *       指向前/右兄弟叶（叶子成双向链表）。</li>
 *   <li>内部：{@code children} 长度为 {@code keys}+1，{@code children.get(0)} 即最左孩子
 *       （序列化时写入节点头的 leftChild 字段），第 i 个槽的 rightChild = {@code children.get(i+1)}。</li>
 * </ul>
 */
final class VarNode {

    /** 是否叶子节点。 */
    boolean leaf;

    /** 叶子：右兄弟叶子页号，-1 表示末尾。内部节点恒为 -1。 */
    long nextLeaf = -1;

    /** 叶子：左兄弟叶子页号，-1 表示最前。内部节点恒为 -1。叶子构成双向链表（prevLeaf ↔ nextLeaf）。 */
    long prevLeaf = -1;

    /** 键列表，全树统一为无符号 byte[] 字典序、节点内严格递增。 */
    final List<byte[]> keys = new ArrayList<>();

    /** 叶子：值列表，与 keys 等长。内部节点恒为空。 */
    final List<byte[]> values = new ArrayList<>();

    /** 内部：孩子页号列表，长度为 keys+1；children[0] 为最左孩子。叶子恒为空。 */
    final List<Long> children = new ArrayList<>();
}
