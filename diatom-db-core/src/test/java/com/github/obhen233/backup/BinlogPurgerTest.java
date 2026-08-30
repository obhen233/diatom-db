package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P20 binlog 保留策略清理验收：按已备份位点（minRetainLsn）删除旧段后，
 * 早于保留窗口的读取明确报错、窗口内读取正常；按时间（commitTs cutoff）清理只留最新段。
 */
public class BinlogPurgerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static byte[] key(long id) {
        return ByteUtil.longToBytes(id);
    }

    private static byte[] value(long id) {
        return ByteUtil.longToBytes(id);
    }

    /** 小段上限强制每条记录轮转一段，验证多段下按 minRetainLsn 清理 + 越界读取报错。 */
    @Test
    public void testPurgeByLsnDeletesSegmentsAndErrorsOnPurgedWindow() throws Exception {
        Path db = temp.newFolder("db").toPath();
        BinlogManager b = new BinlogManager(db, 32, () -> 1000L);
        try {
            for (long i = 1; i <= 5; i++) {
                b.log(BinlogEntry.Type.INSERT, "t", key(i), value(i), null);
            }
            int before = b.segmentFiles().size();
            assertTrue("small segment size should rotate multiple segments", before > 1);

            // 保留位点 3：删除 lastLsn < 3 的段（seg1 lsn=1、seg2 lsn=2）
            int n = BinlogPurger.purge(b, new BinlogPurger.Policy(3, 0, 0));
            assertTrue("at least one segment deleted", n >= 1);
            assertEquals(before - n, b.segmentFiles().size());
            long oldest = b.oldestAvailableLsn();
            assertTrue("oldest available moved past purged window", oldest >= 3);

            // 越界读取（fromLsn < oldestAvailableLsn）明确报错
            try {
                b.readFrom(oldest - 1);
                fail("reading before purged window should error");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("purged"));
            }

            // 窗口内读取正常（保留记录全部可见且位点 >= oldest）
            List<BinlogEntry> recs = b.readAll();
            assertTrue("retained records survive purge", !recs.isEmpty());
            for (BinlogEntry e : recs) {
                assertTrue("retained lsn >= oldest", e.lsn() >= oldest);
            }
        } finally {
            b.close();
        }
    }

    /** 时间清理：删除 commitTs <= cutoff 的段，保留含 cutoff 之后记录的段。 */
    @Test
    public void testPurgeByTimeKeepsPostCutoffSegments() throws Exception {
        Path db = temp.newFolder("db").toPath();
        BinlogManager b = new BinlogManager(db, 32, () -> 1000L);
        try {
            b.setClock(() -> 1000L); // 旧批次
            b.log(BinlogEntry.Type.INSERT, "t", key(1), value(1), null);
            b.log(BinlogEntry.Type.INSERT, "t", key(2), value(2), null);
            b.setClock(() -> 5000L); // 新批次
            b.log(BinlogEntry.Type.INSERT, "t", key(3), value(3), null);

            int n = BinlogPurger.purgeOlderThan(b, 2000L, 0, 0);
            assertTrue("old segments deleted", n >= 1);
            List<BinlogEntry> recs = b.readAll();
            assertTrue("post-cutoff records survive", !recs.isEmpty());
            for (BinlogEntry e : recs) {
                assertTrue("surviving record commitTs > cutoff", e.commitTs() > 2000L);
            }
            assertTrue("at least one segment retained", b.segmentFiles().size() >= 1);
        } finally {
            b.close();
        }
    }

    /** 全部段都早于 cutoff：至少保留最新一段（不删光）。 */
    @Test
    public void testPurgeByTimeKeepsLatestWhenAllExpired() throws Exception {
        Path db = temp.newFolder("db").toPath();
        BinlogManager b = new BinlogManager(db, 32, () -> 1000L);
        try {
            b.log(BinlogEntry.Type.INSERT, "t", key(1), value(1), null);
            b.log(BinlogEntry.Type.INSERT, "t", key(2), value(2), null);

            // cutoff 在全部记录之后：删到只剩最新一段
            int n = BinlogPurger.purgeOlderThan(b, 9999L, 0, 0);
            assertTrue("segments deleted", n >= 1);
            assertEquals(1, b.segmentFiles().size());
            assertTrue("latest record survives", !b.readAll().isEmpty());
        } finally {
            b.close();
        }
    }
}
