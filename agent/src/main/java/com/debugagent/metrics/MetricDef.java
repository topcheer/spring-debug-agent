package com.debugagent.metrics;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Definition of one metric the flight-recorder tools accept: name, kind, unit, description
 * and how the value is read from the retained samples. The first thirteen names are the
 * cross-port contract shared with every debug-agent port; entries after them are JVM-specific.
 * <p>
 * A {@code gauge} is measured at the sample's timestamp; a {@code per_interval} value
 * describes the interval that ended at the sample and is derived from cumulative counters
 * (the very first sample has no interval value).
 */
public final class MetricDef {

    public static final String GAUGE = "gauge";
    public static final String PER_INTERVAL = "per_interval";

    // Metric names (snake_case, shared verbatim across ports).
    public static final String RSS_BYTES = "rss_bytes";
    public static final String HEAP_USED_BYTES = "heap_used_bytes";
    public static final String CPU_PERCENT = "cpu_percent";
    public static final String THREAD_COUNT = "thread_count";
    public static final String OPEN_FDS = "open_fds";
    public static final String ACTIVE_REQUESTS = "active_requests";
    public static final String REQUEST_RATE = "request_rate";
    public static final String REQUEST_LATENCY_MS = "request_latency_ms";
    public static final String RESPONSE_5XX_RATE = "response_5xx_rate";
    public static final String RESPONSE_4XX_RATE = "response_4xx_rate";
    public static final String ERROR_RATE = "error_rate";
    public static final String GC_PAUSE_MS = "gc_pause_ms";
    public static final String GC_COUNT = "gc_count";
    public static final String LOADED_CLASSES = "loaded_classes";

    /** Every metric name, comma-separated, in reporting order (a compile-time constant for tool descriptions). */
    public static final String NAMES = RSS_BYTES + ", " + HEAP_USED_BYTES + ", " + CPU_PERCENT + ", "
            + THREAD_COUNT + ", " + OPEN_FDS + ", " + ACTIVE_REQUESTS + ", " + REQUEST_RATE + ", "
            + REQUEST_LATENCY_MS + ", " + RESPONSE_5XX_RATE + ", " + RESPONSE_4XX_RATE + ", "
            + ERROR_RATE + ", " + GC_PAUSE_MS + ", " + GC_COUNT + ", " + LOADED_CLASSES;

    public final String name;
    public final String kind;
    public final String unit;
    public final String description;
    private final Predicate<MetricSample> present;
    private final BiFunction<Integer, List<MetricSample>, Double> at;

    private MetricDef(String name, String kind, String unit, String description,
                      Predicate<MetricSample> present,
                      BiFunction<Integer, List<MetricSample>, Double> at) {
        this.name = name;
        this.kind = kind;
        this.unit = unit;
        this.description = description;
        this.present = present;
        this.at = at;
    }

    /** Whether the platform/runtime can measure this metric in the given sample. */
    public boolean isPresent(MetricSample sample) {
        return present.test(sample);
    }

    /** Value of sample {@code i} (may be {@code null} = no value); {@code i == 0} of a per-interval metric is {@code null}. */
    public Double valueAt(int i, List<MetricSample> samples) {
        return at.apply(i, samples);
    }

    public static MetricDef find(String name) {
        for (MetricDef def : ALL) {
            if (def.name.equals(name)) {
                return def;
            }
        }
        return null;
    }

