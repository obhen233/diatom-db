package com.github.obhen233.jdbc.dialect;

import java.util.List;

import javax.persistence.Entity;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.SequenceGenerator;
import javax.persistence.Table;

import com.github.obhen233.jdbc.DiatomDriver;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.cfg.Configuration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P32 Hibernate 端到端冒烟：Hibernate 5.6 经 {@link DiatomDialect} 直连 diatom-db 嵌入式库
 * （jdbc:diatom:&lt;tmp&gt;）。覆盖 hbm2ddl 建表、IDENTITY/SEQUENCE 主键生成、save/update/delete、
 * HQL 查询、分页（PAGE n SIZE m 改写）、方言自动识别（DiatomDialectResolver）。
 *
 * <p>注意：diatom 的 LAST_INSERT_ID 是连接级会话态，故 identity select 走同连接；
 * 强制 {@code use_get_generated_keys=false}（驱动 getGeneratedKeys 返回空结果集）。
 */
public class HibernateSmokeTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Entity
    @Table(name = "users")
    public static class User {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    @Entity
    @Table(name = "seq_users")
    public static class SeqUser {
        @Id
        @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "seq_gen")
        @SequenceGenerator(name = "seq_gen", sequenceName = "test_seq",
                initialValue = 10, allocationSize = 1)
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    private SessionFactory buildFactory(Class<?>... entities) throws Exception {
        String url = "jdbc:diatom:" + temp.newFolder().toPath().toAbsolutePath();
        Configuration cfg = new Configuration()
                .setProperty(AvailableSettings.DRIVER, DiatomDriver.class.getName())
                .setProperty(AvailableSettings.DIALECT, DiatomDialect.class.getName())
                .setProperty(AvailableSettings.URL, url)
                .setProperty(AvailableSettings.HBM2DDL_AUTO, "create")
                .setProperty(AvailableSettings.USE_GET_GENERATED_KEYS, "false");
        for (Class<?> c : entities) {
            cfg.addAnnotatedClass(c);
        }
        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySettings(cfg.getProperties()).build();
        try {
            return cfg.buildSessionFactory(registry);
        } catch (RuntimeException e) {
            StandardServiceRegistryBuilder.destroy(registry);
            throw e;
        }
    }

    /** IDENTITY 自增主键 + save/reload/update/HQL/delete 全链路。 */
    @Test
    public void testIdentityCrudAndHql() throws Exception {
        SessionFactory sf = buildFactory(User.class);
        try {
            Session s = sf.openSession();
            s.getTransaction().begin();
            User u = new User();
            u.setName("alice");
            s.save(u);
            s.getTransaction().commit();
            Long id = u.getId();
            assertNotNull("identity generated key", id);

            s.getTransaction().begin();
            User loaded = s.get(User.class, id);
            assertEquals("alice", loaded.getName());
            loaded.setName("bob");
            s.update(loaded);
            s.getTransaction().commit();

            s.getTransaction().begin();
            // HQL 实体名：嵌套 @Entity 类 Hibernate 以 FQN（setEntityName=getName()）注册，
            // 短名 "User" 不在 entityPersisters 键集，须用 User.class.getName()。
            List<User> users = s.createQuery("from " + User.class.getName() + " u order by u.name").list();
            s.getTransaction().commit();
            assertEquals(1, users.size());
            assertEquals("bob", users.get(0).getName());

            s.getTransaction().begin();
            s.delete(users.get(0));
            s.getTransaction().commit();

            s.getTransaction().begin();
            Long cnt = (Long) s.createQuery("select count(*) from " + User.class.getName()).uniqueResult();
            s.getTransaction().commit();
            assertEquals(Long.valueOf(0L), cnt);
            s.close();
        } finally {
            sf.close();
        }
    }

    /** SEQUENCE 生成器：id 取自 diatom 显式序列（NEXT VALUE FOR）。 */
    @Test
    public void testSequenceGenerator() throws Exception {
        SessionFactory sf = buildFactory(SeqUser.class);
        try {
            Session s = sf.openSession();
            s.getTransaction().begin();
            SeqUser su = new SeqUser();
            su.setName("seq");
            s.save(su);
            s.getTransaction().commit();
            Long id = su.getId();
            assertNotNull("sequence generated key", id);
            assertEquals("首值=initialValue 10", Long.valueOf(10L), id);

            s.getTransaction().begin();
            SeqUser loaded = s.get(SeqUser.class, id);
            s.getTransaction().commit();
            assertEquals("seq", loaded.getName());
            s.close();
        } finally {
            sf.close();
        }
    }

    /** 分页：setFirstResult/setMaxRows → LIMIT max OFFSET first（#22 行偏移语义）。 */
    @Test
    public void testPagination() throws Exception {
        SessionFactory sf = buildFactory(User.class);
        try {
            Session s = sf.openSession();
            s.getTransaction().begin();
            for (int i = 1; i <= 5; i++) {
                User u = new User();
                u.setName("user" + i);
                s.save(u);
            }
            s.getTransaction().commit();

            s.getTransaction().begin();
            // 对齐偏移（firstRow=2,maxResults=2）→ LIMIT 2 OFFSET 2 → 第 3、4 行。
            List<User> page = s.createQuery("from " + User.class.getName() + " u order by u.id")
                    .setFirstResult(2).setMaxResults(2).list();
            s.getTransaction().commit();
            assertEquals(2, page.size());
            assertEquals("user3", page.get(0).getName());
            assertEquals("user4", page.get(1).getName());

            // 非对齐偏移（firstRow=1,maxResults=2）→ LIMIT 2 OFFSET 1 → 第 2、3 行
            // （旧 PAGE first/max 映射无法表达页内偏移，PAGE 0 错返第 1、2 行——#22 修复）。
            s.getTransaction().begin();
            List<User> misaligned = s.createQuery("from " + User.class.getName() + " u order by u.id")
                    .setFirstResult(1).setMaxResults(2).list();
            s.getTransaction().commit();
            assertEquals(2, misaligned.size());
            assertEquals("user2", misaligned.get(0).getName());
            assertEquals("user3", misaligned.get(1).getName());
            s.close();
        } finally {
            sf.close();
        }
    }

    /** 不显式配 hibernate.dialect → 经 DiatomDialectResolver 自动识别。 */
    @Test
    public void testDialectAutoDetectedByResolver() throws Exception {
        String url = "jdbc:diatom:" + temp.newFolder().toPath().toAbsolutePath();
        Configuration cfg = new Configuration()
                .setProperty(AvailableSettings.DRIVER, DiatomDriver.class.getName())
                .setProperty(AvailableSettings.URL, url)
                .setProperty(AvailableSettings.HBM2DDL_AUTO, "create")
                .setProperty(AvailableSettings.USE_GET_GENERATED_KEYS, "false");
        cfg.addAnnotatedClass(User.class);
        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySettings(cfg.getProperties()).build();
        try {
            SessionFactory sf = cfg.buildSessionFactory(registry);
            try {
                assertTrue("resolver 应自动选用 DiatomDialect",
                        ((SessionFactoryImplementor) sf).getDialect() instanceof DiatomDialect);
            } finally {
                sf.close();
            }
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }
}
