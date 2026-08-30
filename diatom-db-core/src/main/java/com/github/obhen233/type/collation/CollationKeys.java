package com.github.obhen233.type.collation;

import com.github.obhen233.storage.btree.KeyComparator;
import com.github.obhen233.type.CharsetCodec;

import java.nio.charset.Charset;
import java.util.Comparator;

/**
 * 字节键比较器工厂：把列 collation 落到 B+ 树键比较（P14 决策 3：构造注入比较器而非排序键化）。
 * <p>
 * {@link #wholeKeyComparator(Charset, Collation)}：整键 = 列值字节（主键 / 聚簇索引键）。
 * binary → 默认无符号字节比较（与列原始字节序一致）；非 binary → 解码为字符串后按 collation 比较
 * （大小写不敏感 / 区域规则），使 {@code WHERE} / {@code ORDER BY} 与树索引序一致。
 * <p>
 * {@link #secondaryKeyComparator(Charset, Collation)}：二级索引复合键
 * {@code [int len][列值][int len][主键]}（{@link com.github.obhen233.engine.row.SecondaryIndex#encode}）：
 * 列值段按 collation 比较、主键段按无符号字节序 tiebreak。保证 collation 相等列值在树中连续，
 * 供二级索引等值区间扫描（collation 感知停止）。
 */
public final class CollationKeys {

    private CollationKeys() {
    }

    /** 整键比较器（主键 / 聚簇索引）。 */
    public static Comparator<byte[]> wholeKeyComparator(Charset charset, Collation collation) {
        if (collation.isBinary()) {
            return KeyComparator.bytes();
        }
        Charset cs = charset == null ? CharsetCodec.DEFAULT_CHARSET : charset;
        return new Comparator<byte[]>() {
            @Override
            public int compare(byte[] a, byte[] b) {
                return collation.compare(decode(a, cs), decode(b, cs));
            }
        };
    }

    /** 二级索引复合键比较器。 */
    public static Comparator<byte[]> secondaryKeyComparator(Charset charset, Collation collation) {
        if (collation.isBinary()) {
            return KeyComparator.bytes();
        }
        Charset cs = charset == null ? CharsetCodec.DEFAULT_CHARSET : charset;
        return new Comparator<byte[]>() {
            @Override
            public int compare(byte[] a, byte[] b) {
                int alen = readLen(a, 0);
                int blen = readLen(b, 0);
                int c = collation.compare(
                        decode(a, 4, alen, cs),
                        decode(b, 4, blen, cs));
                if (c != 0) {
                    return c;
                }
                return unsignedBytesCompare(a, 4 + alen, b, 4 + blen);
            }
        };
    }

    private static String decode(byte[] data, Charset cs) {
        return CharsetCodec.decode(data, cs, CharsetCodec.Mode.REPLACE);
    }

    private static String decode(byte[] data, int off, int len, Charset cs) {
        byte[] slice = new byte[len];
        System.arraycopy(data, off, slice, 0, len);
        return CharsetCodec.decode(slice, cs, CharsetCodec.Mode.REPLACE);
    }

    private static int readLen(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static int unsignedBytesCompare(byte[] a, int offA, byte[] b, int offB) {
        int n = Math.min(a.length - offA, b.length - offB);
        for (int i = 0; i < n; i++) {
            int x = a[offA + i] & 0xFF;
            int y = b[offB + i] & 0xFF;
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        return Integer.compare(a.length - offA, b.length - offB);
    }
}
