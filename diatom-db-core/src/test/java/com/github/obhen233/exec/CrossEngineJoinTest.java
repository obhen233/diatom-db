package com.github.obhen233.exec;

import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.MixStorageEngine;
import com.github.obhen233.engine.StorageEngine;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * P17 跨引擎 JOIN：行式（row_mem）表与列式（col_disk）表同库连接。
 * <p>
 * 优化器经 MixStorageEngine 按表路由 stats/scan/get，跨引擎哈希连接与主键 Index NLJ
 * 均正确；EXPLAIN 显示跨引擎计划形状。
 */
public class CrossEngineJoinTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final class Holder {
        final StorageEngine engine;
        final Executor ex;

        Holder(StorageEngine engine) {
            this.engine = engine;
            this.ex = new Executor(engine);
        }
    }

    private static Holder mix(Path dir) throws Exception {
        return new Holder(MixStorageEngine.create("row_mem", EngineContext.of(dir)));
    }

    /**
     * customers（row_mem）3 行；orders（col_disk）100 行，customer_id 值 1..3 循环。
     * 返回 Holder（调用方 finally 关闭引擎）。
     */
    private static Holder seed(Holder h) {
        h.ex.execute("CREATE TABLE customers (id BIGINT NOT NULL, name VARCHAR NOT NULL, PRIMARY KEY (id)) ENGINE=row_mem");
        h.ex.execute("INSERT INTO customers VALUES (1, 'c1'), (2, 'c2'), (3, 'c3')");
        h.ex.execute("CREATE TABLE orders (id BIGINT NOT NULL, customer_id BIGINT, amount INT, PRIMARY KEY (id)) ENGINE=col_disk");
        StringBuilder sb = new StringBuilder("INSERT INTO orders VALUES ");
        for (int i = 1; i <= 100; i++) {
            if (i > 1) {
                sb.append(", ");
            }
            sb.append('(').append(i).append(", ").append(((i - 1) % 3) + 1).append(", ").append(i).append(')');
        }
        h.ex.execute(sb.toString());
        return h;
    }

    /** 跨引擎哈希连接：orders.customer_id（非主键）→ build 小侧（customers）。 */
    @Test
    public void testCrossEngineHashJoin() throws Exception {
        Holder h = seed(mix(temp.newFolder().toPath()));
        try {
            assertEquals(100L, h.ex.execute(
                    "SELECT COUNT(*) FROM customers JOIN orders ON customers.id = orders.customer_id").value(0, 0));
            QueryResult r = h.ex.execute(
                    "EXPLAIN SELECT * FROM customers JOIN orders ON customers.id = orders.customer_id");
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("HashJoin build=left on=(customers.id = orders.customer_id)"));
        } finally {
            h.engine.close();
        }
    }

    /** 跨引擎主键 Index NLJ：orders.id 是主键 → 内表 orders 走主键探针。 */
    @Test
    public void testCrossEngineIndexNlj() throws Exception {
        Holder h = seed(mix(temp.newFolder().toPath()));
        try {
            assertEquals(3L, h.ex.execute(
                    "SELECT COUNT(*) FROM customers JOIN orders ON customers.id = orders.id").value(0, 0));
            QueryResult r = h.ex.execute(
                    "EXPLAIN SELECT * FROM customers JOIN orders ON customers.id = orders.id");
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("IndexNLJ inner=orders pk=id on=(customers.id = orders.id)"));
            // 结果正确性：三行匹配（orders.id ∈ {1,2,3}）
            QueryResult res = h.ex.execute(
                    "SELECT customers.name, orders.amount FROM customers JOIN orders ON customers.id = orders.id ORDER BY orders.id");
            assertEquals(3, res.rowCount());
            assertEquals("c1", res.value(0, 0));
            assertEquals(1L, res.value(0, 1));
            assertEquals("c3", res.value(2, 0));
            assertEquals(3L, res.value(2, 1));
        } finally {
            h.engine.close();
        }
    }

    /** 跨引擎谓词下推 + 小表驱动大表：单表谓词下推到行式表扫描，连接只处理命中行。 */
    @Test
    public void testCrossEnginePushdownAndSmallDrivesBig() throws Exception {
        Holder h = seed(mix(temp.newFolder().toPath()));
        try {
            // c2（id=2）匹配 customer_id=2 的订单：i%3==2 → 33 行
            assertEquals(33L, h.ex.execute(
                    "SELECT COUNT(*) FROM customers c JOIN orders o ON c.id = o.customer_id AND c.name = 'c2'").value(0, 0));
            QueryResult r = h.ex.execute(
                    "EXPLAIN SELECT * FROM customers c JOIN orders o ON c.id = o.customer_id AND c.name = 'c2'");
            assertEquals(3, r.rowCount());
            String root = (String) r.value(0, 0);
            assertTrue(root, root.contains("HashJoin build=left on=(c.id = o.customer_id)"));
            assertTrue((String) r.value(1, 0), ((String) r.value(1, 0)).contains("Scan customers AS c"));
            assertTrue((String) r.value(1, 0), ((String) r.value(1, 0)).contains("filter=(c.name = 'c2')"));
            assertTrue((String) r.value(2, 0), ((String) r.value(2, 0)).contains("Scan orders AS o estRows=100"));
            // 命中订单金额最小 = 2（i=2,5,8,...）
            assertEquals(2L, h.ex.execute(
                    "SELECT o.amount FROM customers c JOIN orders o ON c.id = o.customer_id AND c.name = 'c2' ORDER BY o.amount").value(0, 0));
        } finally {
            h.engine.close();
        }
    }
}
