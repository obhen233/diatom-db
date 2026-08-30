package com.github.obhen233.storage.btree;

import java.util.Comparator;

/**
 * B+ 树键比较器。当前支持 int / long / String / 无符号 byte[] 四种统一比较。
 * <p>
 * 本阶段为内存版；未来磁盘版按键序列化后复用同一套比较语义（byte[] 比较即原始键比较）。
 */
public interface KeyComparator<K> extends Comparator<K> {

    /** int 键比较器。 */
    static KeyComparator<Integer> ints() {
        return Integer::compare;
    }

    /** long 键比较器。 */
    static KeyComparator<Long> longs() {
        return Long::compare;
    }

    /** String 键比较器（字典序）。 */
    static KeyComparator<String> strings() {
        return String::compareTo;
    }

    /** 无符号 byte[] 比较器（字典序），适合原始键 / rowid。 */
    static KeyComparator<byte[]> bytes() {
        return (a, b) -> {
            int len = Math.min(a.length, b.length);
            for (int i = 0; i < len; i++) {
                int d = (a[i] & 0xFF) - (b[i] & 0xFF);
                if (d != 0) {
                    return d;
                }
            }
            return a.length - b.length;
        };
    }
}
