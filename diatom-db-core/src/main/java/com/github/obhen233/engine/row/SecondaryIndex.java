package com.github.obhen233.engine.row;

import com.github.obhen233.engine.PK;
import com.github.obhen233.storage.btree.VarBTree;
import com.github.obhen233.storage.btree.VarBTreeCursor;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.collation.Collation;
import com.github.obhen233.type.collation.Collations;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 二级索引（非聚簇）：独立 B+ 树，key = {@code encodeIndexKey(列值, 主键)}，value = 主键字节。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>key 含主键作后缀，使「(列值, 主键)」唯一 —— 支持非唯一列索引（同列值多行不互相覆盖）；</li>
 *   <li>等值点查 = 对 {@code encode(列值, 空主键)} 起扫，直到列值段与目标不再匹配即停止
 *       （二进制按字节前缀；非二进制按列 collation 判等，依赖树比较器保证 collation 相等值连续），
 *       取出 value（主键）后**回表**聚簇索引取整行；</li>
 *   <li>列值为 NULL 不入索引（对齐 MySQL：NULL 不参与普通索引）。</li>
 * </ul>
 * 索引键编码 {@code [int len][列值字节][int len][主键字节]}（小端、定长前缀），
 * 仅保证「同列值区间连续」，不保证跨列值字典序（P6 只做等值点查，不做索引范围扫描）。
 * <p>
 * P14：列字符集/排序规则绑定（构造注入；{@link Collations#binary} 为旧默认），树按
 * {@link com.github.obhen233.type.collation.CollationKeys#secondaryKeyComparator} 排序，
 * 使 _ci 索引列值在树中按 collation 连续，等值区间扫描据此停止。
 */
final class SecondaryIndex {

    private final String name;
    private final int columnIndex;
    private final VarBTree tree;
    /** 索引列字符集（P14；编解码等值比较用）。 */
    private final Charset charset;
    /** 索引列排序规则（P14；等值停止条件用）。 */
    private final Collation collation;

    SecondaryIndex(String name, int columnIndex, VarBTree tree) {
        this(name, columnIndex, tree, CharsetCodec.DEFAULT_CHARSET,
                Collations.binary(CharsetCodec.DEFAULT_CHARSET));
    }

    /** 全参构造（P14）：列字符集 + 排序规则。 */
    SecondaryIndex(String name, int columnIndex, VarBTree tree, Charset charset, Collation collation) {
        this.name = name;
        this.columnIndex = columnIndex;
        this.tree = tree;
        this.charset = charset != null ? charset : CharsetCodec.DEFAULT_CHARSET;
        this.collation = collation != null ? collation : Collations.binary(this.charset);
    }

    String name() {
        return name;
    }

    int columnIndex() {
        return columnIndex;
    }

    VarBTree tree() {
        return tree;
    }

    // ==================== 维护 ====================

    /** 加入一行（列值为 null 不入索引）。 */
    void add(PK pk, byte[] rowEncoded) throws IOException {
        byte[] col = RowCodec.decodeRow(rowEncoded).get(columnIndex);
        if (col != null) {
            tree.put(encode(col, pk.bytes()), pk.bytes());
        }
    }

    /** 移除一行（列值为 null 时原本未入索引，无需处理）。 */
    void remove(PK pk, byte[] rowEncoded) throws IOException {
        byte[] col = RowCodec.decodeRow(rowEncoded).get(columnIndex);
        if (col != null) {
            tree.remove(encode(col, pk.bytes()));
        }
    }

    // ==================== 查询（等值点查 + 回表） ====================

    /**
     * 等值查询：返回列值 == value 的全部主键（同值多行）。
     * 从 {@code encode(value, 空主键)} 起升序扫描，列值段与目标不再匹配即停止
     * （二进制按字节前缀；非二进制按列 collation 判等）。
     */
    List<PK> lookup(byte[] value) throws IOException {
        List<PK> out = new ArrayList<>();
        byte[] lo = encode(value, new byte[0]);
        VarBTreeCursor cur = tree.rangeScan(lo, null);
        while (cur.hasNext()) {
            byte[] key = cur.next().key();
            if (!matchesValue(key, value)) {
                break; // 已超出该列值的索引区间
            }
            byte[] pkBytes = keySuffixPk(key);
            out.add(new PK(pkBytes));
        }
        return out;
    }

    /**
     * 扫到与 value 不同的首条即停：二进制 → 字节前缀 {@code [len(value)][value]} 判等；
     * 非二进制 → 解码列值段与目标，按 collation 判等（树序保证 collation 相等值连续）。
     */
    private boolean matchesValue(byte[] key, byte[] value) {
        int len = readLen(key, 0);
        if (len + 4 > key.length) {
            return false;
        }
        if (collation.isBinary()) {
            if (len != value.length) {
                return false;
            }
            for (int i = 0; i < value.length; i++) {
                if (key[4 + i] != value[i]) {
                    return false;
                }
            }
            return true;
        }
        byte[] kv = new byte[len];
        System.arraycopy(key, 4, kv, 0, len);
        String k = CharsetCodec.decode(kv, charset, CharsetCodec.Mode.REPLACE);
        String v = CharsetCodec.decode(value, charset, CharsetCodec.Mode.REPLACE);
        return collation.equals(k, v);
    }

    /** 从 key 中解出主键后缀（按 key 自身列值段长度偏移，不依赖外部 value）。 */
    private static byte[] keySuffixPk(byte[] key) {
        int off = 4 + readLen(key, 0);
        int pkLen = readLen(key, off);
        byte[] pk = new byte[pkLen];
        System.arraycopy(key, off + 4, pk, 0, pkLen);
        return pk;
    }

    // ==================== 统计（B5-1 #20 CBO） ====================

    /**
     * 索引列去重值数（NDV）：全扫索引键，按列值前缀去重计数（NULL 不入索引故不计）。
     * 仅供 CBO 选择性估计；代价为一次全索引扫描，调用方负责缓存（引擎表状态层）。
     * <p>
     * 注意：按列值原始字节去重——_ci 排序规则下 'A'/'a' 各计一个（高估 NDV、低估过滤收缩）。
     * 对 CBO 启发式估计可接受；二进制排序规则下精确。
     */
    long distinctValueCount() throws IOException {
        Set<ByteBuffer> seen = new HashSet<>();
        VarBTreeCursor cur = tree.scanAll();
        while (cur.hasNext()) {
            // 键数组来自脱钩 VarNode（无复用缓冲），零拷贝切片 [4, 4+len) 即列值前缀
            byte[] key = cur.next().key();
            seen.add(ByteBuffer.wrap(key, 4, readLen(key, 0)));
        }
        return seen.size();
    }

    // ==================== 编码 ====================

    /** 索引键：{@code [int len][列值][int len][主键]}。 */
    static byte[] encode(byte[] colValue, byte[] pk) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + colValue.length + pk.length);
        writeLen(out, colValue.length);
        out.write(colValue, 0, colValue.length);
        writeLen(out, pk.length);
        out.write(pk, 0, pk.length);
        return out.toByteArray();
    }

    private static void writeLen(ByteArrayOutputStream out, int len) {
        out.write(len & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 24) & 0xFF);
    }

    private static int readLen(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    @Override
    public String toString() {
        return "SecondaryIndex{" + name + ", col=" + columnIndex + '}';
    }
}
