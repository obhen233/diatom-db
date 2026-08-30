package com.github.obhen233.engine;

import java.util.Map;

/**
 * 序列持久化接口（P23）：由支持序列落盘的引擎（row_mem / row_disk）实现。
 * <p>
 * 序列值**不随事务回滚**（MySQL/PG 语义），因此用独立的原子重写文件而非 WAL 事务管理；
 * 崩溃时允许出现间隙，但重启后从持久化水位继续，不重复分配已发出的值。
 */
public interface SequenceStore {

    /** 加载全部持久化序列快照；无状态返回空 Map。 */
    Map<String, SequenceData> loadSequences();

    /** 持久化/更新一个序列（定义 + 当前水位）。 */
    void persistSequence(SequenceData data);

    /** 删除一个序列的持久化状态。 */
    void removeSequence(String name);
}
