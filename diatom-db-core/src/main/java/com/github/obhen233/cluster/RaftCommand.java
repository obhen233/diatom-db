package com.github.obhen233.cluster;

import com.github.obhen233.common.ByteUtil;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Raft 复制载荷（P19 集群）：集群把「写入 SQL」编码为 Raft 日志条目的不透明 data；
 * 快照 data = 命令列表编码（清空状态机后按序重放可重建）。
 * <p>
 * - 单命令：{@code UTF-8} 字节（trim 去除首尾空白）；<br>
 * - 命令列表（快照）：{@code [int count][per: int len + bytes]}（ByteUtil 小端）。
 */
public final class RaftCommand {

    private RaftCommand() {
    }

    /** 编码单条 SQL 命令。 */
    public static byte[] encode(String sql) {
        return sql == null ? new byte[0] : sql.trim().getBytes(StandardCharsets.UTF_8);
    }

    /** 解码单条 SQL 命令（空 data 返回空串，调用方按 no-op 处理）。 */
    public static String decode(byte[] data) {
        return data == null ? "" : new String(data, StandardCharsets.UTF_8);
    }

    /** 编码命令列表（快照数据）。 */
    public static byte[] encodeSnapshot(List<byte[]> commands) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeInt(out, commands.size());
        for (byte[] c : commands) {
            writeInt(out, c.length);
            out.write(c, 0, c.length);
        }
        return out.toByteArray();
    }

    /** 解码快照数据为命令列表（SQL 串）。 */
    public static List<String> decodeSnapshot(byte[] snapshotData) {
        List<byte[]> raw = decodeSnapshotBytes(snapshotData);
        List<String> cmds = new ArrayList<>(raw.size());
        for (byte[] b : raw) {
            cmds.add(new String(b, StandardCharsets.UTF_8));
        }
        return cmds;
    }

    /** 解码快照数据为命令字节列表（快照合并时复用旧快照命令，避免 UTF-8 往返）。 */
    public static List<byte[]> decodeSnapshotBytes(byte[] snapshotData) {
        List<byte[]> out = new ArrayList<>();
        if (snapshotData == null || snapshotData.length == 0) {
            return out;
        }
        int pos = 0;
        int count = ByteUtil.bytesToInt(snapshotData, pos);
        pos += 4;
        for (int i = 0; i < count; i++) {
            int len = ByteUtil.bytesToInt(snapshotData, pos);
            pos += 4;
            byte[] b = new byte[len];
            System.arraycopy(snapshotData, pos, b, 0, len);
            out.add(b);
            pos += len;
        }
        return out;
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        byte[] b = new byte[4];
        ByteUtil.writeInt(b, 0, v);
        out.write(b, 0, 4);
    }
}
