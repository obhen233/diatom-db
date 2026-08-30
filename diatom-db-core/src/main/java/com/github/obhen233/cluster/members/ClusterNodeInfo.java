package com.github.obhen233.cluster.members;

/**
 * 集群节点描述（P19 集群）：id + raft 监听地址（节点间共识）+ 客户端监听地址（SQL 服务）。
 * 地址格式 {@code host:port}。
 */
public final class ClusterNodeInfo {

    private final String id;
    private final String raftAddress;
    private final String clientAddress;

    public ClusterNodeInfo(String id, String raftAddress, String clientAddress) {
        this.id = id;
        this.raftAddress = raftAddress;
        this.clientAddress = clientAddress;
    }

    public String id() {
        return id;
    }

    /** 节点间 Raft RPC 地址（host:port）。 */
    public String raftAddress() {
        return raftAddress;
    }

    /** 客户端 SQL 服务地址（host:port）。 */
    public String clientAddress() {
        return clientAddress;
    }

    @Override
    public String toString() {
        return "ClusterNodeInfo{" + id + ", raft=" + raftAddress + ", client=" + clientAddress + '}';
    }
}
