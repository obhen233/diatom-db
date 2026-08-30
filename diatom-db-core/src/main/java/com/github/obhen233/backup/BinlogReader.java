package com.github.obhen233.backup;

import com.github.obhen233.common.ByteUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * binlog 顺序读器：解析 {@link BinlogWriter} 写出的记录，容忍尾部 torn write
 * （剩余不足 / 长度越界 / crc 不符即停止）。
 */
public final class BinlogReader {

    private BinlogReader() {
    }

    /** 顺序解析 binlog 段文件，返回全部完整记录；遇 torn 残尾立即停止。 */
    public static List<BinlogEntry> readAll(Path file) throws IOException {
        List<BinlogEntry> entries = new ArrayList<>();
        if (!Files.exists(file)) {
            return entries;
        }
        byte[] data = Files.readAllBytes(file);
        int pos = 0;
        while (pos + 8 <= data.length) {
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
            entries.add(BinlogEntry.decode(payload));
        }
        return entries;
    }

    /**
     * 最后一个完整帧的末尾字节偏移（未含残尾）；文件不存在或为空返回 0。
     * 供 {@link BinlogManager} 重开时截断 torn 残尾。
     */
    public static long validLength(Path file) throws IOException {
        if (!Files.exists(file)) {
            return 0;
        }
        byte[] data = Files.readAllBytes(file);
        int pos = 0;
        int last = 0;
        while (pos + 8 <= data.length) {
            int start = pos;
            int payloadLen = ByteUtil.bytesToInt(data, pos);
            int expectedCrc = ByteUtil.bytesToInt(data, pos + 4);
            pos += 8;
            if (payloadLen < 0 || pos + payloadLen > data.length) {
                break;
            }
            CRC32 crc = new CRC32();
            crc.update(data, pos, payloadLen);
            if ((int) crc.getValue() != expectedCrc) {
                break;
            }
            pos += payloadLen;
            last = pos;
        }
        return last;
    }
}
