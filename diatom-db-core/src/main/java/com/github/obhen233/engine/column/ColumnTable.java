package com.github.obhen233.engine.column;

import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.hotcold.ColdRegion;
import com.github.obhen233.engine.hotcold.HotRegion;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单表列存状态（col_mem / col_disk 内存侧共用）：基数组（列优先）+ Delta 行缓冲。
 * <p>
 * 基数组：每列一个 {@link ColumnArray}，行号即下标；{@code alive[]} 标记存活行，
 * {@code pkIndex}（pk → 基行号）提供点查路径。基数组在合并间保持不变。
 * Delta：{@code ConcurrentHashMap<PK, Row>} 承接高频写入（insert/update 直接落 delta），
 * 扫描时合并：基存活行（按行号序）被 delta 同名键覆盖，delta 新键追加到末尾。
 * <p>
 * 删除：pk 在 delta 中 → 直接移除；pk 在基中 → 置 {@code alive=false} 并从 {@code pkIndex} 移除
 * （行槽保留，待合并/重写时清理）。
 */
final class ColumnTable {

    final Schema schema;
    final ColumnArray[] columns;
    boolean[] alive;                             // 基行存活掩码（随追加增长）
    final ConcurrentHashMap<PK, Integer> pkIndex; // pk → 基行号
    final ConcurrentHashMap<PK, Row> delta;       // 待合并写入
    volatile boolean loaded;                     // P25 懒加载：行数据是否已从磁盘加载

    // ==================== P27 热冷分离（enabled=false 恒 null/0） ====================
    ColdRegion cold;                             // 块树：key=4B LE blockId、value=BaseBlock 序列化
    HotRegion<Long, BaseBlock> blockCache;       // 热区：K=blockId、V=BaseBlock（缓存，dirty 恒 false）
    Set<PK> deletedPks;                          // 基行删除墓碑（与 delta 互斥）
    Set<PK> deltaOverBase;                       // delta 中覆盖基行的键（rowCount 去重用）
    List<BlockMeta> blockMetas;                  // Zone Map（tierMeta 持久化）
    long blockCount;                             // 冷区块数
    long baseRowCount;                           // 基存活行数
    volatile boolean tierInit;                   // 冷区已 open + AOF tail 已重放
    volatile long coldWatermark;                 // 冷区已持久化水位（catalog tierMeta）
    long blockLoads;                             // 块磁盘读计数（测试钩子）

    ColumnTable(Schema schema) {
        this.schema = schema;
        int n = schema.columnCount();
        this.columns = new ColumnArray[n];
        for (int i = 0; i < n; i++) {
            columns[i] = new ColumnArray(16);
        }
        this.alive = new boolean[0];
        this.pkIndex = new ConcurrentHashMap<>();
        this.delta = new ConcurrentHashMap<>();
    }

    // ==================== 基行访问 ====================

    int baseRowCount() {
        return columns[0].size();
    }

    /** 追加一行到基数组（追加于列尾）。 */
    void appendBase(Row r) {
        int rid = baseRowCount();
        for (int i = 0; i < columns.length; i++) {
            columns[i].append(r.get(i));
        }
        growAlive(rid + 1);
        alive[rid] = true;
    }

    /** 原地覆盖基行第 {@code rid} 行各列值。 */
    void setBase(int rid, Row r) {
        for (int i = 0; i < columns.length; i++) {
            columns[i].set(rid, r.get(i));
        }
        growAlive(rid + 1);
        alive[rid] = true;
    }

    void markDead(int rid) {
        if (rid >= 0 && rid < alive.length) {
            alive[rid] = false;
        }
    }

    /** 由基行号构建整行（pk 列 + 各列）。 */
    Row buildRow(int rid) {
        int n = columns.length;
        byte[][] vals = new byte[n][];
        for (int i = 0; i < n; i++) {
            vals[i] = columns[i].get(rid);
        }
        return new Row(new PK(columns[schema.primaryKeyIndex()].get(rid)), vals);
    }

    // ==================== 扫描合并 ====================

    /** 物化全量行：基存活行（按行号序）+ delta 覆盖/新增行。 */
    List<Row> materializeRows() {
        int pkIdx = schema.primaryKeyIndex();
        List<Row> rows = new ArrayList<>(baseRowCount() + delta.size());
        int n = baseRowCount();
        for (int i = 0; i < n; i++) {
            if (i >= alive.length || !alive[i]) {
                continue;
            }
            PK pk = new PK(columns[pkIdx].get(i));
            if (delta.containsKey(pk)) { // 被 delta 覆盖，跳过基版本
                continue;
            }
            rows.add(buildRow(i));
        }
        for (Row r : delta.values()) {
            rows.add(r);
        }
        return rows;
    }

    /** 合并 delta 进基数组：已有键原地覆盖，新键追加；随后清空 delta。 */
    void mergeDelta() {
        for (Row r : delta.values()) {
            PK pk = r.pk();
            Integer rid = pkIndex.get(pk);
            if (rid != null) {
                setBase(rid, r);
            } else {
                appendBase(r);
                pkIndex.put(pk, baseRowCount() - 1);
            }
        }
        delta.clear();
    }

    /** 基存活行数。 */
    int aliveCount() {
        int c = 0;
        for (boolean b : alive) {
            if (b) {
                c++;
            }
        }
        return c;
    }

    /** delta 与基重叠键数（基存活且被 delta 覆盖的行；rowCount 需扣除避免双计数）。 */
    int deltaBaseOverlap() {
        int c = 0;
        for (PK pk : delta.keySet()) {
            if (pkIndex.containsKey(pk)) {
                c++;
            }
        }
        return c;
    }

    /** 从基主键列重建 pkIndex（快照恢复用；忽略已删除行）。 */
    void rebuildPkIndex() {
        pkIndex.clear();
        int pkIdx = schema.primaryKeyIndex();
        int n = baseRowCount();
        for (int i = 0; i < n; i++) {
            if (i < alive.length && !alive[i]) {
                continue;
            }
            pkIndex.put(new PK(columns[pkIdx].get(i)), i);
        }
    }

    private void growAlive(int len) {
        // alive[] 只增不减；追加仅在合并/恢复（写锁）下进行，无并发问题
        if (len > alive.length) {
            alive = java.util.Arrays.copyOf(alive, Math.max(alive.length * 2, len));
        }
    }

    /** 块 Zone Map 元信息（P27，tierMeta 持久化）：pkMin/pkMax 按主键排序序比较；blockId 为冷区键。 */
    static final class BlockMeta {
        final int blockId;
        final byte[] pkMin;
        final byte[] pkMax;

        BlockMeta(int blockId, byte[] pkMin, byte[] pkMax) {
            this.blockId = blockId;
            this.pkMin = pkMin;
            this.pkMax = pkMax;
        }
    }
}
