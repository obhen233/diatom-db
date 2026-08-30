package com.github.obhen233.engine;

import java.util.Arrays;

/**
 * 主键值包装：主键以 {@code byte[]} 存储（编码后的列值，可含 NULL？主键列不允许 NULL），
 * 提供基于字节内容的值相等（{@link #equals}/{@link #hashCode}），可直接作为 HashMap 键。
 */
public final class PK {

    private final byte[] bytes;

    public PK(byte[] bytes) {
        if (bytes == null) {
            throw new IllegalArgumentException("primary key must be non-null");
        }
        this.bytes = bytes.clone();
    }

    /** 主键字节（只读视图；修改会破坏哈希不变式，调用方勿改）。 */
    public byte[] bytes() {
        return bytes;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof PK)) {
            return false;
        }
        return Arrays.equals(bytes, ((PK) o).bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "PK(" + Arrays.toString(bytes) + ')';
    }
}
