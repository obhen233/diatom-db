package com.github.obhen233.engine.hotcold;

import com.github.obhen233.storage.btree.VarBTree;
import com.github.obhen233.storage.btree.VarBTreeCursor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 冷区（P27 热冷分离）：per-table 磁盘 {@link VarBTree}（{@code <table>.cold}）。
 * <p>
 * 语义：
 * <ul>
 *   <li>row_mem：key = {@code pk.bytes()}、value = {@code RowCodec.encodeRow}，默认字节比较器
 *       （避免 collation 折叠主键成同键覆盖）；</li>
 *   <li>col_mem：key = 4B LE blockId、value = {@code BaseBlock.serialize} 序列化块。</li>
 * </ul>
 * 冷区是**权威持久底**：checkpoint / close 全量（或脏）写回 + 推进水位。所有访问必须在引擎
 * monitor 串行下进行（VarBTree 单线程，帧 pin 语义）。
 * <p>
 * {@link #approxBytes()} 为差量维护的近似字节数（dataSize 用，免全扫）：open 后未知（0），
 * 随 put/remove 增减；checkpoint/写回后与实际量级一致。
 */
public final class ColdRegion {

    private final Path file;
    private VarBTree tree;
    private long approxBytes;   // 差量近似：Σ(key+value 长度)，open 后从 0 计

    public ColdRegion(Path file) {
        this.file = file;
    }

    /** open 失败（文件缺失/损坏）则 create —— 镜像 {@code RowDiskEngine.openOrCreateTree}。 */
    public void openOrCreate() throws IOException {
        try {
            tree = VarBTree.open(file);
        } catch (IOException e) {
            tree = VarBTree.create(file);
        }
        approxBytes = 0; // 打开后差量从 0 计（近似量级）
    }

    /** 点查；不存在返回 null。 */
    public byte[] get(byte[] key) throws IOException {
        return tree == null ? null : tree.get(key);
    }

    /** 是否存在。 */
    public boolean containsKey(byte[] key) throws IOException {
        return tree != null && tree.containsKey(key);
    }

    /** 写入并返回旧值；不存在返回 null。差量维护 {@code approxBytes}。 */
    public byte[] put(byte[] key, byte[] value) throws IOException {
        byte[] old = tree.put(key, value);
        approxBytes += key.length + value.length;
        if (old != null) {
            approxBytes -= key.length + old.length;
        }
        return old;
    }

    /** 删除并返回旧值；不存在返回 null。 */
    public byte[] remove(byte[] key) throws IOException {
        byte[] old = tree.remove(key);
        if (old != null) {
            approxBytes -= key.length + old.length;
        }
        return old;
    }

    /** 全量升序遍历游标（{@link VarBTreeCursor} 非 AutoCloseable，用 for-each，禁止 try-with-resources）。 */
    public VarBTreeCursor scanAll() throws IOException {
        return tree.scanAll();
    }

    /** 条目数（O(1)，VarBTree.size() 维护）。 */
    public long size() {
        return tree == null ? 0 : tree.size();
    }

    /** 近似字节数（dataSize 用，免全扫；open 后从 0 差量计）。 */
    public long approxBytes() {
        return approxBytes;
    }

    /** 清空重开（TRUNCATE / col_mem checkpoint 全量重写用）：关树 → 删文件 → 新建。 */
    public void resetEmpty() throws IOException {
        if (tree != null) {
            tree.close();
            tree = null;
        }
        Files.deleteIfExists(file);
        tree = VarBTree.create(file);
        approxBytes = 0;
    }

    public void flush() throws IOException {
        if (tree != null) {
            tree.flush();
        }
    }

    public void close() throws IOException {
        if (tree != null) {
            tree.close();
            tree = null;
        }
    }
}
