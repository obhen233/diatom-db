package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.storage.wal.WalEntry;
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
 * AofLog 单测：追加/读取 round-trip、按字节偏移增量重放、torn write 容忍、截断。
 */
public class AofLogTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static WalEntry entry(int lsn, String table, int id) {
        return WalEntry.insert(lsn, table, ByteUtil.longToBytes(id), ByteUtil.intToBytes(id * 10));
    }

    @Test
    public void testAppendAndReadAll() throws IOException {
        Path f = temp.newFile("t.aof").toPath();
        try (AofLog log = new AofLog(f, false)) {
            log.append(entry(1, "a", 1));
            log.append(entry(2, "b", 2));
            log.append(entry(3, "a", 3));
            log.force();
        }
        List<WalEntry> es = AofLog.readAll(f, 0);
        assertEquals(3, es.size());
        assertEquals(1, es.get(0).lsn());
        assertEquals("a", es.get(0).table());
        assertEquals(3, es.get(2).lsn());
    }

    @Test
    public void testReadFromOffset() throws IOException {
        Path f = temp.newFile("t.aof").toPath();
        long offset;
        try (AofLog log = new AofLog(f, false)) {
            log.append(entry(1, "a", 1));
            offset = log.size(); // 第 2 条记录起始偏移
            log.append(entry(2, "a", 2));
            log.append(entry(3, "a", 3));
        }
        List<WalEntry> es = AofLog.readAll(f, offset);
        assertEquals(2, es.size());
        assertEquals(2, es.get(0).lsn());
        assertEquals(3, es.get(1).lsn());
    }

    @Test
    public void testTornLengthTailIgnored() throws IOException {
        Path f = temp.newFile("t.aof").toPath();
        try (AofLog log = new AofLog(f, false)) {
            log.append(entry(1, "a", 1));
            log.append(entry(2, "a", 2));
            log.force();
        }
        // 追加一条「声称 1000 字节但实际为空」的残尾：帧头写完即崩溃
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.APPEND)) {
            byte[] head = new byte[8];
            ByteUtil.writeInt(head, 0, 1000);
            ByteUtil.writeInt(head, 4, 0);
            ch.write(java.nio.ByteBuffer.wrap(head));
        }
        List<WalEntry> es = AofLog.readAll(f, 0);
        assertEquals("torn 残尾应被丢弃", 2, es.size());
    }

    @Test
    public void testTornCrcTailIgnored() throws IOException {
        Path f = temp.newFile("t.aof").toPath();
        try (AofLog log = new AofLog(f, false)) {
            log.append(entry(1, "a", 1));
            log.force();
        }
        // 追加一条载荷完整但 crc 错误（模拟半写）
        byte[] payload = RowCodec.encodeWalEntry(entry(99, "x", 9));
        byte[] frame = new byte[8 + payload.length];
        ByteUtil.writeInt(frame, 0, payload.length);
        ByteUtil.writeInt(frame, 4, 12345); // 错误 crc
        System.arraycopy(payload, 0, frame, 8, payload.length);
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.APPEND)) {
            ch.write(java.nio.ByteBuffer.wrap(frame));
        }
        List<WalEntry> es = AofLog.readAll(f, 0);
        assertEquals(1, es.size());
    }

    @Test
    public void testValidCrcAccepted() throws IOException {
        Path f = temp.newFile("t.aof").toPath();
        try (AofLog log = new AofLog(f, false)) {
            log.append(entry(1, "a", 1));
            log.force();
        }
        byte[] payload = RowCodec.encodeWalEntry(entry(2, "b", 2));
        byte[] frame = new byte[8 + payload.length];
        ByteUtil.writeInt(frame, 0, payload.length);
        CRC32 crc = new CRC32();
        crc.update(payload);
        ByteUtil.writeInt(frame, 4, (int) crc.getValue());
        System.arraycopy(payload, 0, frame, 8, payload.length);
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.APPEND)) {
            ch.write(java.nio.ByteBuffer.wrap(frame));
        }
        List<WalEntry> es = AofLog.readAll(f, 0);
        assertEquals(2, es.size());
        assertEquals(2, es.get(1).lsn());
    }

    @Test
    public void testTruncateAndReappend() throws IOException {
        Path f = temp.newFile("t.aof").toPath();
        AofLog log = new AofLog(f, false);
        log.append(entry(1, "a", 1));
        log.force();
        long before = log.size();
        assertTrue(before > 0);
        log.truncate();
        assertEquals(0, log.size());
        assertTrue(AofLog.readAll(f, 0).isEmpty());
        log.append(entry(2, "a", 2));
        log.force();
        log.close();
        List<WalEntry> es = AofLog.readAll(f, 0);
        assertEquals(1, es.size());
        assertEquals(2, es.get(0).lsn());
    }

    @Test
    public void testMissingFileReturnsEmpty() throws IOException {
        Path f = temp.getRoot().toPath().resolve("none.aof");
        assertTrue(AofLog.readAll(f, 0).isEmpty());
    }
}
