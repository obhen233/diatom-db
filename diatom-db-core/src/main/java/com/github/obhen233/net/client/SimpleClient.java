package com.github.obhen233.net.client;

import com.github.obhen233.exec.QueryResult;
import com.github.obhen233.net.protocol.ResultPacket;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 交互式 CLI 客户端（P10 网络层）：stdin 逐行发 SQL，QUERY 结果渲染为对齐表格，
 * OK 打印消息，ERROR 打印错误；输入 {@code exit}/{@code quit} 退出。
 * <p>
 * 用法：{@code java ...SimpleClient [--host 127.0.0.1] [--port 9609]}
 */
public final class SimpleClient {

    private SimpleClient() {
    }

    public static void main(String[] args) {
        String host = "127.0.0.1";
        int port = 9609;
        for (int i = 0; i < args.length; i++) {
            if ("--host".equals(args[i]) && i + 1 < args.length) {
                host = args[++i];
            } else if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            }
        }
        System.out.println("DiatomDB CLI (host=" + host + ", port=" + port
                + "); type 'exit' or 'quit' to leave");
        try (NetClient client = new NetClient(host, port);
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String sql = line.trim();
                if (sql.isEmpty()) {
                    continue;
                }
                if ("exit".equalsIgnoreCase(sql) || "quit".equalsIgnoreCase(sql)) {
                    break;
                }
                render(client.execute(sql));
            }
        } catch (IOException e) {
            System.err.println("connection error: " + e.getMessage());
        }
    }

    private static void render(ResultPacket r) {
        switch (r.kind()) {
            case OK:
                System.out.println(r.message());
                break;
            case QUERY:
                QueryResult qr = QueryResult.query(r.columns(), r.types(), r.rows());
                System.out.println(qr.format());
                break;
            case ERROR:
                System.out.println("ERROR: " + r.errorMessage());
                break;
            default:
                break;
        }
    }
}
