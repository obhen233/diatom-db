package com.github.obhen233.engine;

import com.github.obhen233.common.ByteUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 序列持久化文件（sequences.bin，P23）：{@link SequenceStore} 的文件实现。
 * <p>
 * 写入采用「临时文件 + fsync + 原子 rename」（同 {@code Catalog}），崩溃安全：
 * rename 前若崩溃，旧文件仍在（水位回退一档，可接受——序列允许间隙）；rename 后新文件即生效。
 * <p>
 * 格式：{@code [int magic "DSEQ"][int version][int count]}，
 * 每序列 {@code [int nameLen][name][long start][long increment][long min][long max][byte cycle]
 * [long current][byte implicit][int colLen][column]}（小端，ByteUtil）。
 */
public final class SequenceFile implements SequenceStore {

    private static final String FILE = "sequences.bin";
    private static final String TMP = "sequences.bin.tmp";
    private static final int MAGIC = 0x44534551; // "DSEQ"
    private static final int VERSION = 1;

    private final Path dbPath;

    public SequenceFile(Path dbPath) {
        if (dbPath == null) {
            throw new IllegalArgumentException("dbPath must be non-null");
        }
        this.dbPath = dbPath;
    }

    @Override
    public synchronized Map<String, SequenceData> loadSequences() {
        Map<String, SequenceData> out = new LinkedHashMap<>();
        Path f = dbPath.resolve(FILE);
        if (!Files.exists(f)) {
            return out;
        }
        try {
            byte[] data = Files.readAllBytes(f);
            ByteBuffer buf = ByteBuffer.wrap(data).order(ByteUtil.DEFAULT_ORDER);
            if (buf.remaining() < 12 || buf.getInt() != MAGIC || buf.getInt() != VERSION) {
                throw new IllegalStateException("corrupt sequence file: " + f);
            }
            int count = buf.getInt();
            for (int i = 0; i < count; i++) {
                String name = getString(buf);
                long start = buf.getLong();
                long increment = buf.getLong();
                long min = buf.getLong();
                long max = buf.getLong();
                boolean cycle = buf.get() != 0;
                long current = buf.getLong();
                boolean implicit = buf.get() != 0;
                String column = getString(buf);
                out.put(name, new SequenceData(name, start, increment, min, max, cycle, current, implicit, column));
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read sequence file: " + f, e);
        }
    }

    @Override
    public synchronized void persistSequence(SequenceData data) {
        Map<String, SequenceData> all = loadSequences();
        all.put(data.name(), data);
        rewrite(all);
    }

    @Override
    public synchronized void removeSequence(String name) {
        Map<String, SequenceData> all = loadSequences();
        all.remove(name);
        rewrite(all);
    }

    /** 全量重写序列文件（序列数量少，逐批/DDL 重写开销可忽略）。 */
    private void rewrite(Map<String, SequenceData> all) {
        try {
            Files.createDirectories(dbPath);
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            writeInt(out, MAGIC);
            writeInt(out, VERSION);
            writeInt(out, all.size());
            for (SequenceData d : all.values()) {
                writeString(out, d.name());
                writeLong(out, d.start());
                writeLong(out, d.increment());
                writeLong(out, d.minValue());
                writeLong(out, d.maxValue());
                out.write(d.cycle() ? 1 : 0);
                writeLong(out, d.current());
                out.write(d.implicit() ? 1 : 0);
                writeString(out, d.column() == null ? "" : d.column());
            }
            Path tmp = dbPath.resolve(TMP);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ch.write(ByteBuffer.wrap(out.toByteArray()));
                ch.force(true);
            }
            Files.move(tmp, dbPath.resolve(FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("cannot persist sequence file: " + dbPath, e);
        }
    }

    private static String getString(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0 || buf.remaining() < len) {
            throw new IllegalStateException("corrupt sequence file");
        }
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        byte[] b = ByteUtil.intToBytes(v);
        out.write(b, 0, b.length);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        byte[] b = ByteUtil.longToBytes(v);
        out.write(b, 0, b.length);
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }
}
