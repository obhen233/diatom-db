package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * BinlogManagerTest：段轮转、位点分配、时间戳、读取过滤、torn 残尾截断、保留清理。
 */
public class BinlogManagerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final byte[] K1 = ByteUtil.longToBytes(1);
    private static final byte[] V1 = ByteUtil.longToBytes(111);
    private static final byte[] V2 = ByteUtil.longToBytes(222);
    private static final byte[] K2 = ByteUtil.longToBytes(2);

    @Test
    public void testLogAndReadBack() throws IOException {
        Path db = temp.newFolder("db").toPath();
        try (BinlogManager m = new BinlogManager(db)) {
            m.log(BinlogEntry.Type.INSERT, "t", K1, V1, null);
            m.log(BinlogEntry.Type.UPDATE, "t", K1, V2, V1);
            m.log(BinlogEntry.Type.DELETE, "t", K2, null, V1);
            assertEquals(3, m.position());
            List<BinlogEntry> all = m.readAll();
            assertEquals(3, all.size());
            assertEquals(BinlogEntry.Type.INSERT, all.get(0).type());
            assertEquals(1, all.get(0).lsn());
            assertEquals(2, all.get(1).lsn());
            assertEquals(3, all.get(2).lsn());
            assertTrue(Arrays.equals(V1, all.get(1).undoValue())); // UPDATE 前像
            assertTrue(Arrays.equals(V1, all.get(2).undoValue())); // DELETE 前像
        }
    }

    @Test
    public void testClockControlledCommitTs() throws IOException {
        Path db = temp.newFolder("db2").toPath();
        AtomicLong t = new AtomicLong(1000);
        try (BinlogManager m = new BinlogManager(db)) {
            m.setClock(t::get);
            m.log(BinlogEntry.Type.INSERT, "t", K1, V1, null);
            t.set(2000);
            m.log(BinlogEntry.Type.INSERT, "t", K2, V2, null);
            List<BinlogEntry> all = m.readAll();
            assertEquals(1000, all.get(0).commitTs());
            assertEquals(2000, all.get(1).commitTs());
        }
    }

    @Test
    public void testLogBatchSharesCommitTs() throws IOException {
        Path db = temp.newFolder("db3").toPath();
        AtomicLong t = new AtomicLong(42);
        try (BinlogManager m = new BinlogManager(db)) {
            m.setClock(t::get);
            List<BinlogManager.Change> batch = new ArrayList<>();
            batch.add(new BinlogManager.Change(BinlogEntry.Type.INSERT, "t", K1, V1, null));
            batch.add(new BinlogManager.Change(BinlogEntry.Type.UPDATE, "t", K1, V2, V1));
            m.logBatch(batch);
            List<BinlogEntry> all = m.readAll();
            assertEquals(2, all.size());
            assertEquals(1, all.get(0).lsn());
            assertEquals(2, all.get(1).lsn());
            assertEquals(42, all.get(0).commitTs());
            assertEquals(42, all.get(1).commitTs());
        }
    }

    @Test
    public void testReadFromAfterLsn() throws IOException {
        Path db = temp.newFolder("db4").toPath();
        try (BinlogManager m = new BinlogManager(db)) {
            m.log(BinlogEntry.Type.INSERT, "t", K1, V1, null);
            m.log(BinlogEntry.Type.INSERT, "t", K2, V2, null);
            m.log(BinlogEntry.Type.DELETE, "t", K1, null, V1);
            List<BinlogEntry> after = m.readFrom(1); // lsn > 1
            assertEquals(2, after.size());
            assertEquals(2, after.get(0).lsn());
            assertEquals(3, after.get(1).lsn());
        }
    }

    @Test
    public void testSegmentRotation() throws IOException {
        Path db = temp.newFolder("db5").toPath();
        try (BinlogManager m = new BinlogManager(db, 64, System::currentTimeMillis)) {
            for (int i = 1; i <= 10; i++) {
                m.log(BinlogEntry.Type.INSERT, "t", ByteUtil.longToBytes(i), ByteUtil.longToBytes(i * 10), null);
            }
            assertTrue("small maxSegmentBytes 应触发多段轮转", m.segmentFiles().size() > 1);
            assertEquals(10, m.position());
            assertEquals(10, m.readAll().size()); // 跨段读取完整
            List<BinlogEntry> all = m.readAll();
            assertEquals(1, all.get(0).lsn());
            assertEquals(10, all.get(9).lsn());
        }
    }

    @Test
    public void testReopenRecoversPositionAndTruncatesTornTail() throws IOException {
        Path db = temp.newFolder("db6").toPath();
        Path seg;
        long preTorn;
        try (BinlogManager m = new BinlogManager(db)) {
            m.log(BinlogEntry.Type.INSERT, "t", K1, V1, null);
            m.log(BinlogEntry.Type.INSERT, "t", K2, V2, null);
            m.force();
            seg = m.segmentFiles().get(0);
            preTorn = Files.size(seg);
        }
        // 在段尾部追加半条帧（torn write 模拟：只有长度前缀，无载荷）
        byte[] frame = new byte[4];
        Files.write(seg, frame, java.nio.file.StandardOpenOption.APPEND);
        assertTrue(Files.size(seg) > preTorn);

        try (BinlogManager m2 = new BinlogManager(db)) {
            assertEquals("重开应恢复位点 2", 2, m2.position());
            assertEquals(2, m2.readAll().size());
            // 残尾被截断回合法长度
            assertEquals("torn 残尾应被截断", preTorn, Files.size(seg));
        }
    }

    @Test
    public void testPurgeAndOldPositionError() throws IOException {
        Path db = temp.newFolder("db7").toPath();
        try (BinlogManager m = new BinlogManager(db, 64, System::currentTimeMillis)) {
            for (int i = 1; i <= 10; i++) {
                m.log(BinlogEntry.Type.INSERT, "t", ByteUtil.longToBytes(i), ByteUtil.longToBytes(i), null);
            }
            assertTrue("小段应产生多段", m.segmentFiles().size() > 1);
            m.purge(5, 0, 0); // 保留位点 >= 5 的段（至少保留 1 段）
            long oldest = m.oldestAvailableLsn();
            assertTrue("清理后最老位点应 <= 5（至少保留一段）", oldest <= 5);
            assertTrue("清理后应有段残留", !m.segmentFiles().isEmpty());
            // 早于 oldest 的读取报明确错误
            try {
                m.readFrom(oldest - 1);
                fail("readFrom 早于最老位点应抛异常");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("purged"));
            }
            // 晚于 oldest 的读取正常
            assertFalse(m.readFrom(oldest).isEmpty());
        }
    }

    @Test
    public void testPurgeMaxSegmentsAndBytes() throws IOException {
        Path db = temp.newFolder("db8").toPath();
        try (BinlogManager m = new BinlogManager(db, 64, System::currentTimeMillis)) {
            for (int i = 1; i <= 10; i++) {
                m.log(BinlogEntry.Type.INSERT, "t", ByteUtil.longToBytes(i), ByteUtil.longToBytes(i), null);
            }
            int before = m.segmentFiles().size();
            assertTrue(before > 2);
            m.purge(0, 2, 0);
            assertEquals("段数上限应保留最新 2 段", 2, m.segmentFiles().size());
            assertEquals(10, m.position()); // 清理不影响位点
        }
    }
}
