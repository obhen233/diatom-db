package com.github.obhen233.cluster.raft;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.common.Log;
import org.slf4j.Logger;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于阻塞 TCP 的 {@link RaftTransport}（P19 集群，自定义协议，无第三方框架）。
 * <p>
 * 帧格式 {@code [int len LE][payload]}（payload = {@link RaftCodec#encode(RaftMessage)}）。
 * <ul>
 *   <li>服务端：{@code ServerSocket} 接受循环（daemon 线程），每连接一线程顺序读帧 →
 *       {@code handler.handle} → 写回响应帧；</li>
 *   <li>客户端：{@code send(address, msg)} 维护到每地址的持久连接，同步请求-响应；
 *       I/O 失败时丢弃连接、下次重连。</li>
 * </ul>
 * 适用于小规模演示集群（3–5 节点）；后续可替换为 Netty/gRPC 实现而无需改动 RaftNode。
 */
public final class TcpRaftTransport implements RaftTransport {

    private static final Logger LOG = Log.get(TcpRaftTransport.class);

    /** 出站连接超时：对已停止/未就绪节点快速失败（Windows 对关闭端口的 SYN 是丢弃而非拒绝，会耗满连接超时）。 */
    private static final int CONNECT_TIMEOUT_MS = 150;
    /** 出站请求-响应读超时：防止对端接受连接但无响应时无限阻塞调度线程。 */
    private static final int SEND_READ_TIMEOUT_MS = 500;

    private final AtomicInteger threadSeq = new AtomicInteger();
    private final Map<String, Socket> clients = new HashMap<>();
    /** 已接受的入站连接（close 时一并关闭，避免对端对已停止节点半开连接无限等待）。 */
    private final Set<Socket> inbound = new HashSet<>();

    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private Thread acceptThread;
    private RaftMessageHandler handler;

    @Override
    public void start(int port, RaftMessageHandler handler) throws IOException {
        this.handler = handler;
        this.serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress("127.0.0.1", port), 16);
        this.running = true;
        this.acceptThread = new Thread(this::acceptLoop, "raft-accept-" + threadSeq.incrementAndGet());
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                handleConnection(s);
            } catch (IOException e) {
                if (running) {
                    LOG.debug("raft accept failed: {}", e.toString());
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        synchronized (inbound) {
            inbound.add(socket);
        }
        Thread t = new Thread(() -> serve(socket), "raft-server-" + threadSeq.incrementAndGet());
        t.setDaemon(true);
        t.start();
    }

    private void serve(Socket socket) {
        try {
            while (running) {
                byte[] payload = readFrame(socket);
                if (payload == null) {
                    break; // 对端关闭
                }
                RaftMessage msg = RaftCodec.decode(payload);
                RaftMessage resp = handler.handle(msg);
                if (resp != null) {
                    writeFrame(socket, RaftCodec.encode(resp));
                }
            }
        } catch (IOException e) {
            // 连接关闭/超时：正常路径
        } finally {
            closeQuietly(socket);
            synchronized (inbound) {
                inbound.remove(socket);
            }
        }
    }

    @Override
    public synchronized RaftMessage send(String address, RaftMessage message) throws IOException {
        Socket s = clients.get(address);
        if (s == null || s.isClosed()) {
            s = openSocket(address);
            clients.put(address, s);
        }
        try {
            writeFrame(s, RaftCodec.encode(message));
            byte[] payload = readFrame(s);
            if (payload == null) {
                throw new EOFException("peer closed connection: " + address);
            }
            return RaftCodec.decode(payload);
        } catch (IOException e) {
            closeQuietly(s);
            clients.remove(address);
            throw e;
        }
    }

    private static Socket openSocket(String address) throws IOException {
        int colon = address.lastIndexOf(':');
        String host = colon < 0 ? address : address.substring(0, colon);
        int port = colon < 0 ? 0 : Integer.parseInt(address.substring(colon + 1));
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.setSoTimeout(SEND_READ_TIMEOUT_MS);
        s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        return s;
    }

    @Override
    public int port() {
        ServerSocket ss = serverSocket;
        return ss == null ? 0 : ss.getLocalPort();
    }

    @Override
    public synchronized void close() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignore) {
                // 忽略
            }
        }
        for (Socket s : clients.values()) {
            closeQuietly(s);
        }
        clients.clear();
        synchronized (inbound) {
            for (Socket s : inbound) {
                closeQuietly(s);
            }
            inbound.clear();
        }
    }

    private static void writeFrame(Socket socket, byte[] payload) throws IOException {
        OutputStream out = socket.getOutputStream();
        byte[] header = new byte[4];
        ByteUtil.writeInt(header, 0, payload.length);
        out.write(header);
        out.write(payload);
        out.flush();
    }

    /** 读一帧；对端干净关闭（首字节前 EOF）返回 null，半帧抛 IOException。 */
    private static byte[] readFrame(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        byte[] header = readFully(in, 4, true);
        if (header == null) {
            return null;
        }
        int len = ByteUtil.bytesToInt(header);
        if (len < 0 || len > 64 * 1024 * 1024) {
            throw new IOException("bad frame length: " + len);
        }
        return readFully(in, len, false);
    }

    private static byte[] readFully(InputStream in, int n, boolean eofOk) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) {
                if (eofOk && off == 0) {
                    return null;
                }
                throw new EOFException("connection closed mid-frame");
            }
            off += r;
        }
        return b;
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignore) {
                // 忽略
            }
        }
    }
}
