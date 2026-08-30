package com.github.obhen233.txn;

/**
 * 隔离级别（P9）。
 * <ul>
 *   <li>{@link #REPEATABLE_READ}：快照在 {@code begin} 时固定（快照隔离）；</li>
 *   <li>{@link #READ_COMMITTED}：快照在每条语句读取时刷新到当前提交水位。</li>
 * </ul>
 */
public enum IsolationLevel {

    /** 快照隔离：整个事务看到 begin 时刻的提交水位（固定快照）。 */
    REPEATABLE_READ,

    /** 读已提交：每条语句读取时看到最新提交水位（语句级快照）。 */
    READ_COMMITTED
}
