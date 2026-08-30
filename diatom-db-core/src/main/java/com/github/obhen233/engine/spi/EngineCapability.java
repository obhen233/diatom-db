package com.github.obhen233.engine.spi;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 引擎能力声明矩阵（P33）：用 {@link EnumSet} 声明引擎支持的能力，供
 * {@code SHOW ENGINES} / {@code information_schema.engines}、DDL 校验与后续 CBO 按能力匹配。
 * <p>
 * 与 P17 优化器 {@link com.github.obhen233.engine.EngineCapability}（hasIndex/rowCount 代价接口）
 * 不同：本类是**静态能力声明**（引擎类型固有属性），由 {@link EngineProvider#capability()} 提供。
 * <p>
 * 六大内置引擎（row_mem / row_disk / row_mvcc / col_mem / col_disk / mix）+ P18-B 分片引擎
 * 为内置参考实现；用户可自实现 {@link EngineProvider} 注册接入。时序引擎为后续任务——
 * {@link Capability#APPEND_ONLY} / {@link Capability#RETENTION_POLICY} 为预留扩展位（本次不实现）。
 */
public final class EngineCapability {

    /** 引擎能力位。 */
    public enum Capability {
        /** 行式存储。 */
        ROW_STORED,
        /** 列式存储。 */
        COLUMN_STORED,
        /** 内存引擎。 */
        MEMORY,
        /** 磁盘引擎。 */
        DISK,
        /** 事务（BEGIN/COMMIT/ROLLBACK 提交原子性；WAL 或 MVCC）。 */
        TRANSACTIONS,
        /** 多版本快照隔离（P9 row_mvcc）。 */
        MVCC,
        /** binlog 已提交变更流（P20，备份/复制数据源）。 */
        BINLOG,
        /** 持久化（重启恢复：快照/AOF/WAL）。 */
        PERSISTENCE,
        /** 二级索引（P22/P6）。 */
        INDEX,
        /** 分区表（P26）。 */
        PARTITION,
        /** 表级约束（UNIQUE/FOREIGN KEY，P26）。 */
        CONSTRAINT,
        /** 分片（P18-B SHARD BY）。 */
        SHARDING,
        // ---- 时序引擎预留扩展位（后续任务，本次不实现）----
        /** 追加写优化（时间序索引）。 */
        APPEND_ONLY,
        /** 保留策略/降采样。 */
        RETENTION_POLICY;

        /** 展示用小写名（SHOW ENGINES / information_schema.engines 的 features 列）。 */
        public String display() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** 空能力（未声明能力的自定义引擎默认值）。 */
    public static final EngineCapability NONE = new EngineCapability(EnumSet.noneOf(Capability.class));

    private final EnumSet<Capability> caps;

    private EngineCapability(EnumSet<Capability> caps) {
        this.caps = caps;
    }

    /** 由可变参数构造能力集。 */
    public static EngineCapability of(Capability... caps) {
        if (caps == null || caps.length == 0) {
            return NONE;
        }
        EnumSet<Capability> set = EnumSet.noneOf(Capability.class);
        Collections.addAll(set, caps);
        return new EngineCapability(set);
    }

    /** 是否支持指定能力。 */
    public boolean supports(Capability c) {
        return caps.contains(c);
    }

    /** 能力集（不可修改视图）。 */
    public Set<Capability> capabilities() {
        return Collections.unmodifiableSet(caps);
    }

    /** 能力个数（0 = 未声明）。 */
    public int size() {
        return caps.size();
    }

    /** 逗号连接的能力小写名（字典序，供 features 列/测试断言）。 */
    public String features() {
        java.util.List<String> list = new java.util.ArrayList<>();
        for (Capability c : caps) {
            list.add(c.display());
        }
        java.util.Collections.sort(list);
        return String.join(",", list);
    }

    @Override
    public String toString() {
        return "EngineCapability{" + features() + '}';
    }
}
