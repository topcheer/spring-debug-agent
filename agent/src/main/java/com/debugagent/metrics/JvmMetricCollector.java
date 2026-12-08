package com.debugagent.metrics;

import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.util.List;

/**
 * The default collector of the flight recorder: the JVM's own view of the process, read through
 * the JDK's management beans and procfs. JDK-only (no Spring, no SLF4J) so that the javaagent can
 * load and start it at premain from the system class loader; the HTTP/error counters of the host
 * are read through the {@link MetricRecorder.Counters} adapter the inspector side installs.
 * <p>
 * Optional platform values use reflection-style guards ({@code com.sun.management.OperatingSystemMXBean}
 * is not on every JVM) and are {@code null} - never a process spawn - where they are not cheaply readable.
 * This class is not thread-safe: the recorder calls {@link #collect()} from one thread at a time.
 */
final class JvmMetricCollector implements MetricRecorder.Collector {

    private final MetricRecorder recorder;

    /** The previous sample's cumulative values ({@code valid} = there was one). */
    private boolean valid;
    private long prevTsMillis;
    private double prevCpuSeconds;
    private long gcBaseline = -1;

    /** {@code getProcessCpuTime} of {@code com.sun.management.OperatingSystemMXBean}, resolved lazily; {@code cpuUnavailable} = the JVM has none. */
    private static volatile Method processCpuTimeMethod;
    private static volatile boolean cpuUnavailable;

    JvmMetricCollector(MetricRecorder recorder) {
        this.recorder = recorder;
    }

    @Override
    public MetricSample collect() {
        MetricSample s = new MetricSample(recorder.now());
        s.rssBytes = ProcFs.residentSetSize();
        Runtime rt = Runtime.getRuntime();
        s.heapUsedBytes = (double) (rt.totalMemory() - rt.freeMemory());

        Double cpuSeconds = processCpuSeconds();
        if (cpuSeconds != null) {
            s.cpuSecondsTotal = cpuSeconds;
            if (valid) {
                double secs = (s.tsMillis - prevTsMillis) / 1000.0;
                if (secs > 0) {
                    s.cpuPercent = Math.max(0, cpuSeconds - prevCpuSeconds) / secs * 100;
                }
            }
        }

        s.threadCount = ProcFs.taskCount();
        if (s.threadCount == null) {
            ThreadMXBean threads = ManagementFactory.getThreadMXBean();
            if (threads != null) {
                s.threadCount = (double) threads.getThreadCount();
            }
        }
        s.openFds = ProcFs.openFdCount();

        // GC: cumulative pause time and cycles over every collector; the cycle count starts at the agent's mount.
        long pauseMs = 0;
        long cycles = 0;
        boolean gcKnown = false;
        List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
        for (GarbageCollectorMXBean gc : collectors) {
            long count = gc.getCollectionCount();
            long time = gc.getCollectionTime();
            if (count >= 0 && time >= 0) {
                cycles += count;
                pauseMs += time;
                gcKnown = true;
            }
        }
        if (gcKnown) {
            s.gcPauseMsTotal = (double) pauseMs;
            if (gcBaseline < 0) {
                gcBaseline = cycles;
            }
            s.gcCount = (double) Math.max(0, cycles - gcBaseline);
        }

        ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
        if (classes != null) {
            s.loadedClasses = (double) classes.getLoadedClassCount();
        }

        MetricRecorder.Counters counters = recorder.counters();
        if (counters != null) {
            s.activeRequests = counters.activeRequests();
            s.requestCount = counters.requestCount();
            s.requestMsTotal = counters.requestDurationMs();
            s.response5xx = counters.response5xx();
            s.response4xx = counters.response4xx();
            s.errorCount = counters.errorCount();
        }

        valid = true;
        prevTsMillis = s.tsMillis;
        if (cpuSeconds != null) {
            prevCpuSeconds = cpuSeconds;
        }
        return s;
    }

    /** Process CPU time (user+system) in seconds, or {@code null} where the JVM does not expose it. */
    static Double processCpuSeconds() {
        if (cpuUnavailable) {
            return null;
        }
        try {
            OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
            if (processCpuTimeMethod == null) {
                Class<?> sunOs = Class.forName("com.sun.management.OperatingSystemMXBean");
                if (!sunOs.isInstance(os)) {
                    cpuUnavailable = true;
                    return null;
                }
                processCpuTimeMethod = sunOs.getMethod("getProcessCpuTime");
            }
            long nanos = (Long) processCpuTimeMethod.invoke(os);
            return nanos < 0 ? null : nanos / 1e9;
        } catch (Throwable t) {
            cpuUnavailable = true;
            return null;
        }
    }
}
