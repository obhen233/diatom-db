package com.github.obhen233.type.collation;

import com.github.obhen233.type.CharsetCodec;

import java.nio.charset.Charset;
import java.util.Arrays;

/**
 * 二进制排序规则（默认，名称 {@code binary}）：把字符串按列字符集（REPLACE 编码）转为字节后，
 * 按无符号字节序比较。
 * <p>
 * 与 B+ 树默认键序一致：列的原始字节即编码结果，故 PK 查找 / ORDER BY / 索引序语义统一。
 * 在 UTF-8 BMP 区间与 {@code String.compareTo} 顺序一致（既有测试不受影响）；对变长字符集
 * （GBK/GB2312/GB18030 双字节）按编码字节排序，与列内存储序一致。
 */
public final class BinaryCollation implements Collation {

    private final Charset charset;

    BinaryCollation(Charset charset) {
        this.charset = charset;
    }

    @Override
    public String name() {
        return "binary";
    }

    @Override
    public Charset charset() {
        return charset;
    }

    @Override
    public int compare(String a, String b) {
        return unsignedBytesCompare(encode(a), encode(b));
    }

    @Override
    public boolean equals(String a, String b) {
        return compare(a, b) == 0;
    }

    @Override
    public int hashCode(String s) {
        return Arrays.hashCode(encode(s));
    }

    @Override
    public boolean charEquals(char a, char b) {
        return a == b;
    }

    @Override
    public boolean isBinary() {
        return true;
    }

    private byte[] encode(String s) {
        return CharsetCodec.encode(s, charset, CharsetCodec.Mode.REPLACE);
    }

    private static int unsignedBytesCompare(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF;
            int y = b[i] & 0xFF;
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        return Integer.compare(a.length, b.length);
    }

    @Override
    public String toString() {
        return "binary";
    }
}
