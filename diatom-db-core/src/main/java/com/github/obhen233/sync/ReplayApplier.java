package com.github.obhen233.sync;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.common.Log;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.type.Schema;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.List;

/**
 * 共享幂等重放应用器（P18 CDC 与 P19 主从复制复用）：把一批 {@link BinlogEntry} 按 LSN 序
 * 应用到目标引擎。
 * <p>
 * 幂等核心（at-least-once 重放安全）：
 * <ul>
 *   <li>{@code upsert} —— 先 {@code target.get(pk)} 判定：不存在走 {@code insert}、存在走
 *       {@code update}（row_disk/col_disk 对重复主键插入抛 "duplicate primary key"、对缺失
 *       主键更新/删除抛 "no such primary key"，任何幂等重放必须先判定）；</li>
 *   <li>{@code delete} —— 先 {@code get(pk)}，存在才删；</li>
 *   <li>{@code createTableIfAbsent} / {@code dropTableIfExists} —— 以 {@code target.schema}
 *       判定表存在性；</li>
 *   <li>ALTER/RENAME/CREATE_INDEX/DROP_INDEX —— 跳过 + 警告（schema 演进不复制，
 *       CDC 目标按源建表、复制数据行）。</li>
 * </ul>
 */
public final class ReplayApplier {

    private static final Logger LOG = Log.get(ReplayApplier.class);

    private ReplayApplier() {
    }

    /** 目标表不存在才建表（幂等）。 */
    public static void createTableIfAbsent(StorageEngine target, Schema schema) {
        if (target.schema(schema.tableName()) == null) {
            target.createTable(schema);
        }
    }

    /** 目标表存在才删表（幂等）。 */
    public static void dropTableIfExists(StorageEngine target, String table) {
        if (target.schema(table) != null) {
            target.dropTable(table);
        }
    }

    /** TRUNCATE（目标不支持时由引擎抛 UnsupportedOperationException，调用方决策）。 */
    public static void truncate(StorageEngine target, String table) {
        target.truncate(table);
    }

    /** 幂等 upsert：主键不存在插入、存在更新（at-least-once 重放安全）。 */
    public static void upsert(StorageEngine target, String table, Row row) throws IOException {
        if (target.get(table, row.pk()) == null) {
            target.insert(table, row);
        } else {
            target.update(table, row.pk(), row);
        }
    }

    /** 幂等删除：主键存在才删。 */
    public static void delete(StorageEngine target, String table, byte[] pkBytes) throws IOException {
        PK pk = new PK(pkBytes);
        if (target.get(table, pk) != null) {
            target.delete(table, pk);
        }
    }

    /**
     * 按 LSN 序应用一批 binlog 记录到目标引擎。
     * 目标表 schema 以 CREATE_TABLE 记录载荷为准（无该记录时数据记录不得先行）。
     */
    public static void apply(StorageEngine target, List<BinlogEntry> entries) throws IOException {
        for (BinlogEntry e : entries) {
            switch (e.type()) {
                case CREATE_TABLE:
                    Schema schema = RowCodec.decodeSchema(BinlogEntry.decodeSchemaFromCreateTable(e.value()));
                    createTableIfAbsent(target, schema);
                    break;
                case DROP_TABLE:
                    dropTableIfExists(target, e.table());
                    break;
                case TRUNCATE:
                    truncate(target, e.table());
                    break;
                case ALTER_TABLE:
                case RENAME_TABLE:
                case CREATE_INDEX:
                case DROP_INDEX:
                    LOG.warn("replay: skip {} for table {} (schema evolution not replicated)",
                            e.type(), e.table());
                    break;
                case INSERT:
                case UPDATE:
                    upsert(target, e.table(), RowCodec.decodeRow(e.value()));
                    break;
                case DELETE:
                    delete(target, e.table(), e.key());
                    break;
                default:
                    LOG.warn("replay: unknown binlog type {}", e.type());
                    break;
            }
        }
    }

    /** 全量拷贝（初始同步）：建表（幂等）后整表逐行 upsert。 */
    public static void copyTable(StorageEngine target, Schema schema, Cursor cursor) throws IOException {
        createTableIfAbsent(target, schema);
        try (Cursor c = cursor) {
            while (c.next()) {
                upsert(target, schema.tableName(), c.row());
            }
        }
    }
}
