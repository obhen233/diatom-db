package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowDiskEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.exec.operator.WindowOp;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * #36 B2：窗口算子排序共享——同 (PARTITION BY, ORDER BY) 规范的多个窗口调用
 * 只分区分组、区内排序一次（partitionSorts 钩子计数），结果与逐调用独立排序一致。
 */
public class ExecutorWindowShareTest {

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
                WindowOp.partitionSorts.set(0);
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

    /** 两个窗口函数共享同一 ORDER BY → 排序 1 次（非 2 次），结果正确。 */
    @Test
    public void testSharedOrderBySortsOnce() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn, "
                    + "SUM(age) OVER (ORDER BY id) AS s FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 1));
            assertEquals(Arrays.asList(30L, 55L, 90L, 115L), col(r, 2));
            assertEquals("shared ORDER BY must sort once per partition", 1, WindowOp.partitionSorts.get());
        });
    }

    /** 两个窗口函数共享同一 PARTITION BY（无 ORDER BY）→ 每分区排序一次，分 3 区 → 3 次。 */
    @Test
    public void testSharedPartitionBySortsPerPartition() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, SUM(age) OVER (PARTITION BY age) AS a, "
                    + "AVG(age) OVER (PARTITION BY age) AS b FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 50L, 35L, 50L), col(r, 1));
            assertEquals(30.0, (Double) r.value(0, 2), 0.0001);
            assertEquals(25.0, (Double) r.value(1, 2), 0.0001);
            assertEquals(35.0, (Double) r.value(2, 2), 0.0001);
            assertEquals(25.0, (Double) r.value(3, 2), 0.0001);
            assertEquals("3 partitions, shared spec sorts once each", 3, WindowOp.partitionSorts.get());
        });
    }

    /** 规范不同（ORDER BY id vs id DESC）→ 不共享，各排序一次。 */
    @Test
    public void testDifferentSpecsDoNotShare() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn, "
                    + "ROW_NUMBER() OVER (ORDER BY id DESC) AS rn2 FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 1));
            assertEquals(Arrays.asList(4L, 3L, 2L, 1L), col(r, 2));
            assertEquals("distinct specs sort independently", 2, WindowOp.partitionSorts.get());
        });
    }

    /** 混合：3 个调用，2 个共享 + 1 个独立 → 2 次排序。 */
    @Test
    public void testMixedShareAndIndependent() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn, "
                    + "SUM(age) OVER (ORDER BY id) AS s, "
                    + "RANK() OVER (ORDER BY age) AS rk FROM users ORDER BY id");
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), col(r, 1));
            assertEquals(Arrays.asList(30L, 55L, 90L, 115L), col(r, 2));
            // age 序：Bob(25),Dave(25),Alice(30),Carol(35) → RANK 1,1,3,4
            assertEquals(Arrays.asList(3L, 1L, 4L, 1L), col(r, 3));
            assertEquals("2 shared + 1 independent spec → 2 sorts", 2, WindowOp.partitionSorts.get());
        });
    }

    /** 多分区 + 多共享调用：2 个分区键 × 1 签名 → 2 次排序。 */
    @Test
    public void testSharedAcrossMultiplePartitions() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE emp (id BIGINT NOT NULL, dept INT NOT NULL, salary INT, PRIMARY KEY (id))");
            ex.execute("INSERT INTO emp VALUES (1, 1, 100), (2, 1, 200), (3, 2, 300), (4, 2, 400), (5, 2, 500)");
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (PARTITION BY dept ORDER BY id) AS rn, "
                    + "SUM(salary) OVER (PARTITION BY dept ORDER BY id) AS s FROM emp ORDER BY id");
            // dept 1：rn 1,2 s 100,300；dept 2：rn 1,2,3 s 300,700,1200
            assertEquals(Arrays.asList(1L, 2L, 1L, 2L, 3L), col(r, 1));
            assertEquals(Arrays.asList(100L, 300L, 300L, 700L, 1200L), col(r, 2));
            assertEquals("2 partitions × 1 shared spec → 2 sorts", 2, WindowOp.partitionSorts.get());
        });
    }

    /** 共享排序含 DESC 与多列 ORDER BY：结构相等才共享。 */
    @Test
    public void testSharedMultiColumnOrderBy() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, ROW_NUMBER() OVER (ORDER BY age, id) AS rn, "
                    + "DENSE_RANK() OVER (ORDER BY age, id) AS dr FROM users ORDER BY id");
            // (age,id) 序：(25,2),(25,4),(30,1),(35,3) → rn 1,2,3,4；dr 1,2,3,4
            assertEquals(Arrays.asList(3L, 1L, 4L, 2L), col(r, 1));
            assertEquals(Arrays.asList(3L, 1L, 4L, 2L), col(r, 2));
            assertEquals(1, WindowOp.partitionSorts.get());
        });
    }

    /** 同一 ORDER BY 但不同 frame 的共享：帧各自独立，仍共享排序。 */
    @Test
    public void testSharedSortWithDifferentFrames() throws Exception {
        both(ex -> {
            seedUsers(ex);
            QueryResult r = ex.execute("SELECT id, SUM(age) OVER (ORDER BY id "
                    + "ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS s1, "
                    + "SUM(age) OVER (ORDER BY id "
                    + "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS s2 FROM users ORDER BY id");
            assertEquals(Arrays.asList(30L, 55L, 90L, 115L), col(r, 1));
            assertEquals(Arrays.asList(30L, 55L, 60L, 60L), col(r, 2));
            assertEquals(1, WindowOp.partitionSorts.get());
        });
    }
}
