package com.github.obhen233.etl;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.backup.BinlogManager;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.Values;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 清洗作业（P30 M3）：列映射投影 + 行级增量。
 * <ul>
 *   <li>{@link #run(StorageEngine)} 全量：扫描源表 → 解码 → filter → 逐目标列取值/变换 →
 *       upsert 目标表（target PK 已存在则 update，否则 insert）；</li>
 *   <li>{@link #runIncremental(StorageEngine, BinlogManager, long, long)} 行级增量：读源表
 *       binlog 段 {@code (fromLsn, toLsn]} 收集受影响 PK → 逐 PK 取源行（null→删目标行）
 *       → 映射/过滤/变换 → upsert 目标。</li>
 * </ul>
 * 目标表必须已存在于同一引擎；目标主键须由源主键映射而来（删除情形按目标主键定位）。
 */
public final class CleanJob {

    private static final Logger LOG = Log.get(CleanJob.class);

    private final String name;
    private final String sourceTable;
    private final String targetTable;
    /** targetCol → sourceCol（缺省回退同名）。 */
    private final Map<String, String> columnMap;
    /** targetCol → 变换（入参为解码后的源行值数组）。 */
    private final Map<String, Function<Object[], Object>> transforms;
    /** 行过滤（入参为解码后的源行值数组；null = 不过滤）。 */
    private final Predicate<Object[]> filter;
    private final Charset charset = StandardCharsets.UTF_8;

    public CleanJob(String name, String sourceTable, String targetTable,
                    Map<String, String> columnMap,
                    Map<String, Function<Object[], Object>> transforms,
                    Predicate<Object[]> filter) {
        this.name = name;
        this.sourceTable = sourceTable;
        this.targetTable = targetTable;
        this.columnMap = columnMap == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(columnMap);
        this.transforms = transforms == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(transforms);
        this.filter = filter;
    }

    public String name() {
        return name;
    }

    public String sourceTable() {
        return sourceTable;
    }

    public String targetTable() {
        return targetTable;
    }

    /** 全量清洗：扫描源表逐行处理，返回处理行数（含删除）。 */
    public long run(StorageEngine engine) throws IOException {
        Schema src = require(engine.schema(sourceTable), sourceTable);
        Schema tgt = require(engine.schema(targetTable), targetTable);
        validatePkMapping(src, tgt);
        long n = 0;
        try (Cursor c = engine.scan(sourceTable, null)) {
            while (c.next()) {
                n += applyRow(engine, src, tgt, c.row());
            }
        }
        return n;
    }

    /**
     * 行级增量：binlog 段 {@code (fromLsn, toLsn]} 内该源表受影响主键重算。
     * 源行已删（get 为 null）→ 删目标行；否则映射/过滤/变换 → upsert。
     * 返回处理的主键数。
     */
    public long runIncremental(StorageEngine engine, BinlogManager binlog, long fromLsn, long toLsn)
            throws IOException {
        Schema src = require(engine.schema(sourceTable), sourceTable);
        Schema tgt = require(engine.schema(targetTable), targetTable);
        validatePkMapping(src, tgt);
        List<BinlogEntry> entries = binlog.readRange(fromLsn, toLsn, 0, 0);
        Set<PK> pks = new HashSet<>();
        for (BinlogEntry e : entries) {
            if (!sourceTable.equals(e.table())) {
                continue;
            }
            if (e.type() == BinlogEntry.Type.INSERT
                    || e.type() == BinlogEntry.Type.UPDATE
                    || e.type() == BinlogEntry.Type.DELETE) {
                pks.add(new PK(e.key()));
            }
        }
        long n = 0;
        for (PK pk : pks) {
            Row srcRow = engine.get(sourceTable, pk);
            if (srcRow == null) {
                engine.delete(targetTable, new PK(targetPkBytes(src, tgt, pk.bytes())));
                n++;
            } else {
                n += applyRow(engine, src, tgt, srcRow);
            }
        }
        return n;
    }

    // ==================== 内部 ====================

    private void validatePkMapping(Schema src, Schema tgt) {
        String srcPk = src.hasPrimaryKey() ? src.column(src.primaryKeyIndex()).name() : null;
        String tgtPk = tgt.hasPrimaryKey() ? tgt.column(tgt.primaryKeyIndex()).name() : null;
        if (srcPk == null || tgtPk == null) {
            throw new IllegalArgumentException(
                    "CleanJob requires primary keys on source and target tables");
        }
        String mapped = columnMap.getOrDefault(tgtPk, tgtPk);
        if (!mapped.equalsIgnoreCase(srcPk)) {
            throw new IllegalArgumentException(
                    "CleanJob target pk '" + tgtPk + "' must map from source pk '" + srcPk
                            + "' but maps from '" + mapped + "'");
        }
    }

    /** 处理一行：filter → 映射/变换 → upsert 目标。返回 1（处理）或 0（被过滤）。 */
    private int applyRow(StorageEngine engine, Schema src, Schema tgt, Row srcRow) throws IOException {
        Object[] decoded = decodeRow(src, srcRow);
        if (filter != null && !filter.test(decoded)) {
            return 0;
        }
        Row tgtRow = buildTarget(src, tgt, decoded);
        if (engine.get(targetTable, tgtRow.pk()) == null) {
            engine.insert(targetTable, tgtRow);
        } else {
            engine.update(targetTable, tgtRow.pk(), tgtRow);
        }
        return 1;
    }

    private Object[] decodeRow(Schema src, Row row) {
        Object[] out = new Object[src.columnCount()];
        for (int i = 0; i < src.columnCount(); i++) {
            out[i] = Values.decode(src.column(i).type(), row.get(i), charset);
        }
        return out;
    }

    /** 按目标 schema 构建目标行：每目标列取 columnMap 源列 → 变换 → 编码。 */
    private Row buildTarget(Schema src, Schema tgt, Object[] decoded) {
        byte[][] vals = new byte[tgt.columnCount()][];
        for (int i = 0; i < tgt.columnCount(); i++) {
            String tCol = tgt.column(i).name();
            String sCol = columnMap.getOrDefault(tCol, tCol);
            int srcIdx = src.indexOf(sCol);
            Object v = srcIdx < 0 ? null : decoded[srcIdx];
            Function<Object[], Object> f = transforms.get(tCol);
            if (f != null) {
                v = f.apply(decoded);
            }
            vals[i] = Values.encode(tgt.column(i).type(), v, charset);
        }
        return new Row(new PK(vals[tgt.primaryKeyIndex()]), vals);
    }

    /** 源主键字节 → 目标主键字节（类型可能不同，解码后重编码）。 */
    private byte[] targetPkBytes(Schema src, Schema tgt, byte[] srcPkBytes) {
        Object v = Values.decode(src.column(src.primaryKeyIndex()).type(), srcPkBytes, charset);
        return Values.encode(tgt.column(tgt.primaryKeyIndex()).type(), v, charset);
    }

    private static Schema require(Schema s, String table) {
        if (s == null) {
            throw new IllegalArgumentException("no such table: " + table);
        }
        return s;
    }
}
