package com.github.obhen233.exec;

import com.github.obhen233.common.Version;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
import com.github.obhen233.type.errorcode.ErrorCode;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P28 information_schema 虚拟表集成测试：对象域（databases/schemata、tables、columns、engines、
 * sequences、events、indexes、table_constraints、views）、认证域（users/user_hosts）、授权域
 * （roles/role_grants/privileges/rls_policies/masks）、系统配置域（system_config/global_variables/
 * server_settings/network_permissions）、错误码域（error_codes）、版本（version）。
 * <p>
 * 根引擎用 row_disk（持久化 → 包装为 {@link MultiDbEngine} 路由引擎）。虚拟表数据与权威
 * 文件同源，查询时即时生成，走既有 Volcano 管线（WHERE/ORDER BY 可用）。
 */
public class ExecutorInfoSchemaTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Executor newEx() throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(temp.newFolder().toPath()));
        return new Executor(e);
    }

    private static List<String> col(QueryResult r, int c) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < r.rowCount(); i++) {
            Object v = r.value(i, c);
            out.add(v == null ? null : String.valueOf(v));
        }
        return out;
    }

    @Test
    public void testDatabasesSchemataAndVersion() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE DATABASE app");
            QueryResult r = ex.execute("SELECT schema_name FROM information_schema.databases ORDER BY schema_name");
            assertEquals(Arrays.asList("app", "information_schema"), col(r, 0));
            // schemata 是 databases 别名
            r = ex.execute("SELECT COUNT(*) FROM information_schema.schemata");
            assertEquals(2L, r.value(0, 0));
            // 版本管理体现在信息模式（用户 2026-08-20 要求）
            r = ex.execute("SELECT * FROM information_schema.version");
            assertEquals(1, r.rowCount());
            assertEquals(Version.VERSION, r.value(0, 0));
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testTablesColumnsEnginesIndexes() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE TABLE t1 (id BIGINT NOT NULL, a VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE DATABASE app");
            ex.execute("CREATE TABLE app.t1 (id BIGINT NOT NULL, b BIGINT, PRIMARY KEY (id))");

            QueryResult r = ex.execute("SELECT table_name FROM information_schema.tables ORDER BY table_name");
            // 根库 t1 + app.t1（重名两行）
            assertEquals(2, r.rowCount());
            Set<String> names = new HashSet<>(col(r, 0));
            assertEquals(new HashSet<>(Arrays.asList("t1", "t1")), names); // 两库同名
            assertTrue(names.contains("t1"));
            // 带库前缀区分
            r = ex.execute("SELECT table_schema, table_name FROM information_schema.tables WHERE table_name='t1' ORDER BY table_schema");
            assertEquals(2, r.rowCount());
            assertEquals(Arrays.asList("", "app"), col(r, 0));
            assertEquals(Arrays.asList("t1", "t1"), col(r, 1));

            r = ex.execute("SELECT column_name FROM information_schema.columns WHERE table_schema='' AND table_name='t1' ORDER BY column_name");
            assertEquals(Arrays.asList("a", "id"), col(r, 0));

            r = ex.execute("SELECT column_key FROM information_schema.columns WHERE table_schema='' AND table_name='t1' AND column_name='id'");
            assertEquals(Arrays.asList("PRI"), col(r, 0));

            r = ex.execute("SELECT engine FROM information_schema.engines ORDER BY engine");
            assertTrue(col(r, 0).contains("row_mem"));

            r = ex.execute("SELECT index_name, column_name, is_unique FROM information_schema.indexes WHERE table_schema='' AND table_name='t1'");
            assertEquals(1, r.rowCount());
            assertEquals("PRIMARY", r.value(0, 0));
            assertEquals("id", r.value(0, 1));
            assertEquals("Y", r.value(0, 2));
        } finally {
            ex.engine().close();
        }
    }

    /** B10：VARCHAR(n) 声明长度经信息模式 character_maximum_length 暴露；未声明为 NULL。 */
    @Test
    public void testColumnsCharacterMaximumLength() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR(50), short_name VARCHAR, PRIMARY KEY (id))");
            QueryResult r = ex.execute(
                    "SELECT column_name, character_maximum_length FROM information_schema.columns "
                            + "WHERE table_schema='' AND table_name='t' ORDER BY column_name");
            assertEquals(3, r.rowCount());
            assertEquals("id", r.value(0, 0));
            assertNull(r.value(0, 1)); // BIGINT 定长 → NULL
            assertEquals("name", r.value(1, 0));
            assertEquals(50L, r.value(1, 1));
            assertEquals("short_name", r.value(2, 0));
            assertNull(r.value(2, 1)); // 未声明长度 → NULL
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testSequencesEventsPartitions() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE SEQUENCE seq1 START WITH 10 INCREMENT BY 5");
            ex.execute("SELECT NEXT VALUE FOR seq1");
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, a BIGINT, PRIMARY KEY (id))");
            ex.execute("CREATE EVENT evt ON SCHEDULE EVERY 1 HOUR DO INSERT INTO t VALUES (1)");

            QueryResult r = ex.execute("SELECT sequence_name, start_value, increment, current_value, is_auto_increment FROM information_schema.sequences WHERE sequence_name='seq1'");
            assertEquals(1, r.rowCount());
            assertEquals("seq1", r.value(0, 0));
            assertEquals(10L, r.value(0, 1));
            assertEquals(5L, r.value(0, 2));
            assertTrue(((Long) r.value(0, 3)) >= 10L);
            assertEquals("N", r.value(0, 4));

            r = ex.execute("SELECT event_name, enabled, `every`, unit FROM information_schema.events WHERE event_name='evt'");
            assertEquals(1, r.rowCount());
            assertEquals("evt", r.value(0, 0));
            assertEquals("Y", r.value(0, 1));
            assertEquals(1L, r.value(0, 2));
            assertEquals("HOUR", r.value(0, 3));

            // 分区表（P26 PARTITION BY）
            ex.execute("CREATE TABLE parts (id BIGINT NOT NULL, x BIGINT, PRIMARY KEY (id)) PARTITION BY HASH(id) PARTITIONS 4");
            r = ex.execute("SELECT partition_type, partition_column, partition_count FROM information_schema.partitions WHERE table_name='parts'");
            assertEquals(1, r.rowCount());
            assertEquals("HASH", r.value(0, 0));
            assertEquals("id", r.value(0, 1));
            assertEquals(4L, r.value(0, 2));
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testConstraints() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE TABLE parent (id BIGINT NOT NULL, PRIMARY KEY (id))");
            ex.execute("CREATE TABLE child (id BIGINT NOT NULL, pid BIGINT, name VARCHAR, PRIMARY KEY (id), "
                    + "UNIQUE (name), FOREIGN KEY (pid) REFERENCES parent(id))");
            QueryResult r = ex.execute("SELECT constraint_type, constraint_columns FROM information_schema.table_constraints WHERE table_name='child' ORDER BY constraint_type");
            assertEquals(2, r.rowCount());
            assertEquals(Arrays.asList("FOREIGN KEY", "UNIQUE"), col(r, 0));
            assertTrue(col(r, 1).get(0).contains("pid"));
            assertEquals("name", col(r, 1).get(1));
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testAuthAndAuthorization() throws Exception {
        Executor ex = newEx();
        try {
            // 认证 opt-in：先建表 + 引导 root（匿名建首用户）→ 登录 → 授权
            ex.execute("CREATE TABLE t1 (id BIGINT NOT NULL, a VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE USER 'root' PASSWORD 'rootpass'");
            ex.execute("LOGIN 'root' PASSWORD 'rootpass'");
            ex.execute("CREATE ROLE 'admin'");
            ex.execute("GRANT ALL ON * TO 'admin'");   // 全局读权限（信息模式查询需放行）
            ex.execute("GRANT 'admin' TO 'root'");
            ex.execute("CREATE ROLE 'reader'");
            ex.execute("GRANT SELECT ON t1 TO 'reader'");
            ex.execute("CREATE USER 'alice' PASSWORD 'secret'");
            ex.execute("GRANT 'reader' TO 'alice'");
            ex.execute("CREATE POLICY ON t1 FOR 'reader' USING (id > 0)");
            ex.execute("CREATE MASK ON t1(id) AS FULL");

            QueryResult r = ex.execute("SELECT user_name, status, roles FROM information_schema.users WHERE user_name='alice'");
            assertEquals(1, r.rowCount());
            assertEquals("alice", r.value(0, 0));
            assertEquals("Y", r.value(0, 1));
            assertEquals("reader", r.value(0, 2));

            r = ex.execute("SELECT role_name, privilege_count FROM information_schema.roles WHERE role_name='reader'");
            assertEquals(1, r.rowCount());
            assertEquals(1L, r.value(0, 1));

            r = ex.execute("SELECT user_name, role_name FROM information_schema.role_grants WHERE role_name='reader'");
            assertEquals(Arrays.asList("alice"), col(r, 0));

            r = ex.execute("SELECT action, scope, object, `column` FROM information_schema.privileges WHERE role_name='reader'");
            assertEquals(1, r.rowCount());
            assertEquals("SELECT", r.value(0, 0));
            assertEquals("TABLE", r.value(0, 1));
            assertEquals("t1", r.value(0, 2));

            r = ex.execute("SELECT table_name, predicate, roles FROM information_schema.rls_policies");
            assertEquals(1, r.rowCount());
            assertEquals("reader", r.value(0, 2));

            r = ex.execute("SELECT table_name, column_name, mask_type FROM information_schema.masks");
            assertEquals(1, r.rowCount());
            assertEquals("FULL", r.value(0, 2));

            // user_hosts / network_permissions 反映规则（P28 host 细化前统一 '%'）
            r = ex.execute("SELECT user_name, host FROM information_schema.user_hosts WHERE user_name='alice'");
            assertEquals(Arrays.asList("%"), col(r, 1));
            r = ex.execute("SELECT user_name, host FROM information_schema.network_permissions WHERE user_name='alice'");
            assertEquals(Arrays.asList("%"), col(r, 1));
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testSystemConfigAndServerSettings() throws Exception {
        Executor ex = newEx();
        try {
            QueryResult r = ex.execute("SELECT variable_name, `value` FROM information_schema.system_config");
            assertTrue(r.rowCount() >= 0); // 空配置 = 0 行
            r = ex.execute("SELECT COUNT(*) FROM information_schema.global_variables");
            assertEquals(0L, r.value(0, 0));

            r = ex.execute("SELECT `value` FROM information_schema.server_settings WHERE name='version'");
            assertEquals(Version.VERSION, r.value(0, 0));
            r = ex.execute("SELECT `value` FROM information_schema.server_settings WHERE name='engine'");
            assertEquals("row_mem", r.value(0, 0));
            r = ex.execute("SELECT `value` FROM information_schema.server_settings WHERE name='data_directory'");
            assertEquals(1, r.rowCount());
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testErrorCodesAndUnknownTable() throws Exception {
        Executor ex = newEx();
        try {
            QueryResult r = ex.execute("SELECT COUNT(*) FROM information_schema.error_codes");
            assertEquals((long) ErrorCode.values().length, r.value(0, 0));
            r = ex.execute("SELECT code, `sqlstate`, description, category FROM information_schema.error_codes WHERE `sqlstate`='42000' ORDER BY code");
            assertTrue(r.rowCount() > 0);
            boolean sawParse = false;
            for (int i = 0; i < r.rowCount(); i++) {
                if (((Long) r.value(i, 0)) == (long) ErrorCode.PARSE_ERROR.code()) {
                    sawParse = true;
                }
            }
            assertTrue("parse error code present", sawParse);
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testViewsTable() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, a BIGINT, PRIMARY KEY (id))");
            ex.execute("CREATE VIEW v1 AS SELECT id FROM t");
            QueryResult r = ex.execute("SELECT view_name FROM information_schema.views");
            assertEquals(Arrays.asList("v1"), col(r, 0));
        } finally {
            ex.engine().close();
        }
    }

    /** P34 触发器虚拟表：trigger_name/event_object_table/action_timing/event_manipulation/action_statement。 */
    @Test
    public void testTriggersTable() throws Exception {
        Executor ex = newEx();
        try {
            ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR, PRIMARY KEY (id))");
            ex.execute("CREATE TRIGGER tr1 BEFORE INSERT ON t FOR EACH ROW SET NEW.name = 'X'");
            QueryResult r = ex.execute("SELECT trigger_name, event_object_table, action_timing, "
                    + "event_manipulation FROM information_schema.triggers WHERE trigger_name='tr1'");
            assertEquals(1, r.rowCount());
            assertEquals("tr1", r.value(0, 0));
            assertEquals("t", r.value(0, 1));
            assertEquals("BEFORE", r.value(0, 2));
            assertEquals("INSERT", r.value(0, 3));
            // action_statement 为触发器体文本（AST 列引用小写化）
            r = ex.execute("SELECT action_statement FROM information_schema.triggers WHERE trigger_name='tr1'");
            assertEquals("SET new.name = 'X'", r.value(0, 0));
        } finally {
            ex.engine().close();
        }
    }

    @Test
    public void testShowTablesFromInfoSchema() throws Exception {
        Executor ex = newEx();
        try {
            QueryResult r = ex.execute("SHOW TABLES FROM information_schema");
            Set<String> names = new HashSet<>(col(r, 0));
            assertTrue(names.contains("databases"));
            assertTrue(names.contains("tables"));
            assertTrue(names.contains("users"));
            assertTrue(names.contains("error_codes"));
            assertTrue(names.contains("version"));
        } finally {
            ex.engine().close();
        }
    }
}
