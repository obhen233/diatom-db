package com.github.obhen233.storage.page;

import com.github.obhen233.common.ByteUtil;

/**
 * 页头布局（定长 24 字节），直接读写页字节数组，不做拷贝。
 * <pre>
 *   offset 0:  magic           (4 字节)  魔数，用于页有效性校验
 *   offset 4:  pageType        (1 字节)  页类型
 *   offset 5:  flags           (1 字节)  标志位
 *   offset 6:  freeSpaceOffset (2 字节)  页内可用空间起始偏移
 *   offset 8:  nextFreePageId  (8 字节)  空闲链表下一项，-1 表示无
 *   offset 16: checksum        (4 字节)  数据区 CRC32 校验和
 *   offset 20: reserved        (4 字节)  预留
 * </pre>
 */
public final class PageHeader {

    public static final int HEADER_SIZE = 24;
    public static final int MAGIC = 0x44494154; // "DIAT"

    public static final byte PAGE_TYPE_FREE = 0;
    public static final byte PAGE_TYPE_DATA = 1;
    public static final byte PAGE_TYPE_TABLE = 2;
    public static final byte PAGE_TYPE_INDEX = 3;
    public static final byte PAGE_TYPE_OVERFLOW = 4;

    private PageHeader() {
    }

    /** 校验页头魔数是否合法。 */
    public static boolean isValid(byte[] pageData) {
        return pageData != null && pageData.length >= HEADER_SIZE && ByteUtil.bytesToInt(pageData, 0) == MAGIC;
    }

    /** 初始化页头为指定类型（校验和置 0，由写页时计算）。 */
    public static void init(byte[] pageData, byte pageType) {
        if (pageData.length < HEADER_SIZE) {
            throw new IllegalArgumentException("Page data too small for header");
        }
        ByteUtil.writeInt(pageData, 0, MAGIC);
        pageData[4] = pageType;
        pageData[5] = 0;
        ByteUtil.writeShort(pageData, 6, (short) HEADER_SIZE);
        ByteUtil.writeLong(pageData, 8, -1L);
        ByteUtil.writeInt(pageData, 16, 0);
        ByteUtil.writeInt(pageData, 20, 0);
    }

    // ==================== 读 ====================

    public static int readMagic(byte[] pageData) {
        return ByteUtil.bytesToInt(pageData, 0);
    }

    public static byte readPageType(byte[] pageData) {
        return pageData[4];
    }

    public static byte readFlags(byte[] pageData) {
        return pageData[5];
    }

    public static int readFreeSpaceOffset(byte[] pageData) {
        return ByteUtil.bytesToShort(pageData, 6) & 0xFFFF;
    }

    public static long readNextFreePageId(byte[] pageData) {
        return ByteUtil.bytesToLong(pageData, 8);
    }

    public static int readChecksum(byte[] pageData) {
        return ByteUtil.bytesToInt(pageData, 16);
    }

    // ==================== 写 ====================

    public static void writePageType(byte[] pageData, byte pageType) {
        pageData[4] = pageType;
    }

    public static void writeFlags(byte[] pageData, byte flags) {
        pageData[5] = flags;
    }

    public static void writeFreeSpaceOffset(byte[] pageData, int offset) {
        ByteUtil.writeShort(pageData, 6, (short) offset);
    }

    public static void writeNextFreePageId(byte[] pageData, long pageId) {
        ByteUtil.writeLong(pageData, 8, pageId);
    }

    // ==================== 校验和 ====================

    /** 计算并写入数据区（页头之后）的 CRC32 校验和。 */
    public static void computeAndWriteChecksum(byte[] pageData) {
        int crc = PageChecksum.crc32(pageData, HEADER_SIZE, pageData.length - HEADER_SIZE);
        ByteUtil.writeInt(pageData, 16, crc);
    }

    /** 校验数据区 CRC32 是否与页头一致。 */
    public static boolean verifyChecksum(byte[] pageData) {
        if (pageData.length <= HEADER_SIZE) {
            return true;
        }
        int expected = readChecksum(pageData);
        int actual = PageChecksum.crc32(pageData, HEADER_SIZE, pageData.length - HEADER_SIZE);
        return expected == actual;
    }
}
