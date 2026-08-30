package com.github.obhen233.web;

import com.github.obhen233.net.client.NetClient;
import com.github.obhen233.net.protocol.ResultPacket;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P34 Web 管理控制台：集群控制器（/api/cluster/*）。
 * <p>
 * 经 {@link NetClient}（protocol 模块既有线协议）与注册节点通信：健康探测、远程查询、
 * 远程 Schema 清单。注意 NetClient 不带认证——若目标节点要求登录，会返回
 * {@code ok:false + "authentication required"}（管理控制台可接受）。
 * <p>
 * 本控制器只做「多节点管控」；Raft 复制/选举/故障转移在 P19 {@code cluster/} 包，不在本类。
 */
public final class ClusterController {

    /** #28/#29：远程节点读写超时（毫秒）——节点宕机/挂死时 fetch 不无限阻塞，超时转错误 JSON。 */
    private static final int DEFAULT_REMOTE_TIMEOUT_MILLIS = 5000;

    private final ClusterManager manager;
    private final int readTimeoutMillis;

    public ClusterController(ClusterManager manager) {
        this(manager, DEFAULT_REMOTE_TIMEOUT_MILLIS);
    }

    /** #29：可配读超时（毫秒，测试用短值）。 */
    public ClusterController(ClusterManager manager, int readTimeoutMillis) {
        this.manager = manager;
        this.readTimeoutMillis = readTimeoutMillis;
    }

    /** #29：有限读超时的 NetClient（UTF-8 不发握手，等同 2 参构造行为）。 */
    private NetClient client(ClusterNode node) throws IOException {
        return new NetClient(node.getHost(), node.getPort(),
                java.nio.charset.StandardCharsets.UTF_8, readTimeoutMillis);
    }

    /** 全部注册节点（纯注册表数据）。 */
    public List<ClusterNode> nodes() {
        return manager.list();
    }

    /** 注册节点；返回 {@code {ok, id, node}}。 */
    public Map<String, Object> register(ClusterNode node) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String id = manager.register(node.getHost(), node.getPort(), node.getName());
            out.put("ok", true);
            out.put("id", id);
            out.put("node", manager.get(id));
        } catch (IllegalArgumentException e) {
            out.put("ok", false);
            out.put("error", e.getMessage());
        }
        return out;
    }

    /** 移除节点；返回 {@code {ok}}。 */
    public Map<String, Object> remove(String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", manager.remove(id));
        if (!Boolean.TRUE.equals(out.get("ok"))) {
            out.put("error", "no such node: " + id);
        }
        return out;
    }

    /**
     * 健康探测：Socket 连通 + 发 SELECT 1（P31 起无 FROM 合法）验证协议。
     * 返回 {@code {ok, online, latencyMs, address, error?}}。
     */
    public Map<String, Object> health(String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        ClusterNode node = manager.get(id);
        if (node == null) {
            out.put("ok", false);
            out.put("online", false);
            out.put("error", "no such node: " + id);
            return out;
        }
        long start = System.nanoTime();
        try (NetClient client = client(node)) {
            ResultPacket r = client.execute("SELECT 1");
            long latency = (System.nanoTime() - start) / 1_000_000L;
            out.put("ok", r.kind() != ResultPacket.Kind.ERROR);
            out.put("online", true);
            out.put("latencyMs", latency);
            out.put("address", node.address());
            if (r.kind() == ResultPacket.Kind.ERROR) {
                out.put("error", r.errorMessage());
            }
        } catch (IOException e) {
            out.put("ok", false);
            out.put("online", false);
            out.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return out;
    }

    /**
     * 远程查询：把结果包映射为与 /api/query 相同 JSON
     * （{@code ok/message/affectedRows/isQuery/columns/types/rows/truncated/error/line/col/code}）。
     */
    public Map<String, Object> query(ClusterQueryRequest req) {
        Map<String, Object> out = new LinkedHashMap<>();
        ClusterNode node = manager.get(req.getNodeId());
        if (node == null) {
            return error("no such node: " + req.getNodeId(), 0, 0);
        }
        try (NetClient client = client(node)) {
            ResultPacket r = client.execute(req.getSql());
            switch (r.kind()) {
                case OK:
                    out.put("ok", true);
                    out.put("message", r.message());
                    out.put("affectedRows", r.affectedRows());
                    out.put("isQuery", false);
                    break;
                case QUERY:
                    out.put("ok", true);
                    out.put("isQuery", true);
                    out.put("columns", r.columns());
                    out.put("types", r.types());
                    List<Object[]> all = r.rows();
                    int cap = req.getMaxRows() > 0 ? req.getMaxRows() : Integer.MAX_VALUE;
                    boolean truncated = all.size() > cap;
                    List<Object> rows = new ArrayList<>(Math.min(all.size(), cap));
                    int n = Math.min(all.size(), cap);
                    for (int i = 0; i < n; i++) {
                        Object[] src = all.get(i);
                        List<Object> row = new ArrayList<>(src.length);
                        java.util.Collections.addAll(row, src);
                        rows.add(row);
                    }
                    out.put("rows", rows);
                    out.put("truncated", truncated);
                    break;
                case ERROR:
                    return error(r.errorMessage(), r.errorLine(), r.errorCol());
                default:
                    return error("unknown result kind", 0, 0);
            }
            return out;
        } catch (IOException e) {
            return error(e.getMessage() == null ? e.toString() : e.getMessage(), 0, 0);
        }
    }

    /** 远程 Schema：{@code listTables()} → {@code {ok, tables:[...]}}。 */
    public Map<String, Object> schema(String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        ClusterNode node = manager.get(id);
        if (node == null) {
            return error("no such node: " + id, 0, 0);
        }
        try (NetClient client = client(node)) {
            ResultPacket r = client.listTables();
            if (r.kind() == ResultPacket.Kind.ERROR) {
                return error(r.errorMessage(), r.errorLine(), r.errorCol());
            }
            List<String> tables = new ArrayList<>();
            for (Object[] row : r.rows()) {
                tables.add(row.length > 0 && row[0] != null ? String.valueOf(row[0]) : "");
            }
            out.put("ok", true);
            out.put("tables", tables);
            return out;
        } catch (IOException e) {
            return error(e.getMessage() == null ? e.toString() : e.getMessage(), 0, 0);
        }
    }

    private static Map<String, Object> error(String msg, int line, int col) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("code", 0);
        out.put("error", msg == null ? "unknown error" : msg);
        if (line > 0) {
            out.put("line", line);
        }
        if (col > 0) {
            out.put("col", col);
        }
        return out;
    }
}
