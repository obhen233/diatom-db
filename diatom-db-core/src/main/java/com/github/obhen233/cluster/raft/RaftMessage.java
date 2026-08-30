package com.github.obhen233.cluster.raft;

import java.util.Collections;
import java.util.List;

/**
 * Raft 节点间 RPC 消息（P19 集群）：单一容器 + 类型枚举，按类型携带不同字段。
 * <p>
 * 类型：
 * <ul>
 *   <li>{@link Type#REQUEST_VOTE} / {@link Type#VOTE_RESPONSE} —— 选举（VoteRequest/Granted）；</li>
 *   <li>{@link Type#APPEND_ENTRIES} / {@link Type#APPEND_RESPONSE} —— 日志复制 + 心跳（AppendEntries）；</li>
 *   <li>{@link Type#INSTALL_SNAPSHOT} / {@link Type#SNAPSHOT_RESPONSE} —— 快照追赶（InstallSnapshot）。</li>
 * </ul>
 * 线格式见 {@link RaftCodec}（ByteUtil 小端）。
 */
public final class RaftMessage {

    /** RPC 类型。 */
    public enum Type {
        REQUEST_VOTE,
        VOTE_RESPONSE,
        APPEND_ENTRIES,
        APPEND_RESPONSE,
        INSTALL_SNAPSHOT,
        SNAPSHOT_RESPONSE,
        /** 预选（Raft §9.6）：不增 term 的试探投票，防落后/孤立节点刷高 term 扰动集群。 */
        PRE_VOTE,
        PRE_VOTE_RESPONSE
    }

    private final Type type;
    private final int term;
    private final String nodeId;

    // REQUEST_VOTE
    private final long lastLogIndex;
    private final long lastLogTerm;

    // VOTE_RESPONSE / APPEND_RESPONSE / SNAPSHOT_RESPONSE
    private final boolean voteGranted;
    private final boolean success;
    private final long matchIndex;

    // APPEND_ENTRIES
    private final long prevLogIndex;
    private final long prevLogTerm;
    private final long leaderCommit;
    private final List<RaftLogEntry> entries;

    // INSTALL_SNAPSHOT
    private final long snapshotIndex;
    private final long snapshotTerm;
    private final byte[] snapshotData;

    private RaftMessage(Type type, int term, String nodeId, long lastLogIndex, long lastLogTerm,
                        boolean voteGranted, boolean success, long matchIndex,
                        long prevLogIndex, long prevLogTerm, long leaderCommit,
                        List<RaftLogEntry> entries, long snapshotIndex, long snapshotTerm, byte[] snapshotData) {
        this.type = type;
        this.term = term;
        this.nodeId = nodeId;
        this.lastLogIndex = lastLogIndex;
        this.lastLogTerm = lastLogTerm;
        this.voteGranted = voteGranted;
        this.success = success;
        this.matchIndex = matchIndex;
        this.prevLogIndex = prevLogIndex;
        this.prevLogTerm = prevLogTerm;
        this.leaderCommit = leaderCommit;
        this.entries = entries == null ? Collections.<RaftLogEntry>emptyList() : entries;
        this.snapshotIndex = snapshotIndex;
        this.snapshotTerm = snapshotTerm;
        this.snapshotData = snapshotData;
    }

    // ==================== 工厂 ====================

    /** RequestVote：候选人发起选举。 */
    public static RaftMessage voteRequest(int term, String candidateId, long lastLogIndex, long lastLogTerm) {
        return new RaftMessage(Type.REQUEST_VOTE, term, candidateId, lastLogIndex, lastLogTerm,
                false, false, 0, 0, 0, 0, null, 0, 0, null);
    }

    /** VoteResponse：被投票节点回执。 */
    public static RaftMessage voteResponse(int term, String nodeId, boolean granted) {
        return new RaftMessage(Type.VOTE_RESPONSE, term, nodeId, 0, 0,
                granted, false, 0, 0, 0, 0, null, 0, 0, null);
    }

    /** PreVoteRequest：预选探测（携带当前 term，不增 term）。 */
    public static RaftMessage preVoteRequest(int term, String candidateId, long lastLogIndex, long lastLogTerm) {
        return new RaftMessage(Type.PRE_VOTE, term, candidateId, lastLogIndex, lastLogTerm,
                false, false, 0, 0, 0, 0, null, 0, 0, null);
    }

    /** PreVoteResponse：预选回执（不改对端 term/votedFor）。 */
    public static RaftMessage preVoteResponse(int term, String nodeId, boolean granted) {
        return new RaftMessage(Type.PRE_VOTE_RESPONSE, term, nodeId, 0, 0,
                granted, false, 0, 0, 0, 0, null, 0, 0, null);
    }

    /** AppendEntries：Leader 复制日志/心跳。 */
    public static RaftMessage appendEntries(int term, String leaderId, long prevLogIndex, long prevLogTerm,
                                            List<RaftLogEntry> entries, long leaderCommit) {
        return new RaftMessage(Type.APPEND_ENTRIES, term, leaderId, 0, 0,
                false, false, 0, prevLogIndex, prevLogTerm, leaderCommit, entries, 0, 0, null);
    }

    /** AppendResponse：Follower 对 AppendEntries 的回执（success + matchIndex）。 */
    public static RaftMessage appendResponse(int term, String nodeId, boolean success, long matchIndex) {
        return new RaftMessage(Type.APPEND_RESPONSE, term, nodeId, 0, 0,
                false, success, matchIndex, 0, 0, 0, null, 0, 0, null);
    }

    /** InstallSnapshot：Leader 向落后 Follower 推送快照。 */
    public static RaftMessage installSnapshot(int term, String leaderId, RaftSnapshot snapshot) {
        return new RaftMessage(Type.INSTALL_SNAPSHOT, term, leaderId, 0, 0,
                false, false, 0, 0, 0, 0, null,
                snapshot.index(), snapshot.term(), snapshot.data());
    }

    /** SnapshotResponse：Follower 对快照安装的回执。 */
    public static RaftMessage snapshotResponse(int term, String nodeId, boolean success) {
        return new RaftMessage(Type.SNAPSHOT_RESPONSE, term, nodeId, 0, 0,
                false, success, 0, 0, 0, 0, null, 0, 0, null);
    }

    // ==================== 访问器 ====================

    public Type type() {
        return type;
    }

    public int term() {
        return term;
    }

    /** 发送方节点 id（候选人/Leader）。 */
    public String nodeId() {
        return nodeId;
    }

    public long lastLogIndex() {
        return lastLogIndex;
    }

    public long lastLogTerm() {
        return lastLogTerm;
    }

    public boolean voteGranted() {
        return voteGranted;
    }

    public boolean success() {
        return success;
    }

    public long matchIndex() {
        return matchIndex;
    }

    public long prevLogIndex() {
        return prevLogIndex;
    }

    public long prevLogTerm() {
        return prevLogTerm;
    }

    public long leaderCommit() {
        return leaderCommit;
    }

    public List<RaftLogEntry> entries() {
        return entries;
    }

    public long snapshotIndex() {
        return snapshotIndex;
    }

    public long snapshotTerm() {
        return snapshotTerm;
    }

    public byte[] snapshotData() {
        return snapshotData;
    }

    @Override
    public String toString() {
        return "RaftMessage{" + type + ", term=" + term + ", from=" + nodeId + '}';
    }
}
