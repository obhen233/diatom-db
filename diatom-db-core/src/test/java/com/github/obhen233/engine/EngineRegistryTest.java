package com.github.obhen233.engine;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.engine.spi.EngineProvider;
import com.github.obhen233.type.DataType;
import com.github.obhen233.type.Schema;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * EngineRegistry 单测：按引擎名创建、未知引擎报错、运行时注册自定义引擎。
 */
public class EngineRegistryTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void testBuiltInRowMemRegistered() {
        assertTrue(EngineRegistry.isRegistered(RowMemoryEngine.ENGINE_NAME));
        assertTrue(EngineRegistry.engineNames().contains(RowMemoryEngine.ENGINE_NAME));
    }

    @Test
    public void testBuiltInRowDiskRegistered() {
        assertTrue(EngineRegistry.isRegistered(RowDiskEngine.ENGINE_NAME));
        assertTrue(EngineRegistry.engineNames().contains(RowDiskEngine.ENGINE_NAME));
    }

    @Test
    public void testCreateRowDiskByEngineName() throws IOException {
        Path dir = temp.newFolder("rowdisk").toPath();
        StorageEngine e = EngineRegistry.create(RowDiskEngine.ENGINE_NAME, EngineContext.of(dir));
        try {
            assertEquals("row_disk", e.engineName());
            Schema schema = new Schema("t", Arrays.asList(
                    new Schema.Column("id", DataType.BIGINT, false),
                    new Schema.Column("v", DataType.VARCHAR, true)), 0);
            e.createTable(schema);
            Row r = new Row(new PK(ByteUtil.longToBytes(1L)), 2);
            r.set(0, ByteUtil.longToBytes(1L));
            r.set(1, "x".getBytes(StandardCharsets.UTF_8));
            e.insert("t", r);
            Row got = e.get("t", new PK(ByteUtil.longToBytes(1L)));
            assertArrayEquals("x".getBytes(StandardCharsets.UTF_8), got.get(1));
        } finally {
            e.close();
        }
    }

    @Test
    public void testCreateRowMemByEngineName() throws IOException {
        Path dir = temp.newFolder("db").toPath();
        StorageEngine e = EngineRegistry.create("row_mem", EngineContext.of(dir));
        try {
            assertEquals("row_mem", e.engineName());
            Schema schema = new Schema("t", Arrays.asList(
                    new Schema.Column("id", DataType.BIGINT, false),
                    new Schema.Column("v", DataType.VARCHAR, true)), 0);
            e.createTable(schema);
            Row r = new Row(new PK(ByteUtil.longToBytes(1L)), 2);
            r.set(0, ByteUtil.longToBytes(1L));
            r.set(1, "x".getBytes(StandardCharsets.UTF_8));
            e.insert("t", r);
            Row got = e.get("t", new PK(ByteUtil.longToBytes(1L)));
            assertArrayEquals("x".getBytes(StandardCharsets.UTF_8), got.get(1));
        } finally {
            e.close();
        }
    }

    @Test
    public void testUnknownEngineThrows() throws IOException {
        try {
            EngineRegistry.create("nope", EngineContext.of(temp.newFolder("x").toPath()));
            fail("unknown engine should throw");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void testRuntimeRegisterCustomEngine() throws IOException {
        final String name = "custom_test";
        EngineRegistry.register(name, new StorageEngineFactory() {
            @Override
            public String engineName() {
                return name;
            }

            @Override
            public StorageEngine create() {
                return new StorageEngine() {
                    private boolean open;

                    @Override
                    public String engineName() {
                        return name;
                    }

                    @Override
                    public String ddl() {
                        return "noop";
                    }

                    @Override
                    public void open(EngineContext ctx) {
                        open = true;
                    }

                    @Override
                    public void close() {
                        open = false;
                    }

                    @Override
                    public void flush() {
                    }

                    @Override
                    public void checkpoint() {
                    }

                    @Override
                    public void restore() {
                    }

                    @Override
                    public void createTable(Schema schema) {
                    }

                    @Override
                    public void dropTable(String table) {
                    }

                    @Override
                    public void insert(String table, Row row) {
                    }

                    @Override
                    public void update(String table, PK pk, Row row) {
                    }

                    @Override
                    public void delete(String table, PK pk) {
                    }

                    @Override
                    public Row get(String table, PK pk) {
                        return null;
                    }

                    @Override
                    public Cursor scan(String table, Filter filter) {
                        return Cursor.empty();
                    }

                    @Override
                    public Cursor scan(String table, java.util.List<String> columns, Filter filter) {
                        return Cursor.empty();
                    }

                    @Override
                    public long currentVersion() {
                        return 0;
                    }

                    @Override
                    public void applyWal(com.github.obhen233.storage.wal.WalEntry entry) {
                    }

                    @Override
                    public long rowCount(String table) {
                        return 0;
                    }

                    @Override
                    public long dataSize(String table) {
                        return 0;
                    }
                };
            }
        });
        assertTrue(EngineRegistry.isRegistered(name));
        try {
            StorageEngine e = EngineRegistry.create(name, EngineContext.of(temp.newFolder("c").toPath()));
            assertEquals(name, e.engineName());
            e.close();
        } finally {
            // 清理，避免影响其他测试
            // 注册表为静态单例，此测试自定义名不会冲突
        }
    }

    @Test
    public void testRegisterRejectsNull() {
        try {
            EngineRegistry.register(null, null);
            fail("should reject null");
        } catch (IllegalArgumentException expected) {
        }
    }

    /** P33：provider / capability 查询；未注册返回 null / 抛异常。 */
    @Test
    public void testProviderAndCapability() {
        EngineProvider p = EngineRegistry.provider("row_disk");
        assertNotNull(p);
        assertEquals("row_disk", p.engineName());
        assertTrue(EngineRegistry.capability("row_disk").size() > 0);
        assertNull(EngineRegistry.provider("nope"));
        try {
            EngineRegistry.capability("nope");
            fail("unknown engine should throw");
        } catch (IllegalArgumentException expected) {
        }
        // register(name, factory) 兼容路径：能力为 NONE（自注册，避免跨测试顺序依赖）
        final String tmp = "provider_cap_test";
        EngineRegistry.register(tmp, new StorageEngineFactory() {
            @Override
            public String engineName() {
                return tmp;
            }

            @Override
            public StorageEngine create() {
                throw new UnsupportedOperationException("not used");
            }
        });
        assertNotNull(EngineRegistry.provider(tmp));
        assertEquals(0, EngineRegistry.capability(tmp).size());
    }
}