    /** Every metric the tools accept, in reporting order. */
    public static final List<MetricDef> ALL = List.of(
            new MetricDef(RSS_BYTES, GAUGE, "bytes",
                    "Resident set size of the process (Linux procfs /proc/self/statm; null on other platforms)",
                    has(s -> s.rssBytes), sampled(s -> s.rssBytes)),
            new MetricDef(HEAP_USED_BYTES, GAUGE, "bytes",
                    "Bytes in use by the Java heap (Runtime.totalMemory() - Runtime.freeMemory())",
                    has(s -> s.heapUsedBytes), sampled(s -> s.heapUsedBytes)),
            new MetricDef(CPU_PERCENT, PER_INTERVAL, "percent_of_one_core",
                    "Process CPU time (user+system) over the interval as a percent of one core; 100 = one full core, "
                            + "can exceed 100 (com.sun.management.OperatingSystemMXBean process CPU time; null on JVMs without it)",
                    has(s -> s.cpuSecondsTotal), sampled(s -> s.cpuPercent)),
            new MetricDef(THREAD_COUNT, GAUGE, "count",
                    "Threads of the process: OS threads on Linux (/proc/self/task), otherwise the JVM's live "
                            + "threads incl. daemon threads (ThreadMXBean.getThreadCount)",
                    has(s -> s.threadCount), sampled(s -> s.threadCount)),
            new MetricDef(OPEN_FDS, GAUGE, "count",
                    "Open file descriptors (/proc/self/fd on Linux, /dev/fd on macOS; null on Windows)",
                    has(s -> s.openFds), sampled(s -> s.openFds)),
            new MetricDef(ACTIVE_REQUESTS, GAUGE, "count",
                    "HTTP requests in flight at the sample; only requests seen by RequestCaptureFilter or wrapped with "
                            + "RequestCaptureFilter.beginRequest are tracked (embedded mode); null without the servlet API",
                    has(s -> s.activeRequests), sampled(s -> s.activeRequests)),
            new MetricDef(REQUEST_RATE, PER_INTERVAL, "per_second",
                    "HTTP requests recorded by RequestCaptureFilter per second over the interval",
                    has(s -> s.requestCount), sincePrevious(perSecond(s -> s.requestCount))),
            new MetricDef(REQUEST_LATENCY_MS, PER_INTERVAL, "ms",
                    "Average duration of the requests completed over the interval; null when no request completed",
                    has(s -> s.requestMsTotal), sincePrevious((prev, cur) -> {
                        Double countA = prev.requestCount, countB = cur.requestCount;
                        if (countA == null || countB == null || cur.requestMsTotal == null || prev.requestMsTotal == null) {
                            return null;
                        }
                        double n = countB - countA;
                        if (n <= 0) {
                            return null;
                        }
                        return (cur.requestMsTotal - prev.requestMsTotal) / n;
                    })),
            new MetricDef(RESPONSE_5XX_RATE, PER_INTERVAL, "per_second",
                    "5xx responses recorded by RequestCaptureFilter per second over the interval",
                    has(s -> s.response5xx), sincePrevious(perSecond(s -> s.response5xx))),
            new MetricDef(RESPONSE_4XX_RATE, PER_INTERVAL, "per_second",
                    "4xx responses recorded by RequestCaptureFilter per second over the interval",
                    has(s -> s.response4xx), sincePrevious(perSecond(s -> s.response4xx))),
            new MetricDef(ERROR_RATE, PER_INTERVAL, "per_second",
                    "ERROR log events captured by the Logback ring buffer (get_recent_logs level=ERROR) per second over "
                            + "the interval; not 5xx responses; null without Logback",
                    has(s -> s.errorCount), sincePrevious(perSecond(s -> s.errorCount))),
            new MetricDef(GC_PAUSE_MS, PER_INTERVAL, "ms",
                    "Total stop-the-world GC pause time during the interval (sum of the GarbageCollectorMXBean collection times)",
                    has(s -> s.gcPauseMsTotal), sincePrevious((prev, cur) -> {
                        if (prev.gcPauseMsTotal == null || cur.gcPauseMsTotal == null) {
                            return null;
                        }
                        return Math.max(0, cur.gcPauseMsTotal - prev.gcPauseMsTotal);
                    })),
            new MetricDef(GC_COUNT, GAUGE, "count",
                    "GC cycles completed since the agent was mounted (cumulative, all collectors)",
                    has(s -> s.gcCount), sampled(s -> s.gcCount)),
            new MetricDef(LOADED_CLASSES, GAUGE, "count",
                    "Classes currently loaded by the JVM (ClassLoadingMXBean.getLoadedClassCount; JVM-specific)",
                    has(s -> s.loadedClasses), sampled(s -> s.loadedClasses))
    );

    // ==================== Accessors ====================

    private static BiFunction<Integer, List<MetricSample>, Double> sampled(Function<MetricSample, Double> get) {
        return (i, samples) -> get.apply(samples.get(i));
    }

    /** Derives an interval value from two consecutive samples; the very first sample has no value. */
    private static BiFunction<Integer, List<MetricSample>, Double> sincePrevious(
            BiFunction<MetricSample, MetricSample, Double> f) {
        return (i, samples) -> i == 0 ? null : f.apply(samples.get(i - 1), samples.get(i));
    }

    /** Turns a cumulative counter into a rate over the interval. */
    private static BiFunction<MetricSample, MetricSample, Double> perSecond(Function<MetricSample, Double> counter) {
        return (prev, cur) -> {
            Double a = counter.apply(prev);
            Double b = counter.apply(cur);
            if (a == null || b == null) {
                return null;
            }
            double secs = (cur.tsMillis - prev.tsMillis) / 1000.0;
            if (secs <= 0) {
                return null;
            }
            return Math.max(0, b - a) / secs;
        };
    }

    private static Predicate<MetricSample> has(Function<MetricSample, Double> get) {
        return s -> get.apply(s) != null;
    }
}
