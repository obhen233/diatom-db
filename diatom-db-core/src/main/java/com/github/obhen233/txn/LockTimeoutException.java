package com.github.obhen233.txn;

/**
 * 行锁等待超时（P9）：{@link LockManager#lock} 在超时时间内未获取锁即抛此异常，
 * 用于规避死锁（等待超时放弃，而非无限阻塞）。
 */
public class LockTimeoutException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public LockTimeoutException(String message) {
        super(message);
    }

    public LockTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
