package com.github.obhen233.engine.row;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.PK;
import com.github.obhen233.engine.Row;
import com.github.obhen233.storage.wal.WalEntry;
import com.github.obhen233.type.CharsetCodec;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * RowCodec 编解码单测：行（含 NULL 字段）、日志记录、表结构 三组 round-trip。
 */
public class RowCodecTest {

    private static Row row(long id, String name, Integer age) {
        Row r = new Row(new PK(ByteUtil.longToBytes(id)), 3);
        r.set(0, ByteUtil.longToBytes(id));
        r.set(1, name == null ? null : name.getBytes(StandardCharsets.UTF_8));
        r.set(2, age == null ? null : ByteUtil.intToBytes(age));
        return r;
    }

    @Test
    public void testRowRoundTrip() {
        Row r = row(7L, "alice", 30);
        Row d = RowCodec.decodeRow(RowCodec.encodeRow(r));
        assertEquals(r.pk(), d.pk());
        assertEquals(3, d.size());
        assertArrayEquals(ByteUtil.longToBytes(7L), d.get(0));
        assertArrayEquals("alice".getBytes(StandardCharsets.UTF_8), d.get(1));
        assertArrayEquals(ByteUtil.intToBytes(30), d.get(2));
    }

    @Test
    public void testRowRoundTripWithNullFields() {
        Row r = row(9L, null, null);
        Row d = RowCodec.decodeRow(RowCodec.encodeRow(r));
        assertNull(d.get(1));
        assertNull(d.get(2));
        assertEquals(r.pk(), d.pk());
    }

    @Test
    public void testEmptyRow() {
        Row r = new Row(new PK(new byte[]{1}), 0);
        Row d = RowCodec.decodeRow(RowCodec.encodeRow(r));
        assertEquals(0, d.size());
        assertArrayEquals(new byte[]{1}, d.pk().bytes());
    }

    @Test
    public void testWalEntryInsertRoundTrip() {
        byte[] key = ByteUtil.longToBytes(1L);
        byte[] val = ByteUtil.intToBytes(99);
        WalEntry e = WalEntry.insert(12, "users", key, val);
        WalEntry d = RowCodec.decodeWalEntry(RowCodec.encodeWalEntry(e));
        assertEquals(WalEntry.Type.INSERT, d.type());
        assertEquals(12, d.lsn());
        assertEquals("users", d.table());
        assertArrayEquals(key, d.key());
        assertArrayEquals(val, d.value());
    }

    @Test
    public void testWalEntryDeleteRoundTrip() {
        WalEntry e = WalEntry.delete(13, "users", ByteUtil.longToBytes(1L));
        WalEntry d = RowCodec.decodeWalEntry(RowCodec.encodeWalEntry(e));
        assertEquals(WalEntry.Type.DELETE, d.type());
        assertNull(d.value());
        assertArrayEquals(ByteUtil.longToBytes(1L), d.key());
    }

    @Test
    public void testWalEntryCreateTableRoundTrip() {
        Schema s = schema("users");
        byte[] schemaBytes = RowCodec.encodeSchema(s);
        WalEntry e = WalEntry.createTable(1, "users", schemaBytes);
        WalEntry d = RowCodec.decodeWalEntry(RowCodec.encodeWalEntry(e));
        assertEquals(WalEntry.Type.CREATE_TABLE, d.type());
        assertArrayEquals(schemaBytes, d.value());
        Schema s2 = RowCodec.decodeSchema(d.value());
        assertEquals(s.tableName(), s2.tableName());
        assertEquals(s.primaryKeyIndex(), s2.primaryKeyIndex());
        assertEquals(s.columnCount(), s2.columnCount());
    }

    @Test
    public void testSchemaRoundTripWithTypesAndNullable() {
        Schema s = schema("users");
        Schema d = RowCodec.decodeSchema(RowCodec.encodeSchema(s));
        assertEquals("users", d.tableName());
        assertEquals(0, d.primaryKeyIndex());
        assertEquals(3, d.columnCount());
        assertEquals(DataType.BIGINT, d.column(0).type());
        assertEquals(DataType.VARCHAR, d.column(1).type());
        assertEquals("id", d.column(0).name());
        assertTrue(!d.column(1).nullable());
    }

    @Test
    public void testSchemaCharsetPreserved() {
        Schema.Column col = new Schema.Column("name", DataType.VARCHAR, false, java.nio.charset.Charset.forName("GBK"));
        Schema s = new Schema("t", Arrays.asList(
                new Schema.Column("id", DataType.INT, false), col), 0);
        Schema d = RowCodec.decodeSchema(RowCodec.encodeSchema(s));
        assertEquals("GBK", d.column(1).charset().name());
    }

    /** B10：声明长度（VARCHAR(n) 的 n）经 schema 编解码往返保留；未指定为 null。 */
    @Test
    public void testSchemaLengthRoundTrip() {
        Schema s = new Schema("t", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false, CharsetCodec.DEFAULT_CHARSET,
                        com.github.obhen233.type.collation.Collations.binary(CharsetCodec.DEFAULT_CHARSET), 50),
                new Schema.Column("note", DataType.VARCHAR, true)), 0);
        Schema d = RowCodec.decodeSchema(RowCodec.encodeSchema(s));
        assertNull(d.column(0).length()); // 定长类型未声明
        assertEquals(Integer.valueOf(50), d.column(1).length());
        assertNull(d.column(2).length()); // VARCHAR 未声明长度
    }

    private static Schema schema(String table) {
        return new Schema(table, Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }
}
