package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A CPU profile of the whole process that runs in the background (M10, contracts start_cpu_profile and
 * stop_cpu_profile): every runnable thread's stack is sampled every 100 ms - the same sampling as
 * get_cpu_hotspots - until the duration ends or stop_cpu_profile is called; at most one profile runs.
 * Self time is a sample's top frame; total time counts every sample the function appears in.
 */
public class CpuProfileInspector {

    static final int INTERVAL_MS = 100;
    static final int TOP = 25;

    static final class Session {
        final Instant startedAt = Instant.now();
        final long startNanos = System.nanoTime();
        final int durationSeconds;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong samples = new AtomicLong();
        final ConcurrentHashMap<String, long[]> counts = new ConcurrentHashMap<>();   // function -> {self, total}
        final ConcurrentHashMap<String, StackTraceElement> frames = new ConcurrentHashMap<>();   // function -> a frame it was seen in
        final Thread sampler;

        Session(int durationSeconds) {
            this.durationSeconds = durationSeconds;
            this.sampler = new Thread(this::sample, "debug-agent-cpu-profile");
            this.sampler.setDaemon(true);
        }

        void sample() {
            ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
            while (running.get() && System.nanoTime() - startNanos < durationSeconds * 1_000_000_000L) {
                for (long tid : tmx.getAllThreadIds()) {
                    ThreadInfo info = tmx.getThreadInfo(tid, 64);
                    if (info == null || info.getThreadState() != Thread.State.RUNNABLE) {
                        continue;
                    }
                    StackTraceElement[] stack = info.getStackTrace();
                    boolean self = true;
                    for (StackTraceElement frame : stack) {
                        String function = functionOf(frame);
                        if (function == null) {
                            continue;
                        }
                        frames.putIfAbsent(function, frame);
                        long[] count = counts.computeIfAbsent(function, k -> new long[2]);
                        if (self) {
                            count[0]++;
                            self = false;
                        }
                        count[1]++;
                    }
                    if (!self) {
                        samples.incrementAndGet();
                    }
                }
                try {
                    Thread.sleep(INTERVAL_MS);
                } catch (InterruptedException e) {
                    break;
                }
            }
            running.set(false);
        }

        void stop() {
            running.set(false);
            sampler.interrupt();
        }
    }

    static volatile Session session;
    static volatile Session lastFinished;

    @DebugTool(description = "Start sampling the CPU use of every thread in the background; returns at once.")
    public Map<String, Object> startCpuProfile(
            @ToolParam(description = "Seconds to sample (1-120, default 10); stop_cpu_profile ends it sooner.") Integer durationSeconds
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("backend", "thread-sampling");
        out.put("sampling_interval_ms", INTERVAL_MS);
        Session running = session;
        if (running != null && running.running.get()) {
            out.put("status", "already_running");
            out.put("active", true);
            out.put("duration_seconds", running.durationSeconds);
            out.put("started_at", running.startedAt.toString());
            out.put("message", "A profile started at " + running.startedAt + " is still running; stop_cpu_profile ends it.");
            out.put("error", null);
            return out;
        }
        int duration = Math.min(Math.max(durationSeconds == null ? 10 : durationSeconds, 1), 120);
        Session started = new Session(duration);
        session = started;
        started.sampler.start();
        out.put("status", "started");
        out.put("active", true);
        out.put("duration_seconds", duration);
        out.put("started_at", started.startedAt.toString());
        out.put("message", null);
        out.put("error", null);
        return out;
    }

    @DebugTool(description = "Stop the CPU profile (or read the last finished one) and return the top functions.")
    public Map<String, Object> stopCpuProfile() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("backend", "thread-sampling");
        Session running = session;
        Session result;
        String status;
        if (running != null && running.running.get()) {
            running.stop();
            status = "stopped";
            result = running;
        } else if (running != null) {
            status = "completed";
            result = running;
        } else if (lastFinished != null) {
            status = "completed";
            result = lastFinished;
        } else {
            out.put("status", "not_running");
            out.put("elapsed_seconds", null);
            out.put("total_samples", null);
            out.put("top_functions", null);
            return out;
        }
        try {
            result.sampler.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        lastFinished = result;
        if (session == result) {
            session = null;
        }
        long elapsedNanos = System.nanoTime() - result.startNanos;
        double intervalMs = INTERVAL_MS;
        List<Map<String, Object>> top = new ArrayList<>();
        result.counts.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[0]).reversed())
                .limit(TOP)
                .forEach(e -> {
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("function", e.getKey());
                    StackTraceElement frame = result.frames.get(e.getKey());
                    function.put("file", frame == null ? null : frame.getFileName());
                    function.put("line", frame == null ? null : frame.getLineNumber());
                    function.put("self_ms", Math.round(e.getValue()[0] * intervalMs * 10.0) / 10.0);
                    function.put("total_ms", Math.round(e.getValue()[1] * intervalMs * 10.0) / 10.0);
                    function.put("samples", e.getValue()[0]);
                    function.put("calls", null);
                    top.add(function);
                });
        out.put("status", status);
        out.put("elapsed_seconds", Math.round(elapsedNanos / 1e8) / 10.0);
        out.put("total_samples", result.samples.get());
        out.put("top_functions", top);
        return out;
    }

    private static String functionOf(StackTraceElement frame) {
        String className = frame.getClassName();
        if (className.startsWith("java.lang") || className.startsWith("javax.") || className.startsWith("jdk.")
                || className.startsWith("sun.") || className.startsWith("com.debugagent")) {
            return null;
        }
        return className + "." + frame.getMethodName();
    }
}
