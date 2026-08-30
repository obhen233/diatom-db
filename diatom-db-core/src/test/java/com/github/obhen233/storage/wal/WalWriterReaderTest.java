package com.github.obhen233.storage.wal;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.row.RowCodec;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.zip.CRC32;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * WalWriter/WalReader 单测：帧格式 round-trip、torn write 容忍、增量重放、截断、缺文件。
 */
public class WalWriterReaderTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static WalEntry entry(int lsn, String table, int id) {
        return WalEntry.insert(lsn, table, ByteUtil.longToBytes(id), ByteUtil.intToBytes(id * 10));
    }

    @Test
    public void testAppendAndReadAll() throws IOException {
        Path f = temp.newFile("t.wal").toPath();
        try (WalWriter w = new WalWriter(f, false)) {
            w.append(entry(1, "a", 1));
            w.append(entry(2, "b", 2));
            w.append(WalEntry.commit(9, 3));
            w.force();
        }
        List<WalEntry> es = WalReader.readAll(f, 0);
        assertEquals(3, es.size());
        assertEquals(WalEntry.Type.INSERT, es.get(0).type());
        assertEquals("b", es.get(1).table());
        assertEquals(WalEntry.Type.COMMIT, es.get(2).type());
    }

    @Test
    public void testAppendModeContinuesFromSize() throws IOException {
        Path f = temp.newFile("t.wal").toPath();
        try (WalWriter w = new WalWriter(f, false)) {
            w.append(entry(1, "a", 1));
            w.force();
        }
        try (WalWriter w = new WalWriter(f, true)) {
            w.append(entry(2, "a", 2));
            w.force();
        }
        List<WalEntry> es = WalReader.readAll(f, 0);
        assertEquals(2, es.size());
        assertEquals(1, es.get(0).lsn());
        assertEquals(2, es.get(1).lsn());
    }

    @Test
    public void testReadFromOffset() throws IOException {
        Path f = temp.newFile("t.wal").toPath();
        long offset;
        try (WalWriter w = new WalWriter(f, false)) {
            w.append(entry(1, "a", 1));
            offset = w.size(); // 第 2 条记录起始偏移
            w.append(entry(2, "a", 2));
            w.append(entry(3, "a", 3));
            w.force();
        }
        List<WalEntry> es = WalReader.readAll(f, offset);
        assertEquals(2, es.size());
        assertEquals(2, es.get(0).lsn());
        assertEquals(3, es.get(1).lsn());
    }

    @Test
    public void testTornLengthTailIgnored() throws IOException {
        Path f = temp.newFile("t.wal").toPath();
        try (WalWriter w = new WalWriter(f, false)) {
            w.append(entry(1, "a", 1));
            w.append(entry(2, "a", 2));
            w.force();
        }
        // 追加一条「声称 1000 字节但实际为空」的残尾
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.APPEND)) {
            byte[] head = new byte[8];
            ByteUtil.writeInt(head, 0, 1000);
            ByteUtil.writeInt(head, 4, 0);
            ch.write(java.nio.ByteBuffer.wrap(head));
        }
        assertEquals(2, WalReader.readAll(f, 0).size());
    }

    @Test
    public void testTornCrcTailIgnored() throws IOException {
        Path f = temp.newFile("t.wal").toPath();
        try (WalWriter w = new WalWriter(f, false)) {
            w.append(entry(1, "a", 1));
            w.force();
        }
        byte[] payload = RowCodec.encodeWalEntry(entry(99, "x", 9));
        byte[] frame = new byte[8 + payload.length];
        ByteUtil.writeInt(frame, 0, payload.length);
        ByteUtil.writeInt(frame, 4, 12345); // 错误 crc
        System.arraycopy(payload, 0, frame, 8, payload.length);
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.APPEND)) {
            ch.write(java.nio.ByteBuffer.wrap(frame));
        }
        assertEquals(1, WalReader.readAll(f, 0).size());
    }

    @Test
    public void testTruncateAndReappend() throws IOException {
        Path f = temp.newFile("t.wal").toPath();
        WalWriter w = new WalWriter(f, false);
        w.append(entry(1, "a", 1));
        w.force();
        assertTrue(w.size() > 0);
        w.truncate();
        assertEquals(0, w.size());
        assertTrue(WalReader.readAll(f, 0).isEmpty());
        w.append(entry(2, "a", 2));
        w.force();
        w.close();
        List<WalEntry> es = WalReader.readAll(f, 0);
        assertEquals(1, es.size());
        assertEquals(2, es.get(0).lsn());
    }

    @Test
    public void testMissingFileReturnsEmpty() throws IOException {
        assertTrue(WalReader.readAll(temp.getRoot().toPath().resolve("none.wal"), 0).isEmpty());
    }

    @Test
    public void testOverwriteModeTruncates() throws IOException {
        Path f = temp.newFile("t.wal").toPath();
        try (WalWriter w = new WalWriter(f, false)) {
            w.append(entry(1, "a", 1));
            w.force();
        }
        try (WalWriter w = new WalWriter(f, false)) { // append=false → 截断重写
            w.append(entry(2, "a", 2));
            w.force();
        }
        List<WalEntry> es = WalReader.readAll(f, 0);
        assertEquals(1, es.size());
        assertEquals(2, es.get(0).lsn());
    }
}
