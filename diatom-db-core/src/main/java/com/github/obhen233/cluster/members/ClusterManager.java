package com.github.obhen233.cluster.members;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 集群成员管理（P19 集群）：维护节点拓扑（id → {@link ClusterNodeInfo}）与当前 Leader，
 * 提供按 id 解析 raft/client 地址，以及基于 TCP 探测的健康检查。
 */
public final class ClusterManager {

    private final Map<String, ClusterNodeInfo> nodes = new LinkedHashMap<>();
    private volatile String leaderId;

    public ClusterManager(List<ClusterNodeInfo> nodeList) {
        if (nodeList != null) {
            for (ClusterNodeInfo n : nodeList) {
                nodes.put(n.id(), n);
            }
        }
    }

    /** 登记/替换节点。 */
    public void add(ClusterNodeInfo node) {
        nodes.put(node.id(), node);
    }

    public ClusterNodeInfo node(String id) {
        return nodes.get(id);
    }

    /** 全部节点（保持登记顺序）。 */
    public List<ClusterNodeInfo> nodes() {
        return Collections.unmodifiableList(new ArrayList<>(nodes.values()));
    }

    /** 当前 Leader id（可由 Raft 状态回调更新，可为 null=暂无）。 */
    public String leader() {
        return leaderId;
    }

    /** 更新当前 Leader。 */
    public void setLeader(String id) {
        this.leaderId = id;
    }

    /** 当前 Leader 节点信息；无 Leader 返回 null。 */
    public ClusterNodeInfo leaderNode() {
        return leaderId == null ? null : nodes.get(leaderId);
    }

    public String clientAddressOf(String id) {
        ClusterNodeInfo n = nodes.get(id);
        return n == null ? null : n.clientAddress();
    }

    public String raftAddressOf(String id) {
        ClusterNodeInfo n = nodes.get(id);
        return n == null ? null : n.raftAddress();
    }

    /**
     * 健康检查：向节点 raft 端口发起 TCP 探测（超时短）。用于成员状态轮询；
     * 共识层本身经选举/心跳感知节点故障，此检查供 Proxy 决策/日志用。
     */
    public boolean isAlive(String id) {
        ClusterNodeInfo n = nodes.get(id);
        if (n == null) {
            return false;
        }
        return probe(n.raftAddress());
    }

    /** TCP 探测 {@code host:port} 是否可达（短超时）。 */
    public static boolean probe(String hostPort) {
        int colon = hostPort.lastIndexOf(':');
        String host = colon < 0 ? hostPort : hostPort.substring(0, colon);
        int port = colon < 0 ? 0 : Integer.parseInt(hostPort.substring(colon + 1));
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
