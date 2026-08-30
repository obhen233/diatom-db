package com.github.obhen233.type;

import com.github.obhen233.common.ByteUtil;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;

/**
 * 单个字段值：持有 {@link DataType} 与对应的 Java 值，支持按类型手写编解码为 {@code byte[]}。
 * <p>
 * 编解码为纯字节操作，禁用 Java 原生序列化。NULL 值由上层（如行编码）通过空位图处理，
 * 本类 {@link #encode()} 不接受 NULL。
 */
public final class Field {

    private final DataType type;
    private final Object value;

    private Field(DataType type, Object value) {
        this.type = type;
        this.value = value;
    }

    public static Field of(DataType type, Object value) {
        if (value == null) {
            throw new IllegalArgumentException("Field value must be non-null; use a null bitmap at row level");
        }
        switch (type) {
            case INT:
                requireType(value, Integer.class, type);
                break;
            case BIGINT:
                requireType(value, Long.class, type);
                break;
            case FLOAT:
                requireType(value, Float.class, type);
                break;
            case DOUBLE:
                requireType(value, Double.class, type);
                break;
            case VARCHAR:
                requireType(value, String.class, type);
                break;
            case VARBINARY:
                requireType(value, byte[].class, type);
                break;
            default:
                throw new IllegalArgumentException("Unsupported type: " + type);
        }
        return new Field(type, value);
    }

    private static void requireType(Object value, Class<?> expected, DataType type) {
        if (!expected.isInstance(value)) {
            throw new IllegalArgumentException(type + " expects " + expected.getSimpleName()
                    + ", got " + value.getClass().getSimpleName());
        }
    }

    public DataType type() {
        return type;
    }

    public Object value() {
        return value;
    }

    public int intValue() {
        return (Integer) value;
    }

    public long longValue() {
        return (Long) value;
    }

    public float floatValue() {
        return (Float) value;
    }

    public double doubleValue() {
        return (Double) value;
    }

    public String stringValue() {
        return (String) value;
    }

    // ==================== 编解码 ====================

    /** 编码为字节（VARCHAR 使用默认字符集 UTF-8）。NULL 不允许（见类说明）。 */
    public byte[] encode() {
        return encode(CharsetCodec.DEFAULT_CHARSET);
    }

    /** 编码为字节；VARCHAR 使用指定字符集（严格编码），其余类型忽略 charset。 */
    public byte[] encode(Charset charset) {
        switch (type) {
            case INT:
                return ByteUtil.intToBytes((Integer) value);
            case BIGINT:
                return ByteUtil.longToBytes((Long) value);
            case FLOAT:
                return ByteBuffer.allocate(4).order(ByteUtil.DEFAULT_ORDER).putFloat((Float) value).array();
            case DOUBLE:
                return ByteBuffer.allocate(8).order(ByteUtil.DEFAULT_ORDER).putDouble((Double) value).array();
            case VARCHAR:
                return CharsetCodec.encode((String) value, charset);
            case VARBINARY:
                return (byte[]) value;
            default:
                throw new IllegalStateException("Unsupported type: " + type);
        }
    }

    /** 解码为 Field（VARCHAR 使用默认字符集 UTF-8）。 */
    public static Field decode(DataType type, byte[] data) {
        return decode(type, data, CharsetCodec.DEFAULT_CHARSET);
    }

    /** 解码为 Field；VARCHAR 使用指定字符集（严格解码）。 */
    public static Field decode(DataType type, byte[] data, Charset charset) {
        switch (type) {
            case INT:
                return new Field(type, ByteUtil.bytesToInt(data, 0));
            case BIGINT:
                return new Field(type, ByteUtil.bytesToLong(data, 0));
            case FLOAT:
                return new Field(type, ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER).getFloat());
            case DOUBLE:
                return new Field(type, ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER).getDouble());
            case VARCHAR:
                return new Field(type, CharsetCodec.decode(data, charset));
            case VARBINARY:
                return new Field(type, data);
            default:
                throw new IllegalStateException("Unsupported type: " + type);
        }
    }

    @Override
    public String toString() {
        return String.valueOf(value);
    }
}
