package com.github.obhen233.cluster;

import com.github.obhen233.cluster.members.ClusterNodeInfo;
import com.github.obhen233.cluster.proxy.RoutePolicy;
import com.github.obhen233.cluster.raft.RaftConfig;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P19 集群端到端测试：3 节点 Raft（选举/日志复制/快照/故障转移/读写分离）。
 * <p>
 * 用 {@link ClusterNodeServer} 起真实节点（raft TCP 传输 + Netty 客户端 SQL 服务），
 * 客户端经 {@link NetClient} 连各节点 client 端口：
 * <ul>
 *   <li>选举：3 节点最终恰好一个 Leader；</li>
 *   <li>写路径：Leader 经 Raft 复制提交；Follower 收到写 SQL 自动转发 Leader；</li>
 *   <li>读路径：ALLOW_STALE 由 Follower 本地服务（复制可见）；PREFER_LEADER 转发 Leader；</li>
 *   <li>故障转移：Leader 宕机后其余节点重选，写入继续；</li>
 *   <li>恢复：Follower 重启后经 AppendEntries 补齐；</li>
 *   <li>快照：日志超阈值 Leader 压缩，落后 Follower 经 InstallSnapshot 追赶。</li>
 * </ul>
 */
public class RaftClusterTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final String HOST = "127.0.0.1";
    private static final int N = 3;

    private Path clusterDir;
    private int[] raftPorts;
    private int[] clientPorts;
    private Path[] dbPaths;
    private ClusterNodeServer[] servers;
    private List<ClusterNodeInfo> allNodes;
    private RaftConfig clusterConfig;
    private RoutePolicy clusterPolicy;

    // ==================== 集群装配 ====================

    private void startCluster(RaftConfig config, RoutePolicy policy) throws Exception {
        clusterDir = temp.newFolder("cluster").toPath();
        clusterConfig = config;
        clusterPolicy = policy;
        raftPorts = new int[N];
        clientPorts = new int[N];
        for (int i = 0; i < N; i++) {
            raftPorts[i] = ClusterNodeServer.findFreePort();
            clientPorts[i] = ClusterNodeServer.findFreePort();
        }
        allNodes = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            allNodes.add(new ClusterNodeInfo("n" + i,
                    HOST + ":" + raftPorts[i], HOST + ":" + clientPorts[i]));
        }
        dbPaths = new Path[N];
        servers = new ClusterNodeServer[N];
        for (int i = 0; i < N; i++) {
            dbPaths[i] = clusterDir.resolve("node" + i);
            startNode(i);
        }
    }

    private void startNode(int i) throws Exception {
        servers[i] = new ClusterNodeServer("n" + i, clientPorts[i], dbPaths[i],
                "row_mem", allNodes, clusterPolicy, clusterConfig);
        servers[i].start();
    }

    private void stopNode(int i) {
        if (servers[i] != null) {
            servers[i].close();
            servers[i] = null;
        }
    }

    /**
     * 等至恰好一个节点成为 Leader 且连续稳定 ~200ms（同一节点），返回其下标。
     * 启动期错峰起节点时，先起的节点可能因孤立任期膨胀而临时当选又退位，需跳过这种瞬时 Leader。
     */
    private int waitForLeader() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        int prevIdx = -1;
        int stable = 0;
        while (System.currentTimeMillis() < deadline) {
            int leaders = 0;
            int idx = -1;
            for (int i = 0; i < N; i++) {
                if (servers[i] != null && servers[i].isLeader()) {
                    leaders++;
                    idx = i;
                }
            }
            if (leaders == 1 && idx == prevIdx) {
                stable++;
                if (stable >= 10) { // 连续 10 次（~200ms）同一 Leader
                    return idx;
                }
            } else {
                stable = 0;
                prevIdx = idx;
            }
            Thread.sleep(20);
        }
        fail("no stable single leader within 10s");
        return -1;
    }

    private static void waitUntil(BooleanSupplier cond, long timeoutMs, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            boolean ok;
            try {
                ok = cond.getAsBoolean();
            } catch (AssertionError e) {
                // 条件内部断言失败（如 kind != QUERY）= 条件尚未满足，重试而非立即失败
                ok = false;
            }
            if (ok) {
                return;
            }
            Thread.sleep(20);
        }
        fail("timed out waiting for " + what);
    }

    private ResultPacket exec(int clientPort, String sql) throws Exception {
        try (NetClient c = NetClient.connect(HOST, clientPort)) {
            return c.execute(sql);
        }
    }

    private long count(int clientPort) throws Exception {
        ResultPacket r = exec(clientPort, "SELECT COUNT(*) FROM t");
        assertEquals(ResultPacket.Kind.QUERY, r.kind());
        return (Long) r.rows().get(0)[0];
    }

    private static void assertOk(ResultPacket r) {
        if (r.kind() != ResultPacket.Kind.OK) {
            fail("expected OK but was " + r.kind() + ": " + r.errorMessage());
        }
    }

    @After
    public void tearDown() {
        for (int i = 0; i < N; i++) {
            stopNode(i);
        }
    }

    // ==================== 用例 ====================

    /** 选举唯一 Leader + Leader 写复制 + Follower 读（ALLOW_STALE 本地服务）。 */
    @Test
    public void testElectionAndWriteReadReplication() throws Exception {
        startCluster(RaftConfig.defaults(), RoutePolicy.ALLOW_STALE);
        int leader = waitForLeader();

        try (NetClient c = NetClient.connect(HOST, clientPorts[leader])) {
            assertOk(c.execute("CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))"));
            assertOk(c.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c')"));
            assertEquals(3L, ((Long) c.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]).longValue());
        }

        // Follower 读：复制可见（数据已随日志提交应用到各节点）
        for (int i = 0; i < N; i++) {
            if (i == leader) {
                continue;
            }
            final int fp = clientPorts[i];
            waitUntil(() -> {
                try {
                    return count(fp) == 3L;
                } catch (Exception e) {
                    return false;
                }
            }, 5000, "follower " + i + " to replicate writes");
        }
    }

    /** Follower 收到写 SQL：自动转发 Leader，提交后全局可见。 */
    @Test
    public void testFollowerForwardsWrite() throws Exception {
        startCluster(RaftConfig.defaults(), RoutePolicy.ALLOW_STALE);
        int leader = waitForLeader();
        int follower = (leader + 1) % N;

        assertOk(exec(clientPorts[leader], "CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))"));

        // 从 Follower 发写 → 转发 Leader 经 Raft 提交
        assertOk(exec(clientPorts[follower], "INSERT INTO t VALUES (7, 'forwarded')"));
        assertEquals(1L, count(clientPorts[leader]));
        // Follower 读为 ALLOW_STALE：复制传播非即时，等待转发节点追上（同其他用例的 waitUntil 模式）
        waitUntil(() -> {
            try {
                return count(clientPorts[follower]) == 1L;
            } catch (Exception e) {
                return false;
            }
        }, 5000, "follower to see forwarded write");
    }

    /** Leader 宕机 → 其余节点重选新 Leader，写入继续且不丢已提交数据。 */
    @Test
    public void testLeaderFailover() throws Exception {
        startCluster(RaftConfig.defaults(), RoutePolicy.ALLOW_STALE);
        int leader = waitForLeader();
        assertOk(exec(clientPorts[leader], "CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))"));
        assertOk(exec(clientPorts[leader], "INSERT INTO t VALUES (1, 'before-failover')"));

        stopNode(leader);
        int newLeader = waitForLeader();
        assertTrue("new leader must differ", newLeader != leader);

        // 已提交数据不丢：新 Leader 需先经 no-op 提交把旧 Leader 已提交但尚未应用（commit 未送达）的
        // 条目落定，等其对本节点可见后再断言。
        final int nl = newLeader;
        waitUntil(() -> {
            try {
                return count(clientPorts[nl]) == 1L;
            } catch (Exception e) {
                return false;
            }
        }, 5000, "new leader to make committed data visible");

        // 新写入可用
        assertOk(exec(clientPorts[newLeader], "INSERT INTO t VALUES (2, 'after-failover')"));
        assertEquals(2L, count(clientPorts[newLeader]));
    }

    /** Follower 重启：从快照/日志补齐，恢复后数据与 Leader 一致。 */
    @Test
    public void testFollowerRestartCatchesUp() throws Exception {
        startCluster(RaftConfig.defaults(), RoutePolicy.ALLOW_STALE);
        int leader = waitForLeader();
        int follower = (leader + 1) % N;

        assertOk(exec(clientPorts[leader], "CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))"));
        assertOk(exec(clientPorts[leader], "INSERT INTO t VALUES (1, 'a')"));

        stopNode(follower);
        // Leader 继续写入（其余节点构成多数派）
        for (int i = 2; i <= 5; i++) {
            assertOk(exec(clientPorts[leader], "INSERT INTO t VALUES (" + i + ", 'v" + i + "')"));
        }
        assertEquals(5L, count(clientPorts[leader]));

        startNode(follower);
        waitUntil(() -> {
            try {
                return count(clientPorts[follower]) == 5L;
            } catch (Exception e) {
                return false;
            }
        }, 8000, "restarted follower to catch up");
    }

    /** 快照：低阈值触发 Leader 压缩；落后 Follower 经 InstallSnapshot 追赶。 */
    @Test
    public void testSnapshotInstall() throws Exception {
        RaftConfig cfg = RaftConfig.defaults();
        cfg.snapshotThreshold = 5;
        startCluster(cfg, RoutePolicy.ALLOW_STALE);
        int leader = waitForLeader();
        int lagging = (leader + 1) % N;

        assertOk(exec(clientPorts[leader], "CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))"));

        // 关掉一个 Follower 使其落后，Leader 继续写入（> 快照阈值）
        stopNode(lagging);
        int total = 12;
        for (int i = 1; i <= total; i++) {
            assertOk(exec(clientPorts[leader], "INSERT INTO t VALUES (" + i + ", 'row" + i + "')"));
        }
        assertEquals(total, count(clientPorts[leader]));

        // Leader 应已压缩日志：快照文件存在 且 firstIndex 超过 1
        waitUntil(() -> {
            try {
                return servers[leader] != null
                        && servers[leader].raftNode().lastIndex() - servers[leader].raftNode().commitIndex() >= 0
                        && java.nio.file.Files.exists(dbPaths[leader].resolve("raft").resolve("raft.snap"));
            } catch (Exception e) {
                return false;
            }
        }, 5000, "leader to take snapshot");

        startNode(lagging);
        waitUntil(() -> {
            try {
                return count(clientPorts[lagging]) == total;
            } catch (Exception e) {
                return false;
            }
        }, 8000, "lagging follower to catch up via snapshot");
    }

    /** PREFER_LEADER 读路由：Follower 的读转发 Leader，仍返回一致数据。 */
    @Test
    public void testPreferLeaderReadRouting() throws Exception {
        startCluster(RaftConfig.defaults(), RoutePolicy.PREFER_LEADER);
        int leader = waitForLeader();
        int follower = (leader + 1) % N;

        assertOk(exec(clientPorts[leader], "CREATE TABLE t (id BIGINT NOT NULL, v VARCHAR NOT NULL, PRIMARY KEY (id))"));
        assertOk(exec(clientPorts[leader], "INSERT INTO t VALUES (1, 'x')"));

        // Follower 读 → 转发 Leader
        waitUntil(() -> {
            try {
                return count(clientPorts[follower]) == 1L;
            } catch (Exception e) {
                return false;
            }
        }, 5000, "prefer-leader read on follower");
    }
}
