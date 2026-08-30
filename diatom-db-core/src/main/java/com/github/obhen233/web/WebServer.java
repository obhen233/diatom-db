package com.github.obhen233.web;

import com.github.obhen233.auth.AccessController;
import com.github.obhen233.auth.system.User;
import com.github.obhen233.common.Config;
import com.github.obhen233.common.Log;
import com.github.obhen233.common.Version;
import com.github.obhen233.config.DbManager;
import com.github.obhen233.config.DbMode;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.MultiDbEngine;
import com.github.obhen233.engine.PersistenceMode;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.hotcold.TieredConfig;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.SessionState;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * P12 Web SQL 工具：Netty HTTP 服务，浏览器内执行 SQL 与查看表结构。
 * <p>
 * 路由：
 * <ul>
 *   <li>{@code GET /} — 返回静态首页（classpath:/web/index.html）；</li>
 *   <li>{@code GET /app.js}、{@code GET /style.css} — 静态资源；</li>
 *   <li>{@code POST /api/login} — 认证：body = {@link LoginRequest} JSON，成功签发
 *       {@code {token, user}}（P13）；</li>
 *   <li>{@code POST /api/query} — 执行 SQL（body = {@link QueryRequest} JSON，携带
 *       {@code Authorization: Bearer <token>} 即按该用户鉴权，{@code database} 选多库目标库），
 *       见 {@link QueryController}；</li>
 *   <li>{@code GET /api/schema[?db=]} — 表结构清单（需登录，可带库名），见 {@link SchemaController}；</li>
 *   <li>{@code GET /api/databases} — 已建库清单（需登录，P28 多库）；</li>
 *   <li>{@code POST /api/explain} — 解析 SQL 返回 AST 树 + SELECT 物理计划（需登录），
 *       见 {@link ExplainController}；</li>
 *   <li>{@code GET /api/info} — 服务信息 + 能力矩阵（免认证，登录页可显示）；</li>
 *   <li>{@code /api/cluster/*} — 集群节点注册/健康/远程查询/Schema（需登录），见
 *       {@link ClusterController}。</li>
 * </ul>
 * <p>
 * 线程模型：SQL 在 channel 的 EventLoop 线程上内联执行（与 {@code DatabaseServer} 相同——
 * 同一连接串行、线程亲和），请求无状态、每请求后清理遗留事务。聚合器上限 8MB 以容纳大 SQL。
 */
public final class WebServer implements AutoCloseable {

    private static final Logger LOG = Log.get(WebServer.class);
    private static final int MAX_BODY = 8 * 1024 * 1024;

    private final String host;
    private final int port;
    private final Path dbPath;
    private final String engineName;
    private final DbMode mode;
    private final Config extraConfig; // P25：额外配置（persistence.mode 等），null 用空配置

    private StorageEngine engine;
    private Executor executor; // P26 共享执行器（事件调度线程随其 close 关闭）
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    /** P13 访问控制：/api/login 发 token、Bearer 校验、schema/explain 认证。 */
    private AccessController access;

    /** 启动时加载的静态资源（name → bytes），避免每请求读 classpath。 */
    private final Map<String, byte[]> staticFiles = new LinkedHashMap<>();

    public WebServer(String host, int port, Path dbPath, String engineName) {
        this(host, port, dbPath, engineName, null, null);
    }

    /** P24：{@code mode} 为 ROW/COLUMN/MIX 时经 {@link DbManager} 分派（null 沿用 engineName）。 */
    public WebServer(String host, int port, Path dbPath, String engineName, DbMode mode) {
        this(host, port, dbPath, engineName, mode, null);
    }

    /** P25：{@code extraConfig} 携带 persistence.mode 等引擎配置（null = 空配置）。 */
    public WebServer(String host, int port, Path dbPath, String engineName, DbMode mode, Config extraConfig) {
        this.host = host;
        this.port = port;
        this.dbPath = dbPath;
        this.engineName = engineName;
        this.mode = mode;
        this.extraConfig = extraConfig;
    }

    /** 默认构造：127.0.0.1:9898，row_mem 引擎（P34：持久化 + 支持完整管理功能）。 */
    public WebServer(Path dbPath) {
        this("127.0.0.1", 9898, dbPath, "row_mem");
    }

    /** 启动：创建引擎 + 共享 Executor + 加载静态资源 + 绑定监听。port=0 取临时端口。 */
    public synchronized void start() throws IOException, InterruptedException {
        if (engine != null) {
            throw new IllegalStateException("server already started");
        }
        EngineContext ctx = extraConfig == null ? EngineContext.of(dbPath)
                : new EngineContext.Builder().dbPath(dbPath).config(extraConfig).build();
        engine = DbManager.create(mode, engineName, ctx);
        this.executor = new Executor(engine);
        this.access = executor.accessController(); // P13 访问控制（与 Executor 共享权限目录）
        QueryController query = new QueryController(executor, engine);
        SchemaController schema = new SchemaController(executor.engine()); // P34：MultiDbEngine 包装后
        ExplainController explain = new ExplainController(executor);
        ClusterManager clusterManager = new ClusterManager(dbPath);
        ClusterController clusterCtl = new ClusterController(clusterManager);
        Map<String, Object> serverInfo = buildServerInfo();
        loadStatic();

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
                            ch.pipeline().addLast("http", new HttpServerCodec());
                            ch.pipeline().addLast("aggregator", new HttpObjectAggregator(MAX_BODY));
                            ch.pipeline().addLast("web", new HttpHandler(
                                    query, schema, explain, clusterCtl, serverInfo, staticFiles, access));
                        }
                    });
            ChannelFuture f = b.bind(host, port).sync();
            serverChannel = f.channel();
            LOG.info("diatom web server listening on {}:{} (engine={})", host, port(), engine.engineName());
        } catch (Exception e) {
            shutdownGroups();
            engine = null;
            throw e;
        }
    }

    /** 服务信息 + 能力矩阵（GET /api/info；免认证）。 */
    private Map<String, Object> buildServerInfo() {
        StorageEngine wrapped = executor.engine();
        String rootName = wrapped.engineName();
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", "DiatomDB");
        info.put("version", Version.VERSION);
        info.put("engine", rootName);
        info.put("mode", mode == null ? "-" : mode.name().toLowerCase());
        info.put("persistence", extraConfig == null ? "both"
                : extraConfig.getString(PersistenceMode.KEY, "both"));
        info.put("dataDirectory", wrapped.dataDirectory() == null ? null
                : wrapped.dataDirectory().toString());
        info.put("multiDb", wrapped instanceof MultiDbEngine);
        info.put("port", port());
        // 能力矩阵：管理功能可用性
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("supportsAlter", "row_mem".equals(rootName) || "row_disk".equals(rootName)
                || "mix".equals(rootName));
        caps.put("supportsIndex", "row_disk".equals(rootName));
        caps.put("supportsMultiDb", wrapped instanceof MultiDbEngine);
        info.put("capabilities", caps);
        return info;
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

    /** 关闭：停监听 → 停 EventLoop → 关引擎。 */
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

    /** 从 classpath:/web/ 加载静态资源。 */
    private void loadStatic() throws IOException {
        loadStatic("index.html");
        loadStatic("app.js");
        loadStatic("style.css");
    }

    private void loadStatic(String name) throws IOException {
        try (InputStream in = WebServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) {
                throw new IOException("missing static resource /web/" + name);
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            staticFiles.put(name, bos.toByteArray());
        }
    }

    /** HTTP 请求分发：静态资源 + JSON API（P13 起含 /api/login 与 Bearer 认证）。 */
    private static final class HttpHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

        private final QueryController query;
        private final SchemaController schema;
        private final ExplainController explain;
        private final ClusterController clusterCtl;
        private final Map<String, Object> serverInfo;
        private final Map<String, byte[]> staticFiles;
        private final AccessController access;

        HttpHandler(QueryController query, SchemaController schema, ExplainController explain,
                    ClusterController clusterCtl, Map<String, Object> serverInfo,
                    Map<String, byte[]> staticFiles, AccessController access) {
            this.query = query;
            this.schema = schema;
            this.explain = explain;
            this.clusterCtl = clusterCtl;
            this.serverInfo = serverInfo;
            this.staticFiles = staticFiles;
            this.access = access;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
            if (req.decoderResult().isFailure()) {
                respond(ctx, HttpResponseStatus.BAD_REQUEST, "application/json", "{\"ok\":false,\"error\":\"bad request\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String path = req.uri();
            QueryStringDecoder decoder = new QueryStringDecoder(path);
            String rawPath = decoder.path();
            try {
                if (HttpMethod.GET.equals(req.method()) && ("/".equals(rawPath) || "/index.html".equals(rawPath))) {
                    serveStatic(ctx, "index.html");
                } else if (HttpMethod.GET.equals(req.method()) && "/app.js".equals(rawPath)) {
                    serveStatic(ctx, "app.js");
                } else if (HttpMethod.GET.equals(req.method()) && "/style.css".equals(rawPath)) {
                    serveStatic(ctx, "style.css");
                } else if (HttpMethod.POST.equals(req.method()) && "/api/login".equals(rawPath)) {
                    handleLogin(ctx, req);
                } else if (HttpMethod.GET.equals(req.method()) && "/api/info".equals(rawPath)) {
                    respond(ctx, HttpResponseStatus.OK, "application/json", Json.toBytes(serverInfo));
                } else if (HttpMethod.POST.equals(req.method()) && "/api/query".equals(rawPath)) {
                    SessionState st = sessionOf(ctx, req);
                    if (st == null) {
                        return;
                    }
                    // #4 安全：与 /api/schema /api/databases /api/explain 一致——启用认证后
                    // 未登录请求不得经 /api/query 执行任意 SQL/DDL（修复前该端点绕过 requireAuth）。
                    if (requireAuth(ctx, st)) {
                        handleJson(ctx, req, body -> Json.toBytes(query.execute(readRequest(body), st)));
                    }
                } else if (HttpMethod.GET.equals(req.method()) && "/api/schema".equals(rawPath)) {
                    SessionState st = sessionOf(ctx, req);
                    if (st == null) {
                        return;
                    }
                    if (requireAuth(ctx, st)) {
                        String db = param(decoder, "db");
                        respond(ctx, HttpResponseStatus.OK, "application/json",
                                Json.toBytes(schema.tables(db)));
                    }
                } else if (HttpMethod.GET.equals(req.method()) && "/api/databases".equals(rawPath)) {
                    SessionState st = sessionOf(ctx, req);
                    if (st == null) {
                        return;
                    }
                    if (requireAuth(ctx, st)) {
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("ok", true);
                        out.put("multiDb", serverInfo.get("multiDb"));
                        out.put("databases", schema.databases());
                        respond(ctx, HttpResponseStatus.OK, "application/json", Json.toBytes(out));
                    }
                } else if (HttpMethod.POST.equals(req.method()) && "/api/explain".equals(rawPath)) {
                    SessionState st = sessionOf(ctx, req);
                    if (st == null) {
                        return;
                    }
                    if (requireAuth(ctx, st)) {
                        handleJson(ctx, req, body -> Json.toBytes(explain.explain(readRequest(body), st)));
                    }
                } else if (HttpMethod.GET.equals(req.method()) && "/api/cluster/nodes".equals(rawPath)) {
                    clusterList(ctx, req);
                } else if (HttpMethod.POST.equals(req.method()) && "/api/cluster/nodes".equals(rawPath)) {
                    clusterRegister(ctx, req);
                } else if (HttpMethod.DELETE.equals(req.method()) && "/api/cluster/nodes".equals(rawPath)) {
                    clusterRemove(ctx, req, decoder);
                } else if (HttpMethod.POST.equals(req.method()) && "/api/cluster/health".equals(rawPath)) {
                    clusterHealth(ctx, req);
                } else if (HttpMethod.POST.equals(req.method()) && "/api/cluster/query".equals(rawPath)) {
                    clusterQuery(ctx, req);
                } else if (HttpMethod.GET.equals(req.method()) && "/api/cluster/schema".equals(rawPath)) {
                    clusterSchema(ctx, req, decoder);
                } else {
                    respond(ctx, HttpResponseStatus.NOT_FOUND, "text/plain",
                            "not found".getBytes(StandardCharsets.UTF_8));
                }
            } catch (RuntimeException e) {
                respond(ctx, HttpResponseStatus.BAD_REQUEST, "application/json",
                        Json.toBytes(okFalse(e.getMessage() == null ? e.toString() : e.getMessage())));
            }
        }

        private static String param(QueryStringDecoder decoder, String key) {
            List<String> vals = decoder.parameters().get(key);
            return vals == null || vals.isEmpty() ? null : vals.get(0);
        }

        // ==================== 集群端点（均 requireAuth） ====================

        private void clusterList(ChannelHandlerContext ctx, FullHttpRequest req) {
            SessionState st = sessionOf(ctx, req);
            if (st == null) {
                return;
            }
            if (requireAuth(ctx, st)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("nodes", clusterCtl.nodes());
                respond(ctx, HttpResponseStatus.OK, "application/json", Json.toBytes(out));
            }
        }

        private void clusterRegister(ChannelHandlerContext ctx, FullHttpRequest req) {
            SessionState st = sessionOf(ctx, req);
            if (st == null) {
                return;
            }
            if (requireAuth(ctx, st)) {
                byte[] body = readAll(req.content());
                ClusterNode node = Json.fromBytes(body, ClusterNode.class);
                respond(ctx, HttpResponseStatus.OK, "application/json",
                        Json.toBytes(clusterCtl.register(node)));
            }
        }

        private void clusterRemove(ChannelHandlerContext ctx, FullHttpRequest req, QueryStringDecoder decoder) {
            SessionState st = sessionOf(ctx, req);
            if (st == null) {
                return;
            }
            if (requireAuth(ctx, st)) {
                String id = param(decoder, "id");
                if (id == null) {
                    respond(ctx, HttpResponseStatus.BAD_REQUEST, "application/json",
                            Json.toBytes(okFalse("missing id")));
                    return;
                }
                respond(ctx, HttpResponseStatus.OK, "application/json",
                        Json.toBytes(clusterCtl.remove(id)));
            }
        }

        private void clusterHealth(ChannelHandlerContext ctx, FullHttpRequest req) {
            SessionState st = sessionOf(ctx, req);
            if (st == null) {
                return;
            }
            if (requireAuth(ctx, st)) {
                byte[] body = readAll(req.content());
                ClusterQueryRequest r = Json.fromBytes(body, ClusterQueryRequest.class);
                respond(ctx, HttpResponseStatus.OK, "application/json",
                        Json.toBytes(clusterCtl.health(r.getNodeId())));
            }
        }

        private void clusterQuery(ChannelHandlerContext ctx, FullHttpRequest req) {
            SessionState st = sessionOf(ctx, req);
            if (st == null) {
                return;
            }
            if (requireAuth(ctx, st)) {
                byte[] body = readAll(req.content());
                ClusterQueryRequest r = Json.fromBytes(body, ClusterQueryRequest.class);
                respond(ctx, HttpResponseStatus.OK, "application/json",
                        Json.toBytes(clusterCtl.query(r)));
            }
        }

        private void clusterSchema(ChannelHandlerContext ctx, FullHttpRequest req, QueryStringDecoder decoder) {
            SessionState st = sessionOf(ctx, req);
            if (st == null) {
                return;
            }
            if (requireAuth(ctx, st)) {
                String id = param(decoder, "id");
                if (id == null) {
                    respond(ctx, HttpResponseStatus.BAD_REQUEST, "application/json",
                            Json.toBytes(okFalse("missing id")));
                    return;
                }
                respond(ctx, HttpResponseStatus.OK, "application/json",
                        Json.toBytes(clusterCtl.schema(id)));
            }
        }

        /** 认证 opt-in：无用户目录 → 放行；有用户 → 未登录的 schema/explain 拒绝（401）。 */
        private boolean requireAuth(ChannelHandlerContext ctx, SessionState st) {
            try {
                access.requireAuth(st);
                return true;
            } catch (RuntimeException e) {
                respond(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json",
                        Json.toBytes(okFalse(e.getMessage())));
                return false;
            }
        }

        /** Bearer token → 会话状态：无头 = 匿名；无效/过期/用户不存在 → 401 并返回 null。 */
        private SessionState sessionOf(ChannelHandlerContext ctx, FullHttpRequest req) {
            String auth = req.headers().get("Authorization");
            if (auth == null || auth.trim().isEmpty()) {
                return new SessionState();
            }
            String token = auth.startsWith("Bearer ") ? auth.substring("Bearer ".length()).trim()
                    : auth.trim();
            String userName = access.authenticator().verifyToken(token);
            User u = userName == null ? null : access.users().user(userName);
            if (u == null) {
                respond(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json",
                        Json.toBytes(okFalse("invalid or expired token")));
                return null;
            }
            SessionState st = new SessionState();
            st.login(u);
            return st;
        }

        /** 登录：校验用户名/密码，成功签发 token；失败返回 401。 */
        private void handleLogin(ChannelHandlerContext ctx, FullHttpRequest req) {
            try {
                LoginRequest login = readLogin(readAll(req.content()));
                String user = login.getUser();
                String password = login.getPassword() == null ? "" : login.getPassword();
                User u = user == null ? null : access.users().user(user);
                if (u == null || !u.active() || !access.authenticator().verify(password, u.passwordHash())) {
                    respond(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json",
                            Json.toBytes(okFalse("invalid user or password")));
                    return;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("token", access.authenticator().issueToken(u.name()));
                out.put("user", u.name());
                respond(ctx, HttpResponseStatus.OK, "application/json", Json.toBytes(out));
            } catch (RuntimeException e) {
                respond(ctx, HttpResponseStatus.BAD_REQUEST, "application/json",
                        Json.toBytes(okFalse(e.getMessage() == null ? e.toString() : e.getMessage())));
            }
        }

        /** 解析 QueryRequest；请求体非法时返回 400 且不执行。 */
        private QueryRequest readRequest(byte[] body) {
            return Json.fromBytes(body, QueryRequest.class);
        }

        /** 解析 LoginRequest；请求体非法时返回 400 且不执行。 */
        private LoginRequest readLogin(byte[] body) {
            return Json.fromBytes(body, LoginRequest.class);
        }

        private void handleJson(ChannelHandlerContext ctx, FullHttpRequest req, JsonSupplier fn) {
            byte[] body = readAll(req.content());
            byte[] out = fn.apply(body);
            respond(ctx, HttpResponseStatus.OK, "application/json", out);
        }

        private void serveStatic(ChannelHandlerContext ctx, String name) {
            byte[] bytes = staticFiles.get(name);
            if (bytes == null) {
                respond(ctx, HttpResponseStatus.NOT_FOUND, "text/plain",
                        "not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            respond(ctx, HttpResponseStatus.OK, contentType(name), bytes);
        }

        private static String contentType(String name) {
            if (name.endsWith(".js")) {
                return "application/javascript; charset=UTF-8";
            }
            if (name.endsWith(".css")) {
                return "text/css; charset=UTF-8";
            }
            return "text/html; charset=UTF-8";
        }

        private static byte[] readAll(ByteBuf buf) {
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            return bytes;
        }

        private static Map<String, Object> okFalse(String error) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", error);
            return m;
        }

        private static void respond(ChannelHandlerContext ctx, HttpResponseStatus status,
                                    String contentType, byte[] body) {
            FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
            res.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
            res.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            res.content().writeBytes(body);
            ctx.writeAndFlush(res);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.warn("web request failed: {}", cause.toString());
            ctx.close();
        }
    }

    @FunctionalInterface
    private interface JsonSupplier {
        byte[] apply(byte[] body);
    }

    /** CLI：--host/--port/--db/--engine/--db-mode/--persistence/--hot 启动 Web 工具。 */
    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = 9898;
        Path db = java.nio.file.Paths.get(".").toAbsolutePath().resolve("diatomdb-data");
        String engine = "row_mem"; // P34：持久化引擎，支持完整管理功能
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
        Files.createDirectories(db);
        WebServer server = new WebServer(host, port, db, engine, mode, cfg);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "web-shutdown"));
        server.start();
        System.out.println("DiatomDB Web console: http://" + host + ":" + server.port()
                + " (mode=" + (mode == null ? "-" : mode) + ", engine=" + engine + ", db=" + db + ")");
        server.awaitTermination();
    }
}
