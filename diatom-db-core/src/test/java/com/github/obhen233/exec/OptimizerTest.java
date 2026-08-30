package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P17 优化器（CBO）测试：EXPLAIN 计划形状（点查 / 下推过滤 / Index NLJ / Hash build 侧）、
 * 小表驱动大表、谓词下推正确性、三表连接（多连接边时谓词不丢失）。
 * <p>
 * 用例对 row_mem 与 row_disk 各跑一遍。
 */
public class OptimizerTest {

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

    /** 大表 b：rows 行，bid 主键，cid 非主键（值 1..3 循环）。 */
    private static void seedBigB(Executor ex, int rows) {
        ex.execute("CREATE TABLE b (bid BIGINT NOT NULL, cid BIGINT, y VARCHAR NOT NULL, PRIMARY KEY (bid))");
        StringBuilder sb = new StringBuilder("INSERT INTO b VALUES ");
        for (int i = 1; i <= rows; i++) {
            if (i > 1) {
                sb.append(", ");
            }
            sb.append('(').append(i).append(", ").append(((i - 1) % 3) + 1).append(", 'b").append(i).append("')");
        }
        ex.execute(sb.toString());
    }

    // ==================== EXPLAIN 形状 ====================

    @Test
    public void testExplainSingleTable() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, age INT, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO t VALUES (1, 30, 'a'), (2, 25, 'b'), (3, 35, 'c')");
            // 全表扫描
            QueryResult r = ex.execute("EXPLAIN SELECT * FROM t");
            assertEquals(1, r.rowCount());
            String plan = (String) r.value(0, 0);
            assertTrue(plan, plan.contains("Scan t"));
            assertTrue(plan, plan.contains("estRows=3"));
            // 主键点查
            r = ex.execute("EXPLAIN SELECT * FROM t WHERE id = 1");
            plan = (String) r.value(0, 0);
            assertTrue(plan, plan.contains("[point-lookup]"));
            assertTrue(plan, plan.contains("estRows=1"));
            // 点查 + 残留过滤（点查谓词被消费，其余谓词下推为 filter=）
            r = ex.execute("EXPLAIN SELECT * FROM t WHERE id = 1 AND age > 20");
            plan = (String) r.value(0, 0);
            assertTrue(plan, plan.contains("[point-lookup]"));
            assertTrue(plan, plan.contains("filter=(age > 20)"));
            // 非点查谓词全量下推
            r = ex.execute("EXPLAIN SELECT * FROM t WHERE age > 20");
            plan = (String) r.value(0, 0);
            assertTrue(plan, plan.contains("filter=(age > 20)"));
            // 空表也能 EXPLAIN（只估计不执行）
            ex.execute("CREATE TABLE empty (id BIGINT NOT NULL, PRIMARY KEY (id))");
            r = ex.execute("EXPLAIN SELECT * FROM empty");
            plan = (String) r.value(0, 0);
            assertTrue(plan, plan.contains("Scan empty estRows=0"));
        });
    }

    @Test
    public void testExplainJoinIndexNlj() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE a (aid BIGINT NOT NULL, x VARCHAR NOT NULL, PRIMARY KEY (aid))");
            ex.execute("INSERT INTO a VALUES (1, 'a1'), (2, 'a2'), (3, 'a3')");
            seedBigB(ex, 50);
            QueryResult r = ex.execute("EXPLAIN SELECT * FROM a JOIN b ON a.aid = b.bid");
            assertEquals(3, r.rowCount());
            String root = (String) r.value(0, 0);
            // 大表 b 的主键列是连接键 → 用主键索引探针（inner=b）
            assertTrue(root, root.contains("IndexNLJ inner=b pk=bid on=(a.aid = b.bid)"));
            assertTrue((String) r.value(1, 0), ((String) r.value(1, 0)).contains("Scan a"));
            assertTrue((String) r.value(2, 0), ((String) r.value(2, 0)).contains("Scan b estRows=50"));
        });
    }

    @Test
    public void testExplainHashJoinBuildSmallSide() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE a (aid BIGINT NOT NULL, x VARCHAR NOT NULL, PRIMARY KEY (aid))");
            ex.execute("INSERT INTO a VALUES (1, 'a1'), (2, 'a2'), (3, 'a3')");
            seedBigB(ex, 50);
            // b.cid 非主键 → 哈希连接；种子 a 较小 → build=left
            QueryResult r = ex.execute("EXPLAIN SELECT * FROM a JOIN b ON a.aid = b.cid");
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("HashJoin build=left on=(a.aid = b.cid)"));
        });
    }

    /** #58：等值连接键 collation 不兼容（_ci vs binary）→ HashJoin 运行期静默回落嵌套循环，
     *  EXPLAIN 标注 hash→nested；执行仍正确（ON 按 _ci 复验，不会漏配/错配）。 */
    @Test
    public void testExplainHashJoinCollationDegradation() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE x (xid BIGINT NOT NULL, name VARCHAR(20) CHARACTER SET utf8"
                    + " COLLATE utf8_general_ci, PRIMARY KEY (xid))");
            ex.execute("INSERT INTO x VALUES (1, 'Alice'), (2, 'Bob')");
            ex.execute("CREATE TABLE y (yid BIGINT NOT NULL, name VARCHAR(20) CHARACTER SET utf8, PRIMARY KEY (yid))");
            ex.execute("INSERT INTO y VALUES (10, 'alice'), (20, 'bob')");
            QueryResult r = ex.execute("EXPLAIN SELECT * FROM x JOIN y ON x.name = y.name");
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("HashJoin"));
            assertTrue(root, root.contains("hash→nested"));
            // 运行期正确性：_ci 折叠比较 Alice=alice → 2 行（若哈希键按字节会漏配）
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM x JOIN y ON x.name = y.name").value(0, 0));
        });
    }

    @Test
    public void testExplainCrossJoin() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE a (aid BIGINT NOT NULL, PRIMARY KEY (aid))");
            ex.execute("INSERT INTO a VALUES (1), (2)");
            ex.execute("CREATE TABLE c (cid BIGINT NOT NULL, PRIMARY KEY (cid))");
            ex.execute("INSERT INTO c VALUES (10), (20)");
            // 无连接边 → 交叉连接
            QueryResult r = ex.execute("EXPLAIN SELECT * FROM a, c");
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("NestedLoopJoin"));
            // 交叉结果正确
            assertEquals(4L, ex.execute("SELECT COUNT(*) FROM a, c").value(0, 0));
        });
    }

    // ==================== 小表驱动大表 / 谓词下推 / 多表 ====================

    @Test
    public void testSmallTableDrivesBigTable() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE a (aid BIGINT NOT NULL, x VARCHAR NOT NULL, PRIMARY KEY (aid))");
            ex.execute("INSERT INTO a VALUES (1, 'a1'), (2, 'a2'), (3, 'a3')");
            seedBigB(ex, 100);
            // 大表 b 通过主键被小表 a 驱动：结果恒等于 a 行数
            QueryResult r = ex.execute("SELECT a.aid FROM a JOIN b ON a.aid = b.bid ORDER BY a.aid");
            assertEquals(3, r.rowCount());
            assertEquals(1L, r.value(0, 0));
            assertEquals(2L, r.value(1, 0));
            assertEquals(3L, r.value(2, 0));
            assertEquals(3L, ex.execute("SELECT COUNT(*) FROM a JOIN b ON a.aid = b.bid").value(0, 0));
        });
    }

    @Test
    public void testPredicatePushdownCorrectness() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE a (aid BIGINT NOT NULL, x VARCHAR NOT NULL, PRIMARY KEY (aid))");
            ex.execute("INSERT INTO a VALUES (1, 'a1'), (2, 'a2'), (3, 'a3')");
            seedBigB(ex, 100);
            // 单表谓词下推到 a 扫描（WHERE），连接只处理命中行
            assertEquals(34L, ex.execute(
                    "SELECT COUNT(*) FROM a JOIN b ON a.aid = b.cid WHERE a.aid = 1").value(0, 0));
            // 单表谓词下推到 a 扫描（ON 内合取）
            assertEquals(34L, ex.execute(
                    "SELECT COUNT(*) FROM a JOIN b ON a.aid = b.cid AND a.aid = 1").value(0, 0));
            // 单表谓词下推到 b 扫描（b.y 非空全过 → 100）
            assertEquals(100L, ex.execute(
                    "SELECT COUNT(*) FROM a JOIN b ON a.aid = b.cid AND b.y <> 'zzz'").value(0, 0));
            // 多表非等值谓词 → 残留过滤（Filter 节点兜底）
            QueryResult r = ex.execute(
                    "EXPLAIN SELECT * FROM a JOIN b ON a.aid = b.cid WHERE a.aid <> b.bid");
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("Filter (a.aid != b.bid)"));
            // 残留过滤语义正确：b.bid == b.cid 的前三行（1..3）被剔除
            assertEquals(97L, ex.execute(
                    "SELECT COUNT(*) FROM a JOIN b ON a.aid = b.cid WHERE a.aid <> b.bid").value(0, 0));
        });
    }

    @Test
    public void testThreeWayJoin() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE a (aid BIGINT NOT NULL, PRIMARY KEY (aid))");
            ex.execute("INSERT INTO a VALUES (1), (2), (3)");
            seedBigB(ex, 50);
            ex.execute("CREATE TABLE c (id BIGINT NOT NULL, val VARCHAR NOT NULL, PRIMARY KEY (id))");
            ex.execute("INSERT INTO c VALUES (1, 'x'), (2, 'y'), (3, 'z')");
            // 多连接边：a-b 哈希（非主键边）+ b-c 主键 Index NLJ
            QueryResult r = ex.execute(
                    "EXPLAIN SELECT * FROM a JOIN b ON a.aid = b.cid JOIN c ON b.bid = c.id");
            assertEquals(5, r.rowCount());
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("IndexNLJ inner=c pk=id on=(b.bid = c.id)"));
            assertTrue((String) r.value(1, 0), ((String) r.value(1, 0)).contains("HashJoin build=left on=(a.aid = b.cid)"));
            // 结果：每张 a 只有一行命中 c（b.bid 落在 1..3 且与 a.aid 一致）
            QueryResult res = ex.execute(
                    "SELECT a.aid, c.val FROM a JOIN b ON a.aid = b.cid JOIN c ON b.bid = c.id ORDER BY a.aid");
            assertEquals(3, res.rowCount());
            assertEquals(1L, res.value(0, 0));
            assertEquals("x", res.value(0, 1));
            assertEquals(2L, res.value(1, 0));
            assertEquals("y", res.value(1, 1));
            assertEquals(3L, res.value(2, 0));
            assertEquals("z", res.value(2, 1));
        });
    }
}
