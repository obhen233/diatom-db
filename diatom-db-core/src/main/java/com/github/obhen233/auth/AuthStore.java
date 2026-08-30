package com.github.obhen233.auth;

import com.github.obhen233.auth.system.Mask;
import com.github.obhen233.auth.system.Privilege;
import com.github.obhen233.auth.system.RlsPolicy;
import com.github.obhen233.auth.system.Role;
import com.github.obhen233.auth.system.User;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 权限目录持久化（P13）：{@code auth.bin} 全量快照原子重写。
 * <p>
 * 编码（小端）{@code [magic "DIAU"][version=2]} + 用户 / 角色 / 策略 / 掩码四段；字符串用
 * {@code [int len][utf8]}（len=-1 = null）。文件缺失 = 空目录。目录路径为 null 时纯内存
 * （不落盘，重启即失——如 row_mvcc 无数据目录）。
 * <p>
 * P28 用户记录追加 host 字段（version=2）；version=1 旧文件缺 host → 默认 {@code '%'}。
 */
public final class AuthStore {

    private static final byte[] MAGIC = {'D', 'I', 'A', 'U'};
    private static final int VERSION = 2;

    private final Path file;

    public AuthStore(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    /** 读取目录快照；无文件或路径为 null → 空目录。 */
    public AuthData load() {
        try {
            if (file == null || !Files.exists(file)) {
                return new AuthData(new ArrayList<User>(), new ArrayList<Role>(),
                        new ArrayList<RlsPolicy>(), new ArrayList<Mask>());
            }
            byte[] bytes = Files.readAllBytes(file);
            ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            byte[] magic = new byte[4];
            buf.get(magic);
            if (magic[0] != MAGIC[0] || magic[1] != MAGIC[1]
                    || magic[2] != MAGIC[2] || magic[3] != MAGIC[3]) {
                return new AuthData(new ArrayList<User>(), new ArrayList<Role>(),
                        new ArrayList<RlsPolicy>(), new ArrayList<Mask>());
            }
            int version = buf.getInt();
            if (version != 1 && version != VERSION) {
                return new AuthData(new ArrayList<User>(), new ArrayList<Role>(),
                        new ArrayList<RlsPolicy>(), new ArrayList<Mask>());
            }
            boolean hasHost = version >= 2;
            List<User> users = new ArrayList<>();
            int userCount = buf.getInt();
            for (int i = 0; i < userCount; i++) {
                String name = readString(buf);
                String hash = readString(buf);
                boolean active = buf.get() != 0;
                User u = hasHost ? new User(name, readString(buf), hash, active)
                        : new User(name, hash, active); // v1 旧文件 host 缺省 '%'
                int roleCount = buf.getInt();
                for (int j = 0; j < roleCount; j++) {
                    u.grantRole(readString(buf));
                }
                users.add(u);
            }
            List<Role> roles = new ArrayList<>();
            int roleCount = buf.getInt();
            for (int i = 0; i < roleCount; i++) {
                String name = readString(buf);
                Role r = new Role(name);
                int privCount = buf.getInt();
                for (int j = 0; j < privCount; j++) {
                    Privilege.Scope scope = Privilege.Scope.values()[buf.get()];
                    Privilege.Action action = Privilege.Action.values()[buf.get()];
                    String table = readString(buf);
                    String column = readString(buf);
                    r.grant(priv(scope, action, table, column));
                }
                roles.add(r);
            }
            List<RlsPolicy> policies = new ArrayList<>();
            int policyCount = buf.getInt();
            for (int i = 0; i < policyCount; i++) {
                String table = readString(buf);
                String predicate = readString(buf);
                int prCount = buf.getInt();
                Set<String> pr = new HashSet<>();
                for (int j = 0; j < prCount; j++) {
                    pr.add(readString(buf));
                }
                policies.add(new RlsPolicy(table, predicate, pr));
            }
            List<Mask> masks = new ArrayList<>();
            int maskCount = buf.getInt();
            for (int i = 0; i < maskCount; i++) {
                String table = readString(buf);
                String column = readString(buf);
                Mask.Type type = Mask.Type.values()[buf.get()];
                masks.add(new Mask(table, column, type));
            }
            return new AuthData(users, roles, policies, masks);
        } catch (IOException e) {
            // 损坏/不可读 → 按空目录处理（权限目录是增强功能，不应阻断启动）
            return new AuthData(new ArrayList<User>(), new ArrayList<Role>(),
                    new ArrayList<RlsPolicy>(), new ArrayList<Mask>());
        }
    }

    /** 全量快照原子重写：临时文件 + rename。路径为 null 时忽略。 */
    public void save(AuthData data) {
        if (file == null) {
            return;
        }
        try {
            byte[] bytes = encode(data);
            Path dir = file.toAbsolutePath().getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("failed to persist auth catalog: " + e.getMessage(), e);
        }
    }

    private static byte[] encode(AuthData d) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(256);
        try {
            out.write(MAGIC);
            writeInt(out, VERSION);
            writeInt(out, d.users.size());
            for (User u : d.users) {
                writeString(out, u.name());
                writeString(out, u.passwordHash());
                out.write(u.active() ? 1 : 0);
                writeString(out, u.host()); // P28 host 级网络权限
                writeInt(out, u.roles().size());
                for (String r : u.roles()) {
                    writeString(out, r);
                }
            }
            writeInt(out, d.roles.size());
            for (Role r : d.roles) {
                writeString(out, r.name());
                writeInt(out, r.privileges().size());
                for (Privilege p : r.privileges()) {
                    out.write(p.scope().ordinal());
                    out.write(p.action().ordinal());
                    writeString(out, p.table());
                    writeString(out, p.column());
                }
            }
            writeInt(out, d.policies.size());
            for (RlsPolicy p : d.policies) {
                writeString(out, p.table());
                writeString(out, p.predicate());
                writeInt(out, p.roles().size());
                for (String r : p.roles()) {
                    writeString(out, r);
                }
            }
            writeInt(out, d.masks.size());
            for (Mask m : d.masks) {
                writeString(out, m.table());
                writeString(out, m.column());
                out.write(m.type().ordinal());
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static Privilege priv(Privilege.Scope scope, Privilege.Action action, String table, String column) {
        switch (scope) {
            case GLOBAL:
                return Privilege.global(action);
            case TABLE:
                return Privilege.table(action, table);
            default:
                return Privilege.column(action, table, column);
        }
    }

    private static void writeString(java.io.ByteArrayOutputStream out, String s) throws IOException {
        if (s == null) {
            writeInt(out, -1);
            return;
        }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static String readString(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0) {
            return null;
        }
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeInt(java.io.ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    /** 权限目录快照（加载/保存单位）。 */
    public static final class AuthData {
        public final List<User> users;
        public final List<Role> roles;
        public final List<RlsPolicy> policies;
        public final List<Mask> masks;

        public AuthData(List<User> users, List<Role> roles, List<RlsPolicy> policies, List<Mask> masks) {
            this.users = users;
            this.roles = roles;
            this.policies = policies;
            this.masks = masks;
        }
    }
}
