package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * B5-1 #31 CBO 列统计 + hasIndex 接线测试（二级索引仅 row_disk 引擎支持，一律用 {@link RowDiskEngine}）。
 * <p>
 * 验证：
 * <ul>
 *   <li>二级索引点查的行数估计用列去重值数（NDV）——{@code base/NDV}（高基数列收窄、低基数列不再按 10% 硬编码）；</li>
 *   <li>非索引列等值过滤回退默认启发（10%）；</li>
 *   <li>连接种子 = 下推过滤后行数最小的表（含 NDV 选择性收缩）；</li>
 *   <li>等值连接的内部表列有二级索引 → Index NLJ（索引探针）；无索引 → Hash Join。</li>
 * </ul>
 * 结果正确性不变（join 顺序不改变结果集）。
 */
public class JoinOrderCostTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    private void disk(SqlCase body) throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            body.run(new Executor(e));
        } finally {
            e.close();
        }
    }

    /** 多值 INSERT（n 行，行值由 generator 按 1..n 生成）。 */
    private static String insertN(String table, int n, java.util.function.IntFunction<String> gen) {
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(table).append(" VALUES ");
        for (int i = 1; i <= n; i++) {
            if (i > 1) {
                sb.append(", ");
            }
            sb.append(gen.apply(i));
        }
        return sb.toString();
    }

    /** 单个表的 EXPLAIN 根节点文本（整棵树在首行首列）。 */
    private static String explain(Executor ex, String sql) {
        QueryResult p = ex.execute("EXPLAIN " + sql);
        return (String) p.value(0, 0);
    }

    // ==================== 二级索引点查行数 = base/NDV ====================

    @Test
    public void testIndexLookupEstimateUsesNdv() throws Exception {
        disk(ex -> {
            // 高基数列：100 行 100 个不同 code → NDV=100 → estRows = 100/100 = 1
            ex.execute("CREATE TABLE hi (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_hi ON hi (code)");
            ex.execute(insertN("hi", 100, i -> "(" + i + ", 'v" + i + "')"));
            String root = explain(ex, "SELECT id FROM hi WHERE code = 'v1'");
            assertTrue(root, root.contains("[index-lookup idx=ix_hi col=code]"));
            assertTrue("NDV 基数估计应为 1", root.contains("estRows=1"));

            // 低基数列：100 行只有 2 个不同 code → NDV=2 → estRows = 100/2 = 50（旧 10% 硬编码会估 10）
            ex.execute("CREATE TABLE lo (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_lo ON lo (code)");
            ex.execute(insertN("lo", 100, i -> "(" + i + ", '" + (i % 2 == 0 ? "a" : "b") + "')"));
            String root2 = explain(ex, "SELECT id FROM lo WHERE code = 'a'");
            assertTrue(root2, root2.contains("[index-lookup idx=ix_lo col=code]"));
            assertTrue("NDV 基数估计应为 50", root2.contains("estRows=50"));
        });
    }

    @Test
    public void testNonIndexedFilterFallsBackToHeuristic() throws Exception {
        disk(ex -> {
            // 非索引列等值：无 NDV → 默认启发 10%
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, code VARCHAR, tag VARCHAR, PRIMARY KEY (id))");
            ex.execute(insertN("t", 100, i -> "(" + i + ", 'v" + i + "', 'x')"));
            String root = explain(ex, "SELECT id FROM t WHERE tag = 'x'");
            assertTrue("无索引列应回退默认启发 estRows=10", root.contains("estRows=10"));
            assertFalse("不应走索引路径", root.contains("index-lookup"));
        });
    }

    // ==================== join 种子 = 下推过滤后最小表 ====================

    @Test
    public void testSmallTableDrivesIndexedJoin() throws Exception {
        disk(ex -> {
            // 小表 3 行、大表 100 行（code 周期 a/b/c），大表 code 有二级索引
            ex.execute("CREATE TABLE small (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute("INSERT INTO small VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            ex.execute("CREATE TABLE big (id BIGINT NOT NULL, code VARCHAR, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_code ON big (code)");
            ex.execute(insertN("big", 100, i -> "(" + i + ", '" + (char) ('a' + (i % 3)) + "', 'n" + i + "')"));

            // 种子 = 小表（3 行），大表作为索引内表（Index NLJ）
            String root = explain(ex,
                    "SELECT small.id, big.name FROM small JOIN big ON small.code = big.code");
            assertTrue(root, root.contains("IndexNLJ inner=big key=code idx=ix_code"));

            // 结果正确性不变：100 行大表每行恰匹配一个小表 code
            QueryResult r = ex.execute(
                    "SELECT COUNT(*) FROM small JOIN big ON small.code = big.code");
            assertEquals(100L, r.value(0, 0));
        });
    }

    @Test
    public void testFilterSelectivityShrinksSeed() throws Exception {
        disk(ex -> {
            // small 基表 100 行但 code 有索引（NDV=100），WHERE 过滤后估 1 行；
            // big 仅 5 行无过滤。过滤选择性应让 small 成为种子（旧 0.1 硬编码会估 10 行）。
            ex.execute("CREATE TABLE small (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_small ON small (code)");
            ex.execute(insertN("small", 100, i -> "(" + i + ", 'c" + i + "')"));
            ex.execute("CREATE TABLE big (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_big ON big (code)");
            ex.execute("INSERT INTO big VALUES (1, 'c1'), (2, 'c2'), (3, 'c3'), (4, 'c4'), (5, 'c5')");

            String root = explain(ex,
                    "SELECT small.id, big.id FROM small JOIN big ON small.code = big.code "
                            + "WHERE small.code = 'c1'");
            assertTrue("过滤收缩后 small 驱动（Index NLJ inner=big）", root.contains("IndexNLJ inner=big"));
        });
    }

    // ==================== hasIndex：等值连接优先索引内表 ====================

    @Test
    public void testIndexedColumnPreferredAsInner() throws Exception {
        disk(ex -> {
            // 两表各 10 行、等值连接；b.code 有索引 → b 作为索引内表而非哈希/嵌套循环
            ex.execute("CREATE TABLE a (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute(insertN("a", 10, i -> "(" + i + ", 'k" + i + "')"));
            ex.execute("CREATE TABLE b (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_b ON b (code)");
            ex.execute(insertN("b", 10, i -> "(" + i + ", 'k" + i + "')"));

            String root = explain(ex, "SELECT a.id, b.id FROM a JOIN b ON a.code = b.code");
            assertTrue("有索引侧作内表探针", root.contains("IndexNLJ inner=b key=code idx=ix_b"));

            // 对照：c.code 无索引 → 等值连接回落 Hash Join
            ex.execute("CREATE TABLE c (id BIGINT NOT NULL, code VARCHAR, PRIMARY KEY (id))");
            ex.execute(insertN("c", 10, i -> "(" + i + ", 'k" + i + "')"));
            String root2 = explain(ex, "SELECT a.id, c.id FROM a JOIN c ON a.code = c.code");
            assertTrue("无索引等值连接走 Hash Join", root2.contains("HashJoin"));
        });
    }

    // ==================== #46 INDEX_NLJ collation 兼容性 ====================

    @Test
    public void testIndexNljRejectedWhenProbeCollationStricter() throws Exception {
        disk(ex -> {
            // A.name _ci、B.name binary（有二级索引）：比较语义为 _ci（A 侧折叠），binary 探针过严
            // ——'Alice' 与 'alice' 比较相等但字节不同，探针会漏匹配 → 规划期拒绝 INDEX_NLJ。
            ex.execute("CREATE TABLE a (id BIGINT NOT NULL, name VARCHAR COLLATE utf8_general_ci, PRIMARY KEY (id))");
            ex.execute("INSERT INTO a VALUES (1, 'Alice')");
            ex.execute("CREATE TABLE b (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_b ON b (name)");
            ex.execute("INSERT INTO b VALUES (10, 'alice')");

            String root = explain(ex, "SELECT a.id, b.id FROM a JOIN b ON a.name = b.name");
            assertFalse("binary 探针过严应拒绝 INDEX_NLJ", root.contains("IndexNLJ"));

            // 正确性：_ci 比较匹配 'Alice'='alice'，不因漏匹配丢行
            QueryResult r = ex.execute("SELECT COUNT(*) FROM a JOIN b ON a.name = b.name");
            assertEquals(1L, r.value(0, 0));
        });
    }

    // ==================== #59 db 限定列引用参与连接 ====================

    @Test
    public void testDbQualifiedColumnRefsJoinNotCartesian() throws Exception {
        disk(ex -> {
            // 多库：app.a 3 行、app.b 4 行（多一行 bid=4 不匹配）
            ex.execute("CREATE DATABASE app");
            ex.execute("CREATE TABLE app.a (aid BIGINT NOT NULL, x VARCHAR NOT NULL, PRIMARY KEY (aid))");
            ex.execute("INSERT INTO app.a VALUES (1, 'a1'), (2, 'a2'), (3, 'a3')");
            ex.execute("CREATE TABLE app.b (bid BIGINT NOT NULL, y VARCHAR NOT NULL, PRIMARY KEY (bid))");
            ex.execute("INSERT INTO app.b VALUES (1, 'b1'), (2, 'b2'), (3, 'b3'), (4, 'b4')");
            ex.execute("USE app");

            // db 限定列引用（app.a.aid = app.b.bid）：ColumnRefExpr 表名是 "app.a"/"app.b"，
            // 而 FROM 别名是本地名 "a"/"b" —— JoinEdge 必须归一化本地表名才能连接上，
            // 否则等值连接退化为笛卡尔积（NestedLoopJoin 交叉 + 残留过滤）。
            String root = explain(ex,
                    "SELECT * FROM a JOIN b ON app.a.aid = app.b.bid");
            assertTrue("db 限定等值连接应识别连接边（Index NLJ inner 探针）", root.contains("IndexNLJ"));
            assertTrue("内表主键探针 bid", root.contains("pk=bid"));
            assertFalse("不应退化为交叉连接", root.contains("NestedLoopJoin"));

            // 结果正确性：a.aid 1..3 恰命中 b.bid 1..3（b 的 4 不匹配）——若连接边丢失成笛卡尔积，
            // 仍靠残留过滤兜底得 3 行；此断言防谓词丢失导致的漏配/错配。
            QueryResult r = ex.execute(
                    "SELECT COUNT(*) FROM a JOIN b ON app.a.aid = app.b.bid");
            assertEquals(3L, r.value(0, 0));
            // db 限定单表谓词（WHERE app.a.x）应下推到 a 扫描（非笛卡尔积下推正确性）：
            // x='a2' 命中 aid=2（a2 行），恰一行且值正确
            QueryResult q = ex.execute(
                    "SELECT a.aid FROM a JOIN b ON app.a.aid = app.b.bid WHERE app.a.x = 'a2'");
            assertEquals(1, q.rowCount());
            assertEquals(2L, q.value(0, 0));
            // 完整计划（多行，各计划节点一行）：db 限定 WHERE 谓词应下推到 a 扫描
            QueryResult pp = ex.execute(
                    "EXPLAIN SELECT * FROM a JOIN b ON app.a.aid = app.b.bid WHERE app.a.x = 'a2'");
            StringBuilder plan = new StringBuilder();
            for (int i = 0; i < pp.rowCount(); i++) {
                plan.append(pp.value(i, 0)).append('\n');
            }
            assertTrue("db 限定单表谓词下推为扫描过滤: " + plan, plan.toString().contains("filter=(app.a.x = 'a2')"));
        });
    }
}
