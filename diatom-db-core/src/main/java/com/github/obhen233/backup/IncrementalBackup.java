package com.github.obhen233.backup;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.common.Log;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 增量备份（P20）：只备份自上次全量/上次增量位点之后的新增 binlog 记录。
 * <p>
 * 读 {@link BinlogManager#readFrom(long)} 取 {@code lsn > fromLsn} 的已提交变更，写成
 * 标准 binlog 帧段文件 {@code backupDir/incr/incr.<n>.blg}（保留原始 LSN/commitTs），
 * 附 {@code incr.<n>.meta}（{@code from}/{@code to} 覆盖区间）。恢复时按段号升序重放。
 * <p>
 * 位点早于保留窗口（已被 {@link BinlogManager#purge} 清理）时 {@code readFrom} 抛明确错误。
 */
public final class IncrementalBackup {

    private static final Logger LOG = Log.get(IncrementalBackup.class);

    private static final String INC_PREFIX = "incr.";
    private static final String INC_SUFFIX = ".blg";

    private IncrementalBackup() {
    }

    /** 增量备份结果：覆盖区间 [from, to]。 */
    public static final class Result {
        public final long from;
        public final long to;

        Result(long from, long to) {
            this.from = from;
            this.to = to;
        }
    }

    /**
     * 把 {@code lsn ∈ (fromLsn, to]}（to = 调用时刻位点，先取水位再读窗口，保证一致快照）
     * 的 binlog 记录追加为新的增量段。返回覆盖区间。早于保留窗口抛 IllegalStateException。
     */
    public static Result backup(BinlogManager binlog, Path backupDir, long fromLsn) throws IOException {
        long to = binlog.position(); // 先取水位：写入期间新记录 lsn > to，归下次增量段
        List<BinlogEntry> recs = binlog.readRange(fromLsn, to, 0, 0);
        FileUtil.ensureDir(backupDir);
        Path incrDir = backupDir.resolve("incr");
        FileUtil.ensureDir(incrDir);
        int n = nextIncrNumber(incrDir);
        Path seg = incrDir.resolve(INC_PREFIX + n + INC_SUFFIX);
        try (BinlogWriter w = new BinlogWriter(seg, false)) {
            for (BinlogEntry e : recs) {
                w.append(e);
            }
            w.force();
        }
        Files.write(incrDir.resolve(INC_PREFIX + n + ".meta"),
                ("from=" + fromLsn + "\nto=" + to + "\n").getBytes(StandardCharsets.UTF_8));
        LOG.info("incremental backup done: from={} to={} records={} segment={}", fromLsn, to, recs.size(), seg);
        return new Result(fromLsn, to);
    }

    /**
     * 备份目录中已覆盖到的最大位点 = 最近一次增量段 meta 的 {@code to}；
     * 无增量段时取全量 {@code backup.meta} 位点。供下次增量备份接续。
     */
    public static long lastCoveredPosition(Path backupDir) throws IOException {
        long covered = Restore.readMeta(backupDir).position;
        Path incrDir = backupDir.resolve("incr");
        if (Files.isDirectory(incrDir)) {
            try (Stream<Path> s = Files.list(incrDir)) {
                List<Path> metas = new ArrayList<>();
                s.filter(p -> p.getFileName().toString().endsWith(".meta")).forEach(metas::add);
                for (Path m : metas) {
                    for (String line : Files.readAllLines(m, StandardCharsets.UTF_8)) {
                        if (line.startsWith("to=")) {
                            covered = Math.max(covered, Long.parseLong(line.substring("to=".length())));
                        }
                    }
                }
            }
        }
        return covered;
    }

    /** 备份目录中已有的增量段文件（按段号升序）。 */
    static List<Path> incrementalSegments(Path backupDir) {
        Path incrDir = backupDir.resolve("incr");
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(incrDir)) {
            return files;
        }
        try (Stream<Path> s = Files.list(incrDir)) {
            s.filter(p -> p.getFileName().toString().startsWith(INC_PREFIX)
                    && p.getFileName().toString().endsWith(INC_SUFFIX)).forEach(files::add);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        files.sort((a, b) -> Integer.compare(incrNumber(a), incrNumber(b)));
        return files;
    }

    private static int nextIncrNumber(Path incrDir) throws IOException {
        int max = 0;
        try (Stream<Path> s = Files.list(incrDir)) {
            List<Path> files = new ArrayList<>();
            s.filter(p -> p.getFileName().toString().startsWith(INC_PREFIX)
                    && p.getFileName().toString().endsWith(INC_SUFFIX)).forEach(files::add);
            for (Path p : files) {
                max = Math.max(max, incrNumber(p));
            }
        }
        return max + 1;
    }

    private static int incrNumber(Path file) {
        String name = file.getFileName().toString();
        return Integer.parseInt(name.substring(INC_PREFIX.length(), name.length() - INC_SUFFIX.length()));
    }
}
