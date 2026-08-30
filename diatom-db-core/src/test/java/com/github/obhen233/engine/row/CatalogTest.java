package com.github.obhen233.engine.row;

import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Catalog 单测：catalog.bin 写读回环、缺失返回空、损坏返回空（崩溃安全降级）。
 */
public class CatalogTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static Schema users() {
        return new Schema("users", Arrays.asList(
                new Schema.Column("id", DataType.BIGINT, false),
                new Schema.Column("name", DataType.VARCHAR, false),
                new Schema.Column("age", DataType.INT, true)), 0);
    }

    @Test
    public void testSaveLoadRoundTrip() throws Exception {
        Path dir = temp.newFolder("rt").toPath();
        List<IndexDef> idx = new ArrayList<>();
        idx.add(new IndexDef("ix_city", "city"));
        idx.add(new IndexDef("ix_age", "age"));
        Map<String, Catalog.TableDef> defs = new LinkedHashMap<>();
        defs.put("users", new Catalog.TableDef(users(), idx));
        defs.put("t2", new Catalog.TableDef(new Schema("t2", Arrays.asList(
                new Schema.Column("k", DataType.INT, false)), 0), new ArrayList<IndexDef>()));

        Catalog.save(dir, defs);
        assertTrue(Files.exists(Catalog.file(dir)));

        Map<String, Catalog.TableDef> loaded = Catalog.load(dir);
        assertEquals(2, loaded.size());

        Catalog.TableDef u = loaded.get("users");
        assertEquals("users", u.schema.tableName());
        assertEquals(3, u.schema.columnCount());
        assertEquals(0, u.schema.primaryKeyIndex());
        assertEquals(2, u.indexes.size());
        assertEquals("ix_city", u.indexes.get(0).name());
        assertEquals("city", u.indexes.get(0).column());
        assertEquals("ix_age", u.indexes.get(1).name());
        assertEquals("age", u.indexes.get(1).column());

        Catalog.TableDef t2 = loaded.get("t2");
        assertEquals("t2", t2.schema.tableName());
        assertTrue(t2.indexes.isEmpty());
    }

    @Test
    public void testLoadMissingReturnsEmpty() throws Exception {
        Map<String, Catalog.TableDef> defs = Catalog.load(temp.newFolder("missing").toPath());
        assertTrue(defs.isEmpty());
    }

    @Test
    public void testLoadCorruptReturnsEmpty() throws Exception {
        Path dir = temp.newFolder("corrupt").toPath();
        Files.write(Catalog.file(dir), "this is not a catalog".getBytes(StandardCharsets.UTF_8));
        assertTrue(Catalog.load(dir).isEmpty());
    }

    @Test
    public void testLoadTruncatedHeaderReturnsEmpty() throws Exception {
        Path dir = temp.newFolder("trunc").toPath();
        Files.write(Catalog.file(dir), new byte[]{0x44, 0x43, 0x41}); // 只有部分 magic
        assertTrue(Catalog.load(dir).isEmpty());
    }
}
