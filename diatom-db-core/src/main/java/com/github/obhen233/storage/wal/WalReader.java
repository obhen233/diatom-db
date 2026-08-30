package com.github.obhen233.storage.wal;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.row.RowCodec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * WAL 顺序读器：解析 {@link WalWriter} 写出的记录，容忍尾部 torn write（剩余不足 /
 * 长度越界 / crc 不符即停止），并从指定字节偏移返回（配合检查点增量重放）。
 */
public final class WalReader {

    private WalReader() {
    }

    /** #21 D1 测试钩子：readAll 调用次数（row_disk 单遍读 WAL 验证）。 */
    public static final AtomicLong readAllCalls = new AtomicLong();

    /**
     * 顺序解析日志，返回起始字节偏移 {@code >= fromOffset} 的记录。
     * 遇 torn write 立即停止 —— 崩溃残尾丢弃。
     */
    public static List<WalEntry> readAll(Path file, long fromOffset) throws IOException {
        readAllCalls.incrementAndGet();
        List<WalEntry> entries = new ArrayList<>();
        if (!Files.exists(file)) {
            return entries;
        }
        byte[] data = Files.readAllBytes(file);
        int pos = 0;
        while (pos + 8 <= data.length) {
            int start = pos;
            int payloadLen = ByteUtil.bytesToInt(data, pos);
            int expectedCrc = ByteUtil.bytesToInt(data, pos + 4);
            pos += 8;
            if (payloadLen < 0 || pos + payloadLen > data.length) {
                break; // torn tail：帧头完好但载荷不完整
            }
            CRC32 crc = new CRC32();
            crc.update(data, pos, payloadLen);
            if ((int) crc.getValue() != expectedCrc) {
                break; // torn/corrupt：载荷校验失败
            }
            byte[] payload = new byte[payloadLen];
            System.arraycopy(data, pos, payload, 0, payloadLen);
            pos += payloadLen;
            if ((long) start >= fromOffset) {
                entries.add(RowCodec.decodeWalEntry(payload));
            }
        }
        return entries;
    }
}
