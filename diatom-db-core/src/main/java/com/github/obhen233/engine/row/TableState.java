package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.hotcold.ColdRegion;
import com.github.obhen233.engine.hotcold.HotRegion;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.Schema;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单表状态：表结构 + 主键→行 主表（包级共享，供引擎与快照使用）。
 * <p>
 * P25 表级懒加载：{@code loaded} 标记行数据是否已从磁盘（per-table 快照 + AOF）加载。
 * open 时从表目录预建空 {@code TableState}（loaded=false），首次访问才懒加载；新建表
 * 直接置 loaded=true（内存已含全部数据）。
 * <p>
 * P27 热冷分离：{@code hot.enabled=true} 时 {@code rows} 不用，行数据在「热区 {@code hot}
 * （LRU+TTL）+ 冷区 {@code cold}（per-table VarBTree）」之间；{@code tierInit} 守卫冷区已
 * open + AOF tail 已重放入热区。关闭时这些字段恒为 null/0，行为与旧版逐字节一致。
 */
final class TableState {

    final Schema schema;
    final ConcurrentHashMap<PK, Row> rows = new ConcurrentHashMap<>();
    volatile boolean loaded;

    // ==================== P26 分区（null = 非分区表，行存 rows） ====================
    final ConcurrentHashMap<Integer, ConcurrentHashMap<PK, Row>> partitions;

    // ==================== P27 热冷分离（enabled=false 恒 null/0） ====================
    HotRegion<PK, Row> hot;        // 热区：K=PK、V=Row
    ColdRegion cold;               // 冷区：key=pk.bytes()、value=encodeRow
    volatile boolean tierInit;     // 冷区已 open + AOF tail 已重放入热区
    volatile long coldWatermark;   // 冷区已持久化水位（catalog tierMeta）
    long coldReads;                // 冷读计数（测试钩子）

    TableState(Schema schema) {
        this.schema = schema;
        this.partitions = schema.partition() == null ? null : new ConcurrentHashMap<>();
    }

    // ==================== 行路由（P26 分区：分区键列 == 主键列，见 CREATE 校验） ====================

    /** 插行（覆盖语义；applyWal 幂等重放用）。 */
    Row putRow(PK pk, Row row) {
        return mapForWrite(pk).put(pk, row);
    }

    /** 仅当键不存在时插行；返回旧值（null = 成功插入）。 */
    Row putIfAbsentRow(PK pk, Row row) {
        return mapForWrite(pk).putIfAbsent(pk, row);
    }

    /** 替换已存在行；返回旧值（null = 键不存在）。 */
    Row replaceRow(PK pk, Row row) {
        ConcurrentHashMap<PK, Row> m = mapForRead(pk);
        return m == null ? null : m.replace(pk, row);
    }

    /** 删行；返回旧值（null = 键不存在）。 */
    Row removeRow(PK pk) {
        ConcurrentHashMap<PK, Row> m = mapForRead(pk);
        return m == null ? null : m.remove(pk);
    }

    /** 点查。 */
    Row getRow(PK pk) {
        ConcurrentHashMap<PK, Row> m = mapForRead(pk);
        return m == null ? null : m.get(pk);
    }

    /** 清空全部行。 */
    void clearRows() {
        if (partitions == null) {
            rows.clear();
            return;
        }
        for (ConcurrentHashMap<PK, Row> m : partitions.values()) {
            m.clear();
        }
    }

    /** 行数（跨分区求和）。 */
    int rowCount() {
        if (partitions == null) {
            return rows.size();
        }
        int n = 0;
        for (ConcurrentHashMap<PK, Row> m : partitions.values()) {
            n += m.size();
        }
        return n;
    }

    /** 全部行（跨分区收集；非分区表 = rows.values() 快照）。 */
    List<Row> allRows() {
        if (partitions == null) {
            return new ArrayList<>(rows.values());
        }
        List<Row> all = new ArrayList<>();
        for (ConcurrentHashMap<PK, Row> m : partitions.values()) {
            all.addAll(m.values());
        }
        return all;
    }

    /** 读路径分区 map（不存在返回 null，不创建）。 */
    private ConcurrentHashMap<PK, Row> mapForRead(PK pk) {
        if (partitions == null) {
            return rows;
        }
        return partitions.get(partitionOf(pk));
    }

    /** 写路径分区 map（不存在按需创建）。 */
    private ConcurrentHashMap<PK, Row> mapForWrite(PK pk) {
        if (partitions == null) {
            return rows;
        }
        return partitions.computeIfAbsent(partitionOf(pk), k -> new ConcurrentHashMap<>());
    }

    /** 分区路由：主键字节 → 分区键对象（对齐 exec.Values.decode，避免引擎依赖 exec）。 */
    private int partitionOf(PK pk) {
        Schema.Column col = schema.column(schema.primaryKeyIndex());
        return schema.partition().partitionOf(decodePk(col, pk.bytes()));
    }

    private static Object decodePk(Schema.Column col, byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        switch (col.type()) {
            case INT:
                return (long) ByteUtil.bytesToInt(bytes, 0);
            case BIGINT:
                return ByteUtil.bytesToLong(bytes, 0);
            case FLOAT:
                return (double) ByteBuffer.wrap(bytes).order(ByteUtil.DEFAULT_ORDER).getFloat();
            case DOUBLE:
                return ByteBuffer.wrap(bytes).order(ByteUtil.DEFAULT_ORDER).getDouble();
            case VARCHAR:
                return CharsetCodec.decode(bytes, col.charset());
            case VARBINARY:
                return bytes;
            default:
                throw new IllegalArgumentException("unsupported partition key type: " + col.type());
        }
    }
}
