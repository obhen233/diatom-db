package com.github.obhen233.storage.wal;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.FileUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 检查点元数据：记录「已刷盘的日志水位」（checkpoint LSN）。
 * <p>
 * 恢复时跳过 {@code lsn <= checkpointLsn} 的日志段，缩短恢复时间
 * （{@link Recovery#recover(Path, WalRecoverable, long)}）。
 * <p>
 * 文件格式：{@code [int magic "CPKT"][int version=1][long checkpointLsn]}（小端）。
 * 写入采用「临时文件 + 原子 rename」，崩溃安全。
 */
public final class Checkpoint {

    private static final String FILE = "checkpoint.bin";
    private static final String TMP = "checkpoint.bin.tmp";
    private static final int MAGIC = 0x43504B54; // "CPKT"
    private static final int VERSION = 1;

    private Checkpoint() {
    }

    /** 检查点文件路径。 */
    public static Path file(Path dir) {
        return dir.resolve(FILE);
    }

    /** 检查点文件是否存在。 */
    public static boolean exists(Path dir) {
        return Files.exists(file(dir));
    }

    /**
     * 写入检查点（临时文件 + 原子 rename）。
     *
     * @param lsn 已刷盘的日志水位（此后记录需重放）
     */
    public static void save(Path dir, long lsn) throws IOException {
        Files.createDirectories(dir);
        byte[] buf = new byte[4 + 4 + 8];
        ByteUtil.writeInt(buf, 0, MAGIC);
        ByteUtil.writeInt(buf, 4, VERSION);
        ByteUtil.writeLong(buf, 8, lsn);
        Path tmp = dir.resolve(TMP);
        Files.write(tmp, buf);
        FileUtil.force(tmp); // 写前 fsync：水位落盘后 rename 才提交（#20）
        Files.move(tmp, file(dir), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * 读取检查点 LSN；不存在或格式非法返回 -1。
     */
    public static long load(Path dir) {
        if (!exists(dir)) {
            return -1;
        }
        try {
            byte[] buf = Files.readAllBytes(file(dir));
            if (buf.length < 16 || ByteUtil.bytesToInt(buf, 0) != MAGIC || ByteUtil.bytesToInt(buf, 4) != VERSION) {
                return -1;
            }
            return ByteUtil.bytesToLong(buf, 8);
        } catch (IOException e) {
            return -1;
        }
    }
}
