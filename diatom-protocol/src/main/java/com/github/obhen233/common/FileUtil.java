package com.github.obhen233.common;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * 文件工具：目录创建、文件存在性校验、原子 rename。
 */
public final class FileUtil {

    private FileUtil() {
    }

    /** 确保目录存在（不存在则递归创建），否则抛异常。 */
    public static void ensureDir(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
        }
        if (!Files.isDirectory(dir)) {
            throw new IOException("Not a directory: " + dir);
        }
    }

    /** 确保父目录存在。 */
    public static void ensureParent(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            ensureDir(parent);
        }
    }

    /** 原子重命名（目标已存在则覆盖）。 */
    public static void atomicMove(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    /** 强制落盘（fsync）：写入临时文件后、原子 rename 前调用，保证重命名提交时内容已持久（#20）。 */
    public static void force(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
    }

    /** 文件大小（字节）。 */
    public static long size(Path file) throws IOException {
        return Files.size(file);
    }

    /** 删除文件（不存在则忽略）。 */
    public static void deleteIfExists(Path file) throws IOException {
        Files.deleteIfExists(file);
    }

    /** 截断文件到指定长度（P20 binlog 清 torn 残尾用；文件不存在则忽略）。 */
    public static void truncate(Path file, long length) throws IOException {
        if (!Files.exists(file)) {
            return;
        }
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.truncate(length);
        }
    }
}
