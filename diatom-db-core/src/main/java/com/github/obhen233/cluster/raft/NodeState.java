package com.github.obhen233.cluster.raft;

/**
 * Raft 节点角色（P19 集群）：Follower / Candidate / Leader。
 */
public enum NodeState {
    FOLLOWER,
    CANDIDATE,
    LEADER
}
