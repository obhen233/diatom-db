package com.github.obhen233.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P34 Web 管理控制台：集群节点注册表（内存线程安全 + 可选持久化）。
 * <p>
 * 注意：这只是 Web 控制台的「节点清单」；真正的主从复制/选举/故障转移是 P19 Raft
 * （{@code cluster/} 包），本类不实现复制语义。
 * <p>
 * 持久化：{@code dbPath != null} 时写入 {@code cluster.json}（临时文件 + 原子 rename，
 * 同 Catalog 模式），重启恢复注册的节点。
 */
public final class ClusterManager {

    private static final String FILE = "cluster.json";
    private static final String TMP = "cluster.json.tmp";

    private final Path dbPath;
    private final ConcurrentMap<String, ClusterNode> nodes = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);

    public ClusterManager(Path dbPath) {
        this.dbPath = dbPath;
        load();
    }

    /** 注册节点（校验 host/port/name；返回分配的短 id）。 */
    public String register(String host, int port, String name) {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("host must be non-empty");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("invalid port: " + port);
        }
        String nm = (name == null || name.trim().isEmpty()) ? host + ":" + port : name.trim();
        // 去重：同 host:port 已注册则返回既有 id（幂等）
        for (ClusterNode n : nodes.values()) {
            if (n.getHost().equalsIgnoreCase(host.trim()) && n.getPort() == port) {
                return n.getId();
            }
        }
        String id = "n" + nextId.getAndIncrement();
        nodes.put(id, new ClusterNode(id, nm, host.trim(), port));
        persist();
        return id;
    }

    /** 全部注册节点（按 id 排序）。 */
    public List<ClusterNode> list() {
        List<ClusterNode> out = new ArrayList<>(nodes.values());
        out.sort((a, b) -> a.getId().compareTo(b.getId()));
        return out;
    }

    /** 取节点；不存在返回 null。 */
    public ClusterNode get(String id) {
        return nodes.get(id);
    }

    /** 移除节点；不存在返回 false。 */
    public boolean remove(String id) {
        boolean removed = nodes.remove(id) != null;
        if (removed) {
            persist();
        }
        return removed;
    }

    // ==================== 持久化（cluster.json，临时文件 + 原子 rename） ====================

    private void load() {
        if (dbPath == null) {
            return;
        }
        Path f = dbPath.resolve(FILE);
        if (!Files.exists(f)) {
            return;
        }
        try {
            byte[] data = Files.readAllBytes(f);
            @SuppressWarnings("unchecked")
            List<ClusterNode> list = Json.fromBytes(data, List.class);
            for (Object o : list) {
                try {
                    ClusterNode n = Json.fromBytes(Json.toBytes(o), ClusterNode.class);
                    if (n.getId() != null && n.getHost() != null && n.getPort() > 0) {
                        nodes.put(n.getId(), n);
                        int numeric = parseNumeric(n.getId());
                        if (numeric >= nextId.get()) {
                            nextId.set(numeric + 1);
                        }
                    }
                } catch (RuntimeException ignore) {
                    // 单条损坏忽略
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read cluster registry: " + f, e);
        }
    }

    private void persist() {
        if (dbPath == null) {
            return;
        }
        try {
            Files.createDirectories(dbPath);
            byte[] data = Json.toBytes(new ArrayList<>(nodes.values()));
            Path tmp = dbPath.resolve(TMP);
            Files.write(tmp, data);
            Files.move(tmp, dbPath.resolve(FILE), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("cannot persist cluster registry: " + dbPath, e);
        }
    }

    private static int parseNumeric(String id) {
        if (id != null && id.length() > 1 && Character.isDigit(id.charAt(1))) {
            try {
                return Integer.parseInt(id.substring(1));
            } catch (NumberFormatException ignore) {
                // fallthrough
            }
        }
        return 0;
    }

    static String normalize(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
