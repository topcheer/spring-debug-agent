package com.debugagent.metrics;

/**
 * One tick of the flight recorder. A {@code null} field is a value the platform cannot
 * provide (reported as {@code null}); "since previous" values ({@link #cpuPercent}) describe
 * the interval that ended at {@link #tsMillis}.
 * <p>
 * Metric names and their meanings are shared verbatim with the other debug-agent ports;
 * keep them aligned. This package is deliberately JDK-only and is <b>not</b> relocated by
 * the javaagent shade: {@code JavaAgentBootstrap} starts the recorder at premain through the
 * system class loader, and the tools loaded later by the child-first {@code AgentClassLoader}
 * resolve {@code com.debugagent.metrics.*} parent-first, so both share one buffer.
 */
public final class MetricSample {

    /** Unix epoch milliseconds of the sample. */
    public final long tsMillis;

    public Double rssBytes;          // resident set size
    public Double heapUsedBytes;     // bytes in use by the Java heap
    public Double cpuSecondsTotal;   // cumulative user+system CPU time of the process
    public Double cpuPercent;        // CPU time since the previous sample, percent of one core
    public Double threadCount;       // threads of the process
    public Double openFds;           // open file descriptors
    public Double activeRequests;    // HTTP requests in flight
    public Double gcCount;           // GC cycles completed since the agent was mounted
    public Double gcPauseMsTotal;    // cumulative GC pause time, ms
    public Double requestCount;      // HTTP requests recorded by the tracker, cumulative
    public Double requestMsTotal;    // their total duration, ms, cumulative
    public Double response5xx;       // cumulative 5xx responses
    public Double response4xx;       // cumulative 4xx responses
    public Double errorCount;        // errors captured by the error recorder, cumulative
    public Double loadedClasses;     // JVM-specific extra

    public MetricSample(long tsMillis) {
        this.tsMillis = tsMillis;
    }

    @Override
    public String toString() {
        return "MetricSample{ts=" + tsMillis + ", rss=" + rssBytes + ", heap=" + heapUsedBytes
                + ", cpu%=" + cpuPercent + ", threads=" + threadCount + ", fds=" + openFds
                + ", active=" + activeRequests + ", gc=" + gcCount + ", reqs=" + requestCount
                + ", errors=" + errorCount + ", classes=" + loadedClasses + "}";
    }
}
