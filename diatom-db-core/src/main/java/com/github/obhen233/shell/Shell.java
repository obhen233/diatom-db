package com.github.obhen233.shell;

import com.github.obhen233.common.Config;
import com.github.obhen233.config.DbManager;
import com.github.obhen233.config.DbMode;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.TransactionalEngine;
import com.github.obhen233.engine.hotcold.TieredConfig;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.sql.SqlParseException;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 进程内交互式 Shell（P10 收尾）：不经网络，引擎在进程内直连 {@link Executor} 执行 SQL。
 * <p>
 * 与 {@code client} 模式的区别：client 是 TCP 客户端，需先起 {@code server}；
 * shell 直接在进程内创建引擎（{@code --engine} 默认 row_mvcc），数据落 {@code --db}
 * 目录，适合本地单机直接操作。BEGIN/COMMIT/ROLLBACK 在进程内线程自然生效
 * （引擎默认上下文）。
 * <p>
 * 可测试性：{@link #execute(String)} 执行一条 SQL 并返回渲染文本（含错误处理），
 * 交互循环只负责读 stdin/打印，不依赖控制台。
 */
public final class Shell implements AutoCloseable {

    private final StorageEngine engine;
    private final Executor executor;

    public Shell(StorageEngine engine) {
        if (engine == null) {
            throw new IllegalArgumentException("engine must be non-null");
        }
        this.engine = engine;
        this.executor = new Executor(engine);
    }

    /** 执行一条 SQL，返回渲染结果（QUERY 表格 / OK 消息 / ERROR 文本，去掉尾部换行）。 */
    public String execute(String sql) {
        String out;
        try {
            QueryResult r = executor.execute(sql);
            if (r.columns().isEmpty()) {
                out = r.message() == null ? "" : r.message();
            } else {
                out = r.format();
            }
        } catch (SqlParseException e) {
            out = "ERROR[" + e.getErrorCode() + "]: " + e.getMessage();
        } catch (SqlExecException e) {
            out = "ERROR[" + e.getErrorCode() + "]: " + e.getMessage();
        } catch (RuntimeException e) {
            out = "ERROR[" + com.github.obhen233.type.errorcode.ErrorCodes.resolve(e) + "]: "
                    + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return trimTrailingNewlines(out);
    }

    @Override
    public void close() throws IOException {
        executor.close(); // P26：关闭事件调度线程
        engine.close();
    }

    /** CLI：{@code shell [--db DIR] [--engine NAME] [--db-mode row|column|mix] [--persistence none|snapshot|aof|both] [--hot]}。 */
    public static void main(String[] args) throws IOException {
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8.name()));
        System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8.name()));
        String db = "diatomdb-data";
        String engineName = RowMvccEngine.ENGINE_NAME;
        DbMode mode = null;
        boolean engineGiven = false;
        Config cfg = null;
        for (int i = 0; i < args.length; i++) {
            if ("--db".equals(args[i]) && i + 1 < args.length) {
                db = args[++i];
            } else if ("--engine".equals(args[i]) && i + 1 < args.length) {
                engineName = args[++i];
                engineGiven = true;
            } else if ("--db-mode".equals(args[i]) && i + 1 < args.length) {
                mode = DbMode.fromName(args[++i]);
            } else if ("--persistence".equals(args[i]) && i + 1 < args.length) {
                cfg = cfg == null ? new Config() : cfg;
                cfg.set(PersistenceMode.KEY, args[++i]);
            } else if ("--hot".equals(args[i])) {
                cfg = cfg == null ? new Config() : cfg;
                cfg.set(TieredConfig.KEY_ENABLED, "true");
            }
        }
        if (mode == DbMode.MIX && !engineGiven) {
            engineName = "row_mem"; // mix 默认子引擎（默认 CLI 引擎 row_mvcc 非 mix 子引擎）
        }
        Path dir = Paths.get(db);
        Files.createDirectories(dir);
        EngineContext ctx = cfg == null ? EngineContext.of(dir)
                : new EngineContext.Builder().dbPath(dir).config(cfg).build();
        StorageEngine engine = DbManager.create(mode, engineName, ctx);
        Shell shell = new Shell(engine);
        System.out.println("DiatomDB shell (engine=" + engine.engineName() + ", db=" + dir.toAbsolutePath()
                + "); type 'exit'/'quit' to leave");
        try {
            shell.repl();
        } finally {
            shell.close();
        }
    }

    private void repl() throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while (true) {
                System.out.print(prompt());
                line = reader.readLine();
                if (line == null) {
                    System.out.println();
                    break;
                }
                String sql = line.trim();
                if (sql.isEmpty()) {
                    continue;
                }
                if (isExitCommand(sql)) {
                    break;
                }
                System.out.println(execute(sql));
            }
        }
    }

    /** 提示符：P13 已登录显示 {@code user@} 前缀；事务中显示 {@code (tx)} 标记。 */
    private String prompt() {
        String user = executor.currentUserName();
        String prefix = user == null ? "" : user + "@";
        String tx = (engine instanceof TransactionalEngine && ((TransactionalEngine) engine).inTransaction())
                ? "(tx)" : "";
        return prefix + "diatomdb" + tx + "> ";
    }

    private static String trimTrailingNewlines(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return s.substring(0, end);
    }

    /** 交互退出命令：exit/quit（大小写不敏感，忽略首尾空白），不做 SQL 解析。 */
    static boolean isExitCommand(String sql) {
        String s = sql.trim();
        return "exit".equalsIgnoreCase(s) || "quit".equalsIgnoreCase(s);
    }
}
