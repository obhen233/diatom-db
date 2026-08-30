package com.github.obhen233.exec.event;

import com.github.obhen233.common.FileUtil;
import com.github.obhen233.sql.ast.EventStmt;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * P26 事件调度器：{@code CREATE EVENT ... ON SCHEDULE EVERY n unit DO stmt} 的注册、持久化与到期执行。
 * <p>
 * 调度用 {@link ScheduledExecutorService}（单线程、daemon，**首个事件注册时才创建**，无事件零线程）；
 * 到期在单线程内执行事件体 SQL（经 {@code runner} 回调，通常绑定 Executor.execute）。事件定义持久化
 * 于 {@code <dbPath>/events.bin}（临时文件 + 原子 rename），重启后从文件恢复并重新调度。
 * <p>
 * 生命周期：{@link #close()} 关闭调度线程（引擎关闭时由 Executor.close() 调用）。
 * 事件体执行失败仅记日志，不影响后续调度（{@link ScheduledExecutorService} 遇未捕获异常会停表，
 * 故 runSafe 内部兜底）。
 */
public final class EventScheduler {

    /** 事件持久化文件名（dbPath 下）。 */
    public static final String EVENTS_FILE = "events.bin";

    private static final int MAGIC = 0x45565453; // "EVTS"
    private static final int VERSION = 1;

    /** 单事件运行时状态。 */
    static final class Handle {
        final EventStmt def;
        volatile boolean enabled;
        volatile ScheduledFuture<?> future; // 当前调度任务（null = 未调度/已取消）
        final AtomicLong runCount = new AtomicLong();
        volatile long lastRunMillis;

        Handle(EventStmt def, boolean enabled) {
            this.def = def;
            this.enabled = enabled;
        }
    }

    private final Path eventsFile;
    private final Function<String, Object> runner; // 事件体 SQL → 执行回调
    private final Map<String, Handle> events = new ConcurrentHashMap<>();
    private ScheduledExecutorService executor; // 懒创建（首个事件调度时）

    /**
     * @param dbPath 数据库目录（事件持久化位置）；null = 无持久化（纯内存，重启即失）。
     * @param runner 事件体执行回调（解析+执行一条 SQL）
     */
    public EventScheduler(Path dbPath, Function<String, Object> runner) {
        this.eventsFile = dbPath == null ? null : dbPath.resolve(EVENTS_FILE);
        this.runner = runner;
        load();
    }

    // ==================== 管理操作（SQL CREATE/DROP/ALTER EVENT） ====================

    /** 注册新事件并（若启用）按周期调度。 */
    public synchronized void create(EventStmt stmt) {
        if (events.containsKey(stmt.name())) {
            throw new IllegalArgumentException("event already exists: " + stmt.name());
        }
        Handle h = new Handle(stmt, stmt.enabled());
        events.put(stmt.name(), h);
        if (h.enabled) {
            schedule(h);
        }
        persist();
    }

    /** 删除事件：取消调度并持久化。 */
    public synchronized void drop(String name) {
        Handle h = events.remove(name);
        if (h == null) {
            throw new IllegalArgumentException("no such event: " + name);
        }
        cancel(h);
        persist();
    }

    /** 启用/禁用事件：禁用取消调度，启用从此刻起按周期重新调度。 */
    public synchronized void alter(String name, boolean enabled) {
        Handle h = events.get(name);
        if (h == null) {
            throw new IllegalArgumentException("no such event: " + name);
        }
        cancel(h);
        h.enabled = enabled;
        if (enabled) {
            schedule(h);
        }
        persist();
    }

    /** 事件名清单（已排序，SHOW EVENTS 语义）。 */
    public List<String> names() {
        List<String> names = new ArrayList<>(events.keySet());
        Collections.sort(names);
        return names;
    }

    /** 全部事件定义快照（P28 信息模式 events 视图数据源；按名排序）。 */
    public List<EventStmt> definitions() {
        List<EventStmt> defs = new ArrayList<>(events.size());
        List<String> names = new ArrayList<>(events.keySet());
        Collections.sort(names);
        for (String n : names) {
            defs.add(events.get(n).def);
        }
        return defs;
    }

    /** 立即执行一次事件体（管理/测试钩子）；事件不存在返回 false。 */
    public boolean fire(String name) {
        Handle h = events.get(name);
        if (h == null) {
            return false;
        }
        runSafe(h);
        return true;
    }

    /** 事件已执行次数（测试钩子）。 */
    public long runCount(String name) {
        Handle h = events.get(name);
        return h == null ? 0 : h.runCount.get();
    }

    /** 最近一次执行完成时刻（毫秒；未执行 = 0，测试钩子）。 */
    public long lastRunMillis(String name) {
        Handle h = events.get(name);
        return h == null ? 0 : h.lastRunMillis;
    }

    /** 关闭调度线程并清空事件（引擎关闭时调用）。
     *  <p>用 {@code shutdown()}（优雅关闭）而非 {@code shutdownNow()}：后者会 interrupt 调度线程，
     *  若在途事件体正在写引擎 AOF（{@link java.nio.channels.FileChannel#write}），JDK 中断式通道机制
     *  会把通道关闭并抛 ClosedByInterruptException（ClosedChannelException 子类）——该通道此后永久
     *  关闭（且未经 WalWriter.close()），后续 engine.close() 的 aof.force() 会再次抛
     *  ClosedChannelException。优雅关闭让在途事件体正常跑完、调度线程自然退出；再 awaitTermination
     *  保证不与后续 engine.close() 竞态。 */
    public synchronized void close() {
        if (executor != null) {
            executor.shutdown();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
        events.clear();
    }

    // ==================== 调度 ====================

    /** 按事件周期定时执行；周期非法（<=0）不调度。 */
    private void schedule(Handle h) {
        long period = h.def.periodMillis();
        if (period <= 0) {
            return;
        }
        h.future = executor().scheduleAtFixedRate(
                () -> runSafe(h), period, period, TimeUnit.MILLISECONDS);
    }

    private void cancel(Handle h) {
        ScheduledFuture<?> f = h.future;
        if (f != null) {
            f.cancel(false);
            h.future = null;
        }
    }

    /** 执行事件体：任何异常（解析/执行失败）仅记录，防止调度线程因未捕获异常停表。 */
    private void runSafe(Handle h) {
        try {
            runner.apply(h.def.body());
        } catch (RuntimeException e) {
            // 事件体执行失败不影响后续周期（仅记日志）
            System.err.println("[diatom-event] event '" + h.def.name() + "' body failed: " + e.getMessage());
        } finally {
            h.runCount.incrementAndGet();
            h.lastRunMillis = System.currentTimeMillis();
        }
    }

    /** 懒创建调度线程池（daemon，JVM 退出不阻塞）。 */
    private synchronized ScheduledExecutorService executor() {
        if (executor == null) {
            ThreadFactory tf = r -> {
                Thread t = new Thread(r, "diatom-event-scheduler");
                t.setDaemon(true);
                return t;
            };
            executor = Executors.newSingleThreadScheduledExecutor(tf);
        }
        return executor;
    }

    // ==================== 持久化（events.bin） ====================

    /** 从 events.bin 恢复事件定义并重新调度（enabled 者）。 */
    private void load() {
        if (eventsFile == null || !Files.exists(eventsFile)) {
            return;
        }
        try {
            byte[] data = Files.readAllBytes(eventsFile);
            ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            if (buf.getInt() != MAGIC || buf.getInt() != VERSION) {
                return;
            }
            int count = buf.getInt();
            for (int i = 0; i < count; i++) {
                String name = readString(buf);
                boolean enabled = buf.get() != 0;
                int every = buf.getInt();
                EventStmt.Unit unit = EventStmt.Unit.values()[buf.get()];
                String body = readString(buf);
                Handle h = new Handle(new EventStmt(name, every, unit, body), enabled);
                events.put(name, h);
                if (enabled) {
                    schedule(h);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to load events: " + eventsFile, e);
        } catch (RuntimeException e) {
            // 格式损坏/版本不符：忽略陈旧文件（不阻塞启动）
            events.clear();
        }
    }

    /** 原子重写 events.bin（临时文件 + rename）。 */
    private void persist() {
        if (eventsFile == null) {
            return;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeInt(out, MAGIC);
            writeInt(out, VERSION);
            List<String> names = new ArrayList<>(events.keySet());
            Collections.sort(names);
            writeInt(out, names.size());
            for (String name : names) {
                Handle h = events.get(name);
                writeString(out, name);
                out.write(h.enabled ? 1 : 0);
                writeInt(out, h.def.every());
                out.write(h.def.unit().ordinal());
                writeString(out, h.def.body());
            }
            Path tmp = eventsFile.resolveSibling(eventsFile.getFileName() + ".tmp");
            Files.write(tmp, out.toByteArray());
            FileUtil.atomicMove(tmp, eventsFile);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to persist events: " + eventsFile, e);
        }
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static String readString(ByteBuffer buf) {
        int len = buf.getInt();
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }
}
