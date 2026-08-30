package com.github.obhen233.cluster.raft;

import com.github.obhen233.common.ByteUtil;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link RaftMessage} 线协议编解码（P19 集群）：手写字节（对齐 {@link ByteUtil} 小端）。
 * <p>
 * 帧（payload）格式：
 * <pre>{@code
 * [byte type][int term][string nodeId]
 *   REQUEST_VOTE:      [long lastLogIndex][long lastLogTerm]
 *   VOTE_RESPONSE:     [byte voteGranted]
 *   APPEND_ENTRIES:    [long prevLogIndex][long prevLogTerm][long leaderCommit]
 *                      [int count][RaftLogEntry...]
 *   APPEND_RESPONSE:   [byte success][long matchIndex]
 *   INSTALL_SNAPSHOT:  [long snapshotIndex][long snapshotTerm][int len][data]
 *   SNAPSHOT_RESPONSE: [byte success]
 * }</pre>
 * {@code string} 编码为 {@code [int len][utf8]}。
 */
public final class RaftCodec {

    private RaftCodec() {
    }

    // ==================== 编码 ====================

    public static byte[] encode(RaftMessage m) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(m.type().ordinal());
        writeInt(out, m.term());
        writeString(out, m.nodeId());
        switch (m.type()) {
            case REQUEST_VOTE:
                writeLong(out, m.lastLogIndex());
                writeLong(out, m.lastLogTerm());
                break;
            case VOTE_RESPONSE:
                out.write(m.voteGranted() ? 1 : 0);
                break;
            case PRE_VOTE:
                writeLong(out, m.lastLogIndex());
                writeLong(out, m.lastLogTerm());
                break;
            case PRE_VOTE_RESPONSE:
                out.write(m.voteGranted() ? 1 : 0);
                break;
            case APPEND_ENTRIES:
                writeLong(out, m.prevLogIndex());
                writeLong(out, m.prevLogTerm());
                writeLong(out, m.leaderCommit());
                writeInt(out, m.entries().size());
                for (RaftLogEntry e : m.entries()) {
                    byte[] eb = e.encode();
                    out.write(eb, 0, eb.length);
                }
                break;
            case APPEND_RESPONSE:
                out.write(m.success() ? 1 : 0);
                writeLong(out, m.matchIndex());
                break;
            case INSTALL_SNAPSHOT:
                writeLong(out, m.snapshotIndex());
                writeLong(out, m.snapshotTerm());
                byte[] data = m.snapshotData();
                writeInt(out, data.length);
                out.write(data, 0, data.length);
                break;
            case SNAPSHOT_RESPONSE:
                out.write(m.success() ? 1 : 0);
                break;
            default:
                throw new IllegalStateException("unknown raft message type: " + m.type());
        }
        return out.toByteArray();
    }

    // ==================== 解码 ====================

    public static RaftMessage decode(byte[] b) {
        int pos = 0;
        RaftMessage.Type type = RaftMessage.Type.values()[b[pos++] & 0xFF];
        int term = readInt(b, pos);
        pos += 4;
        String nodeId = readString(b, pos);
        pos += 4 + nodeId.length();
        switch (type) {
            case REQUEST_VOTE: {
                long lastLogIndex = readLong(b, pos);
                long lastLogTerm = readLong(b, pos + 8);
                return RaftMessage.voteRequest(term, nodeId, lastLogIndex, lastLogTerm);
            }
            case VOTE_RESPONSE: {
                boolean granted = b[pos] != 0;
                return RaftMessage.voteResponse(term, nodeId, granted);
            }
            case PRE_VOTE: {
                long lastLogIndex = readLong(b, pos);
                long lastLogTerm = readLong(b, pos + 8);
                return RaftMessage.preVoteRequest(term, nodeId, lastLogIndex, lastLogTerm);
            }
            case PRE_VOTE_RESPONSE: {
                boolean granted = b[pos] != 0;
                return RaftMessage.preVoteResponse(term, nodeId, granted);
            }
            case APPEND_ENTRIES: {
                long prevLogIndex = readLong(b, pos);
                long prevLogTerm = readLong(b, pos + 8);
                long leaderCommit = readLong(b, pos + 16);
                int count = readInt(b, pos + 24);
                int p = pos + 28;
                List<RaftLogEntry> entries = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    RaftLogEntry e = readEntry(b, p);
                    entries.add(e);
                    p += 20 + e.data().length;
                }
                return RaftMessage.appendEntries(term, nodeId, prevLogIndex, prevLogTerm, entries, leaderCommit);
            }
            case APPEND_RESPONSE: {
                boolean success = b[pos] != 0;
                long matchIndex = readLong(b, pos + 1);
                return RaftMessage.appendResponse(term, nodeId, success, matchIndex);
            }
            case INSTALL_SNAPSHOT: {
                long snapIndex = readLong(b, pos);
                long snapTerm = readLong(b, pos + 8);
                int dataLen = readInt(b, pos + 16);
                byte[] data = new byte[dataLen];
                System.arraycopy(b, pos + 20, data, 0, dataLen);
                return RaftMessage.installSnapshot(term, nodeId, RaftSnapshot.of(snapIndex, snapTerm, data));
            }
            case SNAPSHOT_RESPONSE: {
                boolean success = b[pos] != 0;
                return RaftMessage.snapshotResponse(term, nodeId, success);
            }
            default:
                throw new IllegalStateException("unknown raft message type: " + type);
        }
    }

    private static RaftLogEntry readEntry(byte[] b, int p) {
        long index = readLong(b, p);
        long entryTerm = readLong(b, p + 8);
        int len = readInt(b, p + 16);
        byte[] data = new byte[len];
        System.arraycopy(b, p + 20, data, 0, len);
        return new RaftLogEntry(index, entryTerm, data);
    }

    // ==================== 基本读写（小端） ====================

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) (v >>> (8 * i)) & 0xFF);
        }
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static int readInt(byte[] b, int p) {
        return ByteUtil.bytesToInt(b, p);
    }

    private static long readLong(byte[] b, int p) {
        return ByteUtil.bytesToLong(b, p);
    }

    private static String readString(byte[] b, int p) {
        int len = readInt(b, p);
        return new String(b, p + 4, len, StandardCharsets.UTF_8);
    }
}
