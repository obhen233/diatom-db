package com.github.obhen233.storage.page;

import java.util.zip.CRC32;

/**
 * 页校验和：CRC32，用于检测页数据损坏。
 */
public final class PageChecksum {

    private PageChecksum() {
    }

    /** 计算指定区域的 CRC32 校验和。 */
    public static int crc32(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }
}
