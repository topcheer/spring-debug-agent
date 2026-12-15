package com.debugagent.inspector;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * The last uncaught exceptions of this process (M10): the default uncaught-exception handler (chained to
 * the one that was there, which keeps its behaviour) and, in embedded mode, a lowest-priority servlet
 * filter that records what the filter chain throws. The buffer is also the second source of
 * get_error_patterns.
 */
public final class UncaughtExceptionBuffer {

    public static final int MAX_BUFFER = 500;
    public static final int STACK_FRAMES = 10;
    static final Deque<Captured> CAPTURED = new ArrayDeque<>();
    static volatile boolean installed;
    public static volatile boolean servletFilterInstalled;

    record Captured(long id, Instant at, String thread, String name, String message, List<String> stack, String source) {}

    private UncaughtExceptionBuffer() {}

    /** Installs the default handler once; the handler that was there still runs. */
    static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            record(error, "uncaught_exception", thread.getName());
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }

    /** Embedded mode registers the servlet filter; get_recent_errors names the sources that really feed it. */
    public static void servletFilterInstalled() {
        servletFilterInstalled = true;
    }

    public static void record(Throwable error, String source) {
        record(error, source, Thread.currentThread().getName());
    }

    public static void record(Throwable error, String source, String threadName) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        List<String> stack = new ArrayList<>();
        for (int i = 0; i < Math.min(STACK_FRAMES, root.getStackTrace().length); i++) {
            stack.add(root.getStackTrace()[i].toString());
        }
        synchronized (CAPTURED) {
            CAPTURED.addLast(new Captured(IDS.incrementAndGet(), Instant.now(), threadName,
                    root.getClass().getName(), root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage(),
                    stack, source));
            while (CAPTURED.size() > MAX_BUFFER) {
                CAPTURED.removeFirst();
            }
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong IDS = new java.util.concurrent.atomic.AtomicLong();

    static List<Captured> copy() {
        synchronized (CAPTURED) {
            return new ArrayList<>(CAPTURED);
        }
    }

    public static List<Captured> clear() {
        synchronized (CAPTURED) {
            List<Captured> all = new ArrayList<>(CAPTURED);
            CAPTURED.clear();
            return all;
        }
    }
}
