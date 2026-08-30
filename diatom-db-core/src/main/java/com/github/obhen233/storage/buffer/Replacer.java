package com.github.obhen233.storage.buffer;

/**
 * 帧替换策略接口：只追踪「可逐出」帧（pin 计数为 0）。
 * <p>
 * 语义与经典 Buffer Pool 替换器一致：
 * <ul>
 *   <li>帧被 {@code pin}（正在使用）时从可逐出集合移除；</li>
 *   <li>帧被 {@code unpin} 到 0 时加入可逐出集合；</li>
 *   <li>{@link #victim()} 选出并移除下一个应逐出的帧，无可逐出帧返回 -1。</li>
 * </ul>
 * 实现类必须线程安全（本阶段调用方已持锁，同步开销可忽略）。
 */
public interface Replacer {

    /** 帧被 pin：从可逐出集合移除（幂等）。 */
    void pin(int frameId);

    /** 帧被 unpin 到 0：加入可逐出集合（重复 unpin 视为刷新，不重复计数）。 */
    void unpin(int frameId);

    /** 选出并移除下一个可逐出的帧；无可逐出帧返回 -1。 */
    int victim();

    /** 当前可逐出帧数。 */
    int size();
}
