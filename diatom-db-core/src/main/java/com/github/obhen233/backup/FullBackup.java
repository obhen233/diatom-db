package com.github.obhen233.backup;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.StorageEngine;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * 全量备份（P20）：冻结写路径 → {@code checkpoint} 落盘 → 拷贝数据文件（排除 binlog/）→
 * 记录 binlog 位点。位点是增量备份的接续点与 PITR 的语义基准。
 * <p>
 * 冻结实现：对引擎实例 {@code synchronized} —— 磁盘引擎（row_disk/col_disk/mix）的 DML/DDL
 * 均对该实例串行化，持锁拷贝即冻结写路径，保证拷贝与位点一致。
 * 备份目录布局：{@code backupDir/data/}（数据树）+ {@code backupDir/backup.meta}
 * （{@code kind=full},{@code position=N}）。
 */
public final class FullBackup {

    private static final Logger LOG = Log.get(FullBackup.class);

    private FullBackup() {
    }

    /** 全量备份结果：备份时刻的 binlog 位点。 */
    public static final class Result {
        public final long position;

        Result(long position) {
            this.position = position;
        }
    }

    /**
     * 对 {@code engine} 做全量备份到 {@code backupDir}。返回备份位点
     * （= {@link BinlogManager#position()}，增量备份从此位点接续）。
     */
    public static Result backup(StorageEngine engine, Path backupDir) throws IOException {
        BinlogManager binlog = engine.binlogManager();
        if (binlog == null) {
            throw new IllegalStateException(
                    "engine " + engine.engineName() + " has no binlog; cannot full backup");
        }
        Path dataDir = binlog.dir().getParent(); // 数据根目录（含 binlog/ 与全部数据文件/子目录）
        if (dataDir == null) {
            throw new IllegalStateException("binlog dir has no parent: " + binlog.dir());
        }
        synchronized (engine) {
            engine.checkpoint(); // 冻结期把脏页全部落盘，数据文件与 binlog 位点一致
            long position = binlog.position();
            Path dataOut = backupDir.resolve("data");
            FileUtil.ensureDir(backupDir);
            FileUtil.ensureDir(dataOut);
            copyTreeExcluding(dataDir, dataOut, "binlog");
            Files.write(backupDir.resolve("backup.meta"),
                    ("kind=full\nposition=" + position + "\n").getBytes(StandardCharsets.UTF_8));
            LOG.info("full backup done: position={} dir={}", position, backupDir);
            return new Result(position);
        }
    }

    /** 递归拷贝源树到目标树，跳过根级名为 {@code excludeDirName} 的目录（binlog/）。 */
    static void copyTreeExcluding(Path src, Path dst, String excludeDirName) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(src)) {
                    return FileVisitResult.CONTINUE;
                }
                if (dir.getFileName().toString().equals(excludeDirName)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path target = dst.resolve(src.relativize(dir));
                Files.createDirectories(target);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path target = dst.resolve(src.relativize(file));
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
