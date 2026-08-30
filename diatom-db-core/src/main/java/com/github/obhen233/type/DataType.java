package com.github.obhen233.type;

/**
 * 类型系统：基础数据类型。后续可扩展 DECIMAL / TIMESTAMP 等。
 */
public enum DataType {

    /** 32 位有符号整数。 */
    INT(4),
    /** 64 位有符号整数。 */
    BIGINT(8),
    /** 单精度浮点。 */
    FLOAT(4),
    /** 双精度浮点。 */
    DOUBLE(8),
    /** 变长字符串（编码时长度前置）。 */
    VARCHAR(-1),
    /** 变长字节串（编码时长度前置）。 */
    VARBINARY(-1);

    /** 定长类型占用的字节数；-1 表示变长。 */
    public final int fixedSize;

    DataType(int fixedSize) {
        this.fixedSize = fixedSize;
    }

    /** 是否变长类型。 */
    public boolean isVariableLength() {
        return fixedSize < 0;
    }
}
