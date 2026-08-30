package com.github.obhen233.cluster;

import com.github.obhen233.cluster.members.ClusterManager;
import com.github.obhen233.cluster.proxy.Proxy;
import com.github.obhen233.cluster.proxy.RoutePolicy;
import com.github.obhen233.cluster.raft.RaftException;
import com.github.obhen233.cluster.raft.RaftNode;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.exec.SessionState;
import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 集群客户端会话（P19 集群 读写分离）：每连接一个实例，按 {@link Proxy} 分类路由：
 * <ul>
 *   <li>写语句 → 本节点为 Leader 则经 Raft 复制提交（{@link #executeViaRaft}），否则转发到 Leader；</li>
 *   <li>读语句 → {@link RoutePolicy#PREFER_LEADER} 转发 Leader；{@link RoutePolicy#ALLOW_STALE}
 *       由本节点直接服务（Follower 承载读、卸载 Leader）。</li>
 * </ul>
 * 集群为**自动提交模式**：BEGIN/COMMIT/ROLLBACK 显式拒绝（跨语句原子性依赖引擎本地事务，
 * 与逐语句 Raft 复制存在冲突，P19 一期不支持，文档约定）。
 */
public final class ClusterSession implements AutoCloseable {

    private final ClusterNodeServer node;
    private final SessionState sessionState = new SessionState();
    private Charset charset = StandardCharsets.UTF_8;
    private NetClient forwardClient;
    private String forwardLeaderId;

    public ClusterSession(ClusterNodeServer node) {
        this.node = node;
    }

    /** 连接字符集（P14 握手后设置）。 */
    public void setCharset(Charset charset) {
        this.charset = charset != null ? charset : StandardCharsets.UTF_8;
    }

    public Charset charset() {
        return charset;
    }

    /** 执行一条 SQL 并返回结果包；错误收敛为 ERROR 包。 */
    public ResultPacket execute(String sql) {
        try {
            Proxy.RequestKind kind = Proxy.classify(sql);
            if (kind == Proxy.RequestKind.BEGIN
                    || kind == Proxy.RequestKind.COMMIT
                    || kind == Proxy.RequestKind.ROLLBACK) {
                return ResultPacket.error(0, 0,
                        "transactions are not supported in cluster mode (autocommit per statement)");
            }
            if (Proxy.isWrite(sql)) {
                if (node.isLeader()) {
                    try {
                        return executeViaRaft(sql);
                    } catch (RaftException e) {
                        // 写请求到达时仍是 Leader，但追加前已退位：改走转发，等待新 Leader 选出
                        if (e.getMessage() != null && e.getMessage().contains("not leader")) {
                            return forwardToLeader(sql);
                        }
                        throw e;
                    }
                }
                return forwardToLeader(sql);
            }
            if (node.routePolicy() == RoutePolicy.PREFER_LEADER && !node.isLeader()) {
                return forwardToLeader(sql);
            }
            return executeLocal(sql);
        } catch (RuntimeException e) {
            return ResultPacket.error(0, 0,
                    e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 枚举全部表名（JDBC 元数据）：单列 QUERY 包 {@code [TABLE_NAME] VARCHAR}。 */
    public ResultPacket listTables() {
        try {
            List<String> names = new ArrayList<>(node.engine().tableNames());
            Collections.sort(names);
            List<Object[]> rows = new ArrayList<>(names.size());
            for (String n : names) {
                rows.add(new Object[]{n});
            }
            return ResultPacket.query(Collections.singletonList("TABLE_NAME"),
                    Collections.singletonList("VARCHAR"), rows);
        } catch (RuntimeException e) {
            return ResultPacket.error(0, 0,
                    e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 本节点直接执行（Leader 或 Follower 的读路径）。 */
    private ResultPacket executeLocal(String sql) {
        Executor ex = node.executor();
        QueryResult r = ex.runInSession(sessionState, () -> ex.execute(sql));
        return toPacket(r);
    }

    /** Leader 写路径：Raft 追加命令 → 等待提交 → 取回应用结果。 */
    private ResultPacket executeViaRaft(String sql) {
        RaftNode raft = node.raftNode();
        long index = raft.appendCommand(RaftCommand.encode(sql));
        raft.waitCommitted(index, node.raftConfig().waitCommitTimeoutMs);
        ClusterNodeServer.ApplyOutcome outcome = node.appliedResults().remove(index);
        if (outcome == null) {
            return ResultPacket.error(0, 0, "raft apply result missing for index " + index);
        }
        if (outcome.isError()) {
            return ResultPacket.error(0, 0, outcome.error());
        }
        return toPacket(outcome.result());
    }

    /** 转发到 Leader（Follower 的写路径 / PREFER_LEADER 的读路径）；Leader 变更时重连一次。 */
    private ResultPacket forwardToLeader(String sql) {
        String leader = awaitLeader(node.raftConfig().waitCommitTimeoutMs);
        NetClient c = ensureForward(leader);
        if (c == null) {
            return ResultPacket.error(0, 0, "no leader available; retry later");
        }
        try {
            return c.execute(sql);
        } catch (IOException e) {
            // 旧 Leader 可能已故障：清空缓存、重解析 Leader 后重试一次
            closeForward();
            node.clusterManager().setLeader(null);
            String l2 = awaitLeader(node.raftConfig().waitCommitTimeoutMs);
            NetClient c2 = ensureForward(l2);
            if (c2 == null) {
                return ResultPacket.error(0, 0, "no leader available after reconnect");
            }
            try {
                return c2.execute(sql);
            } catch (IOException e2) {
                return ResultPacket.error(0, 0,
                        "forward to leader failed: " + (e2.getMessage() == null ? e2.toString() : e2.getMessage()));
            }
        }
    }

    /** 领导者换届窗口：轮询等待 Leader 选出（写/转发不因瞬时无 Leader 立即失败）。 */
    private String awaitLeader(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String l = node.leaderId();
            if (l != null) {
                return l;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private NetClient ensureForward(String leader) {
        if (leader == null) {
            return null;
        }
        if (forwardClient != null && leader.equals(forwardLeaderId)) {
            return forwardClient;
        }
        closeForward();
        ClusterManager cm = node.clusterManager();
        String addr = cm.clientAddressOf(leader);
        if (addr == null) {
            return null;
        }
        int colon = addr.lastIndexOf(':');
        String host = colon < 0 ? addr : addr.substring(0, colon);
        int port = colon < 0 ? 0 : Integer.parseInt(addr.substring(colon + 1));
        try {
            forwardClient = new NetClient(host, port, charset);
            forwardLeaderId = leader;
            return forwardClient;
        } catch (IOException e) {
            forwardClient = null;
            forwardLeaderId = null;
            return null;
        }
    }

    private void closeForward() {
        if (forwardClient != null) {
            try {
                forwardClient.close();
            } catch (IOException ignore) {
                // 忽略
            }
            forwardClient = null;
            forwardLeaderId = null;
        }
    }

    private static ResultPacket toPacket(QueryResult r) {
        if (r.columns().isEmpty()) {
            return ResultPacket.ok(r.affectedRows(), r.message() == null ? "" : r.message());
        }
        List<Object[]> rows = new ArrayList<>(r.rows().size());
        for (Object[] row : r.rows()) {
            rows.add(row.clone());
        }
        return ResultPacket.query(r.columns(), r.types(), rows);
    }

    @Override
    public void close() {
        closeForward();
    }
}
