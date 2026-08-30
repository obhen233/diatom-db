package com.github.obhen233.txn;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * TransactionManager 单测：事务号/提交序号单调递增、commitOfTxn 可见性、
 * abort 无提交序号、watermark。
 */
public class TransactionManagerTest {

    @Test
    public void testTxnIdMonotonic() {
        TransactionManager tm = new TransactionManager();
        long a = tm.begin(IsolationLevel.REPEATABLE_READ);
        long b = tm.begin(IsolationLevel.READ_COMMITTED);
        assertTrue("txnId should be monotonic", b > a);
        assertEquals(a + 1, b);
    }

    @Test
    public void testCommitSeqMonotonicAndCommitOf() {
        TransactionManager tm = new TransactionManager();
        long t1 = tm.begin(IsolationLevel.REPEATABLE_READ);
        long t2 = tm.begin(IsolationLevel.REPEATABLE_READ);
        long s1 = tm.commit(t1);
        long s2 = tm.commit(t2);
        assertTrue("commit seq should be monotonic", s2 > s1);
        assertEquals(s1, tm.commitOf(t1).longValue());
        assertEquals(s2, tm.commitOf(t2).longValue());
    }

    @Test
    public void testAbortHasNoCommitSeq() {
        TransactionManager tm = new TransactionManager();
        long t1 = tm.begin(IsolationLevel.REPEATABLE_READ);
        long t2 = tm.begin(IsolationLevel.REPEATABLE_READ);
        tm.abort(t1);
        long s2 = tm.commit(t2);
        assertNull("aborted txn should have no commit seq", tm.commitOf(t1));
        assertEquals(s2, tm.commitOf(t2).longValue());
    }

    @Test
    public void testWatermark() {
        TransactionManager tm = new TransactionManager();
        assertEquals(0, tm.watermark());
        long t1 = tm.begin(IsolationLevel.REPEATABLE_READ);
        tm.commit(t1);
        assertEquals(1, tm.watermark());
        long t2 = tm.begin(IsolationLevel.REPEATABLE_READ);
        tm.abort(t2); // 中止不推进水位
        assertEquals(1, tm.watermark());
        long t3 = tm.begin(IsolationLevel.REPEATABLE_READ);
        tm.commit(t3);
        assertEquals(2, tm.watermark());
    }

    @Test
    public void testCommittedVersionsVisibleAfterCommit() {
        TransactionManager tm = new TransactionManager();
        long t1 = tm.begin(IsolationLevel.REPEATABLE_READ);
        long t2 = tm.begin(IsolationLevel.REPEATABLE_READ);
        tm.commit(t1);
        // t2 的提交发生在 t1 之后 → commitOf 更大
        tm.commit(t2);
        assertNotNull(tm.commitOf(t1));
        assertNotNull(tm.commitOf(t2));
        assertTrue(tm.commitOf(t2) > tm.commitOf(t1));
    }

    @Test
    public void testUnknownTxnNoCommitSeq() {
        TransactionManager tm = new TransactionManager();
        assertNull(tm.commitOf(999L));
    }

    /**
     * #40 D7：commit 顺序契约——冲突检测先于提交序号登记，committedRows 应用后于登记。
     * 快照 = 水位 N 的读者保证看到全部 commitOf ≤ N 的提交。
     */
    @Test
    public void testCommitOrderingConflictCheckBeforeRegisterBeforeApply() {
        TransactionManager tm = new TransactionManager();
        LockManager locks = new LockManager();
        final List<String> order = new ArrayList<>();
        final long[] seqAtConflictCheck = {-1L};
        final long[] seqAtApply = {-1L};
        TransactionContext.CommitHandler handler = new TransactionContext.CommitHandler() {
            @Override
            public void conflictCheck(Transaction txn) {
                order.add("conflictCheck");
                Long s = tm.commitOf(txn.txnId());
                seqAtConflictCheck[0] = s == null ? -1 : s;
            }

            @Override
            public void applyCommit(Transaction txn) {
                order.add("applyCommit");
                Long s = tm.commitOf(txn.txnId());
                seqAtApply[0] = s == null ? -1 : s;
            }
        };
        TransactionContext ctx = new TransactionContext(tm, locks, handler);
        Transaction txn = ctx.begin(IsolationLevel.REPEATABLE_READ);
        long txnId = txn.txnId();
        assertEquals(txnId, ctx.commit());
        assertEquals(Arrays.asList("conflictCheck", "applyCommit"), order);
        assertEquals("conflict detection must precede seq registration", -1, seqAtConflictCheck[0]);
        assertTrue("committedRows apply must see registered seq", seqAtApply[0] > 0);
        assertEquals(seqAtApply[0], tm.watermark());
        assertEquals(seqAtApply[0], tm.commitOf(txnId).longValue());
        assertNull("current cleared after commit", ctx.current());
    }

