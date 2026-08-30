package com.github.obhen233.cluster.members;

import com.github.obhen233.common.Log;
import org.slf4j.Logger;

/**
 * 故障切换协调（P19 集群）：监听 Raft Leader 变更事件，驱动上层（代理/转发连接）失效处理。
 * <p>
 * Raft 的选举机制本身完成「故障检测 + 新 Leader 产生」；本类作为观察者，在
 * {@link #onLeaderChange} 时触发回调（如：清空到旧 Leader 的缓存连接、记录切换日志），
 * 使读写路由及时指向新 Leader。
 */
public final class Failover {

    private static final Logger LOG = Log.get(Failover.class);

    private final String nodeId;
    private final Runnable onLeaderChange;
    private volatile String lastLeaderId;

    public Failover(String nodeId, Runnable onLeaderChange) {
        this.nodeId = nodeId;
        this.onLeaderChange = onLeaderChange;
    }

    /**
     * Leader 变更回调（由 Raft 状态监听调用）：切换非本节点时记日志，并触发上层失效处理。
     *
     * @param newLeaderId 新 Leader id；null 表示暂无 Leader
     */
    public void onLeaderChange(String newLeaderId) {
        String old = lastLeaderId;
        this.lastLeaderId = newLeaderId;
        if (old != null && !old.equals(newLeaderId)) {
            LOG.info("cluster[{}] leader changed {} -> {}", nodeId, old,
                    newLeaderId == null ? "none" : newLeaderId);
        }
        if (onLeaderChange != null) {
            onLeaderChange.run();
        }
    }
}
