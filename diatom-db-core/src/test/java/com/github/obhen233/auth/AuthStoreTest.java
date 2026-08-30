package com.github.obhen233.auth;

import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.auth.system.RlsPolicy;
import com.github.obhen233.auth.system.Role;
import com.github.obhen233.auth.system.User;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * P13 权限目录持久化单元测试：用户/角色/权限/策略/掩码 全量快照原子重写 + 读回。
 */
public class AuthStoreTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static AuthStore.AuthData sample() {
        User u = new User("alice", "iter:salt:hash", true);
        u.grantRole("reader");
        Role r = new Role("reader");
        r.grant(Privilege.table(Privilege.Action.SELECT, "users"));
        r.grant(Privilege.column(Privilege.Action.INSERT, "users", "name"));
        ArrayList<RlsPolicy> policies = new ArrayList<>();
        policies.add(new RlsPolicy("orders", "amount > 100", Collections.singleton("reader")));
        ArrayList<Mask> masks = new ArrayList<>();
        masks.add(new Mask("users", "phone", Mask.Type.PARTIAL));
        return new AuthStore.AuthData(Collections.singletonList(u), Collections.singletonList(r),
                policies, masks);
    }

    @Test
    public void testSaveLoadRoundTrip() throws Exception {
        Path file = temp.newFolder("auth").toPath().resolve("auth.bin");
        AuthStore store = new AuthStore(file);
        store.save(sample());

        AuthStore reopened = new AuthStore(file);
        AuthStore.AuthData d = reopened.load();
        assertEquals(1, d.users.size());
        User u = d.users.get(0);
        assertEquals("alice", u.name());
        assertEquals("iter:salt:hash", u.passwordHash());
        assertTrue(u.active());
        assertEquals(Collections.singleton("reader"), u.roles());

        assertEquals(1, d.roles.size());
        Role r = d.roles.get(0);
        assertEquals("reader", r.name());
        assertEquals(2, r.privileges().size());
        assertTrue("table SELECT should be read back",
                r.privileges().contains(Privilege.table(Privilege.Action.SELECT, "users")));

        assertEquals(1, d.policies.size());
        RlsPolicy p = d.policies.get(0);
        assertEquals("orders", p.table());
        assertEquals("amount > 100", p.predicate());
        assertEquals(Collections.singleton("reader"), p.roles());

        assertEquals(1, d.masks.size());
        Mask m = d.masks.get(0);
        assertEquals("users", m.table());
        assertEquals("phone", m.column());
        assertEquals(Mask.Type.PARTIAL, m.type());
    }

    @Test
    public void testMissingFileLoadsEmpty() {
        AuthStore store = new AuthStore(temp.getRoot().toPath().resolve("nope.bin"));
        AuthStore.AuthData d = store.load();
        assertNotNull(d);
        assertTrue(d.users.isEmpty());
        assertTrue(d.roles.isEmpty());
        assertTrue(d.policies.isEmpty());
        assertTrue(d.masks.isEmpty());
    }

    @Test
    public void testNullPathIsInMemoryOnly() {
        AuthStore store = new AuthStore(null);
        store.save(sample()); // 不抛
        AuthStore.AuthData d = store.load();
        assertTrue("null path load returns empty", d.users.isEmpty());
    }
}