    /** #40 D7：冲突检测失败的中止事务不登记提交序号（naive 重排会使中止版本可见）。 */
    @Test
    public void testConflictAbortDoesNotRegisterSeq() {
        TransactionManager tm = new TransactionManager();
        LockManager locks = new LockManager();
        TransactionContext.CommitHandler handler = new TransactionContext.CommitHandler() {
            @Override
            public void conflictCheck(Transaction txn) {
                throw new CommitConflictException("conflict");
            }

            @Override
            public void applyCommit(Transaction txn) {
                fail("applyCommit must not be called when conflictCheck throws");
            }
        };
        TransactionContext ctx = new TransactionContext(tm, locks, handler);
        Transaction txn = ctx.begin(IsolationLevel.REPEATABLE_READ);
        long txnId = txn.txnId();
        try {
            ctx.commit();
            fail("commit should throw CommitConflictException");
        } catch (CommitConflictException expected) {
            // ok
        }
        assertNull("aborted txn must not be registered", tm.commitOf(txnId));
        assertEquals("watermark must not advance on aborted commit", 0, tm.watermark());
        assertNull("current cleared after aborted commit", ctx.current());
    }

    // ==================== #17 B2 minActiveSnapshot O(1) 缓存 ====================

    @Test
    public void testMinActiveSnapshotBasic() {
        TransactionManager tm = new TransactionManager();
        assertEquals("empty → watermark", 0, tm.minActiveSnapshot());
        tm.registerActive(1L, 5L);
        tm.registerActive(2L, 2L);
        tm.registerActive(3L, 9L);
        assertEquals(2L, tm.minActiveSnapshot());
    }

    @Test
    public void testMinActiveRisesAfterUnregisterMin() {
        TransactionManager tm = new TransactionManager();
        tm.registerActive(1L, 5L);
        tm.registerActive(2L, 2L);
        tm.registerActive(3L, 9L);
        assertEquals(2L, tm.minActiveSnapshot());
        tm.unregisterActive(2L); // 移除最小值 → 升到 5
        assertEquals(5L, tm.minActiveSnapshot());
        tm.unregisterActive(1L);
        assertEquals(9L, tm.minActiveSnapshot());
        tm.unregisterActive(3L);
        assertEquals("empty again → watermark", 0, tm.minActiveSnapshot());
    }

    @Test
    public void testMinActiveAfterUpdateSnapshot() {
        TransactionManager tm = new TransactionManager();
        tm.registerActive(1L, 10L);
        tm.registerActive(2L, 20L);
        assertEquals(10L, tm.minActiveSnapshot());
        tm.updateActiveSnapshot(1L, 15L); // RC 刷新升高
        assertEquals(15L, tm.minActiveSnapshot());
        tm.updateActiveSnapshot(2L, 5L); // 刷新降低
        assertEquals(5L, tm.minActiveSnapshot());
    }

    @Test
    public void testMinActiveConcurrent() throws Exception {
        final TransactionManager tm = new TransactionManager();
        final AtomicBoolean fail = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            // 读者：重复读取 minActiveSnapshot，必须 >= 0 且不抛异常（竞态下缓存语义保持）
            CountDownLatch start = new CountDownLatch(1);
            for (int r = 0; r < 4; r++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 20000; i++) {
                            long m = tm.minActiveSnapshot();
                            if (m < 0) {
                                fail.set(true);
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (RuntimeException e) {
                        fail.set(true);
                    }
                });
            }
            for (int w = 0; w < 4; w++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 10000; i++) {
                            long id = i;
                            tm.registerActive(id, id % 100);
                            tm.updateActiveSnapshot(id, (id + 1) % 100);
                            tm.unregisterActive(id);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (RuntimeException e) {
                        fail.set(true);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue("concurrent minActiveSnapshot must not fail", pool.awaitTermination(60, TimeUnit.SECONDS));
            assertTrue("no reader/writer crash", !fail.get());
            assertEquals("all writers finished → empty → watermark", 0, tm.minActiveSnapshot());
        } finally {
            pool.shutdownNow();
        }
    }
}
