package com.debugagent.inspector;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The recent runs of {@code @Scheduled} tasks (M10, get_job_history): a decorator around the
 * application's TaskScheduler records every task's start, end, duration and exception - the last
 * 500 per task, in this agent's memory. The decorator is installed by the embedded auto-configuration
 * (a BeanPostProcessor); in javaagent mode the agent gets the context after SpringApplication.run,
 * the scheduler has been in use since, and the decorator cannot be inserted - get_job_history says so.
 */
public final class ScheduledRunHistory {

    public static final int RUNS_PER_JOB = 500;
    static final Map<String, Deque<Run>> RUNS = new LinkedHashMap<>();
    static volatile boolean installed;

    /** The decorator could not be put around the scheduler (no spring-aop, a final class): history stays unavailable. */
    public static void notInstalled() {
        installed = false;
    }

    public record Run(Instant startedAt, long durationMs, String status, String error) {}

    /** Tasks submitted in code (lambdas) have no stable class name: one number per task object. */
    private static final java.util.IdentityHashMap<Object, String> ANONYMOUS = new java.util.IdentityHashMap<>();
    private static int anonymousCount;

    private ScheduledRunHistory() {}

    /** The embedded auto-configuration calls this when it wrapped the scheduler. */
    public static void installed() {
        installed = true;
    }

    public static boolean isInstalled() {
        return installed;
    }

    /** Wraps a task so that its runs are recorded under its job name. */
    public static Runnable recording(String job, Runnable task) {
        return () -> {
            Instant startedAt = Instant.now();
            long start = System.nanoTime();
            try {
                task.run();
                record(job, new Run(startedAt, (System.nanoTime() - start) / 1_000_000, "success", null));
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) {
                    root = root.getCause();
                }
                record(job, new Run(startedAt, (System.nanoTime() - start) / 1_000_000, "failed",
                        root.getClass().getName() + ": " + root.getMessage()));
                throw t;
            }
        };
    }

    static void record(String job, Run run) {
        synchronized (RUNS) {
            Deque<Run> runs = RUNS.computeIfAbsent(job, k -> new ArrayDeque<>());
            runs.addLast(run);
            while (runs.size() > RUNS_PER_JOB) {
                runs.removeFirst();
            }
        }
    }

    /** A copy of the recorded runs, newest first. */
    public static Map<String, List<Run>> snapshot() {
        synchronized (RUNS) {
            Map<String, List<Run>> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Deque<Run>> entry : RUNS.entrySet()) {
                List<Run> runs = new ArrayList<>(entry.getValue());
                java.util.Collections.reverse(runs);
                copy.put(entry.getKey(), runs);
            }
            return copy;
        }
    }

    /** The job name of a task Spring scheduled: the scheduled method when it is one, else the class. */
    public static String jobNameOf(Runnable task) {
        try {
            // ScheduledMethodRunnable is package-private: its public getMethod() needs setAccessible
            java.lang.reflect.Method getMethod = task.getClass().getMethod("getMethod");
            getMethod.setAccessible(true);
            Object method = getMethod.invoke(task);
            if (method instanceof java.lang.reflect.Method m) {
                return m.getDeclaringClass().getSimpleName() + "." + m.getName();
            }
        } catch (Exception ignored) {
            // not a method-backed task
        }
        synchronized (ANONYMOUS) {
            String name = ANONYMOUS.get(task);
            if (name == null) {
                name = "anonymous-" + (++anonymousCount);
                ANONYMOUS.put(task, name);
            }
            return name;
        }
    }
}
