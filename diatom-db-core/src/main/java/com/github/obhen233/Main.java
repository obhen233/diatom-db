package com.github.obhen233;

import com.github.obhen233.net.DatabaseServer;
import com.github.obhen233.net.client.SimpleClient;
import com.github.obhen233.shell.Shell;
import com.github.obhen233.web.WebServer;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 统一启动入口（P10 收尾）：{@code java -jar diatom-db.jar <command> [args...]}。
 * <p>
 * 命令（首个参数，大小写不敏感）：
 * <ul>
 *   <li>{@code server} — 启动数据库服务端（剩余参数转给 {@link DatabaseServer}：
 *       {@code --host/--port/--db/--engine/--db-mode/--persistence/--hot}，port=0 取临时端口）；</li>
 *   <li>{@code client} — 启动交互式 CLI 客户端（剩余参数转给 {@link SimpleClient}：
 *       {@code --host/--port}），连接已运行的 server；</li>
 *   <li>{@code shell} — 启动进程内交互式 Shell（{@link Shell}，不经网络，引擎内嵌），
 *       参数 {@code --db/--engine/--db-mode/--persistence/--hot}；</li>
 *   <li>{@code web} — 启动 P12 Web SQL 工具（{@link WebServer}，浏览器执行 SQL）：
 *       {@code --host/--port/--db/--engine/--db-mode/--persistence/--hot}，port=0 取临时端口；</li>
 *   <li>{@code help} / 无参数 — 打印用法。</li>
 * </ul>
 * <p>
 * 由 maven-shade-plugin 打进 {@code target/diatom-db.jar}（含 Netty/log4j 依赖），
 * 因此可脱离 Maven 直接 {@code java -jar} 运行。
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        // 强制 UTF-8 输出：避免 Windows 平台默认编码（GBK）与终端（UTF-8）不一致导致中文乱码
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8.name()));
        System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8.name()));
        if (args.length == 0) {
            usage();
            return;
        }
        String cmd = args[0].toLowerCase(Locale.ROOT);
        String[] rest = new String[args.length - 1];
        System.arraycopy(args, 1, rest, 0, rest.length);
        switch (cmd) {
            case "server":
            case "serve":
                DatabaseServer.main(rest);
                break;
            case "client":
            case "cli":
                SimpleClient.main(rest);
                break;
            case "shell":
                Shell.main(rest);
                break;
            case "web":
                WebServer.main(rest);
                break;
            case "cluster":
            case "node":
                com.github.obhen233.cluster.ClusterNodeServer.main(rest);
                break;
            case "help":
            case "--help":
            case "-h":
                usage();
                break;
            default:
                System.err.println("unknown command: " + args[0]);
                usage();
        }
    }

    private static void usage() {
        System.out.println("DiatomDB - a multi-engine SQL database (JDK 8)");
        System.out.println("Usage: java -jar diatom-db.jar <command> [args...]");
        System.out.println();
        System.out.println("Commands:");
        System.out.println("  server   Start the database server");
        System.out.println("             [--host HOST]    Listen address, default 127.0.0.1");
        System.out.println("             [--port PORT]    Listen port, default 9609; 0 = random free port");
        System.out.println("             [--db DIR]       Data directory, default ./diatomdb-data");
        System.out.println("             [--engine NAME]  Engine row_mvcc|row_mem|row_disk|col_mem|col_disk, default row_mvcc");
        System.out.println("             [--db-mode MODE] Database mode row|column|mix (mix: ENGINE= picks one of four)");
        System.out.println("             [--persistence P] Memory-engine persistence none|snapshot|aof|both (default both)");
        System.out.println("             [--hot]          Enable hot/cold tiered storage (row_mem/col_mem, default off)");
        System.out.println("  client   Start the interactive CLI client (connect to a running server)");
        System.out.println("             [--host HOST]    Server address, default 127.0.0.1");
        System.out.println("             [--port PORT]    Server port, default 9609");
        System.out.println("  shell    Start the in-process interactive Shell (no network, embedded engine)");
        System.out.println("             [--db DIR]       Data directory, default ./diatomdb-data");
        System.out.println("             [--engine NAME]  Engine row_mvcc|row_mem|row_disk|col_mem|col_disk, default row_mvcc");
        System.out.println("             [--db-mode MODE] Database mode row|column|mix (mix: ENGINE= picks one of four)");
        System.out.println("             [--persistence P] Memory-engine persistence none|snapshot|aof|both (default both)");
        System.out.println("             [--hot]          Enable hot/cold tiered storage (row_mem/col_mem, default off)");
        System.out.println("  cluster  Start a cluster node (Raft election / log replication / read-write split)");
        System.out.println("             [--node-id ID]       Node id (required)");
        System.out.println("             [--raft-port PORT]   Inter-node Raft listen port (required)");
        System.out.println("             [--client-port PORT] Client SQL port (default raft+1000)");
        System.out.println("             [--host HOST]        Listen address, default 127.0.0.1");
        System.out.println("             [--db DIR]           Data directory");
        System.out.println("             [--engine NAME]      Engine row_mem|row_disk|row_mvcc etc., default row_mem");
        System.out.println("             [--peers \"id=host:raftPort,...\"] Other nodes (client port = raft+1000)");
        System.out.println("             [--route-policy P]   Read routing prefer_leader|allow_stale, default allow_stale");
        System.out.println("  web      Start the Web management console (run SQL in browser / data / cluster control)");
        System.out.println("             [--host HOST]    Listen address, default 127.0.0.1");
        System.out.println("             [--port PORT]    Listen port, default 9898; 0 = random free port");
        System.out.println("             [--db DIR]       Data directory, default ./diatomdb-data");
        System.out.println("             [--engine NAME]  Engine row_mem|row_mvcc|row_disk|col_mem|col_disk, default row_mem (persistent, full management)");
        System.out.println("             [--db-mode MODE] Database mode row|column|mix (mix: ENGINE= picks one of four)");
        System.out.println("             [--persistence P] Memory-engine persistence none|snapshot|aof|both (default both)");
        System.out.println("             [--hot]          Enable hot/cold tiered storage (row_mem/col_mem, default off)");
        System.out.println("  help     Print this help");
        System.out.println();
        System.out.println("Examples:");
        System.out.println("  java -jar diatom-db.jar server --port 9609");
        System.out.println("  java -jar diatom-db.jar server --db-mode mix --db ./mixdb");
        System.out.println("  java -jar diatom-db.jar server --persistence snapshot");
        System.out.println("  java -jar diatom-db.jar server --engine row_mem --hot");
        System.out.println("  java -jar diatom-db.jar client --port 9609");
        System.out.println("  java -jar diatom-db.jar shell --db ./data");
        System.out.println("  java -jar diatom-db.jar shell --db-mode column --engine col_mem");
        System.out.println("  java -jar diatom-db.jar web --port 9898");
    }
}
