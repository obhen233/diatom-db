package com.github.obhen233.cluster.raft;

/**
 * Raft 状态变更回调（P19 集群）：集成层（集群节点服务器）实现以把共识结果落到本地状态机。
 */
public interface RaftStateListener {

    /** 本节点当选 Leader（可开始接受写入）。 */
    void onBecomeLeader();

    /** 本节点降级/失去 Leader 地位（转 Follower/Candidate）。 */
    void onBecomeFollower();

    /** Leader 变更（newLeaderId 可为 null=暂无 Leader；含自身当选）。 */
    void onLeaderChange(String newLeaderId);

    /** 已提交条目应用到状态机（Leader/Follower 一致路径；data 为空=空操作条目，应跳过）。 */
    void onApply(RaftLogEntry entry);

    /** 安装快照：清空本地状态机并重放到快照位点。 */
    void onInstallSnapshot(RaftSnapshot snapshot);
}
