package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * #33 D6 binlog 默认保留策略：配置解析、段数/字节/时间窗口清理、close 收束、后台周期清理。
 * <p>
 * 用包内 5 参构造建小段管理器（maxSegmentBytes=64）快速触发轮转；时间窗口用注入时钟控制。
 */
public class BinlogRetentionTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final byte[] K = ByteUtil.longToBytes(1);

    /** 写 n 条记录（段 64B 小限触发轮转）。 */
    private static void write(BinlogManager m, int n) throws IOException {
        for (int i = 1; i <= n; i++) {
            m.log(BinlogEntry.Type.INSERT, "t", ByteUtil.longToBytes(i), ByteUtil.longToBytes(i), null);
        }
    }

    @Test
    public void testConfigParsing() {
        BinlogRetention r = BinlogRetention.from(new Config());
        assertEquals("默认最多保留 10 段", 10, r.maxSegments);
        assertEquals(0, r.maxBytes);
        assertEquals(0, r.retainHours);
        assertEquals(60, r.purgeIntervalSeconds);
        assertTrue("默认策略应启用", r.enabled());

        Config cfg = new Config();
        cfg.set(BinlogRetention.KEY_MIN_RETAIN_LSN, 100L);
        cfg.set(BinlogRetention.KEY_MAX_SEGMENTS, 5);
        cfg.set(BinlogRetention.KEY_MAX_BYTES, 1024L);
        cfg.set(BinlogRetention.KEY_RETAIN_HOURS, 48L);
        cfg.set(BinlogRetention.KEY_PURGE_INTERVAL_SECONDS, 30L);
        BinlogRetention r2 = BinlogRetention.from(cfg);
        assertEquals(100, r2.minRetainLsn);
        assertEquals(5, r2.maxSegments);
        assertEquals(1024, r2.maxBytes);
        assertEquals(48, r2.retainHours);
        assertEquals(30, r2.purgeIntervalSeconds);

        assertFalse("DISABLED 策略不启用（不安排后台任务）", BinlogRetention.DISABLED.enabled());
    }

    /** runRetention 段数收束：保留最新 N 段，位点不受影响，清理后仍可读取保留段记录。 */
    @Test
    public void testRunRetentionMaxSegments() throws IOException {
        Path db = temp.newFolder("r1").toPath();
        BinlogRetention ret = new BinlogRetention(0, 2, 0, 0, 60);
        try (BinlogManager m = new BinlogManager(db, 64, System::currentTimeMillis, null, ret)) {
            write(m, 10);
            assertTrue("小段应产生多段", m.segmentFiles().size() > 2);
            m.runRetention();
            assertEquals("应只保留最新 2 段", 2, m.segmentFiles().size());
            assertEquals("位点不受清理影响", 10, m.position());
            assertEquals("保留段（各 1 条）记录可读", 2, m.readAll().size());
        }
    }

    /**
     * 时间窗口清理：保留最近 {@code retainHours} 小时记录。旧段（commitTs &lt;= cutoff）被删，
     * 位点不受影响，新段记录可读。
     */
    @Test
    public void testRunRetentionTimeWindow() throws IOException {
        Path db = temp.newFolder("r2").toPath();
        AtomicLong clock = new AtomicLong(1_000_000L);
        BinlogRetention ret = new BinlogRetention(0, 0, 0, 1, 60); // 保留 1 小时，段数/字节不限
        try (BinlogManager m = new BinlogManager(db, 64, clock::get, null, ret)) {
            write(m, 10); // t0：10 条，均 commitTs=1_000_000
            clock.set(1_000_000L + 2 * 3600_000L); // 时钟前进 2 小时
            write(m, 5);  // t1：5 条，均 commitTs=2 小时后
            assertTrue("两时段应产生多段", m.segmentFiles().size() > 1);
            m.runRetention();
            // 纯 t0 段（commitTs<=cutoff=1 小时前）被清；含 t1 记录的段保留 → 最老位点 > 5
            assertTrue("旧段（超保留窗口）应被清掉", m.oldestAvailableLsn() > 5);
            assertEquals("位点不受清理影响", 15, m.position());
            assertTrue("保留段记录可读", !m.readAll().isEmpty());
        }
    }

    /** close 时收束一次到策略内（无 scheduler 场景）：关闭后再重开只剩策略内段数。 */
    @Test
    public void testClosePurgesToRetention() throws IOException {
        Path db = temp.newFolder("r3").toPath();
        BinlogRetention ret = new BinlogRetention(0, 2, 0, 0, 60);
        try (BinlogManager m = new BinlogManager(db, 64, System::currentTimeMillis, null, ret)) {
            write(m, 10);
            assertTrue(m.segmentFiles().size() > 2);
        } // close 触发 runRetention
        try (BinlogManager m2 = new BinlogManager(db)) {
            assertEquals("close 后应只剩策略内 2 段", 2, m2.segmentFiles().size());
            assertEquals("重开位点完整", 10, m2.position());
        }
    }

    /** 后台周期清理：提供 scheduler 时按 binlog.purge.interval.seconds 周期收束段数。 */
    @Test
    public void testScheduledBackgroundPurge() throws IOException, InterruptedException {
        Path db = temp.newFolder("r4").toPath();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            Config cfg = new Config();
            cfg.set(BinlogRetention.KEY_MAX_SEGMENTS, 2);
            cfg.set(BinlogRetention.KEY_PURGE_INTERVAL_SECONDS, 1);
            BinlogManager m = new BinlogManager(db, 64, System::currentTimeMillis, scheduler,
                    BinlogRetention.from(cfg));
            try {
                write(m, 10);
                assertTrue(m.segmentFiles().size() > 2);
                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline && m.segmentFiles().size() > 2) {
                    Thread.sleep(100);
                }
                assertEquals("后台周期清理应把段数收束到 2", 2, m.segmentFiles().size());
                assertEquals(10, m.position());
            } finally {
                m.close();
            }
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** 缺省配置（binlog.retain.segments=10）自动生效：超过 10 段时 close 收束。 */
    @Test
    public void testDefaultRetentionAtClose() throws IOException {
        Path db = temp.newFolder("r5").toPath();
        Config cfg = new Config(); // 缺省：maxSegments=10
        try (BinlogManager m = new BinlogManager(db, 32, System::currentTimeMillis, null, BinlogRetention.from(cfg))) {
            write(m, 40); // 小段 32B → 大量段
            assertTrue(m.segmentFiles().size() > 10);
        } // close 触发缺省策略收束
        try (BinlogManager m2 = new BinlogManager(db)) {
            assertEquals("缺省策略 close 后应收束到 10 段", 10, m2.segmentFiles().size());
            assertEquals(40, m2.position());
        }
    }
}
