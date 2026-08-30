package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.exec.operator.IndexNestedLoopJoinOp;
import com.github.obhen233.exec.operator.ScanOp;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * B5-1 #30 二级索引访问路径测试：WHERE 二级索引列点查（命中 / 未命中 / NULL 不入索引）、
 * 等值连接走二级索引探针 + 引擎 lookup 计数、内表下推过滤随探针逐行校验、显式事务中
 * 禁用二级索引访问（row_disk 二级索引不经 overlay，禁用保 read-your-writes）。
 * <p>
 * 二级索引仅 row_disk 引擎支持，用例一律用 {@link RowDiskEngine}。
 * 访问路径分流用 {@link ScanOp#indexOpens} / {@link IndexNestedLoopJoinOp#indexProbes}
 * 静态计数器断言（与 {@code ExecutorPointDmlTest} 的 point/seq 计数同模式）。
 */
public class SecondaryIndexJoinTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    /** 打开 row_disk 引擎并跑用例（每用例独立临时目录）。 */
    private void disk(SqlCase body) throws Exception {
        StorageEngine e = RowDiskEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        try {
            body.run(new Executor(e));
        } finally {
            e.close();
        }
    }

    private static List<Object> col(QueryResult r, int c) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            out.add(r.value(i, c));
        }
        return out;
    }

    /** 建表 + 二级索引 + 数据（含一条 NULL 城市行，NULL 不入索引）。 */
    private static void seed(Executor ex) {
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, city VARCHAR, age INT, PRIMARY KEY (id))");
        ex.execute("CREATE INDEX ix_city ON t (city)");
        ex.execute("INSERT INTO t VALUES (1, 'beijing', 40), (2, 'beijing', 40), (3, 'shanghai', 20), (4, NULL, 50)");
    }

    // ==================== WHERE 二级索引列点查 ====================

    @Test
    public void testWhereSecondaryIndexPointLookup() throws Exception {
        disk(ex -> {
            seed(ex);
            ScanOp.indexOpens.set(0);
            // 命中：索引点查 1 次，返回城市相等的两行；NULL 行不入索引不出现在结果
            QueryResult r = ex.execute("SELECT id FROM t WHERE city = 'beijing' ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L), col(r, 0));
            assertEquals("secondary index point lookup", 1, ScanOp.indexOpens.get());
            // 未命中：索引路径返回空
            assertEquals(0, ex.execute("SELECT id FROM t WHERE city = 'nonexistent'").rowCount());
            // 非索引列等值 → 不误走索引（全表扫描）
            ScanOp.indexOpens.set(0);
            ScanOp.seqOpens.set(0);
            assertEquals(2L, ex.execute("SELECT COUNT(*) FROM t WHERE age = 40").value(0, 0));
            assertEquals(1, ScanOp.seqOpens.get());
            assertEquals(0, ScanOp.indexOpens.get());
            // 计划形状：索引访问路径而非 point-lookup / 全表扫描
            QueryResult plan = ex.execute("EXPLAIN SELECT id FROM t WHERE city = 'beijing'");
            String root = (String) plan.value(0, 0);
            assertTrue(root, root.contains("[index-lookup idx=ix_city col=city]"));
            // B5-1 #31：行数估计用列去重值数（NDV=2）→ base/NDV = 4/2 = 2，不再硬编码 10%
            assertTrue(root, root.contains("estRows=2"));
        });
    }

    @Test
    public void testWhereSecondaryIndexOnVarcharGbk() throws Exception {
        disk(ex -> {
            // 中文城市名 + 非二进制排序规则（GBK 编码入库，索引键随列字符集）
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, city VARCHAR CHARACTER SET gbk, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_city ON t (city)");
            ex.execute("INSERT INTO t VALUES (1, '北京'), (2, '上海')");
            ScanOp.indexOpens.set(0);
            QueryResult r = ex.execute("SELECT id FROM t WHERE city = '北京'");
            assertEquals(Arrays.asList(1L), col(r, 0));
            assertEquals(1, ScanOp.indexOpens.get());
        });
    }

    // ==================== 等值连接走二级索引探针 ====================

    @Test
    public void testJoinSecondaryIndexProbe() throws Exception {
        disk(ex -> {
            ex.execute("CREATE TABLE cities (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
            ex.execute("INSERT INTO cities VALUES (1, 'beijing'), (2, 'shanghai'), (3, 'guangzhou')");
            ex.execute("CREATE TABLE employees (id BIGINT NOT NULL, city_code VARCHAR, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_city ON employees (city_code)");
            ex.execute("INSERT INTO employees VALUES (1, 'beijing', 'a'), (2, 'shanghai', 'b'), "
                    + "(3, 'beijing', 'c'), (4, 'guangzhou', 'd'), (5, 'shenzhen', 'e')");
            IndexNestedLoopJoinOp.indexProbes.set(0);
            // 等值连接：employees.city_code 二级索引探针（beijing 命中两行，同值多行）
            QueryResult r = ex.execute(
                    "SELECT cities.name, employees.name FROM cities JOIN employees "
                            + "ON cities.name = employees.city_code ORDER BY employees.id");
            assertEquals(4, r.rowCount());
            assertEquals("beijing", r.value(0, 0));
            assertEquals("a", r.value(0, 1));
            assertEquals("shanghai", r.value(1, 0));
            assertEquals("b", r.value(1, 1));
            assertEquals("beijing", r.value(2, 0));
            assertEquals("c", r.value(2, 1));
            assertEquals("guangzhou", r.value(3, 0));
            assertEquals("d", r.value(3, 1));
            assertTrue("secondary index probe", IndexNestedLoopJoinOp.indexProbes.get() >= 1);
            // 计划形状：IndexNLJ key=city_code idx=ix_city（二级索引探针，内表别名=表名无 AS 后缀）
            QueryResult plan = ex.execute(
                    "EXPLAIN SELECT cities.name, employees.name FROM cities JOIN employees "
                            + "ON cities.name = employees.city_code");
            String root = (String) plan.value(0, 0);
            assertTrue(root, root.contains("IndexNLJ inner=employees key=city_code idx=ix_city"));
        });
    }

    @Test
    public void testJoinSecondaryIndexProbeWithInnerFilter() throws Exception {
        disk(ex -> {
            // 种子（cities）1 行、内表（employees）5 行过滤后估 1 行 → 1 vs 1 平局取首表 cities，
            // employees 仍为 INDEX_NLJ 内表（city_code 有二级索引），内表下推过滤随探针校验。
            ex.execute("CREATE TABLE cities (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id))");
            ex.execute("INSERT INTO cities VALUES (1, 'beijing')");
            ex.execute("CREATE TABLE employees (id BIGINT NOT NULL, city_code VARCHAR, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE INDEX ix_city ON employees (city_code)");
            ex.execute("INSERT INTO employees VALUES (1, 'beijing', 'a'), (2, 'shanghai', 'b'), "
                    + "(3, 'beijing', 'c'), (4, 'guangzhou', 'd'), (5, 'shenzhen', 'e')");
            // 内表下推过滤（employees.name <> 'a'）随探针命中逐行校验：beijing 的 'a' 被剔除，只剩 'c'
            QueryResult r = ex.execute(
                    "SELECT cities.name, employees.name FROM cities JOIN employees "
                            + "ON cities.name = employees.city_code "
                            + "WHERE employees.name <> 'a' ORDER BY employees.id");
            assertEquals(1, r.rowCount());
            assertEquals("beijing", r.value(0, 0));
            assertEquals("c", r.value(0, 1));
            // 计划仍走二级索引探针（内表过滤被携带而非丢失）
            QueryResult plan = ex.execute(
                    "EXPLAIN SELECT cities.name, employees.name FROM cities JOIN employees "
                            + "ON cities.name = employees.city_code "
                            + "WHERE employees.name <> 'a'");
            String root = (String) plan.value(0, 0);
            assertTrue(root, root.contains("IndexNLJ inner=employees key=city_code idx=ix_city"));
        });
    }

    // ==================== 显式事务中禁用二级索引访问 ====================

    @Test
    public void testExplicitTransactionDisablesIndexAccess() throws Exception {
        disk(ex -> {
            seed(ex);
            ex.execute("BEGIN");
            ex.execute("INSERT INTO t VALUES (5, 'beijing', 60)");
            ScanOp.indexOpens.set(0);
            // 事务内禁用二级索引 → 全表扫描 + overlay 合并 → 能看到未提交行（read-your-writes）
            QueryResult r = ex.execute("SELECT id FROM t WHERE city = 'beijing' ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 5L), col(r, 0));
            assertEquals("index access disabled in explicit txn", 0, ScanOp.indexOpens.get());
            // 提交后恢复二级索引访问
            ex.execute("COMMIT");
            ScanOp.indexOpens.set(0);
            QueryResult r2 = ex.execute("SELECT id FROM t WHERE city = 'beijing' ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 5L), col(r2, 0));
            assertEquals(1, ScanOp.indexOpens.get());
        });
    }
}
