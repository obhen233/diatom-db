package com.github.obhen233.common;

import java.nio.ByteOrder;

/**
 * 字节级编解码工具：int / long / short / boolean 与 {@code byte[]} 互转。
 * <p>
 * 统一使用小端字节序（{@link ByteOrder#LITTLE_ENDIAN}），文件与网络格式保持一致。
 * 全部为手写位移实现，避免依赖 Java 序列化。
 */
public final class ByteUtil {

    /** 全局统一的字节序。 */
    public static final ByteOrder DEFAULT_ORDER = ByteOrder.LITTLE_ENDIAN;

    private ByteUtil() {
    }

    // ==================== int ====================

    public static int bytesToInt(byte[] b, int offset) {
        return (b[offset] & 0xFF)
                | ((b[offset + 1] & 0xFF) << 8)
                | ((b[offset + 2] & 0xFF) << 16)
                | ((b[offset + 3] & 0xFF) << 24);
    }

    public static int bytesToInt(byte[] b) {
        return bytesToInt(b, 0);
    }

    public static void writeInt(byte[] b, int offset, int value) {
        b[offset] = (byte) (value & 0xFF);
        b[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        b[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        b[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    public static byte[] intToBytes(int value) {
        byte[] b = new byte[4];
        writeInt(b, 0, value);
        return b;
    }

    // ==================== long ====================

    public static long bytesToLong(byte[] b, int offset) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[offset + i] & 0xFFL);
        }
        return v;
    }

    public static long bytesToLong(byte[] b) {
        return bytesToLong(b, 0);
    }

    public static void writeLong(byte[] b, int offset, long value) {
        for (int i = 0; i < 8; i++) {
            b[offset + i] = (byte) (value >>> (8 * i));
        }
    }

    public static byte[] longToBytes(long value) {
        byte[] b = new byte[8];
        writeLong(b, 0, value);
        return b;
    }

    // ==================== short ====================

    public static short bytesToShort(byte[] b, int offset) {
        return (short) ((b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8));
    }

    public static void writeShort(byte[] b, int offset, short value) {
        b[offset] = (byte) (value & 0xFF);
        b[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    // ==================== boolean ====================

    public static boolean bytesToBoolean(byte[] b, int offset) {
        return b[offset] != 0;
    }

    public static void writeBoolean(byte[] b, int offset, boolean value) {
        b[offset] = value ? (byte) 1 : (byte) 0;
    }
}
