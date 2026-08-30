package com.github.obhen233.engine.row;

import com.github.obhen233.storage.btree.VarBTree;
import com.github.obhen233.type.Schema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * row_disk 表的运行态：表结构 + 聚簇索引（B+ 树，key=主键、value=编码整行）+ 二级索引列表。
 */
final class DiskTableState {

    private final Schema schema;
    private final VarBTree tree; // 聚簇索引
    private final List<SecondaryIndex> indexes = new ArrayList<>();
    /** B5-1 #20：二级索引列 NDV 缓存（索引名 → 去重值数）；DML 后陈旧可接受（仅优化估计）。 */
    private final Map<String, Long> ndvCache = new HashMap<>();

    DiskTableState(Schema schema, VarBTree tree) {
        this.schema = schema;
        this.tree = tree;
    }

    Schema schema() {
        return schema;
    }

    VarBTree tree() {
        return tree;
    }

    List<SecondaryIndex> indexes() {
        return indexes;
    }

    /** 按索引名查找；不存在返回 null。 */
    SecondaryIndex index(String name) {
        for (SecondaryIndex ix : indexes) {
            if (ix.name().equalsIgnoreCase(name)) {
                return ix;
            }
        }
        return null;
    }

    /** 索引 NDV 缓存读取（未算过返回 null）。 */
    Long ndv(String indexName) {
        return ndvCache.get(indexName);
    }

    /** 缓存索引 NDV（CBO 选择性估计用）。 */
    void cacheNdv(String indexName, long ndv) {
        ndvCache.put(indexName, ndv);
    }

    /** 索引结构变化（建/删/重建）后清空 NDV 缓存，防陈旧估计。 */
    void invalidNdv() {
        ndvCache.clear();
    }
}
