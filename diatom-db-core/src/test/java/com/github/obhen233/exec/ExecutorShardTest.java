package com.github.obhen233.exec;

import com.github.obhen233.common.Config;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.shard.ShardedEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P18-B SQL 级分片测试：CREATE ... SHARD BY、跨分片 INSERT/点查/COUNT/ORDER BY 全局序、
 * UPDATE/DELETE、普通引擎拒绝 SHARD BY。
 */
public class ExecutorShardTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final int SHARDS = 4;

    private static class Holder implements AutoCloseable {
        final StorageEngine engine;
        final Executor ex;

        Holder(StorageEngine engine) {
            this.engine = engine;
            this.ex = new Executor(engine);
        }

        @Override
        public void close() throws Exception {
            engine.close();
        }
    }

    private static Holder sharded(Path dir) throws Exception {
        Config cfg = new Config();
        cfg.set(ShardedEngine.KEY_DEFAULT_SHARD_COUNT, SHARDS);
        ShardedEngine e = ShardedEngine.create(new EngineContext.Builder().dbPath(dir).config(cfg).build());
        return new Holder(e);
    }

    private static void seed(Holder h) {
        h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id)) SHARD BY id SHARDS 4");
        h.ex.execute("INSERT INTO users VALUES (1, 'Alice'), (2, 'Bob'), (3, 'Carol'), (4, 'Dave'), "
                + "(10, 'Eve'), (20, 'Frank'), (100, 'Grace'), (200, 'Heidi')");
    }

    private static List<Object> col(QueryResult r, int c) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            out.add(r.value(i, c));
        }
        return out;
    }

    private static void expectSqlError(Executor ex, String sql, String msgPart) {
        try {
            ex.execute(sql);
            fail("expected SqlExecException for: " + sql);
        } catch (SqlExecException e) {
            assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                    e.getMessage().contains(msgPart));
        }
    }

    /** SQL 级 SHARD BY 建表 + 分片登记。 */
    @Test
    public void testCreateShardedTableSql() throws Exception {
        try (Holder h = sharded(temp.newFolder("sql").toPath())) {
            h.ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id)) SHARD BY id SHARDS 4");
            QueryResult r = h.ex.execute("SELECT COUNT(*) FROM users");
            assertEquals(0L, r.value(0, 0));
            assertTrue(((ShardedEngine) h.engine).catalog().isSharded("users"));
        }
    }

    /** 跨分片 INSERT：全部分片合计可见。 */
    @Test
    public void testInsertAcrossShards() throws Exception {
        try (Holder h = sharded(temp.newFolder("insert").toPath())) {
            seed(h);
            QueryResult r = h.ex.execute("SELECT COUNT(*) FROM users");
            assertEquals(8L, r.value(0, 0));
        }
    }

    /** WHERE pk= 点查经路由落到单分片。 */
    @Test
    public void testPointQueryByPk() throws Exception {
        try (Holder h = sharded(temp.newFolder("point").toPath())) {
            seed(h);
            QueryResult r = h.ex.execute("SELECT name FROM users WHERE id = 3");
            assertEquals(1, r.rowCount());
            assertEquals("Carol", r.value(0, 0));
        }
    }

    /** COUNT 聚合跨分片正确。 */
    @Test
    public void testCountAggregate() throws Exception {
        try (Holder h = sharded(temp.newFolder("count").toPath())) {
            seed(h);
            QueryResult r = h.ex.execute("SELECT COUNT(*) FROM users WHERE id > 5");
            assertEquals(4L, r.value(0, 0));
        }
    }

    /** ORDER BY 全局序：跨分片排序正确。 */
    @Test
    public void testOrderByGlobalOrder() throws Exception {
        try (Holder h = sharded(temp.newFolder("orderby").toPath())) {
            seed(h);
            QueryResult r = h.ex.execute("SELECT id FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 10L, 20L, 100L, 200L), col(r, 0));
            // 降序
            QueryResult desc = h.ex.execute("SELECT id FROM users ORDER BY id DESC");
            assertEquals(Arrays.asList(200L, 100L, 20L, 10L, 4L, 3L, 2L, 1L), col(desc, 0));
        }
    }

    /** UPDATE/DELETE 按主键路由到对应分片并生效。 */
    @Test
    public void testUpdateDelete() throws Exception {
        try (Holder h = sharded(temp.newFolder("dml").toPath())) {
            seed(h);
            QueryResult upd = h.ex.execute("UPDATE users SET name = 'Bobby' WHERE id = 2");
            assertEquals(1, upd.affectedRows());
            QueryResult r = h.ex.execute("SELECT name FROM users WHERE id = 2");
            assertEquals("Bobby", r.value(0, 0));
            // 未命中行不影响
            QueryResult upd0 = h.ex.execute("UPDATE users SET name = 'x' WHERE id = 999");
            assertEquals(0, upd0.affectedRows());

            QueryResult del = h.ex.execute("DELETE FROM users WHERE id = 1");
            assertEquals(1, del.affectedRows());
            assertEquals(0, h.ex.execute("SELECT id FROM users WHERE id = 1").rowCount());
            assertEquals(7L, h.ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
        }
    }

    /** 普通引擎（非 sharded）拒绝 SHARD BY。 */
    @Test
    public void testPlainEngineRejectsShardBy() throws Exception {
        Path dir = temp.newFolder("plain").toPath();
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        try (Holder h = new Holder(e)) {
            expectSqlError(h.ex,
                    "CREATE TABLE t (id INT PRIMARY KEY) SHARD BY id SHARDS 4",
                    "SHARD BY requires a sharded engine");
        }
    }

    /** 分片数 <2（SHARDS 1）在 SQL 层被拒绝。 */
    @Test
    public void testShardsLessThanTwoRejected() throws Exception {
        try (Holder h = sharded(temp.newFolder("low").toPath())) {
            expectSqlError(h.ex,
                    "CREATE TABLE t (id INT PRIMARY KEY) SHARD BY id SHARDS 1",
                    "SHARDS must be >= 2");
        }
    }
}
