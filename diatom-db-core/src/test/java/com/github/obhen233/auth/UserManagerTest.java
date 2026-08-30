package com.github.obhen233.auth;

import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.auth.system.User;
import org.junit.Test;

import java.util.Collections;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * P13 权限目录 CRUD + 有效权限计算单元测试：用户/角色/权限/RLS/掩码、can()、readableColumns()。
 */
public class UserManagerTest {

    private static UserManager mem() {
        return new UserManager(new AuthStore(null));
    }

    @Test
    public void testUserRolePrivilegeCrud() {
        UserManager um = mem();
        assertFalse("no users initially", um.hasUsers());
        um.createUser("alice", "hash", true);
        um.createRole("reader");
        um.grantPrivilege("reader", Privilege.table(Privilege.Action.SELECT, "users"));
        um.grantRoleToUser("reader", "alice");

        assertTrue(um.hasUsers());
        User alice = um.user("ALICE");
        assertEquals("alice", alice.name());
        assertEquals(Collections.singleton("reader"), alice.roles());

        assertTrue("table SELECT granted", um.can(alice, Privilege.Action.SELECT, "users", null));
        assertFalse("no INSERT on users", um.can(alice, Privilege.Action.INSERT, "users", null));
        assertFalse("no SELECT on other table", um.can(alice, Privilege.Action.SELECT, "orders", null));

        um.revokePrivilege("reader", Privilege.table(Privilege.Action.SELECT, "users"));
        assertFalse("revoked SELECT no longer granted", um.can(alice, Privilege.Action.SELECT, "users", null));

        um.dropUser("alice");
        assertNull(um.user("alice"));
        um.dropRole("reader");
        assertNull(um.role("reader"));
    }

    @Test
    public void testGlobalPrivilegeCoversAll() {
        UserManager um = mem();
        um.createUser("root", "h", true);
        um.createRole("admin");
        um.grantPrivilege("admin", Privilege.global(Privilege.Action.ALL));
        um.grantRoleToUser("admin", "root");
        User root = um.user("root");
        assertTrue(um.can(root, Privilege.Action.SELECT, "any_table", "any_col"));
        assertTrue(um.can(root, Privilege.Action.DELETE, "x", null));
        assertNull("GLOBAL read = all columns", um.readableColumns(root, "users"));
    }

    @Test
    public void testColumnLevelReadableColumns() {
        UserManager um = mem();
        um.createUser("alice", "h", true);
        um.createRole("partial");
        um.grantPrivilege("partial", Privilege.column(Privilege.Action.SELECT, "users", "name"));
        um.grantRoleToUser("partial", "alice");
        User alice = um.user("alice");

        Set<String> cols = um.readableColumns(alice, "users");
        assertEquals(Collections.singleton("name"), cols);
        assertTrue("name column readable", cols.contains("name"));
        assertFalse("id column NOT readable", cols.contains("id"));

        // 列级 SELECT 不覆盖该表任意列的写判定
        assertFalse(um.can(alice, Privilege.Action.INSERT, "users", null));
        assertFalse(um.can(alice, Privilege.Action.SELECT, "orders", "name"));
    }

    @Test
    public void testTableLevelReadableColumnsIsAll() {
        UserManager um = mem();
        um.createUser("bob", "h", true);
        um.createRole("reader");
        um.grantPrivilege("reader", Privilege.table(Privilege.Action.SELECT, "users"));
        um.grantRoleToUser("reader", "bob");
        assertNull("TABLE SELECT = all columns", um.readableColumns(um.user("bob"), "users"));
    }

    @Test
    public void testPoliciesAndMasks() {
        UserManager um = mem();
        um.createRole("vp");
        um.createPolicy("orders", "amount > 100", Collections.singleton("vp"));
        um.createPolicy("orders", "region = 'cn'", Collections.<String>emptySet()); // FOR ALL 覆盖
        assertEquals(2, um.policiesFor("orders").size());
        assertTrue(um.policiesFor("orders").get(0).appliesTo(Collections.singleton("vp")));
        assertFalse(um.policiesFor("orders").get(0).appliesTo(Collections.<String>emptySet())); // {vp} 策略不适用匿名
        assertTrue(um.policiesFor("orders").get(1).appliesTo(Collections.<String>emptySet())); // FOR ALL 策略适用全部

        um.createMask("users", "phone", Mask.Type.PARTIAL);
        assertEquals(Mask.Type.PARTIAL, um.maskFor("USERS", "PHONE").type());
        um.dropMask("users", "phone");
        assertNull(um.maskFor("users", "phone"));

        um.dropPolicy("orders");
        assertTrue(um.policiesFor("orders").isEmpty());
    }
}
