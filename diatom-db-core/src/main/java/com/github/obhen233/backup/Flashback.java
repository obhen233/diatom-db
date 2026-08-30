package com.github.obhen233.backup;

import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowCodec;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 表级闪回（P20）：反向解析 binlog，对目标点（含）之后发生的 DML 生成**补偿操作**，
 * 逆序执行把表恢复到目标点之前的状态（业务误操作回滚，非事务级 rollback）。
 * <p>
 * 补偿映射（反向于原操作）：INSERT→删除该主键、UPDATE→写回前像（undoValue）、
 * DELETE→重插前像。DDL 记录无法简单补偿 → 抛 {@link UnsupportedOperationException}
 * （表结构变更建议用 {@link Restore} PITR 恢复）。
 * <p>
 * 补偿经引擎公开 DML 执行，引擎自身的 WAL/AOF/binlog 同步记录（闪回是**日志化操作**，
 * 与 MySQL 一致）。因此**重复 flashback 会基于补偿后的变更再次补偿**——正确用法是
 * 闪回后重建全量备份基线。
 * <p>
 * 边界语义：{@code fromLsn}/{@code fromTs} 为**首个待撤销记录**（含）——撤销
 * {@code lsn >= fromLsn}（且 {@code commitTs >= fromTs}）的记录，对应
 * {@code FLASHBACK TABLE t TO BEFORE LSN n}（恢复到记录 n 之前的状态）。
 */
public final class Flashback {

    private Flashback() {
    }

    /**
     * 撤销 {@code table} 在边界点（含）之后的所有 DML，恢复该表到边界点之前。
     * 返回补偿的记录数；边界点之后含该表 DDL 记录时抛
     * {@link UnsupportedOperationException}（不做部分补偿）。
     */
    public static int flashbackTable(StorageEngine engine, BinlogManager binlog, String table,
                                     long fromLsn, long fromTs) throws IOException {
        if (binlog == null) {
            throw new IllegalStateException(
                    "engine " + engine.engineName() + " has no binlog; cannot flashback");
        }
        List<BinlogEntry> recs = binlog.readAll(); // 快照：本次闪回不重新读入补偿产生的记录
        List<BinlogEntry> undo = new ArrayList<>();
        for (BinlogEntry e : recs) {
            if (!e.table().equalsIgnoreCase(table)) {
                continue;
            }
            if (fromLsn > 0 && e.lsn() < fromLsn) {
                continue;
            }
            if (fromTs > 0 && e.commitTs() < fromTs) {
                continue;
            }
            undo.add(e);
        }
        // 逆序补偿（最新变更先撤销）
        for (int i = undo.size() - 1; i >= 0; i--) {
            compensate(engine, undo.get(i));
        }
        return undo.size();
    }

    private static void compensate(StorageEngine engine, BinlogEntry e) throws IOException {
        switch (e.type()) {
            case INSERT: {
                PK pk = new PK(e.key());
                if (engine.get(e.table(), pk) != null) {
                    engine.delete(e.table(), pk);
                }
                break;
            }
            case UPDATE: {
                engine.update(e.table(), new PK(e.key()), RowCodec.decodeRow(e.undoValue()));
                break;
            }
            case DELETE: {
                engine.insert(e.table(), RowCodec.decodeRow(e.undoValue()));
                break;
            }
            default:
                throw new UnsupportedOperationException(
                        "flashback cannot compensate DDL record: " + e.type());
        }
    }
}
