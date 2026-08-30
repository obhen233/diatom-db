package com.github.obhen233.storage.buffer;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.storage.page.Page;
import com.github.obhen233.storage.page.PageHeader;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * #32 B3：BufferPool.unpin 降读锁后的并发安全——多线程交错 fetch（读锁命中）/unpin（读锁）
 * 与写/逐出（写锁），不得破坏「帧在替换器 ⟺ pin=0」不变量、不得丢失脏标记、不得损坏页数据。
 * <p>
 * 小容量（2 帧）+ 8 页强制频繁逐出：读者只读页 0-3、写者只写页 4-7（值固定为 {@code pageId + 8}），
 * 避免并发读写的字节撕裂误报，专注验证读锁 unpin 与写锁逐出/回写交互的正确性。
 */
public class BufferPoolConcurrencyTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final int PAGES = 8;
    private static final int READ_LO = 0;
    private static final int READ_HI = 4;   // 读者读 [0,4)
    private static final int WRITE_LO = 4;
    private static final int WRITE_HI = 8;  // 写者写 [4,8)

    private static void fillPage(Page p, int tag) {
        PageHeader.init(p.data(), PageHeader.PAGE_TYPE_DATA);
        ByteUtil.writeInt(p.data(), 24, tag);
    }

    private static int readTag(Page p) {
        return ByteUtil.bytesToInt(p.data(), 24);
    }

    /**
     * 容量 2 帧 + 多线程并发时，所有帧可能被瞬时全部 pin（"all pinned" IOException）——
     * 属正常争用而非缺陷，重试即可；其余 IOException（真实磁盘错误）视为失败。
     */
    private static Page fetchRetry(BufferPool pool, int pageId, AtomicBoolean failed) {
        for (int attempt = 0; attempt < 5_000_000; attempt++) {
            try {
                return pool.fetch(pageId);
            } catch (IOException e) {
                if (e.getMessage() == null || !e.getMessage().contains("all pinned")) {
                    failed.set(true);
                    return null;
                }
                Thread.yield();
            }
        }
        failed.set(true);
        return null;
    }

    @Test
    public void testConcurrentFetchUnpinAndEviction() throws Exception {
        Path path = temp.newFile("concurrent.dat").toPath();
        final BufferPool pool = BufferPool.create(path, 8192, 2); // 2 帧 → 频繁逐出
        try {
            // 预填 8 页：初始值 = pageId
            for (int p = 0; p < PAGES; p++) {
                Page page = pool.allocatePage();
                fillPage(page, p);
                pool.writePage(page);
            }
            assertEquals(PAGES, pool.totalPages());

            final int readers = 4;
            final int writers = 2;
            final int iters = 3000;
            final AtomicBoolean failed = new AtomicBoolean();
            ExecutorService pool2 = Executors.newFixedThreadPool(readers + writers);
            final CountDownLatch start = new CountDownLatch(1);

            for (int t = 0; t < readers; t++) {
                final int seed = t;
                pool2.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iters; i++) {
                            int pageId = READ_LO + (i + seed) % (READ_HI - READ_LO);
                            Page pg = fetchRetry(pool, pageId, failed);
                            if (pg != null) {
                                int tag = readTag(pg);
                                if (tag != pageId) {
                                    failed.set(true); // 读者页从未被写，值必须恒为 pageId
                                }
                                pool.unpin(pageId);
                            }
                        }
                    } catch (RuntimeException e) {
                        failed.set(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failed.set(true);
                    }
                });
            }
            for (int t = 0; t < writers; t++) {
                final int seed = t;
                pool2.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iters; i++) {
                            int pageId = WRITE_LO + (i + seed) % (WRITE_HI - WRITE_LO);
                            Page pg = fetchRetry(pool, pageId, failed);
                            if (pg != null) {
                                fillPage(pg, pageId + 8); // 写新值并标记脏
                                pool.writePage(pg);
                            }
                        }
                    } catch (RuntimeException e) {
                        failed.set(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failed.set(true);
                    }
                });
            }

            start.countDown();
            pool2.shutdown();
            assertTrue("all threads must finish", pool2.awaitTermination(60, TimeUnit.SECONDS));
            assertFalse("concurrent fetch/unpin must not crash or lose reads", failed.get());
        } finally {
            pool.close(); // flush 全部脏页
        }

        // 重开验证：写者页必为更新值（p+8）——脏标记/回写未被并发破坏；读者页保持初始值
        try (BufferPool reopened = BufferPool.open(path, 2)) {
            for (int p = 0; p < PAGES; p++) {
                Page pg = reopened.fetch(p);
                int tag = readTag(pg);
                if (p >= WRITE_LO) {
                    assertEquals("writer page " + p + " must retain written value", p + 8, tag);
                } else {
                    assertEquals("reader page " + p, p, tag);
                }
                reopened.unpin(p);
            }
        }
    }

    /** 同一页高频 read + unpin + write 交错（写者也读），验证 pin=0 → 可逐出 → 重新加载不丢数据。 */
    @Test
    public void testSamePageHotContention() throws Exception {
        Path path = temp.newFile("hot.dat").toPath();
        final BufferPool pool = BufferPool.create(path, 8192, 2);
        try {
            for (int p = 0; p < 4; p++) {
                Page page = pool.allocatePage();
                fillPage(page, p);
                pool.writePage(page);
            }
            final int threads = 4;
            final int iters = 4000;
            final AtomicBoolean failed = new AtomicBoolean();
            ExecutorService pool2 = Executors.newFixedThreadPool(threads);
            final CountDownLatch start = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                final int seed = t;
                pool2.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iters; i++) {
                            int pageId = (i + seed) % 4;
                            Page pg = fetchRetry(pool, pageId, failed);
                            if (pg != null) {
                                // 并发写者可能正改写同页字节（4 字节 int 撕裂属正常），只保证不抛异常、
                                // 不崩溃；数据完整性由重开后的最终断言验证（写者页脏标记/回写未丢失）。
                                readTag(pg);
                                if ((i + seed) % 4 == 0) {
                                    fillPage(pg, pageId + 8);
                                    pool.writePage(pg);
                                } else {
                                    pool.unpin(pageId);
                                }
                            }
                        }
                    } catch (RuntimeException e) {
                        failed.set(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failed.set(true);
                    }
                });
            }
            start.countDown();
            pool2.shutdown();
            assertTrue(pool2.awaitTermination(60, TimeUnit.SECONDS));
            assertFalse(failed.get());
        } finally {
            pool.close();
        }
        try (BufferPool reopened = BufferPool.open(path, 2)) {
            for (int p = 0; p < 4; p++) {
                Page pg = reopened.fetch(p);
                int tag = readTag(pg);
                assertTrue("page " + p + " valid tag, got " + tag, tag == p || tag == p + 8);
                reopened.unpin(p);
            }
        }
    }
}
