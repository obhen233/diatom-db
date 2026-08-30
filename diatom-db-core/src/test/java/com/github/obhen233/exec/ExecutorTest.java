package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P8 执行器集成测试：对 row_mem 与 row_disk 两个引擎运行同一套 SQL 用例。
 * <p>
 * 覆盖：建表/插入/查询、WHERE（三值逻辑）、投影与算术、ORDER BY（含别名/降序）、
 * DISTINCT、PAGE/SIZE 分页（含负数页码）、聚合、标量函数、交叉/等值(NLJ)/Hash 连接、
 * 主键点查优化、UPDATE（含主键变更）、DELETE、NOT NULL/主键校验、重启持久化。
 */
public class ExecutorTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    /** 单用例体：在给定执行器上运行 SQL 并断言。 */
    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    /** 对两个引擎各跑一遍用例（每个引擎独立临时目录）。 */
    private void both(SqlCase body) throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            StorageEngine e = newEngine(disk, temp.newFolder().toPath());
            try {
                body.run(new Executor(e));
            } finally {
                e.close();
            }
        }
    }

    private static StorageEngine newEngine(boolean disk, Path dir) throws Exception {
        StorageEngine e = disk ? RowDiskEngine.factory().create() : RowMemoryEngine.factory().create();
        e.open(EngineContext.of(dir));
        return e;
    }

    /** 建 users 表并插入 4 行固定数据。 */
    private static void seedUsers(Executor ex) {
        ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO users VALUES (1, 'Alice', 30), (2, 'Bob', 25), (3, 'Carol', 35), (4, 'Dave', 25)");
    }

    /** 收集第 c 列（0 起始）的全部值。 */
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
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    // ==================== 基础 CRUD ====================

    @Test
    public void testCreateInsertSelect() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, name FROM users ORDER BY id");
            assertEquals(Arrays.asList("id", "name"), r.columns());
            assertEquals(4, r.rowCount());
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 0));
            assertEquals(Arrays.asList("Alice", "Bob", "Carol", "Dave"), col(r, 1));
        });
    }

    @Test
    public void testSelectStar() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT * FROM users ORDER BY id");
            assertEquals(4, r.rowCount());
            assertEquals(3, r.columns().size());
            assertEquals(1L, r.value(0, 0));
            assertEquals("Alice", r.value(0, 1));
            assertEquals(30L, r.value(0, 2));
        });
    }

    @Test
    public void testInsertAffectedAndDmlMessage() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult ins = ex.execute("INSERT INTO users VALUES (5, 'Eve', 40)");
            assertEquals(1, ins.affectedRows());
            QueryResult upd = ex.execute("UPDATE users SET age = 41 WHERE id = 5");
            assertEquals(1, upd.affectedRows());
            QueryResult del = ex.execute("DELETE FROM users WHERE id = 5");
            assertEquals(1, del.affectedRows());
        });
    }

    @Test
    public void testInsertColumnMapping() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (a BIGINT NOT NULL, b VARCHAR NOT NULL, c INT, PRIMARY KEY (a))");
            ex.execute("INSERT INTO t (b, a, c) VALUES ('x', 7, 100)");
            QueryResult r = ex.execute("SELECT a, b, c FROM t");
            assertEquals(1, r.rowCount());
            assertEquals(7L, r.value(0, 0));
            assertEquals("x", r.value(0, 1));
            assertEquals(100L, r.value(0, 2));
        });
    }

    // ==================== WHERE / 三值逻辑 ====================

    @Test
    public void testWhereComparison() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(Arrays.asList(1L, 3L), col(ex.execute("SELECT id FROM users WHERE age > 25 ORDER BY id"), 0));
            assertEquals(Arrays.asList(1L, 3L), col(ex.execute("SELECT id FROM users WHERE age >= 30 ORDER BY id"), 0));
            assertEquals(Arrays.asList(2L, 4L), col(ex.execute("SELECT id FROM users WHERE age < 30 ORDER BY id"), 0));
            assertEquals(Arrays.asList(2L), col(ex.execute("SELECT id FROM users WHERE age = 25 AND name = 'Bob' ORDER BY id"), 0));
            assertEquals(Arrays.asList(1L, 2L, 4L), col(ex.execute("SELECT id FROM users WHERE age != 35 ORDER BY id"), 0));
        });
    }

    @Test
    public void testWhereAndOrNot() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(Arrays.asList(1L, 2L, 4L),
                    col(ex.execute("SELECT id FROM users WHERE age >= 25 AND age < 35 ORDER BY id"), 0));
            assertEquals(Arrays.asList(2L, 4L),
                    col(ex.execute("SELECT id FROM users WHERE name = 'Bob' OR name = 'Dave' ORDER BY id"), 0));
            assertEquals(Arrays.asList(1L, 3L),
                    col(ex.execute("SELECT id FROM users WHERE NOT (age = 25) ORDER BY id"), 0));
        });
    }

    @Test
    public void testWhereNoMatch() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id FROM users WHERE age > 100");
            assertEquals(0, r.rowCount());
        });
    }

    // ==================== 投影 / 算术 ====================

    @Test
    public void testProjectionArithmetic() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, age + 1 AS a, age * 2 AS m, age - 5 AS s FROM users WHERE id = 1");
            assertEquals(1, r.rowCount());
            assertEquals(1L, r.value(0, 0));
            assertEquals(31L, r.value(0, 1));
            assertEquals(60L, r.value(0, 2));
            assertEquals(25L, r.value(0, 3));
        });
    }

    @Test
    public void testDivision() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age / 2 AS h FROM users WHERE id = 1");
            assertEquals(15.0, r.value(0, 0));
        });
    }

    @Test
    public void testProjectionAlias() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT name AS n FROM users WHERE id = 2");
            assertEquals(Arrays.asList("n"), r.columns());
            assertEquals("Bob", r.value(0, 0));
        });
    }

    // ==================== ORDER BY ====================

    @Test
    public void testOrderBy() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(Arrays.asList(2L, 4L, 1L, 3L),
                    col(ex.execute("SELECT id FROM users ORDER BY age, id"), 0));
            assertEquals(Arrays.asList(3L, 1L, 2L, 4L),
                    col(ex.execute("SELECT id FROM users ORDER BY age DESC, id"), 0));
            assertEquals(Arrays.asList(4L, 3L, 2L, 1L),
                    col(ex.execute("SELECT id FROM users ORDER BY id DESC"), 0));
        });
    }

    @Test
    public void testOrderByAlias() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age AS a FROM users ORDER BY a DESC");
            assertEquals(Arrays.asList(35L, 30L, 25L, 25L), col(r, 0));
        });
    }

    // ==================== DISTINCT ====================

    @Test
    public void testDistinct() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT DISTINCT age FROM users ORDER BY age");
            assertEquals(Arrays.asList(25L, 30L, 35L), col(r, 0));
        });
    }

    // ==================== 分页 ====================

    @Test
    public void testPagination() throws Exception {
        both(ex -> {
            seedUsers(ex);
            List<Object> all = Arrays.asList(1L, 2L, 3L, 4L);
            assertEquals(Arrays.asList(1L, 2L), col(ex.execute("SELECT id FROM users ORDER BY id PAGE 0 SIZE 2"), 0));
            assertEquals(Arrays.asList(3L, 4L), col(ex.execute("SELECT id FROM users ORDER BY id PAGE 1 SIZE 2"), 0));
            assertEquals(Arrays.asList(1L, 2L), col(ex.execute("SELECT id FROM users ORDER BY id SIZE 2"), 0));
            // 超出范围返回空
            assertEquals(Arrays.asList(), col(ex.execute("SELECT id FROM users ORDER BY id PAGE 5 SIZE 2"), 0));
            // 不分页返回全部
            assertEquals(all, col(ex.execute("SELECT id FROM users ORDER BY id"), 0));
        });
    }

    @Test
    public void testPaginationFromEnd() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // 4 行，每页 2（整除）：倒数第 1 页 = 第 1 页（0 起始），倒数第 2 页 = 第 0 页
            assertEquals(Arrays.asList(3L, 4L), col(ex.execute("SELECT id FROM users ORDER BY id PAGE -1 SIZE 2"), 0));
            assertEquals(Arrays.asList(1L, 2L), col(ex.execute("SELECT id FROM users ORDER BY id PAGE -2 SIZE 2"), 0));
        });
    }

    @Test
    public void testPaginationFromEndRuntPage() throws Exception {
        both(ex -> {
            seedUsers(ex);
            ex.execute("INSERT INTO users VALUES (5, 'Eve', 28)");
            // 5 行，每页 2（有余数）：从后向前对齐页尾，余数页在前
            assertEquals(Arrays.asList(4L, 5L), col(ex.execute("SELECT id FROM users ORDER BY id PAGE -1 SIZE 2"), 0));
            assertEquals(Arrays.asList(2L, 3L), col(ex.execute("SELECT id FROM users ORDER by id PAGE -2 SIZE 2"), 0));
            assertEquals(Arrays.asList(1L), col(ex.execute("SELECT id FROM users ORDER BY id PAGE -3 SIZE 2"), 0));
            // 页码超出 → 空
            assertEquals(Arrays.asList(), col(ex.execute("SELECT id FROM users ORDER BY id PAGE -4 SIZE 2"), 0));
        });
    }

    /** P2：分页只保留目标窗口（不物化全量）后切片结果仍正确——大表深页 + 从后向前滚动窗口。 */
    @Test
    public void testPaginationWindowed() throws Exception {
        both(ex -> {
            seedUsers(ex);
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            for (long i = 1; i <= 25; i++) {
                ex.execute("INSERT INTO t VALUES (" + i + ")");
            }
            // 正向页：跨页边界
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L),
                    col(ex.execute("SELECT id FROM t ORDER BY id PAGE 0 SIZE 10"), 0));
            assertEquals(Arrays.asList(11L, 12L, 13L, 14L, 15L, 16L, 17L, 18L, 19L, 20L),
                    col(ex.execute("SELECT id FROM t ORDER BY id PAGE 1 SIZE 10"), 0));
            assertEquals(Arrays.asList(21L, 22L, 23L, 24L, 25L),
                    col(ex.execute("SELECT id FROM t ORDER BY id PAGE 2 SIZE 10"), 0));
            // 从后向前：滚动窗口路径（keep=10/20/30）
            assertEquals(Arrays.asList(16L, 17L, 18L, 19L, 20L, 21L, 22L, 23L, 24L, 25L),
                    col(ex.execute("SELECT id FROM t ORDER BY id PAGE -1 SIZE 10"), 0));
            assertEquals(Arrays.asList(6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L, 15L),
                    col(ex.execute("SELECT id FROM t ORDER BY id PAGE -2 SIZE 10"), 0));
            // DISTINCT 须全量去重后再分页（不走窗口裁剪），结果仍正确
            assertEquals(Arrays.asList(25L, 30L, 35L),
                    col(ex.execute("SELECT DISTINCT age FROM users ORDER BY age PAGE 0 SIZE 10"), 0));
        });
    }

    /** #22：LIMIT/OFFSET 行偏移语义（非页号分页）——LIMIT n / LIMIT n OFFSET m / MySQL LIMIT m, n。 */
    @Test
    public void testLimitOffset() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // LIMIT n：前 n 行
            assertEquals(Arrays.asList(1L, 2L), col(ex.execute("SELECT id FROM users ORDER BY id LIMIT 2"), 0));
            // LIMIT n OFFSET m：跳过前 m 行取 n 行（m 是行偏移，非页号）
            assertEquals(Arrays.asList(3L, 4L), col(ex.execute("SELECT id FROM users ORDER BY id LIMIT 2 OFFSET 2"), 0));
            // 非对齐偏移：从第 1 行（0 起始）取 2 行
            assertEquals(Arrays.asList(2L, 3L), col(ex.execute("SELECT id FROM users ORDER BY id LIMIT 2 OFFSET 1"), 0));
            // MySQL LIMIT m, n：m=行偏移、n=页大小（跳过 1 行取 3 行）
            assertEquals(Arrays.asList(2L, 3L, 4L), col(ex.execute("SELECT id FROM users ORDER BY id LIMIT 1, 3"), 0));
            // OFFSET 超出总行数 → 空
            assertEquals(Arrays.asList(), col(ex.execute("SELECT id FROM users ORDER BY id LIMIT 2 OFFSET 100"), 0));
            // 不带 ORDER BY 的 LIMIT 等价（row_mem 无序，只验行数）
            assertEquals(2, ex.execute("SELECT id FROM users LIMIT 2").rowCount());
        });
    }

    /** #60：SIZE 0 / LIMIT 0 合法，返回空结果（此前 SIZE/LIMIT 0 被解析器拒绝）。 */
    @Test
    public void testZeroSizeReturnsEmpty() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(0, ex.execute("SELECT id FROM users PAGE 0 SIZE 0").rowCount());
            assertEquals(0, ex.execute("SELECT id FROM users SIZE 0").rowCount());
            assertEquals(0, ex.execute("SELECT id FROM users LIMIT 0").rowCount());
            assertEquals(0, ex.execute("SELECT id FROM users LIMIT 0 OFFSET 1").rowCount());
            // LIMIT 0, 5（MySQL 双参形式，m=行偏移 0）：取前 5 行不受 0 偏移影响（users 仅 4 行 → 全取）
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L),
                    col(ex.execute("SELECT id FROM users ORDER BY id LIMIT 0, 5"), 0));
            // 非分页查询不受影响
            assertEquals(4, ex.execute("SELECT id FROM users").rowCount());
        });
    }

    // ==================== 聚合 ====================

    @Test
    public void testAggregate() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(4L, ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
            assertEquals(4L, ex.execute("SELECT COUNT(age) FROM users").value(0, 0));
            assertEquals(115L, ex.execute("SELECT SUM(age) FROM users").value(0, 0));
            assertEquals(28.75, ex.execute("SELECT AVG(age) FROM users").value(0, 0));
            assertEquals(25L, ex.execute("SELECT MIN(age) FROM users").value(0, 0));
            assertEquals(35L, ex.execute("SELECT MAX(age) FROM users").value(0, 0));
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM users WHERE age > 25").value(0, 0));
        });
    }

    @Test
    public void testAggregateMultipleItems() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT COUNT(*) AS cnt, SUM(age) AS total, MAX(name) AS top FROM users");
            assertEquals(1, r.rowCount());
            assertEquals(4L, r.value(0, 0));
            assertEquals(115L, r.value(0, 1));
            assertEquals("Dave", r.value(0, 2));
        });
    }

    @Test
    public void testAggregateConstant() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT COUNT(*), 'tag' AS k FROM users");
            assertEquals(4L, r.value(0, 0));
            assertEquals("tag", r.value(0, 1));
        });
    }

    @Test
    public void testAggregateEmptyTable() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, PRIMARY KEY (id))");
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertNull(ex.execute("SELECT AVG(id) FROM t").value(0, 0));
        });
    }

    @Test
    public void testAggregateError() throws Exception {
        both(ex -> {
            seedUsers(ex);
            expectSqlError(ex, "SELECT id, COUNT(*) FROM users", "must appear in an aggregate function");
        });
    }

    // #24 B6：嵌套聚合——聚合嵌在算术/标量函数内也能识别（旧代码只认顶层 FuncCallExpr → "unknown function"）
    @Test
    public void testAggregateNestedExpression() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(5L, ex.execute("SELECT 1 + COUNT(*) FROM users").value(0, 0));
            assertEquals(1L, ex.execute("SELECT COUNT(*) - 3 FROM users").value(0, 0));
            assertEquals(230L, ex.execute("SELECT SUM(age) * 2 FROM users").value(0, 0));
            assertEquals(4.0, ex.execute("SELECT COUNT(*) * 1.0 FROM users").value(0, 0));
            assertEquals(5L, ex.execute("SELECT ABS(COUNT(*)) + 1 FROM users").value(0, 0));
            // 聚合外裸列仍报错
            expectSqlError(ex, "SELECT id + COUNT(*) FROM users", "must appear in an aggregate function");
        });
    }

    // #27 B4+B15：聚合健壮性——空表 SUM=NULL、全 NULL SUM=NULL、非数值干净报错、long 溢出报错
    @Test
    public void testAggregateSumRobustness() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // B4：空表 SUM → NULL（对齐 MySQL；COUNT 仍为 0）
            ex.execute("CREATE TABLE e (id BIGINT NOT NULL, PRIMARY KEY (id))");
            assertNull(ex.execute("SELECT SUM(id) FROM e").value(0, 0));
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM e").value(0, 0));
            // B4：表有行但列全 NULL → SUM 仍为 NULL
            ex.execute("CREATE TABLE n (id BIGINT NOT NULL, v BIGINT, PRIMARY KEY (id))");
            ex.execute("INSERT INTO n VALUES (1, NULL), (2, NULL)");
            assertNull(ex.execute("SELECT SUM(v) FROM n").value(0, 0));
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM n").value(0, 0));
            // B4：嵌套聚合中空表 SUM → 外层表达式得 NULL（SUM(x)+1 = NULL+1 = NULL）
            assertNull(ex.execute("SELECT SUM(id) + 1 FROM e").value(0, 0));
            // B15：SUM(VARCHAR 列) → 干净 SqlExecException，非裸 ClassCastException
            expectSqlError(ex, "SELECT SUM(name) FROM users", "invalid operand for SUM");
            // B15：长整型累加溢出 → 干净 SqlExecException，非静默回绕
            ex.execute("CREATE TABLE o (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ex.execute("INSERT INTO o VALUES (9223372036854775807), (1)");
            expectSqlError(ex, "SELECT SUM(id) FROM o", "SUM overflow");
            // B15：SUM(Boolean 字面量) → 归一化 0/1
            assertEquals(2L, ex.execute("SELECT SUM(age > 25) FROM users").value(0, 0));
        });
    }

    // ==================== 标量函数 ====================

    @Test
    public void testScalarFunctions() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(5L, ex.execute("SELECT LENGTH(name) FROM users WHERE id = 1").value(0, 0));
            assertEquals("ALICE", ex.execute("SELECT UPPER(name) FROM users WHERE id = 1").value(0, 0));
            assertEquals("alice", ex.execute("SELECT LOWER(name) FROM users WHERE id = 1").value(0, 0));
            assertEquals("Alice!", ex.execute("SELECT CONCAT(name, '!') FROM users WHERE id = 1").value(0, 0));
            assertEquals("Alice", ex.execute("SELECT COALESCE(name, 'none') FROM users WHERE id = 1").value(0, 0));
            assertEquals(10L, ex.execute("SELECT ABS(age - 40) FROM users WHERE id = 1").value(0, 0));
            // 未知函数报错
            expectSqlError(ex, "SELECT NOPE(name) FROM users WHERE id = 1", "unknown function");
        });
    }

    // ==================== 连接 ====================

    private static void seedJoinTables(Executor ex) {
        ex.execute("CREATE TABLE a (aid BIGINT NOT NULL, x VARCHAR NOT NULL, PRIMARY KEY (aid))");
        ex.execute("INSERT INTO a VALUES (1, 'a1'), (2, 'a2'), (3, 'a3')");
        ex.execute("CREATE TABLE b (bid BIGINT NOT NULL, y VARCHAR NOT NULL, PRIMARY KEY (bid))");
        ex.execute("INSERT INTO b VALUES (2, 'b2'), (3, 'b3'), (4, 'b4')");
    }

    @Test
    public void testCrossJoin() throws Exception {
        both(ex -> {
            seedJoinTables(ex);
            QueryResult r = ex.execute("SELECT a.aid, b.bid FROM a, b ORDER BY a.aid, b.bid");
            assertEquals(9, r.rowCount());
            assertEquals(Arrays.asList(1L, 1L, 1L, 2L, 2L, 2L, 3L, 3L, 3L), col(r, 0));
            assertEquals(Arrays.asList(2L, 3L, 4L, 2L, 3L, 4L, 2L, 3L, 4L), col(r, 1));
        });
    }

    @Test
    public void testEquiJoin() throws Exception {
        both(ex -> {
            seedJoinTables(ex);
            QueryResult r = ex.execute("SELECT a.aid, b.bid FROM a JOIN b ON a.aid = b.bid ORDER BY a.aid");
            assertEquals(2, r.rowCount());
            assertEquals(Arrays.asList(2L, 3L), col(r, 0));
            assertEquals(Arrays.asList(2L, 3L), col(r, 1));
        });
    }

    @Test
    public void testInnerJoinKeyword() throws Exception {
        both(ex -> {
            seedJoinTables(ex);
            QueryResult r = ex.execute("SELECT a.aid, b.bid FROM a INNER JOIN b ON a.aid = b.bid ORDER BY a.aid");
            assertEquals(2, r.rowCount());
        });
    }

    @Test
    public void testNonEquiJoinNestedLoop() throws Exception {
        both(ex -> {
            seedJoinTables(ex);
            QueryResult r = ex.execute("SELECT a.aid, b.bid FROM a JOIN b ON a.aid < b.bid ORDER BY a.aid, b.bid");
            assertEquals(Arrays.asList(1L, 1L, 1L, 2L, 2L, 3L), col(r, 0));
            assertEquals(Arrays.asList(2L, 3L, 4L, 3L, 4L, 4L), col(r, 1));
        });
    }

    @Test
    public void testJoinWithWhere() throws Exception {
        both(ex -> {
            seedJoinTables(ex);
            QueryResult r = ex.execute("SELECT a.x, b.y FROM a JOIN b ON a.aid = b.bid WHERE a.aid > 1 ORDER BY a.aid");
            assertEquals(2, r.rowCount());
            assertEquals("a2", r.value(0, 0));
            assertEquals("b2", r.value(0, 1));
            assertEquals("a3", r.value(1, 0));
            assertEquals("b3", r.value(1, 1));
        });
    }

    @Test
    public void testJoinWithAliases() throws Exception {
        both(ex -> {
            seedJoinTables(ex);
            QueryResult r = ex.execute("SELECT p.x, q.y FROM a AS p JOIN b AS q ON p.aid = q.bid WHERE p.aid = 3");
            assertEquals(1, r.rowCount());
            assertEquals("a3", r.value(0, 0));
            assertEquals("b3", r.value(0, 1));
        });
    }

    @Test
    public void testJoinNoMatch() throws Exception {
        both(ex -> {
            seedJoinTables(ex);
            QueryResult r = ex.execute("SELECT a.aid FROM a JOIN b ON a.aid = b.bid AND a.x = 'zzz' ORDER BY a.aid");
            assertEquals(0, r.rowCount());
        });
    }

    // ==================== 主键点查优化 ====================

    @Test
    public void testPointLookup() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals("Carol", ex.execute("SELECT name FROM users WHERE id = 3").value(0, 0));
            assertEquals(0, ex.execute("SELECT name FROM users WHERE id = 99").rowCount());
            // 反向常量（3 = id）同样走点查
            assertEquals("Carol", ex.execute("SELECT name FROM users WHERE 3 = id").value(0, 0));
        });
    }

    @Test
    public void testPointLookupWithExtraPredicate() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // WHERE id = 1 AND name = 'Alice'：点查取行 + 其余谓词过滤
            assertEquals(1, ex.execute("SELECT id FROM users WHERE id = 1 AND name = 'Alice'").rowCount());
            assertEquals(0, ex.execute("SELECT id FROM users WHERE id = 1 AND name = 'Bob'").rowCount());
        });
    }

    @Test
    public void testPointLookupContradictoryPkConjuncts() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // #2 正确性：点查只消费一个「主键=常量」合取，其余主键合取保留进过滤。
            // WHERE id = 1 AND id = 2 矛盾 → 空结果（修复前全部被丢弃 → 错返 id=1 行）。
            assertEquals(0, ex.execute("SELECT id FROM users WHERE id = 1 AND id = 2").rowCount());
            assertEquals(0, ex.execute("SELECT id FROM users WHERE id = 3 AND id = 99").rowCount());
            // 同值主键合取冗余但一致 → 仍返回该行
            assertEquals("Carol", ex.execute("SELECT name FROM users WHERE id = 3 AND 3 = id AND id = 3").value(0, 0));
            // 点查 + 非主键谓词组合不受影响
            assertEquals(1, ex.execute("SELECT id FROM users WHERE id = 1 AND name = 'Alice'").rowCount());
            assertEquals(0, ex.execute("SELECT id FROM users WHERE id = 1 AND name = 'Bob'").rowCount());
        });
    }

    // ==================== UPDATE ====================

    @Test
    public void testUpdate() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(1, ex.execute("UPDATE users SET age = age + 1 WHERE id = 1").affectedRows());
            assertEquals(31L, ex.execute("SELECT age FROM users WHERE id = 1").value(0, 0));
            assertEquals(1, ex.execute("UPDATE users SET name = 'Bobby' WHERE id = 2").affectedRows());
            assertEquals("Bobby", ex.execute("SELECT name FROM users WHERE id = 2").value(0, 0));
            // 无 WHERE 更新全部
            assertEquals(4, ex.execute("UPDATE users SET age = age + 10").affectedRows());
            assertEquals(41L, ex.execute("SELECT age FROM users WHERE id = 1").value(0, 0));
        });
    }

    @Test
    public void testUpdatePrimaryKeyChange() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(1, ex.execute("UPDATE users SET id = id + 100 WHERE id = 3").affectedRows());
            assertEquals(0, ex.execute("SELECT id FROM users WHERE id = 3").rowCount());
            assertEquals("Carol", ex.execute("SELECT name FROM users WHERE id = 103").value(0, 0));
            assertEquals(4L, ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
        });
    }

    @Test
    public void testUpdateNoMatch() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(0, ex.execute("UPDATE users SET age = 0 WHERE id = 999").affectedRows());
        });
    }

    // ==================== DELETE ====================

    @Test
    public void testDelete() throws Exception {
        both(ex -> {
            seedUsers(ex);
            assertEquals(2, ex.execute("DELETE FROM users WHERE age = 25").affectedRows());
            assertEquals(Arrays.asList(1L, 3L), col(ex.execute("SELECT id FROM users ORDER BY id"), 0));
            assertEquals(2, ex.execute("DELETE FROM users").affectedRows());
            assertEquals(0L, ex.execute("SELECT COUNT(*) FROM users").value(0, 0));
        });
    }

    // ==================== 校验 / 错误 ====================

    @Test
    public void testInsertNotNullAndPkErrors() throws Exception {
        both(ex -> {
            seedUsers(ex);
            expectSqlError(ex, "INSERT INTO users (id) VALUES (NULL)", "cannot be null");
            expectSqlError(ex, "INSERT INTO users (name) VALUES ('X')", "cannot be null");
        });
    }

    @Test
    public void testInsertValueCountMismatch() throws Exception {
        both(ex -> {
            // 用空表，避免与 seed 的既有主键冲突
            ex.execute("CREATE TABLE m (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
            expectSqlError(ex, "INSERT INTO m VALUES (1)", "value count");
            expectSqlError(ex, "INSERT INTO m VALUES (1, 'A', 10), (2, 'B')", "value count");
        });
    }

    @Test
    public void testUnknownTableAndColumn() throws Exception {
        both(ex -> {
            seedUsers(ex);
            expectSqlError(ex, "SELECT * FROM missing", "no such table");
            expectSqlError(ex, "SELECT missing FROM users", "unknown column");
        });
    }

    // ==================== 持久化（close 后重开） ====================

    @Test
    public void testPersistenceReopen() throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            Path dir = temp.newFolder().toPath();
            StorageEngine e = newEngine(disk, dir);
            Executor ex = new Executor(e);
            ex.execute("CREATE TABLE t (id INT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            e.close();

            e = newEngine(disk, dir);
            ex = new Executor(e);
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            assertEquals("b", ex.execute("SELECT name FROM t WHERE id = 2").value(0, 0));
            ex.execute("DELETE FROM t WHERE id = 1");
            e.close();

            e = newEngine(disk, dir);
            ex = new Executor(e);
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM t").value(0, 0));
            e.close();
        }
    }

    // ==================== #38 F1: GROUP BY / HAVING ====================

    @Test
    public void testGroupBySingleColumn() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // 年龄 25 有 2 行（Bob/Dave），30 与 35 各 1 行
            QueryResult r = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY age");
            assertEquals(Arrays.asList(25L, 30L, 35L), col(r, 0));
            assertEquals(Arrays.asList(2L, 1L, 1L), col(r, 1));
        });
    }

    @Test
    public void testGroupByMultiColumn() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT name, age, COUNT(*) AS c FROM users GROUP BY name, age ORDER BY name");
            assertEquals(4, r.rowCount());
            assertEquals("Alice", r.value(0, 0));
            assertEquals(1L, r.value(0, 2));
            assertEquals("Dave", r.value(3, 0));
        });
    }

    @Test
    public void testGroupByAggregateFunctions() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age, SUM(id) AS s, MIN(name) AS mn, MAX(name) AS mx "
                    + "FROM users GROUP BY age ORDER BY age");
            assertEquals(3, r.rowCount());
            // age 25：id 2+4=6，name min=Bob max=Dave
            assertEquals(6L, r.value(0, 1));
            assertEquals("Bob", r.value(0, 2));
            assertEquals("Dave", r.value(0, 3));
            // age 30：id 1，name Alice
            assertEquals(1L, r.value(1, 1));
            assertEquals("Alice", r.value(1, 2));
        });
    }

    @Test
    public void testGroupByHavingAggregate() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age HAVING COUNT(*) > 1 ORDER BY age");
            assertEquals(1, r.rowCount());
            assertEquals(25L, r.value(0, 0));
            assertEquals(2L, r.value(0, 1));
        });
    }

    @Test
    public void testGroupByHavingGroupKeyColumn() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age HAVING age >= 30 ORDER BY age");
            assertEquals(Arrays.asList(30L, 35L), col(r, 0));
            assertEquals(Arrays.asList(1L, 1L), col(r, 1));
        });
    }

    @Test
    public void testGroupByHavingComplexExpr() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // HAVING 混合聚合与分组键：age 25 组 SUM(id)=6>5 保留，其余组不满足
            QueryResult r = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age "
                    + "HAVING SUM(id) > 5 ORDER BY age");
            assertEquals(1, r.rowCount());
            assertEquals(25L, r.value(0, 0));
            assertEquals(2L, r.value(0, 1));
        });
    }

    @Test
    public void testGroupByWhereFiltersBeforeGroup() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age, COUNT(*) AS c FROM users WHERE age > 25 GROUP BY age ORDER BY age");
            assertEquals(Arrays.asList(30L, 35L), col(r, 0));
            assertEquals(Arrays.asList(1L, 1L), col(r, 1));
        });
    }

    @Test
    public void testGroupByEmptyTable() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (dept VARCHAR NOT NULL, id INT NOT NULL, PRIMARY KEY (id))");
            QueryResult r = ex.execute("SELECT dept, COUNT(*) AS c FROM t GROUP BY dept");
            assertEquals(0, r.rowCount());
        });
    }

    @Test
    public void testGroupByOrderByCountDesc() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY c DESC, age");
            assertEquals(Arrays.asList(25L, 30L, 35L), col(r, 0));
            assertEquals(Arrays.asList(2L, 1L, 1L), col(r, 1));
        });
    }

    @Test
    public void testGroupByExpressionKeyWithAlias() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT age + 1 AS a, COUNT(*) AS c FROM users GROUP BY age + 1 ORDER BY a");
            assertEquals(Arrays.asList(26L, 31L, 36L), col(r, 0));
            assertEquals(Arrays.asList(2L, 1L, 1L), col(r, 1));
        });
    }

    @Test
    public void testGroupByNonGroupColumnError() throws Exception {
        both(ex -> {
            seedUsers(ex);
            expectSqlError(ex, "SELECT name, COUNT(*) FROM users GROUP BY age",
                    "must appear in GROUP BY clause");
        });
    }

    @Test
    public void testGroupByCountOnlyNoKeyInSelect() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT COUNT(*) AS c FROM users GROUP BY age ORDER BY c DESC");
            assertEquals(Arrays.asList(2L, 1L, 1L), col(r, 0));
        });
    }

    @Test
    public void testHavingWithoutGroupBy() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // HAVING 对唯一组过滤：COUNT(*)=4>1 保留（输出 4），COUNT(*)<0 整组剔除（0 行）
            assertEquals(4L, ex.execute("SELECT COUNT(*) AS c FROM users HAVING COUNT(*) > 1").value(0, 0));
            QueryResult empty = ex.execute("SELECT COUNT(*) AS c FROM users HAVING COUNT(*) < 0");
            assertEquals(0, empty.rowCount());
        });
    }

    @Test
    public void testGroupByDistinct() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT DISTINCT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY age");
            assertEquals(3, r.rowCount());
            assertEquals(2L, r.value(0, 1));
        });
    }

    @Test
    public void testGroupByPaginate() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // #3 正确性：GROUP BY 结果分页——PAGE 0/1 各取一组，PAGE -1 取最后一组
            QueryResult p0 = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY age PAGE 0 SIZE 1");
            assertEquals(1, p0.rowCount());
            assertEquals(25L, p0.value(0, 0));
            QueryResult p1 = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY age PAGE 1 SIZE 1");
            assertEquals(1, p1.rowCount());
            assertEquals(30L, p1.value(0, 0));
            QueryResult last = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY age PAGE -1 SIZE 1");
            assertEquals(1, last.rowCount());
            assertEquals(35L, last.value(0, 0));
            // 未分页全量不受影响
            assertEquals(3, ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY age").rowCount());
        });
    }

    @Test
    public void testAggregateLimitOffset() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // #3 正确性：聚合结果 LIMIT/OFFSET 行偏移——LIMIT 1 OFFSET 1 返回第二组
            QueryResult r = ex.execute("SELECT age, COUNT(*) AS c FROM users GROUP BY age ORDER BY age LIMIT 1 OFFSET 1");
            assertEquals(1, r.rowCount());
            assertEquals(30L, r.value(0, 0));
            assertEquals(1L, r.value(0, 1));
            // 无 GROUP BY 的单行聚合 + LIMIT 不受影响
            assertEquals(4L, ex.execute("SELECT COUNT(*) FROM users LIMIT 1").value(0, 0));
        });
    }

    @Test
    public void testGroupByDistinctAggregateOutput() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // #3 正确性：聚合输出 DISTINCT 去重——COUNT 值 2、1、1 → 去重后 2、1
            QueryResult r = ex.execute("SELECT DISTINCT COUNT(*) AS c FROM users GROUP BY age ORDER BY c DESC");
            assertEquals(Arrays.asList(2L, 1L), col(r, 0));
            // DISTINCT + 分页：去重后再取前 1 行
            QueryResult p = ex.execute("SELECT DISTINCT COUNT(*) AS c FROM users GROUP BY age ORDER BY c DESC PAGE 0 SIZE 1");
            assertEquals(Arrays.asList(2L), col(p, 0));
        });
    }
}
