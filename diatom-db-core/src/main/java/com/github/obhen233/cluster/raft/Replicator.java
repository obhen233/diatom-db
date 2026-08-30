package com.github.obhen233.cluster.raft;

/**
 * 每个 Follower 的复制进度（P19 集群 Leader 侧状态）：{@code nextIndex} = 下一条要发送的
 * 日志下标、{@code matchIndex} = 已确认复制到该 Follower 的最高下标。
 */
public final class Replicator {

    private final String peerId;
    private long nextIndex;
    private long matchIndex;

    public Replicator(String peerId, long nextIndex, long matchIndex) {
        this.peerId = peerId;
        this.nextIndex = nextIndex;
        this.matchIndex = matchIndex;
    }

    public String peerId() {
        return peerId;
    }

    public long nextIndex() {
        return nextIndex;
    }

    public void setNextIndex(long nextIndex) {
        this.nextIndex = nextIndex;
    }

    public long matchIndex() {
        return matchIndex;
    }

    public void setMatchIndex(long matchIndex) {
        this.matchIndex = matchIndex;
    }
}
