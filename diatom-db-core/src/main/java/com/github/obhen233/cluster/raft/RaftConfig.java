package com.github.obhen233.cluster.raft;

/**
 * Raft 集群时序与阈值配置（P19 集群）。
 * <p>
 * 默认值面向 3 节点演示集群：心跳 100ms、选举超时 300–600ms 随机（低投票分裂概率），
 * 快照阈值 1000 条日志（超阈值后 Leader 压缩日志并分发快照）。
 */
public final class RaftConfig {

    /** 心跳间隔（Leader 向 Follower 发送 AppendEntries 的频率）。 */
    public int heartbeatIntervalMs = 100;

    /** 选举超时下限（随机下限）。 */
    public int electionTimeoutMinMs = 300;

    /** 选举超时上限（随机上限）。 */
    public int electionTimeoutMaxMs = 600;

    /** 内部 tick 间隔：tick 线程检查选举超时/心跳。 */
    public int tickMs = 5;

    /** 日志快照阈值：commitIndex 落后 snapshotIndex 达到该条数时触发快照（<=0 关闭快照）。 */
    public long snapshotThreshold = 1000;

    /** Leader 等待一条命令提交的超时（客户端写超时）。 */
    public long waitCommitTimeoutMs = 5000;

    /** 默认配置。 */
    public static RaftConfig defaults() {
        return new RaftConfig();
    }
}
