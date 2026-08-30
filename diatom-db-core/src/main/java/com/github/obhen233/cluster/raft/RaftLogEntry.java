package com.github.obhen233.cluster.raft;

import com.github.obhen233.common.ByteUtil;

/**
 * Raft 复制日志条目（P19 集群）：{@code (index, term, data)}。
 * <p>
 * {@code data} 为不透明载荷（本项目中为集群集成层编码的 SQL 命令字节，见
 * {@link com.github.obhen233.cluster.RaftCommand}）。帧格式（小端）：
 * {@code [long index][long term][int dataLen][data]}，手写字节编解码（对齐 {@link ByteUtil}）。
 */
public final class RaftLogEntry {

    private final long index;
    private final long term;
    private final byte[] data;

    public RaftLogEntry(long index, long term, byte[] data) {
        this.index = index;
        this.term = term;
        this.data = data == null ? new byte[0] : data;
    }

    public long index() {
        return index;
    }

    public long term() {
        return term;
    }

    public byte[] data() {
        return data;
    }

    /** 序列化：{@code [long index][long term][int dataLen][data]}（小端）。 */
    public byte[] encode() {
        byte[] b = new byte[8 + 8 + 4 + data.length];
        ByteUtil.writeLong(b, 0, index);
        ByteUtil.writeLong(b, 8, term);
        ByteUtil.writeInt(b, 16, data.length);
        System.arraycopy(data, 0, b, 20, data.length);
        return b;
    }

    /** 反序列化。 */
    public static RaftLogEntry decode(byte[] b) {
        long index = ByteUtil.bytesToLong(b, 0);
        long term = ByteUtil.bytesToLong(b, 8);
        int dataLen = ByteUtil.bytesToInt(b, 16);
        byte[] data = new byte[dataLen];
        System.arraycopy(b, 20, data, 0, dataLen);
        return new RaftLogEntry(index, term, data);
    }

    @Override
    public String toString() {
        return "RaftLogEntry{" + index + ", term=" + term + ", data=" + data.length + '}';
    }
}
