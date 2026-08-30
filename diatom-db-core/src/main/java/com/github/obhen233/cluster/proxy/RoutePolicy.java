package com.github.obhen233.cluster.proxy;

/**
 * 读路由策略（P19 集群 读写分离）：
 * <ul>
 *   <li>{@link #PREFER_LEADER} —— 读请求优先发往 Leader（强一致，读自己的写）；</li>
 *   <li>{@link #ALLOW_STALE} —— 读请求可发往 Follower（读写分离，允许短暂延迟）。</li>
 * </ul>
 * 写请求与事务内请求始终发往 Leader（不随策略变化）。
 */
public enum RoutePolicy {

    /** 读 → Leader（强一致）。 */
    PREFER_LEADER,

    /** 读 → Follower（读写分离，允许陈旧读）。 */
    ALLOW_STALE
}
