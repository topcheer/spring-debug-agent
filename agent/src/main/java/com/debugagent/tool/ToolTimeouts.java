package com.debugagent.tool;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded in-tool timeout helper for inspectors performing blocking external I/O
 * (database, Redis, LDAP, Kerberos, ZooKeeper, Nacos, S3, Mongo, Vault, Cassandra,
 * AMQP, and host health-check callbacks).
 *
 * <p>Uses a dedicated bounded daemon pool separate from {@link ToolExecutor}'s pool
 * so nested timeout calls can never deadlock the top-level tool worker pool or spawn
 * unbounded threads.
 */
public final class ToolTimeouts {

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 5_000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_IO_TIMEOUT_SECONDS = 10;

    static final int MAX_IO_WORKERS = 16;

    private static final ThreadPoolExecutor IO_POOL = createBoundedPool("debug-agent-io-", MAX_IO_WORKERS);

    private ToolTimeouts() {}

    /**
     * Creates a bounded daemon pool with zero queueing ({@link SynchronousQueue}): every accepted
     * task starts running immediately on a worker thread (lazily created up to {@code maxWorkers},
     * timed out after 60 s idle), and submissions above {@code maxWorkers} are rejected immediately
     * with {@link RejectedExecutionException} instead of queueing behind stuck tasks.
     */
    static ThreadPoolExecutor createBoundedPool(String prefix, int maxWorkers) {
        int bound = Math.max(1, maxWorkers);
        AtomicInteger counter = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, prefix + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                bound, bound, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * Compatibility overload kept for callers/tests; {@code core} and {@code queueCapacity} are
     * ignored so accepted tasks always start immediately up to {@code max} with zero queueing.
     */
    static ThreadPoolExecutor createBoundedPool(String prefix, int core, int max, int queueCapacity) {
        return createBoundedPool(prefix, max);
    }

    /** Runs a blocking operation with a timeout in seconds on the bounded I/O pool. */
    public static <T> T callWithTimeoutSeconds(int timeoutSeconds, String operationLabel, Callable<T> task)
            throws Exception {
        long ms = Math.max(1, timeoutSeconds) * 1000L;
        return callWithTimeoutMillis(ms, operationLabel, task);
    }

    /** Runs a blocking operation with a timeout in milliseconds on the bounded I/O pool. */
    public static <T> T callWithTimeoutMillis(long timeoutMillis, String operationLabel, Callable<T> task)
            throws Exception {
        long boundedMs = Math.max(1L, timeoutMillis);
        Future<T> future;
        try {
            future = IO_POOL.submit(task);
        } catch (RejectedExecutionException e) {
            throw new TimeoutException(operationLabel + " could not start: I/O timeout executor is busy");
        }
        try {
            return future.get(boundedMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            long displaySec = Math.max(1L, (boundedMs + 999L) / 1000L);
            throw new TimeoutException(operationLabel + " timed out after " + displaySec + " seconds");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new TimeoutException(operationLabel + " was interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        }
    }
}
