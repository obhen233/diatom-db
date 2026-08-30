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

/**
 * #32 P4 ORDER BY 分页 TOP-N 部分排序：验证有界堆部分排序（PAGE/SIZE 前向分页、LIMIT/OFFSET）
 * 的输出与全量排序完全一致（稳定性靠输入序决胜），且倒数页 / DISTINCT 仍走全量排序。
 * <p>
 * 核心不变式：TOP-N 结果必须等于「全量排序结果」的对应切片，逐条断言保证两者严格等价。
 */
public class ExecutorOrderByTopNTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private interface SqlCase {
        void run(Executor ex) throws Exception;
    }

    /** 对 row_mem / row_disk 各跑一遍用例（每引擎独立临时目录）。 */
    private void both(SqlCase body) throws Exception {
        for (boolean disk : new boolean[]{false, true}) {
            StorageEngine e = disk ? RowDiskEngine.factory().create() : RowMemoryEngine.factory().create();
            try {
                e.open(EngineContext.of(temp.newFolder().toPath()));
                body.run(new Executor(e));
            } finally {
                e.close();
            }
        }
    }

    /**
     * t(id, v, w)：v/w 与 id 乱序且含重复，逼使真实排序发生。
     * <pre>
     * id 1→v50 2→v10 3→v30 4→v20 5→v40 6→v10 7→v30 8→v20 9→v10
     * </pre>
     */
    private static void seed(Executor ex) {
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, v INT, w INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 50, 9), (2, 10, 8), (3, 30, 7), (4, 20, 6), "
                + "(5, 40, 5), (6, 10, 4), (7, 30, 3), (8, 20, 2), (9, 10, 1)");
    }

    private static List<Object> col(QueryResult r, int c) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            out.add(r.value(i, c));
        }
        return out;
    }

    // ==================== 升序 TOP-N ====================

    @Test
    public void testTopNAscending() throws Exception {
        both(ex -> {
            seed(ex);
            List<Object> full = col(ex.execute("SELECT id FROM t ORDER BY v, id"), 0);
            assertEquals(Arrays.asList(2L, 6L, 9L, 4L, 8L, 3L, 7L, 5L, 1L), full);
            // PAGE 0 SIZE k = 全量排序前 k（有界堆只保留 k 行）
            assertEquals(full.subList(0, 3), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 0 SIZE 3"), 0));
            assertEquals(full.subList(0, 5), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 0 SIZE 5"), 0));
            // k ≥ 行数 = 全量
            assertEquals(full, col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 0 SIZE 9"), 0));
        });
    }

    // ==================== 降序 + 平键决胜 ====================

    @Test
    public void testTopNDescending() throws Exception {
        both(ex -> {
            seed(ex);
            List<Object> full = col(ex.execute("SELECT id FROM t ORDER BY v DESC, id DESC"), 0);
            assertEquals(Arrays.asList(1L, 5L, 7L, 3L, 8L, 4L, 9L, 6L, 2L), full);
            assertEquals(full.subList(0, 2), col(ex.execute("SELECT id FROM t ORDER BY v DESC, id DESC PAGE 0 SIZE 2"), 0));
            assertEquals(full.subList(0, 4), col(ex.execute("SELECT id FROM t ORDER BY v DESC, id DESC PAGE 0 SIZE 4"), 0));
        });
    }

    // ==================== 深页 ====================

    @Test
    public void testTopNDeeperPage() throws Exception {
        both(ex -> {
            seed(ex);
            List<Object> full = col(ex.execute("SELECT id FROM t ORDER BY v, id"), 0);
            // PAGE 1 SIZE 3：keep=6，排前 6 [2,6,9,4,8,3]，切片 [4,8,3]
            assertEquals(full.subList(3, 6), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 1 SIZE 3"), 0));
            // PAGE 2 SIZE 3：keep=9 覆盖全量 → 切片 [7,5,1]
            assertEquals(full.subList(6, 9), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 2 SIZE 3"), 0));
            // 超页尾：keep=12 > 9 全量排序，切片越过末尾 → 空
            assertEquals(Arrays.asList(), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 3 SIZE 3"), 0));
        });
    }

    // ==================== 行偏移 LIMIT/OFFSET ====================

    @Test
    public void testTopNOffsetLimit() throws Exception {
        both(ex -> {
            seed(ex);
            List<Object> full = col(ex.execute("SELECT id FROM t ORDER BY v, id"), 0);
            // LIMIT 3 OFFSET 2：keep=5，排前 5 [2,6,9,4,8]，切片 [9,4,8]
            assertEquals(full.subList(2, 5), col(ex.execute("SELECT id FROM t ORDER BY v, id LIMIT 3 OFFSET 2"), 0));
            // MySQL 形式 LIMIT m, n（m=偏移）
            assertEquals(full.subList(2, 5), col(ex.execute("SELECT id FROM t ORDER BY v, id LIMIT 2, 3"), 0));
            // 大偏移超出末尾 → 空
            assertEquals(Arrays.asList(), col(ex.execute("SELECT id FROM t ORDER BY v, id LIMIT 3 OFFSET 100"), 0));
        });
    }

    // ==================== 稳定性：全等键 ====================

    /**
     * ORDER BY 常量为全等键：所有键相同，输出 = 输入序（扫描序，非插入序）。核心不变式是
     * TOP-N 前 k 行必须等于同一查询的全量排序结果前缀（两条路径同键同 seq 决胜）。
     */
    @Test
    public void testTopNStableOnEqualKeys() throws Exception {
        both(ex -> {
            seed(ex);
            List<Object> full = col(ex.execute("SELECT id FROM t ORDER BY 1"), 0);
            assertEquals(9, full.size());
            assertEquals(full.subList(0, 4), col(ex.execute("SELECT id FROM t ORDER BY 1 PAGE 0 SIZE 4"), 0));
            assertEquals(full.subList(0, 7), col(ex.execute("SELECT id FROM t ORDER BY 1 PAGE 0 SIZE 7"), 0));
        });
    }

    // ==================== DISTINCT / 倒数页走全量排序 ====================

    @Test
    public void testDistinctFullSort() throws Exception {
        both(ex -> {
            seed(ex);
            // DISTINCT 不裁剪：全量去重后分页
            assertEquals(Arrays.asList(10L, 20L), col(ex.execute("SELECT DISTINCT v FROM t ORDER BY v PAGE 0 SIZE 2"), 0));
            assertEquals(Arrays.asList(30L, 40L), col(ex.execute("SELECT DISTINCT v FROM t ORDER BY v PAGE 1 SIZE 2"), 0));
            assertEquals(Arrays.asList(10L, 20L, 30L, 40L, 50L),
                    col(ex.execute("SELECT DISTINCT v FROM t ORDER BY v"), 0));
        });
    }

    @Test
    public void testBackwardPageFullSort() throws Exception {
        both(ex -> {
            seed(ex);
            List<Object> full = col(ex.execute("SELECT id FROM t ORDER BY v, id"), 0);
            // PAGE -N：须全量排序取尾部（9 行）
            assertEquals(full.subList(6, 9), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE -1 SIZE 3"), 0));
            assertEquals(full.subList(3, 6), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE -2 SIZE 3"), 0));
        });
    }

    // ==================== 较大数据集（堆逐出多次） ====================

    @Test
    public void testTopNLargerDataSet() throws Exception {
        both(ex -> {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, v INT, PRIMARY KEY (id))");
            // v 与 id 反向：id 越大 v 越小 → 升序 = id 降序
            StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");
            for (long i = 1; i <= 60; i++) {
                if (i > 1) {
                    sb.append(", ");
                }
                sb.append("(").append(i).append(", ").append(60 - i).append(")");
            }
            ex.execute(sb.toString());
            List<Object> full = col(ex.execute("SELECT id FROM t ORDER BY v, id"), 0);
            assertEquals(60, full.size());
            assertEquals(full.subList(0, 5), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 0 SIZE 5"), 0));
            assertEquals(full.subList(0, 10), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 0 SIZE 10"), 0));
            assertEquals(full.subList(10, 20), col(ex.execute("SELECT id FROM t ORDER BY v, id PAGE 1 SIZE 10"), 0));
            assertEquals(full.subList(0, 30), col(ex.execute("SELECT id FROM t ORDER BY v, id LIMIT 30 OFFSET 0"), 0));
        });
    }
}
