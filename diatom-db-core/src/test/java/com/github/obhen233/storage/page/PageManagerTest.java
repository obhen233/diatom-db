package com.github.obhen233.storage.page;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class PageManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testAllocateAndWriteRead() throws Exception {
        Path file = tmp.newFile("test.db").toPath();
        try (PageManager pm = PageManager.create(file)) {
            assertEquals(8192, pm.pageSize());
            assertEquals(0, pm.totalPages());

            Page p0 = pm.allocatePage();
            assertEquals(0, p0.pageId());
            Page p1 = pm.allocatePage();
            assertEquals(1, p1.pageId());
            assertEquals(2, pm.totalPages());

            // 写入数据
            byte[] payload = "hello page".getBytes("UTF-8");
            System.arraycopy(payload, 0, p0.data(), PageHeader.HEADER_SIZE, payload.length);
            pm.writePage(p0);

            // 读回
            Page back = pm.readPage(0);
            byte[] got = Arrays.copyOfRange(back.data(), PageHeader.HEADER_SIZE, PageHeader.HEADER_SIZE + payload.length);
            assertEquals("hello page", new String(got, "UTF-8"));
        }
    }

    @Test
    public void testFreeListReuse() throws Exception {
        Path file = tmp.newFile("reuse.db").toPath();
        try (PageManager pm = PageManager.create(file)) {
            Page a = pm.allocatePage(); // 0
            Page b = pm.allocatePage(); // 1
            pm.writePage(a);
            pm.writePage(b);
            assertEquals(2, pm.totalPages());

            pm.freePage(1);
            assertEquals(1, pm.freePageHead());

            Page c = pm.allocatePage(); // 应复用 1
            assertEquals(1, c.pageId());
            assertEquals(2, pm.totalPages()); // 未新增

            Page d = pm.allocatePage(); // 空闲链表空，追加 2
            assertEquals(2, d.pageId());
            assertEquals(3, pm.totalPages());
        }
    }

    @Test
    public void testPersistenceAcrossReopen() throws Exception {
        Path file = tmp.newFile("persist.db").toPath();
        byte[] payload = "persist me".getBytes("UTF-8");
        long pageId;
        try (PageManager pm = PageManager.create(file)) {
            Page p = pm.allocatePage();
            pageId = p.pageId();
            System.arraycopy(payload, 0, p.data(), PageHeader.HEADER_SIZE, payload.length);
            pm.writePage(p);
            pm.close();
        }

        // 重新打开
        try (PageManager pm = PageManager.open(file)) {
            Page back = pm.readPage(pageId);
            byte[] got = Arrays.copyOfRange(back.data(), PageHeader.HEADER_SIZE, PageHeader.HEADER_SIZE + payload.length);
            assertEquals("persist me", new String(got, "UTF-8"));
        }
    }

    @Test
    public void testCorruptionDetected() throws Exception {
        Path file = tmp.newFile("corrupt.db").toPath();
        long pageId;
        try (PageManager pm = PageManager.create(file)) {
            Page p = pm.allocatePage();
            pageId = p.pageId();
            pm.writePage(p);
        }

        // 直接篡改文件数据区
        byte[] raw = Files.readAllBytes(file);
        raw[PageHeader.HEADER_SIZE + 100] ^= 0x7F;
        Files.write(file, raw);

        try (PageManager pm = PageManager.open(file)) {
            IOException ex = assertThrows(IOException.class, () -> pm.readPage(pageId));
            assertTrue(ex.getMessage().contains("Checksum"));
        }
    }

    @Test
    public void testOpenNonDiatomFileRejected() throws Exception {
        Path file = tmp.newFile("notdb.bin").toPath();
        Files.write(file, new byte[128]);
        assertThrows(IOException.class, () -> PageManager.open(file));
    }

    @Test
    public void testReadOutOfRangeRejected() throws Exception {
        Path file = tmp.newFile("range.db").toPath();
        try (PageManager pm = PageManager.create(file)) {
            pm.allocatePage();
            assertThrows(IOException.class, () -> pm.readPage(100));
        }
    }
}
