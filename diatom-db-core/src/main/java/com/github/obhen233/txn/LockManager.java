package com.github.obhen233.txn;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 行锁管理器（P9）：以字符串锁键映射 {@link ReentrantLock}。
 * <p>
 * 锁键 = {@code table + '\u0000' + Arrays.toString(pkBytes)}（{@link #keyOf}）。
 * {@link #lock(String, long)} 用 {@code tryLock} 超时等待：超时抛
 * {@link LockTimeoutException}（死锁规避——等待超时放弃，不无限阻塞）。
 * 写锁由持有者保留到事务 commit/rollback（{@link #releaseAll} 统一释放）。
 * <p>
 * 注意：同一事务对同一键重复写时，{@link LockManager} 仍会重入计数；调用方应在
 * 已持有该键锁时跳过重复获取（见 RowMvccEngine#acquireLock）。
 * <p>
 * 条目回收：每个 {@link LockEntry} 带引用计数（{@code lock()} 进入时 +1、finally 释放时 -1），
 * 仅当引用为 0 且锁未被持有时才从 map 移除——避免「某线程已拿到锁实例引用、条目却被移除，
 * 另一线程创建新锁实例」导致的互斥失效。长时间运行下已释放的行锁不再常驻内存。
 */
public final class LockManager {

    private final ConcurrentHashMap<String, LockEntry> locks = new ConcurrentHashMap<>();
    private final Object mutex = new Object();

    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int refs; // 进入 lock() 的线程数（mutex 保护）
    }

    /** 构造锁键：表名 + 分隔符 + 主键字节的数组字符串。 */
    public static String keyOf(String table, byte[] pkBytes) {
        return table + '\u0000' + java.util.Arrays.toString(pkBytes);
    }

    /** 获取锁（可中断、超时）。成功返回；超时抛 {@link LockTimeoutException}。 */
    public void lock(String key, long timeoutMs) {
        LockEntry e;
        synchronized (mutex) {
            e = locks.computeIfAbsent(key, k -> new LockEntry());
            e.refs++; // 持有引用：在获取锁期间禁止移除该条目
        }
        try {
            boolean acquired;
            try {
                acquired = e.lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new LockTimeoutException("interrupted while waiting for lock: " + key, ex);
            }
            if (!acquired) {
                throw new LockTimeoutException("lock timeout after " + timeoutMs + "ms: " + key);
            }
        } finally {
            releaseRef(key, e);
        }
    }

    /** 释放锁；锁不存在或未被当前线程持有则忽略（防御）。 */
    public void unlock(String key) {
        synchronized (mutex) {
            LockEntry e = locks.get(key);
            if (e == null) {
                return;
            }
            if (e.lock.isHeldByCurrentThread()) {
                e.lock.unlock();
            }
            if (e.refs <= 0 && !e.lock.isLocked()) {
                locks.remove(key, e);
            }
        }
    }

    /** 批量释放（事务提交/回滚时）。 */
    public void releaseAll(Collection<String> keys) {
        for (String k : keys) {
            unlock(k);
        }
    }

    /** lock() 收尾：归还引用；无引用且无人持锁时可移除条目。 */
    private void releaseRef(String key, LockEntry e) {
        synchronized (mutex) {
            e.refs--;
            if (e.refs <= 0 && !e.lock.isLocked()) {
                locks.remove(key, e);
            }
        }
    }
}
