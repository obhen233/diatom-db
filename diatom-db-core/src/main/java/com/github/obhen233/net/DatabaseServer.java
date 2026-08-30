package com.github.obhen233.net;

import com.github.obhen233.common.Config;
import com.github.obhen233.common.Log;
import com.github.obhen233.config.DbManager;
import com.github.obhen233.config.DbMode;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.hotcold.TieredConfig;
import com.github.obhen233.engine.row.RowMvccEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.net.handler.SqlHandler;
import com.github.obhen233.net.protocol.FrameCodec;
import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.net.protocol.WireCodec;
import com.github.obhen233.type.errorcode.ErrorCode;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 数据库服务端（P10 网络层）：Netty 4.1 NIO 服务端，接收客户端 SQL 并返回结果。
 * <p>
 * 线程模型：SQL 在连接所在 EventLoop 线程上内联执行（非 worker 池）。理由：P9 事务
 * 依赖"同一事务同一线程"（{@link TransactionContext} 的 ThreadLocal 绑定），Netty 保证
 * 同一连接的 channelRead 串行、始终在同一个 EventLoop 线程，天然满足线程亲和，且避免
 * 每连接建 Thread。本项目为内存引擎、查询快，EventLoop 短暂阻塞可接受。
 * <p>
 * 会话：每连接一个 {@link Session}（内部持独立 {@link TransactionContext}），BEGIN/COMMIT/
 * ROLLBACK 全程绑定到连接自己的上下文，多连接互不干扰。
 * <p>
 * 协议：小端长度前缀帧 {@code [int len LE][payload]}，见 {@link FrameCodec}/{@link com.github.obhen233.net.protocol.WireCodec}。
 */
public final class DatabaseServer implements AutoCloseable {

    private static final Logger LOG = Log.get(DatabaseServer.class);

    /** #28：并发连接上限配置键（默认 {@link #DEFAULT_MAX_CONNECTIONS}）。 */
    public static final String KEY_MAX_CONNECTIONS = "server.max.connections";
    public static final int DEFAULT_MAX_CONNECTIONS = 1024;
    /** #28：空闲读超时（秒，0 = 禁用）配置键（默认 {@link #DEFAULT_IDLE_TIMEOUT_SECONDS}）。 */
    public static final String KEY_IDLE_TIMEOUT_SECONDS = "server.idle.timeout.seconds";
    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 3600;

    private final String host;
    private final int port;
    private final Path dbPath;
    private final String engineName;
    private final DbMode mode;
    private final Config extraConfig; // P25：额外配置（persistence.mode 等），null 用空配置

    /** #28：活跃连接计数（initChannel 时 CAS 自增，超上限拒绝；closeFuture 自减）。 */
    private final AtomicInteger activeConnections = new AtomicInteger();
    private int maxConnections = DEFAULT_MAX_CONNECTIONS;
    private int idleTimeoutSeconds = DEFAULT_IDLE_TIMEOUT_SECONDS;

    private StorageEngine engine;
    private Executor executor;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public DatabaseServer(String host, int port, Path dbPath, String engineName) {
        this(host, port, dbPath, engineName, null, null);
    }

    /** P24：{@code mode} 为 ROW/COLUMN/MIX 时经 {@link DbManager} 分派（null 沿用 engineName）。 */
    public DatabaseServer(String host, int port, Path dbPath, String engineName, DbMode mode) {
        this(host, port, dbPath, engineName, mode, null);
    }

    /** P25：{@code extraConfig} 携带 persistence.mode 等引擎配置（null = 空配置）。 */
    public DatabaseServer(String host, int port, Path dbPath, String engineName, DbMode mode, Config extraConfig) {
        this.host = host;
        this.port = port;
        this.dbPath = dbPath;
        this.engineName = engineName;
        this.mode = mode;
        this.extraConfig = extraConfig;
    }

    /** 默认构造：127.0.0.1:9609，row_mvcc 引擎。 */
    public DatabaseServer(Path dbPath) {
        this("127.0.0.1", 9609, dbPath, RowMvccEngine.ENGINE_NAME);
    }

