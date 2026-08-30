package com.github.obhen233.txn;

import org.junit.Test;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * LockManager 单测：加锁/解锁、超时抛 {@link LockTimeoutException}、解锁后他人可获锁、键隔离。
 */
public class LockManagerTest {

    @Test
    public void testLockAndUnlock() {
        LockManager lm = new LockManager();
        String key = LockManager.keyOf("t", new byte[]{1, 2, 3});
        lm.lock(key, 100);      // 本线程可重入 + 立即获得
        lm.unlock(key);         // 释放后他人可获（此处本线程再获）
        lm.lock(key, 100);
        lm.unlock(key);
    }

    @Test
    public void testTimeoutThrows() throws InterruptedException {
        final LockManager lm = new LockManager();
        final String key = "k";
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean lockError = new AtomicBoolean();

        Thread holder = new Thread(() -> {
            lm.lock(key, 1000);
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            lm.unlock(key);
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));

        Thread waiter = new Thread(() -> {
            try {
                lm.lock(key, 50); // 被 holder 持有 → 50ms 内超时
                lockError.set(true); // 不应到达
            } catch (LockTimeoutException expected) {
                // ok
            } catch (RuntimeException e) {
                lockError.set(true);
            }
        });
        waiter.start();
        waiter.join(5000);
        release.countDown();
        holder.join(5000);

        assertFalse("waiter should have timed out", lockError.get());
    }

    @Test
    public void testUnlockAllowsOtherThread() throws InterruptedException {
        final LockManager lm = new LockManager();
        final String key = "k";
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean acquired = new AtomicBoolean();

        Thread holder = new Thread(() -> {
            lm.lock(key, 1000);
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            lm.unlock(key);
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));

        Thread waiter = new Thread(() -> {
            try {
                lm.lock(key, 2000); // holder 释放后获得
                acquired.set(true);
                lm.unlock(key);
            } catch (LockTimeoutException e) {
                acquired.set(false);
            }
        });
        waiter.start();
        // 让 waiter 先尝试等待，再释放 holder
        Thread.sleep(100);
        release.countDown();
        waiter.join(5000);
        holder.join(5000);

        assertTrue("waiter should acquire after holder releases", acquired.get());
    }

    @Test
    public void testKeyIsolation() throws InterruptedException {
        final LockManager lm = new LockManager();
        final String key1 = "a";
        final String key2 = "b";
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean acquired = new AtomicBoolean();

        Thread holder = new Thread(() -> {
            lm.lock(key1, 1000);
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            lm.unlock(key1);
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));

        Thread waiter = new Thread(() -> {
            try {
                lm.lock(key2, 500); // 不同键不受 key1 影响
                acquired.set(true);
                lm.unlock(key2);
            } catch (LockTimeoutException e) {
                acquired.set(false);
            }
        });
        waiter.start();
        waiter.join(5000);
        release.countDown();
        holder.join(5000);

        assertTrue("different keys should not contend", acquired.get());
    }

    @Test
    public void testReleaseAll() {
        LockManager lm = new LockManager();
        lm.lock("x", 100);
        lm.lock("y", 100);
        lm.releaseAll(Arrays.asList("x", "y"));
        // 释放后可再次获取（无泄漏）
        lm.lock("x", 100);
        lm.lock("y", 100);
        lm.releaseAll(Arrays.asList("x", "y"));
    }

    /** 锁键区分表与主键（同字节不同表不冲突）。 */
    @Test
    public void testLockKeyOfDistinguishesTables() {
        String a = LockManager.keyOf("t1", new byte[]{1});
        String b = LockManager.keyOf("t2", new byte[]{1});
        assertFalse(a.equals(b));
        assertTrue(a.equals(LockManager.keyOf("t1", new byte[]{1})));
    }
}
