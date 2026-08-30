package com.github.obhen233.cluster.raft;

import com.github.obhen233.common.ByteUtil;

/**
 * Raft 快照（P19 集群）：{@code (index, term, data)}，表示「状态机已应用到 index 为止」。
 * <p>
 * {@code data} 为不透明载荷：本项目中是集成层编码的「命令列表」（{@link com.github.obhen233.cluster.RaftCommand}），
 * 接收方 onInstallSnapshot 会先清空本地状态机再按序重放，从而追赶到快照位点。
 * 帧格式（小端）：{@code [int magic 0x52534150 'RSAP'][long index][long term][int dataLen][data]}。
 */
public final class RaftSnapshot {

    /** 快照文件魔数 "RSAP"（Raft SnaP）。 */
    public static final int MAGIC = 0x52534150;

    private final long index;
    private final long term;
    private final byte[] data;

    public RaftSnapshot(long index, long term, byte[] data) {
        this.index = index;
        this.term = term;
        this.data = data == null ? new byte[0] : data;
    }

    public static RaftSnapshot of(long index, long term, byte[] data) {
        return new RaftSnapshot(index, term, data);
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

    /** 序列化（含魔数头，供快照文件落盘）。 */
    public byte[] encode() {
        byte[] b = new byte[4 + 8 + 8 + 4 + data.length];
        ByteUtil.writeInt(b, 0, MAGIC);
        ByteUtil.writeLong(b, 4, index);
        ByteUtil.writeLong(b, 12, term);
        ByteUtil.writeInt(b, 20, data.length);
        System.arraycopy(data, 0, b, 24, data.length);
        return b;
    }

    /** 反序列化；魔数不符抛 IllegalArgumentException。 */
    public static RaftSnapshot decode(byte[] b) {
        int magic = ByteUtil.bytesToInt(b, 0);
        if (magic != MAGIC) {
            throw new IllegalArgumentException("bad raft snapshot magic: 0x" + Integer.toHexString(magic));
        }
        long index = ByteUtil.bytesToLong(b, 4);
        long term = ByteUtil.bytesToLong(b, 12);
        int dataLen = ByteUtil.bytesToInt(b, 20);
        byte[] data = new byte[dataLen];
        System.arraycopy(b, 24, data, 0, dataLen);
        return new RaftSnapshot(index, term, data);
    }
}
