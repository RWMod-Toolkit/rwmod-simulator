package com.corrodinggames.rts.simulator;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/** 单局进程的本地启动计时。不会进入状态哈希或事件序列。 */
public final class SimulatorStartup {
    private static final JsonObject timings = new JsonObject();
    private static long last;
    private static Path permit;
    private static ProcessHandle coordinator;

    private SimulatorStartup() {}

    static void begin() {
        long now = System.currentTimeMillis();
        ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli)
                .ifPresent(start -> timings.addProperty("jvmEntry", Math.max(0, now - start)));
        last = System.nanoTime();
    }

    public static void mark(String key) {
        if (last == 0) return;
        long now = System.nanoTime();
        timings.addProperty(key, TimeUnit.NANOSECONDS.toMillis(now - last));
        last = now;
    }

    static void prewarm(Path directory, String sessionId, long pid) {
        if (sessionId == null || !sessionId.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("预热需要独立会话 ID");
        coordinator = ProcessHandle.of(pid).orElseThrow(() -> new IllegalStateException("预热控制进程已退出"));
        permit = directory.resolve(sessionId + ".go");
    }

    // 只在未创建地图时等待一次。父进程异常退出后也有界退出，不复用已运行的世界。
    static void awaitStart() {
        if (permit == null) return;
        while (!Files.isRegularFile(permit, LinkOption.NOFOLLOW_LINKS)) {
            if (!coordinator.isAlive())
                throw new IllegalStateException("预热进程没有收到开局许可");
            try { Thread.sleep(15); }
            catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("预热已取消", error);
            }
        }
        mark("warmIdle");
        permit = null;
    }

    static void finish() {
        if (last == 0) return;
        mark("registration");
        last = 0;
        System.out.println("RWMOD_STARTUP " + timings);
    }
}
