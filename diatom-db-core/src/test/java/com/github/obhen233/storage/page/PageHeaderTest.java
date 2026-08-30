package com.github.obhen233.storage.page;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PageHeaderTest {

    @Test
    public void testInitAndRead() {
        byte[] page = new byte[8192];
        PageHeader.init(page, PageHeader.PAGE_TYPE_DATA);

        assertTrue(PageHeader.isValid(page));
        assertEquals(PageHeader.MAGIC, PageHeader.readMagic(page));
        assertEquals(PageHeader.PAGE_TYPE_DATA, PageHeader.readPageType(page));
        assertEquals(PageHeader.HEADER_SIZE, PageHeader.readFreeSpaceOffset(page));
        assertEquals(-1L, PageHeader.readNextFreePageId(page));
    }

    @Test
    public void testWriteFields() {
        byte[] page = new byte[8192];
        PageHeader.init(page, PageHeader.PAGE_TYPE_INDEX);
        PageHeader.writeFreeSpaceOffset(page, 512);
        PageHeader.writeNextFreePageId(page, 42L);
        PageHeader.writeFlags(page, (byte) 0x01);

        assertEquals(PageHeader.PAGE_TYPE_INDEX, PageHeader.readPageType(page));
        assertEquals(512, PageHeader.readFreeSpaceOffset(page));
        assertEquals(42L, PageHeader.readNextFreePageId(page));
        assertEquals(0x01, PageHeader.readFlags(page));
    }

    @Test
    public void testChecksumRoundTrip() {
        byte[] page = new byte[8192];
        PageHeader.init(page, PageHeader.PAGE_TYPE_DATA);
        // 写入数据区
        Random rnd = new Random(1);
        for (int i = PageHeader.HEADER_SIZE; i < 4096; i++) {
            page[i] = (byte) rnd.nextInt(256);
        }
        PageHeader.computeAndWriteChecksum(page);
        assertTrue(PageHeader.verifyChecksum(page));

        // 篡改数据区 -> 校验失败
        page[3000] ^= 0x55;
        assertFalse(PageHeader.verifyChecksum(page));
    }

    @Test
    public void testInvalidMagic() {
        byte[] page = new byte[8192];
        assertFalse(PageHeader.isValid(page)); // 全 0 不是合法魔数
    }
}
