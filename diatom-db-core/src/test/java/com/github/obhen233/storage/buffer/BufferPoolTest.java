package com.github.obhen233.storage.buffer;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageHeader;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 缓冲池单测：命中/未命中计数、脏页逐出写回、pin 阻止逐出、freePage 归还帧、flush 刷脏、暖缓存二次扫描。
 */
public class BufferPoolTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    /** 初始化页头并写入一个 int 载荷（保证重开时魔数/校验和合法）。 */
    private static void fillPage(Page p, int tag) {
        PageHeader.init(p.data(), PageHeader.PAGE_TYPE_DATA);
        ByteUtil.writeInt(p.data(), 24, tag);
    }

    private static int readTag(Page p) {
        return ByteUtil.bytesToInt(p.data(), 24);
    }

    @Test
    public void testFetchHitAndMiss() throws IOException {
        Path path = temp.newFile("hit.dat").toPath();
        try (BufferPool pool = BufferPool.create(path, 8192, 4)) {
            Page a = pool.allocatePage();
            fillPage(a, 111);
            pool.writePage(a);

            // 刚分配且写回：仍在缓存 → fetch 命中，miss 不增长
            Page got = pool.fetch(0);
            assertEquals(111, readTag(got));
            pool.unpin(0);
            assertEquals(0, pool.misses());
            assertTrue(pool.hits() >= 1);
        }
        // 重开：首次 fetch 为 miss（从磁盘加载）
        try (BufferPool pool = BufferPool.open(path, 4)) {
            Page got = pool.fetch(0);
            assertEquals(111, readTag(got));
            pool.unpin(0);
            assertEquals(1, pool.misses());
            assertEquals(0, pool.hits());

            // 再次 fetch → 命中，miss 不变
            Page got2 = pool.fetch(0);
            assertEquals(111, readTag(got2));
            pool.unpin(0);
            assertEquals(1, pool.misses());
            assertEquals(1, pool.hits());
        }
    }

    @Test
    public void testDirtyEvictionWriteBack() throws IOException {
        Path path = temp.newFile("dirty.dat").toPath();
        try (BufferPool pool = BufferPool.create(path, 8192, 2)) {
            for (int i = 0; i < 3; i++) {
                Page p = pool.allocatePage();
                fillPage(p, 1000 + i);
                pool.writePage(p);
            }
            // 容量 2、分配 3 页 → 第 3 次分配必然淘汰脏页并写回
        }
        try (BufferPool pool = BufferPool.open(path, 2)) {
            for (int i = 0; i < 3; i++) {
                Page got = pool.fetch(i);
                assertEquals(1000 + i, readTag(got));
                pool.unpin(i);
            }
        }
    }

    @Test
    public void testPinPreventsEviction() throws IOException {
        Path path = temp.newFile("pin.dat").toPath();
        try (BufferPool pool = BufferPool.create(path, 8192, 1)) {
            Page a = pool.allocatePage(); // page 0，预留帧
            fillPage(a, 1);
            pool.writePage(a);           // 释放 → 可逐出（脏）
            Page pinned = pool.fetch(0); // 命中并 pin → 唯一帧不可逐出

            try {
                pool.allocatePage();     // 需新帧，但无空闲且唯一帧被 pin
                fail("expected IOException when no evictable frame");
            } catch (IOException e) {
                // expected
            }

            pool.unpin(0);               // pin=0 → 可逐出
            Page b = pool.allocatePage(); // 逐出 page0（脏→写回）后分配 page1
            assertEquals(1, b.pageId());
            fillPage(b, 2);
            pool.writePage(b);
        }
        // page0 在逐出时写回，重开可读
        try (BufferPool pool = BufferPool.open(path, 1)) {
            assertEquals(1, readTag(pool.fetch(0)));
            pool.unpin(0);
            assertEquals(2, readTag(pool.fetch(1)));
            pool.unpin(1);
        }
    }

    @Test
    public void testFreePageReturnsFrameAndRecyclesPageId() throws IOException {
        Path path = temp.newFile("free.dat").toPath();
        try (BufferPool pool = BufferPool.create(path, 8192, 2)) {
            Page a = pool.allocatePage();
            fillPage(a, 1);
            pool.writePage(a);           // page 0
            Page b = pool.allocatePage();
            fillPage(b, 2);
            pool.writePage(b);           // page 1

            pool.freePage(0);            // 释放 → 帧与页号 0 回到空闲池

            Page c = pool.allocatePage(); // 复用空闲页号 0
            assertEquals(0, c.pageId());
            fillPage(c, 3);
            pool.writePage(c);

            Page d = pool.allocatePage(); // 追加新页号 2
            assertEquals(2, d.pageId());
            fillPage(d, 4);
            pool.writePage(d);
        }
    }

    @Test
    public void testFlushWritesAllDirty() throws IOException {
        Path path = temp.newFile("flush.dat").toPath();
        try (BufferPool pool = BufferPool.create(path, 8192, 4)) {
            Page a = pool.allocatePage();
            fillPage(a, 5);
            pool.writePage(a);
            Page b = pool.allocatePage();
            fillPage(b, 6);
            pool.writePage(b);
            pool.flush();
        }
        try (BufferPool pool = BufferPool.open(path, 4)) {
            assertEquals(5, readTag(pool.fetch(0)));
            pool.unpin(0);
            assertEquals(6, readTag(pool.fetch(1)));
            pool.unpin(1);
        }
    }

    @Test
    public void testWarmCacheMissCountStable() throws IOException {
        Path path = temp.newFile("warm.dat").toPath();
        int n = 3;
        try (BufferPool pool = BufferPool.create(path, 8192, 4)) {
            for (int i = 0; i < n; i++) {
                Page p = pool.allocatePage();
                fillPage(p, i);
                pool.writePage(p);
            }
            assertEquals(0, pool.misses()); // 分配不计 miss
        }
        try (BufferPool pool = BufferPool.open(path, 4)) {
            for (int i = 0; i < n; i++) { // 第一遍：全 miss
                Page p = pool.fetch(i);
                assertEquals(i, readTag(p));
                pool.unpin(i);
            }
            assertEquals(n, pool.misses());
            assertEquals(0, pool.hits());

            for (int i = 0; i < n; i++) { // 第二遍：全命中
                Page p = pool.fetch(i);
                assertEquals(i, readTag(p));
                pool.unpin(i);
            }
            assertEquals(n, pool.misses());
            assertEquals(n, pool.hits());
            assertEquals(2L * n, pool.accessCount());
        }
    }

    @Test
    public void testLruPolicyWorks() throws IOException {
        Path path = temp.newFile("lru.dat").toPath();
        try (BufferPool pool = BufferPool.create(path, 8192, 2, "lru")) {
            assertEquals("lru", pool.policy());
            for (int i = 0; i < 3; i++) {
                Page p = pool.allocatePage();
                fillPage(p, 2000 + i);
                pool.writePage(p);
            }
        }
        try (BufferPool pool = BufferPool.open(path, 2, "lru")) {
            for (int i = 0; i < 3; i++) {
                Page got = pool.fetch(i);
                assertEquals(2000 + i, readTag(got));
                pool.unpin(i);
            }
        }
    }

    @Test
    public void testUnknownPolicyRejected() throws IOException {
        Path path = temp.newFile("bad.dat").toPath();
        try {
            BufferPool.create(path, 8192, 4, "fifo");
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            // expected
        }
    }
}
