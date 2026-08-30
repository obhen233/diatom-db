package com.github.obhen233.jdbc.dialect;

import java.sql.Types;

import org.hibernate.engine.jdbc.dialect.spi.DialectResolutionInfo;
import org.hibernate.engine.spi.RowSelection;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P32 方言单测：类型映射、IDENTITY/SEQUENCE 生成器、分页改写、Resolver 自动识别。
 * 纯 Hibernate Dialect SPI，不触数据库。
 */
public class DiatomDialectTest {

    private final DiatomDialect d = new DiatomDialect();

    @Test
    public void testTypeMapping() {
        assertEquals("BIGINT", d.getTypeName(Types.BIGINT));
        assertEquals("INT", d.getTypeName(Types.INTEGER));
        assertEquals("INT", d.getTypeName(Types.TINYINT));
        assertEquals("INT", d.getTypeName(Types.SMALLINT));
        assertEquals("INT", d.getTypeName(Types.BOOLEAN));
        assertEquals("DOUBLE", d.getTypeName(Types.DOUBLE));
        assertEquals("FLOAT", d.getTypeName(Types.FLOAT));
        // 带长度的 VARCHAR/VARBINARY
        assertEquals("VARCHAR(32)", d.getTypeName(Types.VARCHAR, 32L, 0, 0));
        assertEquals("VARBINARY(16)", d.getTypeName(Types.VARBINARY, 16L, 0, 0));
        // B9：diatom 无 DECIMAL/NUMERIC → DOUBLE；模板无 $p/$s 占位符，精度/小数位不追加后缀
        assertEquals("DOUBLE", d.getTypeName(Types.DECIMAL));
        assertEquals("DOUBLE", d.getTypeName(Types.NUMERIC));
        assertEquals("DOUBLE", d.getTypeName(Types.DECIMAL, 12L, 2, 2));
        assertEquals("DOUBLE", d.getTypeName(Types.NUMERIC, 12L, 2, 2));
        // B9：无日期/时间类型 → VARCHAR($l) 承接长度
        assertEquals("VARCHAR(20)", d.getTypeName(Types.DATE, 20L, 0, 0));
        assertEquals("VARCHAR(20)", d.getTypeName(Types.TIME, 20L, 0, 0));
        assertEquals("VARCHAR(20)", d.getTypeName(Types.TIMESTAMP, 20L, 0, 0));
    }

    @Test
    public void testIdentityColumns() {
        assertTrue(d.getIdentityColumnSupport().supportsIdentityColumns());
        assertFalse(d.getIdentityColumnSupport().supportsInsertSelectIdentity());
        assertEquals("AUTO_INCREMENT",
                d.getIdentityColumnSupport().getIdentityColumnString(Types.BIGINT));
        assertEquals("SELECT LAST_INSERT_ID()",
                d.getIdentityColumnSupport().getIdentitySelectString("users", "id", Types.BIGINT));
    }

    @Test
    public void testSequences() {
        assertTrue(d.supportsSequences());
        assertEquals("SELECT NEXT VALUE FOR test_seq", d.getSequenceNextValString("test_seq"));
        assertEquals("SELECT NEXT VALUE FOR test_seq", d.getSelectSequenceNextValString("test_seq"));
    }

    @Test
    public void testLimit() {
        assertTrue(d.supportsLimit());
        assertTrue(d.supportsLimitOffset());
        // 旧路径（LegacyLimitHandler）：offset=行偏移、limit=行数 → LIMIT limit OFFSET offset（#22）
        assertEquals("SELECT * FROM t LIMIT 10 OFFSET 20", d.getLimitString("SELECT * FROM t", 20, 10));
        // 主路径（LimitHandler）：Hibernate firstRow=行偏移 → LIMIT maxRows OFFSET firstRow
        assertEquals("SELECT * FROM t LIMIT 3 OFFSET 5",
                d.getLimitHandler().processSql("SELECT * FROM t", rowSelection(5, 3)));
        // 无 offset：OFFSET 0 省略
        assertEquals("SELECT * FROM t LIMIT 3",
                d.getLimitHandler().processSql("SELECT * FROM t", rowSelection(0, 3)));
        // 尾部分号剥离，LIMIT 子句不被分号隔断（firstRow=1,size=2）
        assertEquals("SELECT * FROM t LIMIT 2 OFFSET 1",
                d.getLimitHandler().processSql("SELECT * FROM t;", rowSelection(1, 2)));
        // 非对齐偏移（setFirstResult(4),setMaxResults(2)）精确保留行偏移
        assertEquals("SELECT * FROM t LIMIT 2 OFFSET 4",
                d.getLimitHandler().processSql("SELECT * FROM t", rowSelection(4, 2)));
        // 未请求分页 → 原样返回
        assertEquals("SELECT * FROM t", d.getLimitHandler().processSql("SELECT * FROM t", (RowSelection) null));
        RowSelection noMax = new RowSelection();
        assertEquals("SELECT * FROM t", d.getLimitHandler().processSql("SELECT * FROM t", noMax));
    }

    @Test
    public void testResolver() {
        DiatomDialectResolver r = new DiatomDialectResolver();
        assertNotNull("DiatomDB 命中", r.resolveDialect(fakeInfo("DiatomDB")));
        assertNotNull("小写命中", r.resolveDialect(fakeInfo("diatom")));
        assertNull("其它产品名不命中", r.resolveDialect(fakeInfo("MySQL")));
        assertNull("null 信息", r.resolveDialect(null));
        assertNull("null 产品名", r.resolveDialect(fakeInfo(null)));
    }

    private static RowSelection rowSelection(int first, int max) {
        RowSelection rs = new RowSelection();
        rs.setFirstRow(first);
        rs.setMaxRows(max);
        return rs;
    }

    private static DialectResolutionInfo fakeInfo(String name) {
        return new DialectResolutionInfo() {
            @Override
            public String getDatabaseName() {
                return name;
            }

            @Override
            public int getDatabaseMajorVersion() {
                return 0;
            }

            @Override
            public int getDatabaseMinorVersion() {
                return 0;
            }

            @Override
            public String getDriverName() {
                return "DiatomDriver";
            }

            @Override
            public int getDriverMajorVersion() {
                return 0;
            }

            @Override
            public int getDriverMinorVersion() {
                return 1;
            }
        };
    }
}
