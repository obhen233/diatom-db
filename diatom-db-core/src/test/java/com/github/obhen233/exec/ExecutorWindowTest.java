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
 * P31 SQL99 窗口函数执行测试：对 row_mem 与 row_disk 双引擎跑同一套用例。
 * <p>
 * 覆盖：排名（ROW_NUMBER/RANK/DENSE_RANK/PERCENT_RANK/CUME_DIST/NTILE）、
 * 聚合作窗口（SUM/COUNT/AVG/MIN/MAX + ROWS 帧）、取值（LAG/LEAD/FIRST_VALUE/LAST_VALUE）、
 * PARTITION BY 分区、默认帧（有/无 ORDER BY）、无 FROM 常量投影、WHERE 禁窗口函数、
 * 混用普通聚合与窗口函数报错。
 */
public class ExecutorWindowTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    private void both(SqlCase body) throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            StorageEngine e = disk ? RowDiskEngine.factory().create() : RowMemoryEngine.factory().create();
            e.open(EngineContext.of(temp.newFolder().toPath()));
            try {
                body.run(new Executor(e));
            } finally {
                e.close();
            }
        }
    }

    private static void seedUsers(Executor ex) {
        ex.execute("CREATE TABLE users (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO users VALUES (1, 'Alice', 30), (2, 'Bob', 25), (3, 'Carol', 35), (4, 'Dave', 25)");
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
            if (msgPart != null) {
                assertTrue("message should contain '" + msgPart + "': " + e.getMessage(),
                        e.getMessage().contains(msgPart));
            }
        }
    }

    @Test
    public void testRowNumber() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 0));
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 1));
        });
    }

    @Test
    public void testRowNumberDesc() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY id DESC) AS rn FROM users ORDER BY id");
            assertEquals(Arrays.asList(4L, 3L, 2L, 1L), col(r, 1));
        });
    }

    @Test
    public void testRankPeerGroups() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // 按 age 排序：Bob(25), Dave(25), Alice(30), Carol(35) → RANK 1,1,3,4
            QueryResult r = ex.execute("SELECT id, RANK() OVER (ORDER BY age) AS rk FROM users ORDER BY id");
            assertEquals(Arrays.asList(3L, 1L, 4L, 1L), col(r, 1));
        });
    }

    @Test
    public void testDenseRank() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // DENSE_RANK：1,1,2,3
            QueryResult r = ex.execute("SELECT id, DENSE_RANK() OVER (ORDER BY age) AS dr FROM users ORDER BY id");
            assertEquals(Arrays.asList(2L, 1L, 3L, 1L), col(r, 1));
        });
    }

    @Test
    public void testPercentRankCumeDist() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, PERCENT_RANK() OVER (ORDER BY age) AS p, "
                    + "CUME_DIST() OVER (ORDER BY age) AS c FROM users ORDER BY id");
            // PERCENT_RANK = peerStart/(n-1)：Alice=2/3、Bob=0/3、Carol=3/3、Dave=0/3
            assertEquals(0.6666, (Double) r.value(0, 1), 0.001);
            assertEquals(0.0, (Double) r.value(1, 1), 0.0001);
            assertEquals(1.0, (Double) r.value(2, 1), 0.0001);
            assertEquals(0.0, (Double) r.value(3, 1), 0.0001);
            // CUME_DIST = peerEnd/n：Alice=3/4、Bob=2/4、Carol=4/4、Dave=2/4
            assertEquals(0.75, (Double) r.value(0, 2), 0.0001);
            assertEquals(0.5, (Double) r.value(1, 2), 0.0001);
            assertEquals(1.0, (Double) r.value(2, 2), 0.0001);
            assertEquals(0.5, (Double) r.value(3, 2), 0.0001);
        });
    }

    @Test
    public void testNtile() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, NTILE(2) OVER (ORDER BY id) AS b FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 1L, 2L, 2L), col(r, 1));
        });
    }

    @Test
    public void testNtileMoreBucketsThanRows() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE n (id BIGINT NOT NULL PRIMARY KEY)");
            ex.execute("INSERT INTO n VALUES (1),(2),(3)");
            // #45：k>=n 每行独立一桶（多余桶空），原实现错 1,2,4
            QueryResult r = ex.execute("SELECT id, NTILE(5) OVER (ORDER BY id) AS b FROM n ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L), col(r, 1));
        });
    }

    @Test
    public void testNtileRemainderDistribution() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE n (id BIGINT NOT NULL PRIMARY KEY)");
            ex.execute("INSERT INTO n VALUES (1),(2),(3),(4),(5),(6)");
            // #45：n=6,k=4 → base=1,rem=2 → 大桶在前 1,1,2,2,3,4（原实现 1,1,2,3,3,4）
            QueryResult r = ex.execute("SELECT id, NTILE(4) OVER (ORDER BY id) AS b FROM n ORDER BY id");
            assertEquals(Arrays.asList(1L, 1L, 2L, 2L, 3L, 4L), col(r, 1));
        });
    }

    @Test
    public void testRunningSumDefaultFrame() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // 有 ORDER BY → 默认帧 RANGE 到当前行 → 累计求和
            QueryResult r = ex.execute("SELECT id, SUM(age) OVER (ORDER BY id) AS s FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 55L, 90L, 115L), col(r, 1));
        });
    }

    @Test
    public void testRowsFrame() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, SUM(age) OVER (ORDER BY id "
                    + "ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS s FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 55L, 90L, 115L), col(r, 1));
            QueryResult r2 = ex.execute("SELECT id, SUM(age) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS s FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 55L, 60L, 60L), col(r2, 1));
            QueryResult r3 = ex.execute("SELECT id, SUM(age) OVER (ORDER BY id "
                    + "ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS s FROM users ORDER BY id");
            assertEquals(Arrays.asList(115L, 115L, 115L, 115L), col(r3, 1));
        });
    }

    @Test
    public void testPartitionBy() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // PARTITION BY age：25 组 ids 2,4 → 50；30 → 30；35 → 35
            QueryResult r = ex.execute("SELECT id, SUM(age) OVER (PARTITION BY age) AS s FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 50L, 35L, 50L), col(r, 1));
            // 无 ORDER BY → 默认帧整分区
            QueryResult r2 = ex.execute("SELECT id, AVG(age) OVER (PARTITION BY age) AS a FROM users ORDER BY id");
            assertEquals(30.0, (Double) r2.value(0, 1), 0.0001);
            assertEquals(25.0, (Double) r2.value(1, 1), 0.0001);
        });
    }

    @Test
    public void testCountOver() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, COUNT(*) OVER (ORDER BY id "
                    + "ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS c FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 1));
        });
    }

    @Test
    public void testLagLead() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, LAG(name, 1) OVER (ORDER BY id) AS p, "
                    + "LEAD(name, 1, 'X') OVER (ORDER BY id) AS nxt FROM users ORDER BY id");
            assertEquals(Arrays.asList(null, "Alice", "Bob", "Carol"), col(r, 1));
            assertEquals(Arrays.asList("Bob", "Carol", "Dave", "X"), col(r, 2));
        });
    }

    @Test
    public void testFirstLastValue() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // 默认帧 RANGE 到当前行：FIRST_VALUE 恒 30；LAST_VALUE 取当前行值
            QueryResult r = ex.execute("SELECT id, FIRST_VALUE(age) OVER (ORDER BY id) AS f, "
                    + "LAST_VALUE(age) OVER (ORDER BY id) AS l FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 30L, 30L, 30L), col(r, 1));
            assertEquals(Arrays.asList(30L, 25L, 35L, 25L), col(r, 2));
            // UNBOUNDED FOLLOWING 帧：LAST_VALUE 恒尾行值 25
            QueryResult r2 = ex.execute("SELECT id, LAST_VALUE(age) OVER (ORDER BY id "
                    + "ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS l FROM users ORDER BY id");
            assertEquals(Arrays.asList(25L, 25L, 25L, 25L), col(r2, 1));
        });
    }

    @Test
    public void testMinMaxOver() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, MIN(age) OVER (ORDER BY id) AS mn, "
                    + "MAX(age) OVER (ORDER BY id) AS mx FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 25L, 25L, 25L), col(r, 1));
            assertEquals(Arrays.asList(30L, 30L, 35L, 35L), col(r, 2));
        });
    }

    @Test
    public void testMultipleWindowCalls() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn, "
                    + "SUM(age) OVER (ORDER BY id) AS s FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 1));
            assertEquals(Arrays.asList(30L, 55L, 90L, 115L), col(r, 2));
        });
    }

    @Test
    public void testWindowEmptyTable() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE e (id INT, PRIMARY KEY (id))");
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn FROM e");
            assertEquals(0, r.rowCount());
        });
    }

    @Test
    public void testSelectWithoutFrom() throws Exception {
        both(ex -> {
            QueryResult r = ex.execute("SELECT 1 AS x");
            assertEquals(1, r.rowCount());
            assertEquals(1L, r.value(0, 0));
            QueryResult r2 = ex.execute("SELECT 1 + 2 AS x, 'hi' AS s");
            assertEquals(3L, r2.value(0, 0));
            assertEquals("hi", r2.value(0, 1));
        });
    }

    @Test
    public void testWindowNotAllowedInWhere() throws Exception {
        both(ex -> {
            seedUsers(ex);
            expectSqlError(ex, "SELECT id FROM users WHERE ROW_NUMBER() OVER (ORDER BY id) = 1",
                    "window functions are not allowed in the WHERE clause");
        });
    }

    @Test
    public void testCannotMixWindowAndAggregate() throws Exception {
        both(ex -> {
            seedUsers(ex);
            expectSqlError(ex, "SELECT SUM(age), ROW_NUMBER() OVER (ORDER BY id) FROM users",
                    "cannot mix window functions with aggregate functions");
        });
    }

    @Test
    public void testRangeFrameWithNumericOrder() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // RANGE 1 PRECEDING AND CURRENT ROW：单数值键，帧 = 键值在 [age-1, age] 的行
            QueryResult r = ex.execute("SELECT id, SUM(age) OVER (ORDER BY age "
                    + "RANGE BETWEEN 1 PRECEDING AND CURRENT ROW) AS s FROM users ORDER BY id");
            // 输出按 id 排序；分区键序 25(Bob),25(Dave),30(Alice),35(Carol)
            // 帧含键∈[24,25]/[24,25]/[29,30]/[34,35] → id 顺序 Alice(30),Bob(50),Carol(35),Dave(50)
            assertEquals(30L, r.value(0, 1));
            assertEquals(50L, r.value(1, 1));
            assertEquals(35L, r.value(2, 1));
            assertEquals(50L, r.value(3, 1));
        });
    }

    @Test
    public void testRangedCurrentRowIncludesPeers() throws Exception {
        both(ex -> {
            seedUsers(ex);
            // RANGE CURRENT ROW = peer group（同 age 全含）
            QueryResult r = ex.execute("SELECT id, SUM(age) OVER (ORDER BY age RANGE BETWEEN "
                    + "CURRENT ROW AND CURRENT ROW) AS s FROM users ORDER BY id");
            assertEquals(30L, r.value(0, 1)); // Alice(30)
            assertEquals(50L, r.value(1, 1)); // Bob+Dave(25)
            assertEquals(35L, r.value(2, 1));
            assertEquals(50L, r.value(3, 1));
        });
    }

    // ==================== P2 RANGE 帧二分（O(n log n) 替代每行线性扫描） ====================

    /**
     * P2：RANGE n PRECEDING/FOLLOWING 帧边界现走二分。分区键序 [10,20,20,30,40]，
     * 帧 [key-5, key+5]：10→{10}、20→{20,20}、30→{30}、40→{40}。双侧二分路径。
     */
    @Test
    public void testRangeBinarySearchBothBounds() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE r (id INT NOT NULL PRIMARY KEY, v INT NOT NULL)");
            ex.execute("INSERT INTO r VALUES (1, 10), (2, 20), (3, 20), (4, 30), (5, 40)");
            QueryResult q = ex.execute("SELECT v, SUM(v) OVER (ORDER BY v "
                    + "RANGE BETWEEN 5 PRECEDING AND 5 FOLLOWING) AS s FROM r ORDER BY v");
            assertEquals(Arrays.asList(10L, 20L, 20L, 30L, 40L), col(q, 0));
            assertEquals(Arrays.asList(10L, 40L, 40L, 30L, 40L), col(q, 1));
        });
    }

    /** P2：宽 PRECEDING 使二分下界落在 0（target 小于全部键），上界为 CURRENT ROW peer 末。 */
    @Test
    public void testRangeBinarySearchWidePreceding() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE r (id INT NOT NULL PRIMARY KEY, v INT NOT NULL)");
            ex.execute("INSERT INTO r VALUES (1, 10), (2, 20), (3, 20), (4, 30), (5, 40)");
            QueryResult q = ex.execute("SELECT v, SUM(v) OVER (ORDER BY v "
                    + "RANGE BETWEEN 100 PRECEDING AND CURRENT ROW) AS s FROM r ORDER BY v");
            assertEquals(Arrays.asList(10L, 20L, 20L, 30L, 40L), col(q, 0));
            assertEquals(Arrays.asList(10L, 50L, 50L, 80L, 120L), col(q, 1));
        });
    }

    /** P2：二分下界落在 n（FOLLOWING 偏移超出全部剩余键）→ 空后缀帧。 */
    @Test
    public void testRangeBinarySearchPastEnd() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE r (id INT NOT NULL PRIMARY KEY, v INT NOT NULL)");
            ex.execute("INSERT INTO r VALUES (1, 10), (2, 20), (3, 20), (4, 30), (5, 40)");
            QueryResult q = ex.execute("SELECT v, SUM(v) OVER (ORDER BY v "
                    + "RANGE BETWEEN CURRENT ROW AND 100 FOLLOWING) AS s FROM r ORDER BY v");
            assertEquals(Arrays.asList(10L, 20L, 20L, 30L, 40L), col(q, 0));
            assertEquals(Arrays.asList(120L, 110L, 110L, 70L, 40L), col(q, 1));
        });
    }

    // ==================== #29 P1 增量窗口聚合 ====================

    /**
     * #29 P1：NULL 处理 + 滑动帧（MIN/MAX 单调队列出队路径）+ FOLLOWING 后缀帧。
     * 旧逐行重算与新的前缀和/滑动窗口结果必须一致。
     */
    @Test
    public void testAggregateWindowNullsAndSliding() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE n (id INT NOT NULL, v INT, PRIMARY KEY (id))");
            ex.execute("INSERT INTO n VALUES (1, 10), (2, NULL), (3, 30), (4, 20), (5, NULL)");

            // 1 PRECEDING AND CURRENT ROW：{10}/{10,NULL}/{NULL,30}/{30,20}/{20,NULL}
            QueryResult rs = ex.execute("SELECT id, SUM(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS s FROM n ORDER BY id");
            assertEquals(Arrays.asList(10L, 10L, 30L, 50L, 20L), col(rs, 1));
            QueryResult rc = ex.execute("SELECT id, COUNT(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS c FROM n ORDER BY id");
            assertEquals(Arrays.asList(1L, 1L, 1L, 2L, 1L), col(rc, 1));
            QueryResult ra = ex.execute("SELECT id, AVG(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS a FROM n ORDER BY id");
            assertEquals(10.0, (Double) ra.value(0, 1), 0.0001);
            assertEquals(10.0, (Double) ra.value(1, 1), 0.0001);
            assertEquals(30.0, (Double) ra.value(2, 1), 0.0001);
            assertEquals(25.0, (Double) ra.value(3, 1), 0.0001);
            assertEquals(20.0, (Double) ra.value(4, 1), 0.0001);
            // MIN/MAX：NULL 不入队列，空帧/全 NULL → null
            QueryResult rmn = ex.execute("SELECT id, MIN(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS m FROM n ORDER BY id");
            assertEquals(Arrays.asList(10L, 10L, 30L, 20L, 20L), col(rmn, 1));
            QueryResult rmx = ex.execute("SELECT id, MAX(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS m FROM n ORDER BY id");
            assertEquals(Arrays.asList(10L, 10L, 30L, 30L, 20L), col(rmx, 1));

            // 2 PRECEDING AND CURRENT ROW：MIN 10,10,10,20,20（NULL 被忽略）
            QueryResult rmn2 = ex.execute("SELECT id, MIN(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 2 PRECEDING AND CURRENT ROW) AS m FROM n ORDER BY id");
            assertEquals(Arrays.asList(10L, 10L, 10L, 20L, 20L), col(rmn2, 1));

            // 1 FOLLOWING AND UNBOUNDED FOLLOWING 后缀帧（s 单调前进、e 恒定）
            QueryResult rsx = ex.execute("SELECT id, SUM(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 FOLLOWING AND UNBOUNDED FOLLOWING) AS s FROM n ORDER BY id");
            assertEquals(Arrays.asList(50L, 50L, 20L, 0L, 0L), col(rsx, 1));
            QueryResult rax = ex.execute("SELECT id, AVG(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 FOLLOWING AND UNBOUNDED FOLLOWING) AS a FROM n ORDER BY id");
            assertEquals(25.0, (Double) rax.value(0, 1), 0.0001);
            assertEquals(25.0, (Double) rax.value(1, 1), 0.0001);
            assertEquals(20.0, (Double) rax.value(2, 1), 0.0001);
            assertNull(rax.value(3, 1));
            assertNull(rax.value(4, 1));
            QueryResult rmnx = ex.execute("SELECT id, MIN(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 FOLLOWING AND UNBOUNDED FOLLOWING) AS m FROM n ORDER BY id");
            assertEquals(20L, rmnx.value(0, 1));
            assertEquals(20L, rmnx.value(1, 1));
            assertEquals(20L, rmnx.value(2, 1));
            assertNull(rmnx.value(3, 1));
            assertNull(rmnx.value(4, 1));
            QueryResult rmxx = ex.execute("SELECT id, MAX(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 FOLLOWING AND UNBOUNDED FOLLOWING) AS m FROM n ORDER BY id");
            assertEquals(30L, rmxx.value(0, 1));
            assertEquals(30L, rmxx.value(1, 1));
            assertEquals(20L, rmxx.value(2, 1));
            assertNull(rmxx.value(3, 1));
            assertNull(rmxx.value(4, 1));
        });
    }

    /**
     * #29 P1：5000 行大分区验证增量路径正确性（旧实现此处为 O(n²)=2500 万次求值，
     * 新实现前缀和/单调队列 O(n)）。运行 SUM 累积帧 + 100 PRECEDING 滑动帧 MIN。
     */
    @Test
    public void testAggregateWindowLargePartition() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE big (id INT NOT NULL, v INT, PRIMARY KEY (id))");
            StringBuilder sb = new StringBuilder("INSERT INTO big VALUES ");
            for (int i = 1; i <= 5000; i++) {
                if (i > 1) {
                    sb.append(',');
                }
                sb.append('(').append(i).append(',').append(i).append(')');
            }
            ex.execute(sb.toString());
            // 默认累积帧运行 SUM：1..i
            QueryResult r = ex.execute("SELECT id, SUM(v) OVER (ORDER BY id) AS s FROM big ORDER BY id");
            assertEquals(5000, r.rowCount());
            assertEquals(1L, r.value(0, 1));
            assertEquals(3126250L, r.value(2499, 1));   // 1..2500
            assertEquals(12502500L, r.value(4999, 1));  // 1..5000
            // 滑动帧 MIN（100 PRECEDING AND CURRENT ROW）：单调队列出队路径
            QueryResult rmn = ex.execute("SELECT id, MIN(v) OVER (ORDER BY id "
                    + "ROWS BETWEEN 100 PRECEDING AND CURRENT ROW) AS m FROM big ORDER BY id");
            assertEquals(1L, rmn.value(0, 1));
            assertEquals(1L, rmn.value(99, 1));          // 窗口 ids 1..100
            assertEquals(2400L, rmn.value(2499, 1));     // 窗口 ids 2400..2500
            assertEquals(4900L, rmn.value(4999, 1));     // 窗口 ids 4900..5000
        });
    }
}
