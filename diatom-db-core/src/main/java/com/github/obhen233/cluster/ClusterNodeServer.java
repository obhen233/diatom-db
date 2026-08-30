package com.github.obhen233.cluster;

import com.github.obhen233.cluster.members.ClusterManager;
import com.github.obhen233.cluster.members.ClusterNodeInfo;
import com.github.obhen233.cluster.members.Failover;
import com.github.obhen233.cluster.proxy.RoutePolicy;
import com.github.obhen233.cluster.raft.RaftConfig;
import com.github.obhen233.cluster.raft.RaftLogEntry;
import com.github.obhen233.cluster.raft.RaftNode;
import com.github.obhen233.cluster.raft.RaftSnapshot;
import com.github.obhen233.cluster.raft.RaftStateListener;
import com.github.obhen233.cluster.raft.RaftTransport;
import com.github.obhen233.cluster.raft.TcpRaftTransport;
import com.github.obhen233.common.Log;
import com.github.obhen233.config.DbManager;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SessionState;
import com.github.obhen233.net.protocol.FrameCodec;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * 集群节点服务器（P19 集群 组合根）：本地引擎 + Executor + Raft 节点（共识/复制）+ 客户端
 * Netty 服务（读写分离路由）。
 * <p>
 * 读写路径：
 * <ul>
 *   <li>写 SQL（Leader 节点）：Raft 追加命令 → 复制 → 提交 → 本地 apply（{@code onApply}
 *       经 Executor 执行并把结果暂存 {@link #appliedResults} 供等待的客户端取回）；</li>
 *   <li>写 SQL（Follower 节点）：经 {@link ClusterSession} 转发到 Leader；</li>
 *   <li>读 SQL：本节点直接服务（Follower 承载读/卸载 Leader），或按 {@link RoutePolicy#PREFER_LEADER}
 *       转发 Leader。</li>
 * </ul>
 * 快照：日志超阈值后 Leader 压缩并分发 InstallSnapshot，接收方清空状态机后按序重放命令重建。
 * <p>
 * 持久化：每个节点独立数据目录（本地引擎 AOF/WAL + {@code raft/} 下 raft.log/raft.snap）。
 * 集群为自动提交模式（见 {@link ClusterSession}）。
 */
public final class ClusterNodeServer implements AutoCloseable {

    private static final Logger LOG = Log.get(ClusterNodeServer.class);

    /** apply 结果封装：成功 QueryResult 或错误消息（写命令提交后由等待客户端取回）。 */
    public static final class ApplyOutcome {
        private final QueryResult result;
        private final String error;

        private ApplyOutcome(QueryResult result, String error) {
            this.result = result;
            this.error = error;
        }

        public static ApplyOutcome of(QueryResult result) {
            return new ApplyOutcome(result, null);
        }

        public static ApplyOutcome error(String message) {
            return new ApplyOutcome(null, message);
        }

        public boolean isError() {
            return error != null;
        }

        public QueryResult result() {
            return result;
        }

        public String error() {
            return error;
        }
    }

    private final String nodeId;
    private final String clientHost;
    private final int clientPort;
    private final Path dbPath;
    private final String engineName;
    private final RoutePolicy routePolicy;
    private final RaftConfig raftConfig;
    private final ClusterManager clusterManager;
    private final Failover failover;

    private StorageEngine engine;
    private Executor executor;
    private RaftTransport raftTransport;
    private RaftNode raftNode;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    private final ConcurrentMap<Long, ApplyOutcome> appliedResults = new ConcurrentHashMap<>();
    private final SessionState applySession = new SessionState(); // Raft apply 回调用的节点级会话

    /**
     * @param nodeId     本节点 id（须在 {@code allNodes} 中）
     * @param clientPort 客户端 SQL 服务监听端口（0=临时端口）
     * @param dbPath     本节点数据目录（引擎持久化 + raft 日志）
     * @param engineName 引擎名（null 默认 row_mem）
     * @param allNodes   集群全部节点（含本节点），地址 host:port
     */
    public ClusterNodeServer(String nodeId, int clientPort, Path dbPath, String engineName,
                             List<ClusterNodeInfo> allNodes,
                             RoutePolicy routePolicy, RaftConfig raftConfig) {
        this.nodeId = nodeId;
        this.clientHost = "127.0.0.1";
        this.clientPort = clientPort;
        this.dbPath = dbPath;
        this.engineName = engineName == null ? "row_mem" : engineName;
        this.routePolicy = routePolicy == null ? RoutePolicy.ALLOW_STALE : routePolicy;
        this.raftConfig = raftConfig == null ? RaftConfig.defaults() : raftConfig;
        this.clusterManager = new ClusterManager(allNodes);
        this.failover = new Failover(nodeId, null);
        if (clusterManager.node(nodeId) == null) {
            throw new IllegalArgumentException("node " + nodeId + " not in cluster topology");
        }
    }

    /** 找空闲 TCP 端口（测试用：先 bind 0 再关闭，取临时端口）。 */
    public static int findFreePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("no free port", e);
        }
    }

    /** 启动：建引擎 → 起 Raft → 起客户端服务。 */
    public synchronized void start() throws IOException, InterruptedException {
        if (engine != null) {
            throw new IllegalStateException("cluster node already started");
        }
        // 1. 本地引擎 + 执行器
        EngineContext ctx = EngineContext.of(dbPath);
        engine = DbManager.create(null, engineName, ctx);
        executor = new Executor(engine);

        // 2. Raft：peer 拓扑（其余节点 id → raft 地址）
        ClusterNodeInfo self = clusterManager.node(nodeId);
        int raftPort = parsePort(self.raftAddress());
        Map<String, String> peers = new LinkedHashMap<>();
        for (ClusterNodeInfo n : clusterManager.nodes()) {
            if (!n.id().equals(nodeId)) {
                peers.put(n.id(), n.raftAddress());
            }
        }
        raftTransport = new TcpRaftTransport();
        raftNode = new RaftNode(nodeId, dbPath.resolve("raft"), peers,
                raftTransport, raftConfig, new RaftStateListener() {
                    @Override
                    public void onBecomeLeader() {
                        // Leader 地位由 raftNode.isLeader() 提供
                    }

                    @Override
                    public void onBecomeFollower() {
                        // Follower 地位由 raftNode 提供
                    }

                    @Override
                    public void onLeaderChange(String id) {
                        clusterManager.setLeader(id);
                        failover.onLeaderChange(id);
                    }

                    @Override
                    public void onApply(RaftLogEntry entry) {
                        byte[] data = entry.data();
                        if (data == null || data.length == 0) {
                            return; // 空操作条目
                        }
                        applyCommand(entry.index(), RaftCommand.decode(data));
                    }

                    @Override
                    public void onInstallSnapshot(RaftSnapshot snap) {
                        installSnapshot(snap);
                    }
                });
        raftNode.start(raftPort);

        // 3. 客户端 Netty 服务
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
                            ch.pipeline().addLast("frameIn", FrameCodec.inboundDecoder());
                            ch.pipeline().addLast("frameOut", FrameCodec.outboundEncoder());
                            ch.pipeline().addLast("sql", new ClusterHandler(() -> new ClusterSession(ClusterNodeServer.this)));
                        }
                    });
            ChannelFuture f = b.bind(clientHost, clientPort).sync();
            serverChannel = f.channel();
        } catch (Exception e) {
            shutdownGroups();
            throw e;
        }
        LOG.info("cluster node {} started: raft={} client={} engine={} peers={}",
                nodeId, self.raftAddress(), clientHost + ":" + port(), engine.engineName(), peers.keySet());
    }

    /** Raft apply：执行命令、暂存结果、与状态机持久化对齐（flush 使崩溃后 AOF 与 raft 日志一致）。 */
    private void applyCommand(long index, String sql) {
        try {
            QueryResult r = executor.runInSession(applySession, () -> executor.execute(sql));
            appliedResults.put(index, ApplyOutcome.of(r));
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            appliedResults.put(index, ApplyOutcome.error(msg));
        }
        try {
            engine.flush();
        } catch (IOException e) {
            LOG.warn("cluster apply flush failed on {}: {}", nodeId, e.toString());
        }
    }

    /** 快照安装：清空本地状态机，按序重放命令重建到快照位点。 */
    private void installSnapshot(RaftSnapshot snap) {
        try {
            List<String> cmds = RaftCommand.decodeSnapshot(snap.data());
            for (String t : new ArrayList<>(engine.tableNames())) {
                engine.dropTable(t);
            }
            for (String sql : cmds) {
                if (sql == null || sql.isEmpty()) {
                    continue; // 空操作条目（Leader 任期起始的 no-op）
                }
                executor.runInSession(applySession, () -> executor.execute(sql));
            }
            LOG.info("cluster node {} installed snapshot at index {}", nodeId, snap.index());
        } catch (RuntimeException e) {
            LOG.error("cluster snapshot install failed on {}: {}", nodeId,
                    e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ==================== 访问器（供 ClusterSession） ====================

    public String nodeId() {
        return nodeId;
    }

    public StorageEngine engine() {
        return engine;
    }

    public Executor executor() {
        return executor;
    }

    public RaftNode raftNode() {
        return raftNode;
    }

    public RaftConfig raftConfig() {
        return raftConfig;
    }

    public RoutePolicy routePolicy() {
        return routePolicy;
    }

    public ClusterManager clusterManager() {
        return clusterManager;
    }

    public ConcurrentMap<Long, ApplyOutcome> appliedResults() {
        return appliedResults;
    }

    public boolean isLeader() {
        return raftNode != null && raftNode.isLeader();
    }

    public String leaderId() {
        return raftNode == null ? null : raftNode.leaderId();
    }

    public boolean hasLeader() {
        return leaderId() != null;
    }

    /** 客户端服务实际监听端口（port=0 时取临时端口）。 */
    public int port() {
        if (serverChannel == null) {
            return clientPort;
        }
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    /** 阻塞直至客户端服务关闭。 */
    public void awaitTermination() throws InterruptedException {
        if (serverChannel != null) {
            serverChannel.closeFuture().sync();
        }
    }

    @Override
    public synchronized void close() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        shutdownGroups();
        if (raftNode != null) {
            raftNode.close();
            raftNode = null;
        }
        if (executor != null) {
            executor.close();
            executor = null;
        }
        if (engine != null) {
            try {
                engine.close();
            } catch (IOException e) {
                LOG.warn("cluster engine close failed on {}: {}", nodeId, e.toString());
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

    private static int parsePort(String hostPort) {
        int colon = hostPort.lastIndexOf(':');
        return Integer.parseInt(hostPort.substring(colon + 1));
    }

    /**
     * CLI：{@code --node-id ID --raft-port P [--client-port C] [--host H] [--db DIR] [--engine E]
     * [--peers "id=host:raftPort,..."] [--route-policy prefer_leader|allow_stale]} 启动单集群节点。
     * 客户端端口缺省 = raft 端口 + 1000；peer 客户端端口同样按其 raft 端口 + 1000 推导。
     */
    public static void main(String[] args) throws Exception {
        String nodeId = null;
        String host = "127.0.0.1";
        int raftPort = 0;
        int clientPort = -1;
        Path db = java.nio.file.Paths.get(".").toAbsolutePath().resolve("diatomdb-cluster-" + nodeId);
        String engine = "row_mem";
        String peers = "";
        RoutePolicy policy = RoutePolicy.ALLOW_STALE;
        for (int i = 0; i < args.length; i++) {
            if ("--node-id".equals(args[i]) && i + 1 < args.length) {
                nodeId = args[++i];
            } else if ("--host".equals(args[i]) && i + 1 < args.length) {
                host = args[++i];
            } else if ("--raft-port".equals(args[i]) && i + 1 < args.length) {
                raftPort = Integer.parseInt(args[++i]);
            } else if ("--client-port".equals(args[i]) && i + 1 < args.length) {
                clientPort = Integer.parseInt(args[++i]);
            } else if ("--db".equals(args[i]) && i + 1 < args.length) {
                db = java.nio.file.Paths.get(args[++i]);
            } else if ("--engine".equals(args[i]) && i + 1 < args.length) {
                engine = args[++i];
            } else if ("--peers".equals(args[i]) && i + 1 < args.length) {
                peers = args[++i];
            } else if ("--route-policy".equals(args[i]) && i + 1 < args.length) {
                policy = "prefer_leader".equalsIgnoreCase(args[++i])
                        ? RoutePolicy.PREFER_LEADER : RoutePolicy.ALLOW_STALE;
            }
        }
        if (nodeId == null || raftPort <= 0) {
            System.err.println("usage: cluster --node-id ID --raft-port P [--client-port C] [--host H]"
                    + " [--db DIR] [--engine E] [--peers \"id=host:raftPort,...\"]");
            return;
        }
        if (clientPort < 0) {
            clientPort = raftPort + 1000;
        }
        db = db.getParent() == null ? java.nio.file.Paths.get(nodeId) : db;
        java.nio.file.Files.createDirectories(db);
        List<ClusterNodeInfo> all = new ArrayList<>();
        all.add(new ClusterNodeInfo(nodeId, host + ":" + raftPort, host + ":" + clientPort));
        if (!peers.isEmpty()) {
            for (String p : peers.split(",")) {
                p = p.trim();
                if (p.isEmpty()) {
                    continue;
                }
                int eq = p.indexOf('=');
                String pid = p.substring(0, eq);
                String addr = p.substring(eq + 1);
                int pport = parsePort(addr);
                all.add(new ClusterNodeInfo(pid, addr, host + ":" + (pport + 1000)));
            }
        }
        ClusterNodeServer server = new ClusterNodeServer(nodeId, clientPort, db, engine, all, policy, RaftConfig.defaults());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "cluster-shutdown"));
        server.start();
        System.out.println("Cluster node " + nodeId + " listening: raft=" + host + ":" + raftPort
                + " client=" + host + ":" + server.port() + " engine=" + engine + " peers=" + peers);
        server.awaitTermination();
    }
}
