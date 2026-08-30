package com.github.obhen233.sync;

import com.github.obhen233.backup.BinlogEntry;
import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.Cursor;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.engine.row.RowCodec;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P18 共享幂等重放应用器：at-least-once 重放收敛 / 删已删 pk no-op /
 * DDL create-drop-truncate / ALTER 跳过。
 */
public class ReplayApplierTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static RowDiskEngine rowDisk(Path dir) throws IOException {
        RowDiskEngine e = (RowDiskEngine) RowDiskEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    private static Schema users() {
        return new Schema("users", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }

    private static Row user(long id, String name, int age) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name.getBytes(StandardCharsets.UTF_8));
        r.set(2, ByteUtil.intToBytes(age));
        return r;
    }

    private static byte[] rowBytes(Row r) {
        return RowCodec.encodeRow(r);
    }

    private static long count(RowDiskEngine target, String table) {
        long n = 0;
        try (Cursor c = target.scan(table, null)) {
            while (c.next()) {
                n++;
            }
        }
        return n;
    }

    /** 幂等重放：同一批记录重放两次收敛到同一最终状态，且无重复主键错误。 */
    @Test
    public void testIdempotentReplay() throws Exception {
        Path dir = temp.newFolder("ra").toPath();
        RowDiskEngine target = rowDisk(dir);
        try {
            List<BinlogEntry> entries = new ArrayList<>();
            entries.add(BinlogEntry.createTable(1, 1, "users",
                    RowCodec.encodeSchema(users()), null));
            entries.add(BinlogEntry.insert(2, 1, "users", ByteUtil.longToBytes(1L), rowBytes(user(1, "alice", 30))));
            entries.add(BinlogEntry.update(3, 1, "users", ByteUtil.longToBytes(1L),
                    rowBytes(user(1, "alice", 31)), rowBytes(user(1, "alice", 30))));
            entries.add(BinlogEntry.insert(4, 1, "users", ByteUtil.longToBytes(2L), rowBytes(user(2, "bob", 40))));

            ReplayApplier.apply(target, entries);
            assertEquals(2, count(target, "users"));

            // 同一批重放（at-least-once）：收敛无重复、无异常
            ReplayApplier.apply(target, entries);
            assertEquals(2, count(target, "users"));
        } finally {
            target.close();
        }
    }

    /** 删已删 pk no-op：DELETE 不存在的 pk 不报错。 */
    @Test
    public void testDeleteMissingPkNoOp() throws Exception {
        Path dir = temp.newFolder("ra").toPath();
        RowDiskEngine target = rowDisk(dir);
        try {
            ReplayApplier.apply(target, java.util.Collections.singletonList(
                    BinlogEntry.delete(1, 1, "users", ByteUtil.longToBytes(99L),
                            rowBytes(user(99, "ghost", 1)))));
            assertEquals("表未建时删除记录不报错、不建表", 0, count(target, "users"));
        } finally {
            target.close();
        }
    }

    /** DDL create/drop/truncate 重放。 */
    @Test
    public void testDdlReplay() throws Exception {
        Path dir = temp.newFolder("ra").toPath();
        RowDiskEngine target = rowDisk(dir);
        try {
            // create
            ReplayApplier.apply(target, java.util.Collections.singletonList(
                    BinlogEntry.createTable(1, 1, "users", RowCodec.encodeSchema(users()), null)));
            assertTrue(target.schema("users") != null);

            // truncate
            target.insert("users", user(1, "a", 20));
            ReplayApplier.apply(target, java.util.Collections.singletonList(
                    BinlogEntry.truncate(2, 1, "users")));
            assertEquals(0, count(target, "users"));
            assertTrue("truncate 保留表结构", target.schema("users") != null);

            // drop
            ReplayApplier.apply(target, java.util.Collections.singletonList(
                    BinlogEntry.dropTable(3, 1, "users")));
            assertNull(target.schema("users"));
        } finally {
            target.close();
        }
    }

    /** ALTER/RENAME/INDEX 记录跳过不报错。 */
    @Test
    public void testAlterSkipped() throws Exception {
        Path dir = temp.newFolder("ra").toPath();
        RowDiskEngine target = rowDisk(dir);
        try {
            List<BinlogEntry> entries = new ArrayList<>();
            entries.add(BinlogEntry.createTable(1, 1, "users", RowCodec.encodeSchema(users()), null));
            entries.add(BinlogEntry.alterTable(2, 1, "users",
                    RowCodec.encodeAlterOps(java.util.Collections.emptyList()),
                    RowCodec.encodeSchema(users()), RowCodec.encodeSchema(users())));
            entries.add(BinlogEntry.renameTable(3, 1, "users", "u2".getBytes(StandardCharsets.UTF_8)));
            entries.add(BinlogEntry.createIndex(4, 1, "users",
                    RowCodec.encodeIndexDef("ix_name", "name")));
            entries.add(BinlogEntry.dropIndex(5, 1, "users", "ix_name".getBytes(StandardCharsets.UTF_8)));
            entries.add(BinlogEntry.insert(6, 1, "users", ByteUtil.longToBytes(1L), rowBytes(user(1, "a", 20))));

            ReplayApplier.apply(target, entries);
            // ALTER/RENAME/INDEX 全部跳过，CREATE_TABLE + INSERT 生效
            assertEquals(1, count(target, "users"));
            assertEquals("users", target.schema("users").tableName());
        } finally {
            target.close();
        }
    }
}
