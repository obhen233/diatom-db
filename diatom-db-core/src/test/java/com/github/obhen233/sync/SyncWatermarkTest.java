package com.github.obhen233.sync;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * P30 同步水位：读写 / 原子重写 / 重启续读。
 */
public class SyncWatermarkTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Path dir() throws Exception {
        return temp.newFolder("wm").toPath();
    }

    @Test
    public void testMissingReturnsZero() throws Exception {
        SyncWatermark wm = new SyncWatermark(dir(), "t.wm");
        assertEquals("文件不存在水位为 0", 0, wm.read());
    }

    @Test
    public void testWriteRead() throws Exception {
        SyncWatermark wm = new SyncWatermark(dir(), "t.wm");
        wm.write(42);
        assertEquals(42, wm.read());
    }

    @Test
    public void testOverwrite() throws Exception {
        SyncWatermark wm = new SyncWatermark(dir(), "t.wm");
        wm.write(42);
        wm.write(100);
        assertEquals("覆盖重写", 100, wm.read());
    }

    @Test
    public void testRestartResume() throws Exception {
        Path d = dir();
        new SyncWatermark(d, "t.wm").write(1234);
        // 重启：新实例读同一文件
        assertEquals("重启续读水位", 1234, new SyncWatermark(d, "t.wm").read());
    }

    @Test
    public void testAtomicRewriteNoTempLeftover() throws Exception {
        Path d = dir();
        SyncWatermark wm = new SyncWatermark(d, "t.wm");
        wm.write(1);
        wm.write(2);
        wm.write(3);
        assertEquals(3, wm.read());
        Path tmp = d.resolve("sync").resolve("t.wm.tmp");
        assertFalse("原子重写不应遗留临时文件", Files.exists(tmp));
    }

    @Test
    public void testFileLocation() throws Exception {
        Path d = dir();
        new SyncWatermark(d, "t.wm").write(7);
        assertTrue("水位文件位于 dbPath/sync/<file>",
                Files.exists(d.resolve("sync").resolve("t.wm")));
    }
}
