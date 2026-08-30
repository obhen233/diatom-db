package com.github.obhen233.txn;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.row.RowVersionStore;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * RowVersionStore 单测：MVCC 可见性——自己的未提交写、按快照过滤已提交、墓碑隐藏、
 * abort 不可见、链头优先、first-committer-wins 冲突检测。
 */
public class RowVersionStoreTest {

    /** 用 map 模拟 TransactionManager.commitOf（测试不依赖真实 TM）。 */
    private static final class CommitOf {
        private final ConcurrentHashMap<Long, Long> map = new ConcurrentHashMap<>();

        void commit(long txnId, long seq) {
            map.put(txnId, seq);
        }

        Long apply(Long txnId) {
            return map.get(txnId);
        }

        Function<Long, Long> fn() {
            return this::apply;
        }
    }

    private static PK pk(long id) {
        return new PK(ByteUtil.longToBytes(id));
    }

    private static Row row(long id, String name) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 2);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static String name(Row r) {
        return r == null ? null : new String(r.get(1), StandardCharsets.UTF_8);
    }

    @Test
    public void testOwnUncommittedVisible() {
        RowVersionStore store = new RowVersionStore();
        CommitOf c = new CommitOf();
        store.putVersion(pk(1), new Version(5L, row(1, "mine")));
        // 读者=创建者：未提交也可见（read-your-writes）
        assertEquals("mine", name(store.visibleRow(pk(1), 5L, 0L, c.fn())));
        // 其它读者看不到未提交
        assertNull(store.visibleRow(pk(1), 99L, 0L, c.fn()));
    }

    @Test
    public void testCommittedVisibleWithinSnapshot() {
        RowVersionStore store = new RowVersionStore();
        CommitOf c = new CommitOf();
        store.putVersion(pk(1), new Version(5L, row(1, "a")));
        c.commit(5L, 7L);
        // 快照 >= 提交序号 → 可见
        assertEquals("a", name(store.visibleRow(pk(1), -1L, 7L, c.fn())));
        // 快照 < 提交序号 → 不可见
        assertNull(store.visibleRow(pk(1), -1L, 6L, c.fn()));
    }

    @Test
    public void testTombstoneHides() {
        RowVersionStore store = new RowVersionStore();
        CommitOf c = new CommitOf();
        store.putVersion(pk(1), new Version(5L, null)); // DELETE 墓碑
        c.commit(5L, 7L);
        assertNull("tombstone 对可见读者应隐藏该行", store.visibleRow(pk(1), -1L, 7L, c.fn()));
        assertNull(store.visibleRow(pk(1), -1L, 99L, c.fn()));
    }

    @Test
    public void testAbortedInvisible() {
        RowVersionStore store = new RowVersionStore();
        CommitOf c = new CommitOf();
        store.putVersion(pk(1), new Version(5L, row(1, "ghost")));
        // 5 号事务从未提交（无 commitOf）→ 永不可见
        assertNull(store.visibleRow(pk(1), -1L, Long.MAX_VALUE, c.fn()));
        assertNull(store.visibleRow(pk(1), 99L, Long.MAX_VALUE, c.fn()));
    }

    @Test
    public void testChainHeadPriority() {
        RowVersionStore store = new RowVersionStore();
        CommitOf c = new CommitOf();
        store.putVersion(pk(1), new Version(5L, row(1, "old")));
        store.putVersion(pk(1), new Version(6L, row(1, "new"))); // 链头（新）
        c.commit(5L, 5L);
        c.commit(6L, 6L);
        // 快照 6：链头（新）可见
        assertEquals("new", name(store.visibleRow(pk(1), -1L, 6L, c.fn())));
        // 快照 5：新不可见 → 回退到旧
        assertEquals("old", name(store.visibleRow(pk(1), -1L, 5L, c.fn())));
    }

    @Test
    public void testConflictingCommitDetectsCommittedAfterSnapshot() {
        RowVersionStore store = new RowVersionStore();
        CommitOf c = new CommitOf();
        store.putVersion(pk(1), new Version(5L, row(1, "a")));
        c.commit(5L, 6L);
        // 我的快照 5 < 他人提交序号 6 → 冲突
        Long conflict = store.conflictingCommit(pk(1), 99L, 5L, c.fn());
        assertNotNull(conflict);
        assertEquals(5L, conflict.longValue());
        // 我的快照 6 >= 6 → 无冲突
        assertNull(store.conflictingCommit(pk(1), 99L, 6L, c.fn()));
        // 自己的版本不算冲突
        assertNull(store.conflictingCommit(pk(1), 5L, 5L, c.fn()));
    }

    @Test
    public void testCommitAppliedUpdatesCommittedRows() {
        RowVersionStore store = new RowVersionStore();
        store.commitApplied(pk(1), row(1, "live"));
        assertTrue(store.hasCommitted(pk(1)));
        assertEquals(1, store.committedCount());
        assertNotNull(store.committedRow(pk(1)));

        store.commitApplied(pk(1), null); // 墓碑 → 移除
        assertTrue(!store.hasCommitted(pk(1)));
        assertEquals(0, store.committedCount());
        assertNull(store.committedRow(pk(1)));
    }
}
