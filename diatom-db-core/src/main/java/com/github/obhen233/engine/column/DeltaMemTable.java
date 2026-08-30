package com.github.obhen233.engine.column;

import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Delta 内存写入层（col_disk 的 MemTable）：高频写入先落此层，查询实时合并，
 * checkpoint 刷成不可变 Base Block。
 */
final class DeltaMemTable {

    private final ConcurrentHashMap<PK, Row> map = new ConcurrentHashMap<>();

    void put(PK pk, Row row) {
        map.put(pk, row);
    }

    Row get(PK pk) {
        return map.get(pk);
    }

    /** 移除并返回旧值；不存在返回 null。 */
    Row remove(PK pk) {
        return map.remove(pk);
    }

    boolean contains(PK pk) {
        return map.containsKey(pk);
    }

    Collection<Row> values() {
        return map.values();
    }

    /** 已存在键集合（当前可见键的键集合；供行数统计）。 */
    java.util.Set<PK> keySet() {
        return map.keySet();
    }

    List<Row> snapshotRows() {
        return new ArrayList<>(map.values());
    }

    int size() {
        return map.size();
    }

    void clear() {
        map.clear();
    }
}