    /** 启动：创建引擎 + 共享 Executor + 绑定监听。port=0 时分配临时端口（用 {@link #port()} 取）。 */
    public synchronized void start() throws IOException, InterruptedException {
        if (engine != null) {
            throw new IllegalStateException("server already started");
        }
        Config cfg = extraConfig == null ? new Config() : extraConfig;
        // #28：连接上限 + 空闲超时（0 = 禁用空闲超时）
        maxConnections = Math.max(1, cfg.getInt(KEY_MAX_CONNECTIONS, DEFAULT_MAX_CONNECTIONS));
        idleTimeoutSeconds = Math.max(0, cfg.getInt(KEY_IDLE_TIMEOUT_SECONDS, DEFAULT_IDLE_TIMEOUT_SECONDS));
        EngineContext ctx = extraConfig == null ? EngineContext.of(dbPath)
                : new EngineContext.Builder().dbPath(dbPath).config(extraConfig).build();
        engine = DbManager.create(mode, engineName, ctx);
        executor = new Executor(engine);

        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        try {
            ServerBootstrap b = new ServerBootstrap();
            b.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            // #28：连接上限 —— CAS 自增，超上限发 ERROR 帧后关闭（不回注册事务会话）
                            if (activeConnections.incrementAndGet() > maxConnections) {
                                activeConnections.decrementAndGet();
                                rejectConnection(ch);
                                return;
                            }
                            ch.closeFuture().addListener(f -> activeConnections.decrementAndGet());
                            // #28：空闲读超时 —— 超时由 SqlHandler.userEventTriggered 关连接并回滚未提交事务
                            if (idleTimeoutSeconds > 0) {
                                ch.pipeline().addLast("idle",
                                        new IdleStateHandler(idleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
                            }
                            ch.pipeline().addLast("frameIn", FrameCodec.inboundDecoder());
                            ch.pipeline().addLast("frameOut", FrameCodec.outboundEncoder());
                            ch.pipeline().addLast("sql", new SqlHandler(() -> new Session(engine, executor)));
                        }
                    });
            ChannelFuture f = b.bind(host, port).sync();
            serverChannel = f.channel();
            LOG.info("diatom server listening on {}:{} (engine={}, maxConnections={}, idleTimeout={}s)",
                    host, port(), engine.engineName(), maxConnections, idleTimeoutSeconds);
        } catch (Exception e) {
            shutdownGroups();
            engine = null;
            throw e;
        }
    }

    /** #28：拒绝超上限连接——发 ERROR 帧（客户端可解码）后关闭。 */
    private void rejectConnection(SocketChannel ch) {
        ch.pipeline().addLast("frameOut", FrameCodec.outboundEncoder());
        byte[] err = WireCodec.encodeResult(
                ResultPacket.error(0, 0, "too many connections (server.max.connections=" + maxConnections + ")",
                        ErrorCode.COMMUNICATION_ERROR.code()),
                StandardCharsets.UTF_8);
        ch.writeAndFlush(err).addListener(ChannelFutureListener.CLOSE);
        LOG.warn("connection rejected: max connections reached ({})", maxConnections);
    }

    /** 实际监听端口（port=0 时取临时端口）。 */
    public int port() {
        if (serverChannel == null) {
            return port;
        }
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    /** 阻塞直至服务关闭（用于 main）。 */
    public void awaitTermination() throws InterruptedException {
        if (serverChannel != null) {
            serverChannel.closeFuture().sync();
        }
    }

    /** 关闭：停监听 → 停 EventLoop → 关引擎。同步等待，端口即时释放。 */
    @Override
    public synchronized void close() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        shutdownGroups();
        if (executor != null) {
            executor.close(); // P26：关闭事件调度线程
            executor = null;
        }
        if (engine != null) {
            try {
                engine.close();
            } catch (IOException e) {
                LOG.warn("engine close failed: {}", e.toString());
            }
            engine = null;
        }
    }

    private void shutdownGroups() {
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
            workerGroup = null;
        }
    }

    /** CLI：--host/--port/--db/--engine/--db-mode/--persistence/--hot 启动服务，Ctrl+C 或监听关闭后退出。 */
    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = 9609;
        Path db = java.nio.file.Paths.get(".").toAbsolutePath().resolve("diatomdb-data");
        String engine = RowMvccEngine.ENGINE_NAME;
        DbMode mode = null;
        boolean engineGiven = false;
        Config cfg = null;
        for (int i = 0; i < args.length; i++) {
            if ("--host".equals(args[i]) && i + 1 < args.length) {
                host = args[++i];
            } else if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if ("--db".equals(args[i]) && i + 1 < args.length) {
                db = java.nio.file.Paths.get(args[++i]);
            } else if ("--engine".equals(args[i]) && i + 1 < args.length) {
                engine = args[++i];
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
            engine = "row_mem"; // mix 默认子引擎
        }
        java.nio.file.Files.createDirectories(db);
        DatabaseServer server = new DatabaseServer(host, port, db, engine, mode, cfg);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "server-shutdown"));
        server.start();
        System.out.println("DiatomDB listening on " + host + ":" + server.port()
                + " (mode=" + (mode == null ? "-" : mode) + ", engine=" + engine + ", db=" + db + ")");
        server.awaitTermination();
    }
}
