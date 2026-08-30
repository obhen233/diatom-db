package com.github.obhen233.type;

import org.junit.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SchemaTest {

    private static Schema userSchema() {
        return new Schema("users",
                Arrays.asList(
                        new Schema.Column("id", DataType.BIGINT, false),
                        new Schema.Column("name", DataType.VARCHAR, true),
                        new Schema.Column("age", DataType.INT, true)),
                0);
    }

    @Test
    public void testBasic() {
        Schema s = userSchema();
        assertEquals("users", s.tableName());
        assertEquals(3, s.columnCount());
        assertTrue(s.hasPrimaryKey());
        assertEquals(0, s.primaryKeyIndex());
        assertEquals("id", s.column(0).name());
        assertEquals(DataType.BIGINT, s.column(0).type());
    }

    @Test
    public void testIndexOfIgnoreCase() {
        Schema s = userSchema();
        assertEquals(0, s.indexOf("ID"));
        assertEquals(1, s.indexOf("NAME"));
        assertEquals(2, s.indexOf("Age"));
        assertEquals(-1, s.indexOf("missing"));
    }

    @Test
    public void testNoPrimaryKey() {
        Schema s = new Schema("t",
                Arrays.asList(new Schema.Column("a", DataType.INT)),
                -1);
        assertFalse(s.hasPrimaryKey());
    }

    @Test(expected = IllegalArgumentException.class)
    public void testEmptySchemaRejected() {
        new Schema("t", Arrays.<Schema.Column>asList(), -1);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testBadPkIndexRejected() {
        new Schema("t", Arrays.asList(new Schema.Column("a", DataType.INT)), 5);
    }

    @Test
    public void testColumnNullable() {
        Schema.Column c = new Schema.Column("email", DataType.VARCHAR, false);
        assertFalse(c.nullable());
        assertTrue(new Schema.Column("note", DataType.VARCHAR).nullable());
    }

    @Test
    public void testColumnCharsetDefaultsToUtf8() {
        Schema.Column c = new Schema.Column("name", DataType.VARCHAR);
        assertEquals(StandardCharsets.UTF_8, c.charset());
    }

    @Test
    public void testColumnCharsetCustom() {
        Charset gbk = Charset.forName("GBK");
        Schema.Column c = new Schema.Column("name", DataType.VARCHAR, true, gbk);
        assertEquals(gbk, c.charset());
        Schema s = new Schema("t", Arrays.asList(c), -1);
        assertEquals(gbk, s.column(0).charset());
    }
}
