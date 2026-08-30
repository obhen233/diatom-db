package com.github.obhen233.cluster.raft;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Raft 复制日志（P19 集群）：持久化追加日志，条目帧复用 WAL 帧格式
 * {@code [int payloadLen][int crc32][payload]}（payload = {@link RaftLogEntry#encode()}）。
 * <p>
 * 支持快照：安装快照后日志从 {@code snapshotIndex+1} 起保留；{@code firstIndex()}
 * 与 {@code getTerm(index)} 对快照基（index &lt;= snapshotIndex）返回快照的 term。
 * <p>
 * 崩溃安全：{@code append} 逐条 fsync（先落盘后提交）；打开时按 CRC 容忍 torn tail
 * （剩余不足/长度越界/校验失败即停）。文件：{@code raft.log}（日志）、{@code raft.snap}（快照）。
 */
public final class RaftLog implements AutoCloseable {

    private final FileChannel channel;
    private final Path logFile;
    private final Path snapFile;
    private final Path metaFile;

    /** 内存中的条目（index = snapshotIndex + 1 + 下标）。 */
    private final List<RaftLogEntry> entries = new ArrayList<>();

    /** 每条条目结束后的文件字节偏移（与 entries 一一对应）。 */
    private final List<Long> endOffsets = new ArrayList<>();

    private RaftSnapshot snapshot;
    private long snapshotIndex;
    private long snapshotTerm;

    /** 应用水位：状态机已应用并 flush 的最高 raft 索引（raft.meta 持久化，重启续放依据）。 */
    private long appliedIndex;

    private RaftLog(Path logFile, Path snapFile, Path metaFile, FileChannel channel) {
        this.logFile = logFile;
        this.snapFile = snapFile;
        this.metaFile = metaFile;
        this.channel = channel;
    }

    /** 打开（或创建）日志：读快照 → 读日志（容忍 torn tail）→ 读应用水位。目录不存在则创建。 */
    public static RaftLog open(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path logFile = dir.resolve("raft.log");
        Path snapFile = dir.resolve("raft.snap");
        Path metaFile = dir.resolve("raft.meta");
        FileChannel channel = FileChannel.open(logFile,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        RaftLog log = new RaftLog(logFile, snapFile, metaFile, channel);
        log.recover();
        return log;
    }

    private void recover() throws IOException {
        // 快照
        if (Files.exists(snapFile)) {
            byte[] raw = Files.readAllBytes(snapFile);
            try {
                RaftSnapshot s = RaftSnapshot.decode(raw);
                snapshot = s;
                snapshotIndex = s.index();
                snapshotTerm = s.term();
            } catch (IllegalArgumentException ignore) {
                // 快照损坏：丢弃，视为无快照（日志仍权威）
            }
        }
        // 日志
        byte[] data = Files.readAllBytes(logFile);
        int pos = 0;
        while (pos + 8 <= data.length) {
            int payloadLen = ByteUtil.bytesToInt(data, pos);
            int expectedCrc = ByteUtil.bytesToInt(data, pos + 4);
            if (payloadLen < 0 || pos + 8 + payloadLen > data.length) {
                break; // torn tail
            }
            CRC32 crc = new CRC32();
            crc.update(data, pos + 8, payloadLen);
            if ((int) crc.getValue() != expectedCrc) {
                break; // torn/corrupt
            }
            byte[] payload = new byte[payloadLen];
            System.arraycopy(data, pos + 8, payload, 0, payloadLen);
            RaftLogEntry e = RaftLogEntry.decode(payload);
            if (e.index() <= snapshotIndex) {
                // 快照已覆盖该条目：跳过（快照文件 + 日志文件各自独立恢复时可能出现）
                pos += 8 + payloadLen;
                continue;
            }
            entries.add(e);
            endOffsets.add((long) pos + 8 + payloadLen);
            pos += 8 + payloadLen;
        }
        // 落盘位置对齐最后一条完整条目（丢弃 torn tail）
        long validEnd = entries.isEmpty() ? 0 : endOffsets.get(endOffsets.size() - 1);
        if (channel.size() > validEnd) {
            channel.truncate(validEnd);
            channel.force(true);
        }
        channel.position(validEnd);
        // 应用水位：重启续放依据（raft.log 存的是「已追加」条目，含未提交/未应用条目；
        // 引擎 AOF 只存「已应用」命令，故须单独持久化 lastApplied，否则重启会跳过未应用的条目）
        if (Files.exists(metaFile)) {
            byte[] mb = Files.readAllBytes(metaFile);
            if (mb.length >= 8) {
                appliedIndex = ByteUtil.bytesToLong(mb, 0);
            }
        }
        if (appliedIndex < snapshotIndex) {
            appliedIndex = snapshotIndex; // 快照已覆盖：水位至少到快照基
        }
        if (appliedIndex > lastIndex()) {
            appliedIndex = lastIndex(); // 防御：日志被截断到水位之下
        }
    }

    // ==================== 查询 ====================

    public synchronized long lastIndex() {
        return snapshotIndex + entries.size();
    }

    public synchronized long lastTerm() {
        return entries.isEmpty() ? snapshotTerm : entries.get(entries.size() - 1).term();
    }

    public synchronized long firstIndex() {
        return snapshotIndex + 1;
    }

    public synchronized long snapshotIndex() {
        return snapshotIndex;
    }

    public synchronized RaftSnapshot snapshot() {
        return snapshot;
    }

    /** 应用水位：状态机已应用并 flush 的最高 raft 索引（重启续放依据）。 */
    public synchronized long appliedIndex() {
        return appliedIndex;
    }

    /** index 处条目的 term；index==0 返回 0；index<=snapshotIndex 返回快照 term；越界返回 0。 */
    public synchronized long getTerm(long index) {
        if (index == 0) {
            return 0;
        }
        if (index <= snapshotIndex) {
            return snapshotTerm;
        }
        int i = (int) (index - snapshotIndex - 1);
        if (i < 0 || i >= entries.size()) {
            return 0;
        }
        return entries.get(i).term();
    }

    /** 读取条目；index 越界返回 null。 */
    public synchronized RaftLogEntry get(long index) {
        if (index <= snapshotIndex || index > lastIndex()) {
            return null;
        }
        return entries.get((int) (index - snapshotIndex - 1));
    }

    /** 返回 index >= from 的全部条目（不含快照覆盖部分；无则空列表）。 */
    public synchronized List<RaftLogEntry> getEntriesFrom(long from) {
        long first = Math.max(from, snapshotIndex + 1);
        if (first > lastIndex()) {
            return Collections.emptyList();
        }
        int start = (int) (first - snapshotIndex - 1);
        return new ArrayList<>(entries.subList(start, entries.size()));
    }

    // ==================== 写入 ====================

    /** 追加一条条目（term + 载荷），逐条 fsync。返回新条目。 */
    public synchronized RaftLogEntry append(int term, byte[] data) throws IOException {
        long index = lastIndex() + 1;
        RaftLogEntry e = new RaftLogEntry(index, term, data);
        byte[] payload = e.encode();
        byte[] frame = new byte[8 + payload.length];
        ByteUtil.writeInt(frame, 0, payload.length);
        CRC32 crc = new CRC32();
        crc.update(payload);
        ByteUtil.writeInt(frame, 4, (int) crc.getValue());
        System.arraycopy(payload, 0, frame, 8, payload.length);
        writeFully(ByteBuffer.wrap(frame));
        channel.force(true);
        endOffsets.add(channel.position());
        entries.add(e);
        return e;
    }

    /**
     * 截断后缀：只保留 index < fromIndex 的条目（含落盘截断）。
     * 若 fromIndex <= snapshotIndex+1，则清空日志（保留快照基）。
     */
    public synchronized void truncateSuffix(long fromIndex) throws IOException {
        if (fromIndex <= snapshotIndex + 1) {
            if (channel.size() > 0) {
                channel.truncate(0);
            }
            channel.position(0);
            entries.clear();
            endOffsets.clear();
            return;
        }
        int keep = (int) (fromIndex - snapshotIndex - 1);
        if (keep >= entries.size()) {
            return; // 无后缀可截
        }
        long offset = endOffsets.get(keep - 1);
        channel.truncate(offset);
        channel.position(offset);
        while (entries.size() > keep) {
            entries.remove(entries.size() - 1);
            endOffsets.remove(endOffsets.size() - 1);
        }
    }

    /** 安装快照：持久化快照文件，截断被快照覆盖的日志前缀。 */
    public synchronized void installSnapshot(RaftSnapshot s) throws IOException {
        FileUtil.ensureParent(snapFile);
        Files.write(snapFile, s.encode());
        channel.force(true);
        this.snapshot = s;
        this.snapshotIndex = s.index();
        this.snapshotTerm = s.term();
        truncateSuffix(s.index() + 1);
    }

    /**
     * 持久化应用水位（状态机已应用并 flush 的最高 raft 索引）：原子写 {@code raft.meta}
     * {@code [long lastApplied]}。仅当该索引的命令已应用到状态机并 flush 后才调用，
     * 重启后 {@code commitIndex=lastApplied=appliedIndex} 从正确位置续放。
     */
    public synchronized void persistApplied(long index) throws IOException {
        appliedIndex = index;
        byte[] data = new byte[8];
        ByteUtil.writeLong(data, 0, index);
        Path tmp = metaFile.resolveSibling("raft.meta.tmp");
        try (FileChannel mc = FileChannel.open(tmp,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            mc.write(ByteBuffer.wrap(data));
            mc.force(true);
        }
        FileUtil.atomicMove(tmp, metaFile);
    }

    /**
     * 从日志构造快照（索引到 index 为止）：data = 命令列表编码（见
     * {@link com.github.obhen233.cluster.RaftCommand#encodeSnapshot}）。仅 Leader 压缩日志时调用。
     */
    public synchronized RaftSnapshot createSnapshot(long index) throws IOException {
        long first = snapshotIndex + 1;
        if (index < first || index > lastIndex()) {
            throw new IllegalArgumentException("snapshot index " + index + " out of range [" + first + ", " + lastIndex() + "]");
        }
        int end = (int) (index - snapshotIndex - 1);
        long term = entries.get(end).term();
        // 快照须含「日志起点起」的全量命令（清空状态机后按序重放可重建）。若已有更早快照，
        // 日志已被截断到 snapshotIndex+1，须把旧快照命令解出前置，再追加本次增量条目——
        // 否则增量快照缺前缀（如 CREATE/早期 INSERT），落后节点重放时「no such table」。
        List<byte[]> datas = new ArrayList<>();
        if (snapshot != null) {
            datas.addAll(com.github.obhen233.cluster.RaftCommand.decodeSnapshotBytes(snapshot.data()));
        }
        for (int i = 0; i <= end; i++) {
            datas.add(entries.get(i).data());
        }
        byte[] data = com.github.obhen233.cluster.RaftCommand.encodeSnapshot(datas);
        return new RaftSnapshot(index, term, data);
    }

    // ==================== 工具 ====================

    private void writeFully(ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        channel.force(true);
        channel.close();
    }
}
