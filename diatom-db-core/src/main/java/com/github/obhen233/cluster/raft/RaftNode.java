package com.github.obhen233.cluster.raft;

import com.github.obhen233.common.Log;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Raft 节点状态机（P19 集群）：Leader 选举、日志复制、提交规则与安全性。
 * <p>
 * 线程模型：全部「主动发送」（投票、AppendEntries、快照）发生在单线程调度器
 * （{@code scheduler}）上 —— tick（选举超时/心跳）与复制任务复用同一线程，天然串行，
 * 无需对同一 peer 的并发发送加额外互斥；入站 RPC 由 {@link RaftTransport} 的线程处理，
 * 经 {@link #handle} 加锁进入。状态变更（term/votedFor/state/commitIndex）统一由
 * {@code ReentrantLock} 保护。
 * <p>
 * 提交：Leader 按「当前任期条目 + 多数派 matchIndex」推进 commitIndex，随后
 * {@code applyCommitted()} 依次回调 {@link RaftStateListener#onApply} 并唤醒等待该下标的客户端。
 * 任期起始追加空操作条目（无载荷 data）以提交前任期未提交条目。
 * <p>
 * 快照：日志超过阈值后 Leader 压缩日志（{@link RaftLog#createSnapshot}）并向落后的
 * Follower 发送 {@code INSTALL_SNAPSHOT}（{@link RaftStateListener#onInstallSnapshot} 重建状态机）。
 * <p>
 * 崩溃恢复：{@link RaftLog#open} 从 raft.log/raft.snap 恢复日志；start 时
 * {@code commitIndex=lastApplied=lastIndex()}（假定状态机对每条已提交命令已持久化，见集成层 onApply 的 flush）。
 */
public final class RaftNode implements RaftTransport.RaftMessageHandler, AutoCloseable {

    private static final Logger LOG = Log.get(RaftNode.class);

    private final String nodeId;
    private final Path raftDir;
    private final Map<String, String> peerAddresses; // peer id -> raft 地址 host:port
    private final List<String> peerIds;
    private final RaftTransport transport;
    private final RaftConfig config;
    private final RaftStateListener listener;
    private final ReentrantLock lock = new ReentrantLock();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    /**
     * 状态机应用执行器（单线程）：把 apply/snapshot-install 从 RaftNode 锁与 scheduler 线程上移走，
     * 避免 fsync/慢 SQL 阻塞心跳与入站 RPC（否则会触发虚假选举与发送超时）。
     */
    private final ExecutorService applier = Executors.newSingleThreadExecutor();
    private final Map<String, Replicator> replicators = new HashMap<>();
    private final Map<Long, CountDownLatch> waiters = new ConcurrentHashMap<>();
    /** peer → 退避截止时间（发送失败标记，期间跳过该 peer 的发送/心跳，避免死节点阻塞 scheduler）。 */
    private final ConcurrentHashMap<String, Long> peerDownUntil = new ConcurrentHashMap<>();
    private final ElectionTimer electionTimer;

    private RaftLog log;
    private ScheduledFuture<?> ticker;
    private volatile boolean running;

    private volatile NodeState state = NodeState.FOLLOWER;
    private volatile int currentTerm;
    private volatile String votedFor;
    private volatile String leaderId;
    private volatile long commitIndex;
    private volatile long lastApplied;
    private long lastHeartbeatNanos;
    /** 最近一次从当前 Leader 收到合法 AppendEntries 的时刻（pre-vote 活跃 Leader 判据，与选举定时器解耦）。 */
    private volatile long lastLeaderContactNanos;

    /**
     * @param nodeId         本节点 id
     * @param raftDir        日志/快照持久化目录
     * @param peerAddresses  其它节点 id → raft 地址（host:port）；不含本节点
     * @param transport      传输实现（本节点入站监听端口由 {@link #start} 指定）
     */
    public RaftNode(String nodeId, Path raftDir, Map<String, String> peerAddresses,
                    RaftTransport transport, RaftConfig config, RaftStateListener listener) {
        if (nodeId == null || raftDir == null || transport == null || config == null || listener == null) {
            throw new IllegalArgumentException("raft node params must be non-null");
        }
        this.nodeId = nodeId;
        this.raftDir = raftDir;
        this.peerAddresses = new HashMap<>(peerAddresses == null ? Collections.<String, String>emptyMap() : peerAddresses);
        this.peerIds = Collections.unmodifiableList(new ArrayList<>(this.peerAddresses.keySet()));
        this.transport = transport;
        this.config = config;
        this.listener = listener;
        this.electionTimer = new ElectionTimer(config.electionTimeoutMinMs, config.electionTimeoutMaxMs);
    }

    /** 启动：恢复日志 → 绑定 raft 监听端口 → 启动 tick。单节点（无 peer）立即成为 Leader。 */
    public synchronized void start(int raftPort) throws IOException {
        if (running) {
            throw new IllegalStateException("raft node already started");
        }
        this.log = RaftLog.open(raftDir);
        transport.start(raftPort, this);
        lock.lock();
        try {
            // 崩溃/重启续放水位 = 已应用并 flush 的索引（raft.meta），不是 log.lastIndex()——
            // raft.log 含「已追加未应用」条目，若从 lastIndex 续放会跳过未应用的已提交命令（数据丢失）。
            commitIndex = log.appliedIndex();
            lastApplied = log.appliedIndex();
            currentTerm = (int) log.lastTerm();
        } finally {
            lock.unlock();
        }
        running = true;
        ticker = scheduler.scheduleWithFixedDelay(this::tick, config.tickMs, config.tickMs, TimeUnit.MILLISECONDS);
        if (peerIds.isEmpty()) {
            lock.lock();
            try {
                becomeLeader();
            } finally {
                lock.unlock();
            }
        }
    }

    // ==================== 客户端 API（Leader 写路径） ====================

    /**
     * 追加一条命令到日志并异步发起复制（须为 Leader；否则抛 {@link RaftException}）。
     * 返回日志下标，客户端随后 {@link #waitCommitted} 等待提交。
     */
    public long appendCommand(byte[] data) {
        lock.lock();
        try {
            if (state != NodeState.LEADER) {
                throw new RaftException("not leader: " + nodeId);
            }
            RaftLogEntry e;
            try {
                e = log.append(currentTerm, data);
            } catch (IOException ex) {
                throw new RaftException("append to raft log failed", ex);
            }
            replicate();
            return e.index();
        } finally {
            lock.unlock();
        }
    }

    /** 阻塞等待 index 提交（已应用到状态机）；超时抛 {@link RaftException}。 */
    public void waitCommitted(long index, long timeoutMs) {
        CountDownLatch latch = new CountDownLatch(1);
        lock.lock();
        try {
            if (lastApplied >= index) {
                return;
            }
            waiters.put(index, latch);
        } finally {
            lock.unlock();
        }
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                lock.lock();
                try {
                    if (lastApplied >= index) {
                        return;
                    }
                } finally {
                    lock.unlock();
                }
                throw new RaftException("timed out waiting for commit of index " + index);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RaftException("interrupted waiting for commit of index " + index, e);
        }
    }

    // ==================== 状态查询 ====================

    public String nodeId() {
        return nodeId;
    }

    public List<String> peers() {
        return peerIds;
    }

    public NodeState state() {
        return state;
    }

    public boolean isLeader() {
        return state == NodeState.LEADER;
    }

    public boolean isFollower() {
        return state == NodeState.FOLLOWER;
    }

    public boolean isCandidate() {
        return state == NodeState.CANDIDATE;
    }

    public int currentTerm() {
        return currentTerm;
    }

    public String leaderId() {
        return leaderId;
    }

    public long commitIndex() {
        return commitIndex;
    }

    public long lastApplied() {
        return lastApplied;
    }

    public long lastIndex() {
        lock.lock();
        try {
            return log == null ? 0 : log.lastIndex();
        } finally {
            lock.unlock();
        }
    }

    // ==================== 内部：tick / 选举 / 复制 ====================

    private void tick() {
        if (!running) {
            return;
        }
        // 锁内只做状态判定，实际发送（阻塞 I/O）放到锁外，避免与入站 RPC 互相死锁
        lock.lock();
        boolean heartbeat = false;
        boolean expired = false;
        try {
            if (state == NodeState.LEADER) {
                long now = System.nanoTime();
                long interval = config.heartbeatIntervalMs * 1_000_000L;
                if (now - lastHeartbeatNanos >= interval) {
                    lastHeartbeatNanos = now;
                    heartbeat = true;
                }
            } else if (electionTimer.expired()) {
                expired = true;
            }
        } finally {
            lock.unlock();
        }
        if (heartbeat) {
            for (String peer : peerIds) {
                sendAppendEntries(peer);
            }
        } else if (expired) {
            startElection();
        }
    }

    /**
     * 预选探测：向各 peer 发送 {@code PRE_VOTE}（携带当前 term，不增 term），收集「按日志最新性
     * 是否愿意投我」的意向。获多数才算有资格发起真实选举。落后/孤立节点永远过不了预选 → 其 term 不涨。
     */
    private boolean runPreVote() {
        lock.lock();
        long lastLogIndex;
        long lastLogTerm;
        try {
            if (state == NodeState.LEADER) {
                return false;
            }
            lastLogIndex = log.lastIndex();
            lastLogTerm = log.lastTerm();
        } finally {
            lock.unlock();
        }
        int grants = 1; // 自己的一票
        for (String peer : peerIds) {
            String addr = peerAddresses.get(peer);
            if (addr == null || peerDown(peer)) {
                continue;
            }
            RaftMessage req = RaftMessage.preVoteRequest(currentTerm, nodeId, lastLogIndex, lastLogTerm);
            try {
                RaftMessage resp = transport.send(addr, req);
                markPeerUp(peer);
                if (resp.type() == RaftMessage.Type.PRE_VOTE_RESPONSE && resp.voteGranted()) {
                    grants++;
                }
            } catch (IOException e) {
                markPeerDown(peer);
            }
        }
        return grants >= quorum();
    }

    private void startElection() {
        // 预选（pre-vote）：不增 term 先探多数派是否可能支持。落后/孤立节点（日志不最新）会被拒，
        // 从而不再刷高 term 扰动集群——否则每个被拒的候选任期都 +1，形成持续的选举抖动。
        if (!runPreVote()) {
            electionTimer.reset();
            return;
        }
        // 锁内推进任期/记录日志位点；逐票请求在锁外发送（阻塞 I/O 不持锁），响应回到锁内处理。
        // 请求一律携带本选举任期 electionTerm：若发送期间收到更高任期 RPC 已 stepDown，
        // 响应判据 currentTerm != electionTerm 使本轮投票作废，不会误当选。
        lock.lock();
        long lastLogIndex;
        long lastLogTerm;
        int electionTerm;
        try {
            if (state == NodeState.LEADER) {
                return;
            }
            state = NodeState.CANDIDATE;
            currentTerm++;
            votedFor = nodeId;
            leaderId = null;
            listener.onLeaderChange(null);
            electionTimer.reset();
            lastLogIndex = log.lastIndex();
            lastLogTerm = log.lastTerm();
            electionTerm = currentTerm;
        } finally {
            lock.unlock();
        }
        int votes = 1; // 自己的一票
        for (String peer : peerIds) {
            String addr = peerAddresses.get(peer);
            if (addr == null) {
                continue;
            }
            if (peerDown(peer)) {
                continue; // 最近发送失败过：退避期内跳过，避免 500ms 连接超时拖死调度
            }
            RaftMessage req = RaftMessage.voteRequest(electionTerm, nodeId, lastLogIndex, lastLogTerm);
            RaftMessage resp;
            try {
                resp = transport.send(addr, req);
                markPeerUp(peer);
            } catch (IOException e) {
                LOG.debug("vote request to {} failed: {}", peer, e.toString());
                markPeerDown(peer);
                continue;
            }
            lock.lock();
            try {
                if (resp.term() > currentTerm) {
                    stepDown(resp.term());
                    return;
                }
                if (resp.term() < currentTerm || currentTerm != electionTerm || state != NodeState.CANDIDATE) {
                    continue; // 选举期间任期已变更（收到更高任期 RPC）：本轮作废
                }
                if (resp.voteGranted() && ++votes >= quorum()) {
                    becomeLeader();
                    return;
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private void becomeLeader() {
        if (state == NodeState.LEADER) {
            return;
        }
        state = NodeState.LEADER;
        leaderId = nodeId;
        votedFor = nodeId;
        for (String peer : peerIds) {
            replicators.put(peer, new Replicator(peer, log.lastIndex() + 1, 0));
        }
        lastHeartbeatNanos = System.nanoTime();
        listener.onBecomeLeader();
        listener.onLeaderChange(leaderId);
        // 空操作条目：把前任期未提交条目纳入本任期提交
        try {
            log.append(currentTerm, new byte[0]);
        } catch (IOException e) {
            throw new RaftException("append no-op entry failed", e);
        }
        replicate();
    }

    private void stepDown(int newTerm) {
        if (newTerm > currentTerm) {
            currentTerm = newTerm;
        }
        state = NodeState.FOLLOWER;
        votedFor = null;
        leaderId = null;
        electionTimer.reset();
        listener.onBecomeFollower();
        listener.onLeaderChange(null);
    }

    /** 提交复制任务到调度器（Leader 追加新条目后立即触发）。 */
    private void replicate() {
        if (state != NodeState.LEADER) {
            return;
        }
        scheduler.execute(this::replicateAll);
    }

    private void replicateAll() {
        if (!running) {
            return;
        }
        lock.lock();
        boolean leader = false;
        try {
            leader = state == NodeState.LEADER;
        } finally {
            lock.unlock();
        }
        if (!leader) {
            return;
        }
        for (String peer : peerIds) {
            sendAppendEntries(peer);
        }
    }

    /** 一次发送计划：锁内捕获地址 + 请求，锁外发送，锁内回放响应。 */
    private static final class AppendPlan {
        final String addr;
        final RaftMessage req;
        final boolean isSnapshot;
        final long prevLogIndex; // 非快照：prevLogIndex；快照：snapshotIndex
        final int entryCount;    // 非快照：条目数；快照：0

        AppendPlan(String addr, RaftMessage req, boolean isSnapshot, long prevLogIndex, int entryCount) {
            this.addr = addr;
            this.req = req;
            this.isSnapshot = isSnapshot;
            this.prevLogIndex = prevLogIndex;
            this.entryCount = entryCount;
        }
    }

    /** 锁内捕获对 peer 的下一条发送（AppendEntries 或 InstallSnapshot）。 */
    private AppendPlan captureSend(String peer) {
        lock.lock();
        try {
            if (state != NodeState.LEADER) {
                return null;
            }
            String addr = peerAddresses.get(peer);
            Replicator rep = replicators.get(peer);
            if (addr == null || rep == null) {
                return null;
            }
            if (peerDown(peer)) {
                return null; // 退避期：跳过该 peer 的发送/心跳
            }
            // Follower 落后于日志保留起点 → 发快照
            if (rep.nextIndex() <= log.snapshotIndex()) {
                RaftSnapshot snap = log.snapshot();
                if (snap != null) {
                    return new AppendPlan(addr,
                            RaftMessage.installSnapshot(currentTerm, nodeId, snap), true, snap.index(), 0);
                }
            }
            long nextIndex = rep.nextIndex();
            long prevLogIndex = nextIndex - 1;
            long prevLogTerm = log.getTerm(prevLogIndex);
            List<RaftLogEntry> entries = log.getEntriesFrom(nextIndex);
            RaftMessage req = RaftMessage.appendEntries(currentTerm, nodeId,
                    prevLogIndex, prevLogTerm, entries, commitIndex);
            return new AppendPlan(addr, req, false, prevLogIndex, entries.size());
        } finally {
            lock.unlock();
        }
    }

    /** 发送单条复制/心跳请求：捕获计划（锁内）→ 发送（锁外阻塞 I/O）→ 回放响应（锁内）。 */
    private void sendAppendEntries(String peer) {
        AppendPlan plan = captureSend(peer);
        if (plan == null) {
            return;
        }
        RaftMessage resp;
        try {
            resp = transport.send(plan.addr, plan.req);
            markPeerUp(peer);
        } catch (IOException e) {
            LOG.debug("raft send to {} failed: {}", peer, e.toString());
            markPeerDown(peer);
            return;
        }
        lock.lock();
        try {
            if (resp.term() > currentTerm) {
                stepDown(resp.term());
                return;
            }
            if (resp.term() < currentTerm) {
                return;
            }
            if (state != NodeState.LEADER) {
                return; // 发送期间已退位：忽略过期响应
            }
            Replicator rep = replicators.get(peer);
            if (rep == null) {
                return;
            }
            if (resp.success()) {
                long match = plan.isSnapshot ? plan.prevLogIndex : plan.prevLogIndex + plan.entryCount;
                if (match > rep.matchIndex()) {
                    rep.setMatchIndex(match);
                    rep.setNextIndex(match + 1);
                }
                advanceCommit();
            } else {
                rep.setNextIndex(Math.max(log.firstIndex(), rep.nextIndex() - 1));
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Leader 提交规则：找「多数派已复制且 term==currentTerm」的最大索引提交；此前任期的条目
     * 不做 break，随本任期条目提交而连带提交（Raft Figure 2：只按多数派计数提交本任期条目）。
     * <p>
     * 旧实现 {@code break} 在首个非本任期条目处提前退出：新 Leader 的 no-op 之后仍有前任期
     * 未提交条目（如故障转移时旧 Leader 已提交、新 Leader 日志里 term 较旧的 INSERT）时，
     * commitIndex 永远停在旧值 → 状态机永不应用 → 已提交数据不可见。改扫描至
     * {@code log.lastIndex()}，跳过前任期条目、对本任期条目计数，首个未达多数的本任期条目处停止
     * （matchIndex 单调，更高索引不会比当前更可能达成多数）。
     */
    private void advanceCommit() {
        if (state != NodeState.LEADER) {
            return;
        }
        int quorum = quorum();
        long newCommit = commitIndex;
        long idx = commitIndex + 1;
        long last = log.lastIndex();
        while (idx <= last) {
            RaftLogEntry e = log.get(idx);
            if (e != null && e.term() == currentTerm) {
                int replicated = 1; // 自身
                for (Replicator r : replicators.values()) {
                    if (r.matchIndex() >= idx) {
                        replicated++;
                    }
                }
                if (replicated < quorum) {
                    break;
                }
                newCommit = idx;
            }
            idx++;
        }
        commitIndex = newCommit;
        applyCommitted();
        maybeSnapshot();
    }

    /**
     * 把已提交条目应用到状态机（回调 listener.onApply），并唤醒等待客户端。
     * <p>
     * 锁内只截取待应用批次并推进 {@code lastApplied}，实际 {@code listener.onApply}
     * 提交到单线程 {@link #applier} 执行——状态机 fsync/慢 SQL 不阻塞 RaftNode 锁与
     * scheduler（阻塞会延误心跳 → 虚假选举，并拖死入站 RPC）。applier 单线程保证
     * 严格按提交序应用。
     */
    private void applyCommitted() {
        List<RaftLogEntry> batch = new ArrayList<>();
        lock.lock();
        try {
            while (lastApplied < commitIndex) {
                long idx = lastApplied + 1;
                RaftLogEntry e = log.get(idx);
                lastApplied = idx;
                if (e != null) {
                    batch.add(e);
                }
            }
        } finally {
            lock.unlock();
        }
        if (batch.isEmpty()) {
            return;
        }
        applier.execute(() -> {
            for (RaftLogEntry e : batch) {
                listener.onApply(e);
                signalWaiter(e.index());
                try {
                    // 每条命令应用到状态机并 flush 后推进持久化水位——崩溃/重启据此从正确位置续放
                    log.persistApplied(e.index());
                } catch (IOException ex) {
                    LOG.warn("raft persist applied watermark failed on {} at {}: {}", nodeId, e.index(), ex.toString());
                }
            }
        });
    }

    private void signalWaiter(long index) {
        CountDownLatch latch = waiters.remove(index);
        if (latch != null) {
            latch.countDown();
        }
    }

    private void maybeSnapshot() {
        if (config.snapshotThreshold <= 0 || state != NodeState.LEADER) {
            return;
        }
        if (commitIndex - log.snapshotIndex() < config.snapshotThreshold) {
            return;
        }
        try {
            RaftSnapshot snap = log.createSnapshot(commitIndex);
            log.installSnapshot(snap);
            LOG.info("node {} took snapshot at index {} (entries now from {})",
                    nodeId, commitIndex, log.firstIndex());
        } catch (IOException e) {
            LOG.warn("snapshot failed on {}: {}", nodeId, e.toString());
        }
    }

    private int quorum() {
        return (peerIds.size() + 1) / 2 + 1;
    }

    // ==================== peer 退避（死节点跳过，避免阻塞 scheduler） ====================

    private boolean peerDown(String peer) {
        Long until = peerDownUntil.get(peer);
        return until != null && until > System.currentTimeMillis();
    }

    private void markPeerDown(String peer) {
        peerDownUntil.put(peer, System.currentTimeMillis() + config.electionTimeoutMaxMs);
    }

    private void markPeerUp(String peer) {
        peerDownUntil.remove(peer);
    }

    // ==================== RPC 处理 ====================

    @Override
    public RaftMessage handle(RaftMessage msg) {
        if (!running) {
            // 关闭中仍回响应（拒绝），避免对端发送阻塞到 SO_TIMEOUT（死节点快失败）
            switch (msg.type()) {
                case REQUEST_VOTE:
                    return RaftMessage.voteResponse(currentTerm, nodeId, false);
                case PRE_VOTE:
                    return RaftMessage.preVoteResponse(currentTerm, nodeId, false);
                case APPEND_ENTRIES:
                    return RaftMessage.appendResponse(currentTerm, nodeId, false, 0);
                case INSTALL_SNAPSHOT:
                    return RaftMessage.snapshotResponse(currentTerm, nodeId, false);
                default:
                    return null;
            }
        }
        lock.lock();
        try {
            switch (msg.type()) {
                case REQUEST_VOTE:
                    return handleRequestVote(msg);
                case PRE_VOTE:
                    return handlePreVote(msg);
                case APPEND_ENTRIES:
                    return handleAppendEntries(msg);
                case INSTALL_SNAPSHOT:
                    return handleInstallSnapshot(msg);
                default:
                    LOG.warn("unexpected raft message {} from {}", msg.type(), msg.nodeId());
                    return null;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * pre-vote 响应：不改 term/votedFor。拒判据：
     * <ol>
     *   <li>本节点是跟随者且有活跃 Leader（选举超时未到，最近听过心跳）——拒绝，避免扰动健康集群；</li>
     *   <li>候选日志不最新（同真实投票的日志比较）；</li>
     *   <li>本任期已投给别的候选。</li>
     * </ol>
     */
    private RaftMessage handlePreVote(RaftMessage msg) {
        boolean leaderActive = leaderId != null
                && (System.nanoTime() - lastLeaderContactNanos) / 1_000_000 < config.electionTimeoutMaxMs;
        if (state == NodeState.FOLLOWER && leaderActive) {
            return RaftMessage.preVoteResponse(currentTerm, nodeId, false);
        }
        boolean logUpToDate = msg.lastLogTerm() > log.lastTerm()
                || (msg.lastLogTerm() == log.lastTerm() && msg.lastLogIndex() >= log.lastIndex());
        boolean canVote = votedFor == null || votedFor.equals(msg.nodeId());
        return RaftMessage.preVoteResponse(currentTerm, nodeId, logUpToDate && canVote);
    }

    private RaftMessage handleRequestVote(RaftMessage msg) {
        if (msg.term() < currentTerm) {
            return RaftMessage.voteResponse(currentTerm, nodeId, false);
        }
        if (msg.term() > currentTerm) {
            stepDown(msg.term());
        }
        boolean logUpToDate = msg.lastLogTerm() > log.lastTerm()
                || (msg.lastLogTerm() == log.lastTerm() && msg.lastLogIndex() >= log.lastIndex());
        boolean canVote = votedFor == null || votedFor.equals(msg.nodeId());
        if (logUpToDate && canVote) {
            votedFor = msg.nodeId();
            electionTimer.reset(); // 授予投票重置选举超时，避免无谓扰动
            return RaftMessage.voteResponse(currentTerm, nodeId, true);
        }
        return RaftMessage.voteResponse(currentTerm, nodeId, false);
    }

    private RaftMessage handleAppendEntries(RaftMessage msg) {
        if (msg.term() < currentTerm) {
            return RaftMessage.appendResponse(currentTerm, nodeId, false, 0);
        }
        if (msg.term() > currentTerm || state != NodeState.FOLLOWER) {
            stepDown(msg.term());
        }
        state = NodeState.FOLLOWER;
        leaderId = msg.nodeId();
        listener.onLeaderChange(leaderId);
        electionTimer.reset();
        lastLeaderContactNanos = System.nanoTime();

        // 日志一致性：prevLog 越界或 term 不符 → 拒绝（Leader 回退 nextIndex）
        if (msg.prevLogIndex() > log.lastIndex()) {
            return RaftMessage.appendResponse(currentTerm, nodeId, false, 0);
        }
        if (log.getTerm(msg.prevLogIndex()) != msg.prevLogTerm()) {
            return RaftMessage.appendResponse(currentTerm, nodeId, false, 0);
        }
        for (RaftLogEntry e : msg.entries()) {
            if (e.index() <= log.lastIndex() && log.getTerm(e.index()) != e.term()) {
                try {
                    log.truncateSuffix(e.index());
                } catch (IOException ex) {
                    throw new RaftException("truncate raft log failed", ex);
                }
            }
            if (e.index() > log.lastIndex()) {
                try {
                    log.append((int) e.term(), e.data());
                } catch (IOException ex) {
                    throw new RaftException("append raft log failed", ex);
                }
            }
        }
        if (msg.leaderCommit() > commitIndex) {
            commitIndex = Math.min(msg.leaderCommit(), log.lastIndex());
            applyCommitted();
        }
        long match = msg.prevLogIndex() + msg.entries().size();
        return RaftMessage.appendResponse(currentTerm, nodeId, true, match);
    }

    private RaftMessage handleInstallSnapshot(RaftMessage msg) {
        if (msg.term() < currentTerm) {
            return RaftMessage.snapshotResponse(currentTerm, nodeId, false);
        }
        if (msg.term() > currentTerm || state != NodeState.FOLLOWER) {
            stepDown(msg.term());
        }
        state = NodeState.FOLLOWER;
        leaderId = msg.nodeId();
        listener.onLeaderChange(leaderId);
        electionTimer.reset();
        try {
            RaftSnapshot snap = RaftSnapshot.of(msg.snapshotIndex(), msg.snapshotTerm(), msg.snapshotData());
            log.installSnapshot(snap);
            if (snap.index() > commitIndex) {
                commitIndex = snap.index();
            }
            if (snap.index() > lastApplied) {
                lastApplied = snap.index();
            }
            // 快照重建（清空状态机 + 重放）可能较慢，提交到 applier 与 apply 串行，避免阻塞锁/RPC。
            applier.execute(() -> {
                listener.onInstallSnapshot(snap);
                try {
                    log.persistApplied(snap.index()); // 引擎已重建到快照基，推进持久化水位
                } catch (IOException ex) {
                    LOG.warn("raft persist applied watermark after snapshot failed on {}: {}", nodeId, ex.toString());
                }
            });
            return RaftMessage.snapshotResponse(currentTerm, nodeId, true);
        } catch (IOException e) {
            throw new RaftException("install snapshot failed", e);
        }
    }

    // ==================== 关闭 ====================

    @Override
    public void close() {
        running = false;
        if (ticker != null) {
            ticker.cancel(false);
        }
        scheduler.shutdown();
        // 先关传输：立即停止接受新连接并关闭已有连接，对端发送即快速失败（连接拒绝/EOF）。
        if (transport != null) {
            transport.close();
        }
        if (applier != null) {
            applier.shutdown();
            try {
                // 排空待应用批次：engine 尚在 ClusterNodeServer.close 里最后关闭，此刻 onApply 仍安全
                applier.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (log != null) {
            try {
                log.close();
            } catch (IOException e) {
                LOG.warn("raft log close failed: {}", e.toString());
            }
        }
        // 唤醒所有等待者（避免客户端永久阻塞）
        for (CountDownLatch latch : waiters.values()) {
            latch.countDown();
        }
        waiters.clear();
    }
}
