package com.github.obhen233.sync;

import com.github.obhen233.common.FileUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 同步水位（P30 断点续传）：单目标/单作业独立持久化文件 {@code sync/<fileName>}，
 * 记录上次成功同步到的 binlog 位点（lastSyncedLsn）。
 * <p>
 * 写入采用「临时文件 + {@link FileUtil#atomicMove}」原子重写：崩溃任意时刻，文件要么是
 * 旧水位要么是新水位，绝无半写状态。读取：文件不存在返回 0（首次同步从 0 起）。
 */
public final class SyncWatermark {

    private final Path file;

    /** @param fileName 文件名（如 {@code <targetId>.wm} / {@code <job>.clean}），置于 {@code dbPath/sync/} 下。 */
    public SyncWatermark(Path dbPath, String fileName) {
        this.file = dbPath.resolve("sync").resolve(fileName);
    }

    /** 水位文件路径。 */
    public Path file() {
        return file;
    }

    /** 读取水位；文件不存在返回 0。 */
    public long read() throws IOException {
        if (!Files.exists(file)) {
            return 0;
        }
        String s = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
        return s.isEmpty() ? 0 : Long.parseLong(s);
    }

    /** 原子写入水位。 */
    public synchronized void write(long lsn) throws IOException {
        FileUtil.ensureParent(file);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, Long.toString(lsn).getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        FileUtil.atomicMove(tmp, file);
    }
}
