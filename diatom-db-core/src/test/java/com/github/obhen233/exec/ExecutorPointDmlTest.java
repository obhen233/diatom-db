package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.exec.operator.ScanOp;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;

/**
 * B1-1：UPDATE/DELETE 主键等值 WHERE 走点查（O(1)），避免全表扫描。
 * <p>
 * 用 {@link ScanOp#pointOpens}/{@link ScanOp#seqOpens} 静态计数器断言分流：主键 WHERE
 * 必须触发点查 open 且不触发顺序扫描 open；非主键 WHERE 保持全表扫描。两个引擎各跑一遍。
 */
public class ExecutorPointDmlTest {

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

    private static void resetCounters() {
        ScanOp.pointOpens.set(0);
        ScanOp.seqOpens.set(0);
    }

    private static void seed(Executor ex) {
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 'a', 10), (2, 'b', 20), (3, 'c', 30), (4, 'd', 40)");
    }

    @Test
    public void testUpdatePointKey() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("UPDATE t SET age = 11 WHERE id = 1");
            assertEquals(1, r.affectedRows());
            assertEquals("UPDATE must use point lookup", 1, ScanOp.pointOpens.get());
            assertEquals("UPDATE must not full-scan", 0, ScanOp.seqOpens.get());
            // 数据生效
            QueryResult q = ex.execute("SELECT age FROM t WHERE id = 1");
            assertEquals(11L, q.value(0, 0));
        });
    }

    @Test
    public void testUpdatePointKeyMiss() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("UPDATE t SET age = 99 WHERE id = 999");
            assertEquals(0, r.affectedRows());
            assertEquals(1, ScanOp.pointOpens.get());
            assertEquals(0, ScanOp.seqOpens.get());
        });
    }

    @Test
    public void testDeletePointKey() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("DELETE FROM t WHERE id = 2");
            assertEquals(1, r.affectedRows());
            assertEquals(1, ScanOp.pointOpens.get());
            assertEquals(0, ScanOp.seqOpens.get());
            QueryResult q = ex.execute("SELECT COUNT(*) FROM t");
            assertEquals(3L, q.value(0, 0));
        });
    }

    @Test
    public void testDeletePointKeyMiss() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("DELETE FROM t WHERE id = 42");
            assertEquals(0, r.affectedRows());
            assertEquals(1, ScanOp.pointOpens.get());
            assertEquals(0, ScanOp.seqOpens.get());
        });
    }

    @Test
    public void testNonPkWhereFullScan() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("UPDATE t SET age = 0 WHERE name = 'b'");
            assertEquals(1, r.affectedRows());
            assertEquals("non-pk WHERE must keep full scan", 0, ScanOp.pointOpens.get());
            assertEquals(1, ScanOp.seqOpens.get());
        });
    }

    @Test
    public void testPointKeyWithResidualFilter() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            // 命中主键但残留条件不满足 → 0 affected
            QueryResult r = ex.execute("UPDATE t SET age = 0 WHERE id = 1 AND name = 'zzz'");
            assertEquals(0, r.affectedRows());
            assertEquals(1, ScanOp.pointOpens.get());
            assertEquals(0, ScanOp.seqOpens.get());
            // 数据未被改
            QueryResult q = ex.execute("SELECT age FROM t WHERE id = 1");
            assertEquals(10L, q.value(0, 0));
            // 残留条件满足 → 1 affected
            QueryResult r2 = ex.execute("UPDATE t SET age = 0 WHERE id = 1 AND name = 'a'");
            assertEquals(1, r2.affectedRows());
        });
    }

    @Test
    public void testContradictoryPkConjuncts() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            // WHERE pk=1 AND pk=2：点查取第一个合取（pk=1），残留 pk=2 过滤 → 0 affected
            QueryResult r = ex.execute("DELETE FROM t WHERE id = 1 AND id = 2");
            assertEquals(0, r.affectedRows());
            assertEquals(1, ScanOp.pointOpens.get());
            assertEquals(0, ScanOp.seqOpens.get());
        });
    }

    @Test
    public void testQualifiedColumnPointKey() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("UPDATE t SET age = 5 WHERE t.id = 3");
            assertEquals(1, r.affectedRows());
            assertEquals(1, ScanOp.pointOpens.get());
            assertEquals(0, ScanOp.seqOpens.get());
        });
    }

    @Test
    public void testNoWhereFullScan() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("UPDATE t SET age = 0");
            assertEquals(4, r.affectedRows());
            assertEquals(0, ScanOp.pointOpens.get());
            assertEquals(1, ScanOp.seqOpens.get());
        });
    }

    @Test
    public void testRangeWhereNotPoint() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            QueryResult r = ex.execute("DELETE FROM t WHERE id < 3");
            assertEquals(2, r.affectedRows());
            assertEquals(0, ScanOp.pointOpens.get());
            assertEquals(1, ScanOp.seqOpens.get());
        });
    }

    @Test
    public void testExpressionRightSideNotPoint() throws Exception {
        both(ex -> {
            seed(ex);
            resetCounters();
            // pk = 1+1 是表达式 → detectPointKey 常量求值得 2，仍应点查
            QueryResult r = ex.execute("UPDATE t SET age = 0 WHERE id = 1 + 1");
            assertEquals(1, r.affectedRows());
            assertEquals(1, ScanOp.pointOpens.get());
            assertEquals(0, ScanOp.seqOpens.get());
        });
    }
}
