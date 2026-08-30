package com.github.obhen233.sql;

import com.github.obhen233.sql.ast.CreateTableStmt;
import com.github.obhen233.sql.ast.EventStmt;
import com.github.obhen233.type.constraint.FkAction;
import com.github.obhen233.type.constraint.ForeignKeyDef;
import com.github.obhen233.type.constraint.PartitionDef;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P26 约束/分区/事件语法解析测试：表级与列级 UNIQUE、FOREIGN KEY（含 ON DELETE/ON UPDATE
 * 动作）、PARTITION BY（RANGE/LIST/HASH/KEY）、CREATE/DROP/ALTER EVENT。
 */
public class ParserConstraintTest {

    private static CreateTableStmt create(String sql) {
        return (CreateTableStmt) Parser.parse(sql);
    }

    @Test
    public void testTableLevelUnique() {
        CreateTableStmt s = create("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR, UNIQUE (email))");
        assertNotNull(s.uniqueKeys());
        assertEquals(Arrays.asList("email"), s.uniqueKeys().get(0));
    }

    @Test
    public void testTableLevelCompositeUnique() {
        CreateTableStmt s = create("CREATE TABLE t (id INT PRIMARY KEY, a VARCHAR, b VARCHAR, UNIQUE (a, b))");
        assertEquals(Arrays.asList("a", "b"), s.uniqueKeys().get(0));
    }

    @Test
    public void testColumnLevelUnique() {
        CreateTableStmt s = create("CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR UNIQUE)");
        assertTrue(s.columns().get(1).unique());
    }

    @Test
    public void testForeignKeyDefaultRestrict() {
        CreateTableStmt s = create("CREATE TABLE t (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id))");
        ForeignKeyDef fk = s.foreignKeys().get(0);
        assertEquals(Arrays.asList("pid"), fk.childColumns());
        assertEquals("parent", fk.refTable());
        assertEquals(Arrays.asList("id"), fk.refColumns());
        assertEquals(FkAction.RESTRICT, fk.onDelete());
        assertEquals(FkAction.RESTRICT, fk.onUpdate());
    }

    @Test
    public void testForeignKeyActions() {
        CreateTableStmt s = create("CREATE TABLE t (id INT PRIMARY KEY, pid INT, "
                + "FOREIGN KEY (pid) REFERENCES parent(id) ON DELETE CASCADE ON UPDATE SET NULL)");
        ForeignKeyDef fk = s.foreignKeys().get(0);
        assertEquals(FkAction.CASCADE, fk.onDelete());
        assertEquals(FkAction.SET_NULL, fk.onUpdate());
    }

    @Test
    public void testCompositeForeignKey() {
        CreateTableStmt s = create("CREATE TABLE t (id INT PRIMARY KEY, a VARCHAR, b VARCHAR, "
                + "FOREIGN KEY (a, b) REFERENCES p(x, y) ON DELETE SET NULL)");
        ForeignKeyDef fk = s.foreignKeys().get(0);
        assertEquals(Arrays.asList("a", "b"), fk.childColumns());
        assertEquals(Arrays.asList("x", "y"), fk.refColumns());
        assertEquals(FkAction.SET_NULL, fk.onDelete());
        assertEquals(FkAction.RESTRICT, fk.onUpdate());
    }

    @Test
    public void testPartitionByAllTypes() {
        assertEquals(PartitionDef.Type.HASH,
                create("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR) PARTITION BY HASH(id) PARTITIONS 4").partition().type());
        assertEquals(PartitionDef.Type.KEY,
                create("CREATE TABLE t (id INT PRIMARY KEY) PARTITION BY KEY(id) PARTITIONS 2").partition().type());
        assertEquals(PartitionDef.Type.RANGE,
                create("CREATE TABLE t (id INT PRIMARY KEY) PARTITION BY RANGE(id) PARTITIONS 8").partition().type());
        assertEquals(PartitionDef.Type.LIST,
                create("CREATE TABLE t (id INT PRIMARY KEY) PARTITION BY LIST(id) PARTITIONS 3").partition().type());
    }

    @Test
    public void testPartitionFields() {
        PartitionDef p = create("CREATE TABLE t (id INT PRIMARY KEY) PARTITION BY HASH(id) PARTITIONS 16").partition();
        assertEquals("id", p.column());
        assertEquals(16, p.count());
    }

    @Test
    public void testCreateEvent() {
        EventStmt e = (EventStmt) Parser.parse(
                "CREATE EVENT evt ON SCHEDULE EVERY 1 SECOND DO INSERT INTO t VALUES (1)");
        assertEquals(EventStmt.Action.CREATE, e.action());
        assertEquals("evt", e.name());
        assertEquals(1, e.every());
        assertEquals(EventStmt.Unit.SECOND, e.unit());
        assertTrue(e.enabled());
        assertTrue(e.body().contains("INSERT INTO t"));
    }

    @Test
    public void testCreateEventWeekHour() {
        EventStmt h = (EventStmt) Parser.parse(
                "CREATE EVENT e ON SCHEDULE EVERY 2 HOUR DO DELETE FROM t");
        assertEquals(2, h.every());
        assertEquals(EventStmt.Unit.HOUR, h.unit());
        assertEquals(2L * 3_600_000L, h.periodMillis());

        EventStmt w = (EventStmt) Parser.parse(
                "CREATE EVENT e2 ON SCHEDULE EVERY 1 WEEK DO DELETE FROM t");
        assertEquals(EventStmt.Unit.WEEK, w.unit());
        assertEquals(604_800_000L, w.periodMillis());
    }

    @Test
    public void testDropEvent() {
        EventStmt e = (EventStmt) Parser.parse("DROP EVENT evt");
        assertEquals(EventStmt.Action.DROP, e.action());
        assertEquals("evt", e.name());
    }

    @Test
    public void testAlterEventEnableDisable() {
        EventStmt en = (EventStmt) Parser.parse("ALTER EVENT evt ENABLE");
        assertEquals(EventStmt.Action.ALTER, en.action());
        assertTrue(en.enabled());
        EventStmt dis = (EventStmt) Parser.parse("ALTER EVENT evt DISABLE");
        assertEquals(EventStmt.Action.ALTER, dis.action());
        assertFalse(dis.enabled());
    }

    @Test
    public void testCombinedConstraintsToString() {
        String tree = Parser.parse(
                "CREATE TABLE t (id INT PRIMARY KEY, email VARCHAR UNIQUE, pid INT, "
                        + "FOREIGN KEY (pid) REFERENCES parent(id) ON DELETE CASCADE) "
                        + "PARTITION BY HASH(id) PARTITIONS 4").toString();
        assertTrue(tree.contains("UNIQUE"));
        assertTrue(tree.contains("FOREIGN KEY"));
        assertTrue(tree.contains("PARTITION BY HASH"));
    }
}
