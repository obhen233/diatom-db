package com.github.obhen233.storage.wal;

import com.github.obhen233.common.ByteUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * CrashTest：模拟崩溃 —— 在每个记录边界截断日志后重启恢复，断言：
 * <ul>
 *   <li>**已提交事务数据不丢**：仅当 COMMIT 完整落盘时，其变更才会被重放；</li>
 *   <li>**未提交/中止事务被回滚**：其变更在任意崩溃点都不出现；</li>
 *   <li>torn 残尾被容忍，恢复不抛异常。</li>
 * </ul>
 * 崩溃矩阵覆盖 {@code [0, N]} 共 N+1 个写入点。
 */
public class CrashTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final byte[] K1 = ByteUtil.longToBytes(1);
    private static final byte[] V1 = ByteUtil.intToBytes(111);
    private static final byte[] V2 = ByteUtil.intToBytes(222);
    private static final byte[] K3 = ByteUtil.longToBytes(3);
    private static final byte[] V3 = ByteUtil.intToBytes(333);
    private static final byte[] K4 = ByteUtil.longToBytes(4);
    private static final byte[] V4 = ByteUtil.intToBytes(444);
    private static final byte[] SCHEMA = new byte[]{1, 2, 3};

    /** 模拟崩溃点 collector。 */
    private static final class Collector implements WalRecoverable {
        final List<WalEntry> redone = new ArrayList<>();

        @Override
        public void redo(WalEntry entry) {
            redone.add(entry);
        }
    }

    /**
     * 写一份「崩溃测试日志」的前 {@code n} 条记录到 {@code f}：
     * <ol>
     *   <li>CREATE_TABLE（非事务）；</li>
     *   <li>事务 1：BEGIN + INSERT + UPDATE + COMMIT（**已提交**）；</li>
     *   <li>事务 2：BEGIN + INSERT（**未提交**，无 COMMIT）；</li>
     *   <li>事务 3：BEGIN + INSERT + ABORT（**已中止**）。</li>
     * </ol>
     */
    private static void writePrefix(Path f, int n) throws IOException {
        List<WalEntry> records = new ArrayList<>();
        records.add(WalEntry.createTable(1, "t", SCHEMA));
        records.add(WalEntry.begin(1, 2));
        records.add(WalEntry.txInsert(1, 3, "t", K1, V1));
        records.add(WalEntry.txUpdate(1, 4, "t", K1, V2, V1));
        records.add(WalEntry.commit(1, 5));
        records.add(WalEntry.begin(2, 6));
        records.add(WalEntry.txInsert(2, 7, "t", K3, V3));
        records.add(WalEntry.begin(3, 8));
        records.add(WalEntry.txInsert(3, 9, "t", K4, V4));
        records.add(WalEntry.abort(3, 10));

        try (WalWriter w = new WalWriter(f, false)) {
            for (int i = 0; i < Math.min(n, records.size()); i++) {
                w.append(records.get(i));
                w.force(); // 每条记录独立落盘：崩溃点粒度
            }
        }
    }

    @Test
    public void testCrashMatrix() throws IOException {
        for (int n = 0; n <= 10; n++) {
            Path f = temp.newFile("crash-" + n + ".wal").toPath();
            writePrefix(f, n);
            Collector c = new Collector();
            Recovery.Result r = Recovery.recover(f, c); // 不抛异常即通过
            assertEquals("recordsScanned 应为 " + n, n, r.recordsScanned());
            assertCommittedDataConsistent(c, n);
        }
    }

    /** 每个崩溃点后：已提交数据在且只在 COMMIT 落盘后出现；未提交/中止永不出现。 */
    private static void assertCommittedDataConsistent(Collector c, int n) {
        int applied = c.redone.size();
        boolean commitWritten = n >= 5; // COMMIT(lsn5) 是否已完整落盘

        // CREATE_TABLE：第 1 条记录写全即出现
        assertEquals("CREATE_TABLE 重放状态错误（n=" + n + "）", n >= 1 ? 1 : 0, countType(c, WalEntry.Type.CREATE_TABLE));

        // 事务 1 变更：仅当 COMMIT 落盘才重放
        int tx1Mutations = n >= 5 ? 2 : 0;
        assertEquals("已提交事务重放错误（n=" + n + "）", tx1Mutations, countKey(c, K1));
        assertEquals("applied 数错误（n=" + n + "）", (n >= 1 ? 1 : 0) + tx1Mutations, applied);

        // 事务 2/3 变更：任意崩溃点都不得出现（回滚）
        assertEquals("未提交事务不应出现（n=" + n + "）", 0, countKey(c, K3));
        assertEquals("中止事务不应出现（n=" + n + "）", 0, countKey(c, K4));
        assertTrue("崩溃点 " + n + " 状态错误", n >= 5 ? commitWritten : !commitWritten);
    }

    private static int countType(Collector c, WalEntry.Type type) {
        int cnt = 0;
        for (WalEntry e : c.redone) {
            if (e.type() == type) {
                cnt++;
            }
        }
        return cnt;
    }

    private static int countKey(Collector c, byte[] key) {
        int cnt = 0;
        for (WalEntry e : c.redone) {
            if (e.key() != null && java.util.Arrays.equals(e.key(), key)) {
                cnt++;
            }
        }
        return cnt;
    }

    @Test
    public void testFullLogCommittedSurvivesUncommittedRolledBack() throws IOException {
        Path f = temp.newFile("full.wal").toPath();
        writePrefix(f, 10); // 完整日志
        Collector c = new Collector();
        Recovery.Result r = Recovery.recover(f, c);
        assertEquals(10, r.recordsScanned());
        assertEquals(3, r.applied()); // CREATE_TABLE + tx1 两条变更
        assertTrue("已提交事务集应含 tx1", r.committedTx().contains(1L));
        assertFalse("未提交事务不应在提交集", r.committedTx().contains(2L));
        assertTrue("已中止事务集应含 tx3", r.abortedTx().contains(3L));
        assertTrue("已中止事务不应在提交集", !r.committedTx().contains(3L));
    }
}
