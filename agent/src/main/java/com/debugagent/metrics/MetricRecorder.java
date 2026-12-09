package com.debugagent.metrics;

import com.debugagent.RuntimeSwitch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * The flight recorder (one per process / class loader). Every other inspector reports the
 * present; the recorder samples a fixed set of process metrics every
 * {@code DEBUG_AGENT_METRICS_INTERVAL_SECONDS} seconds from the moment the agent is mounted,
 * keeps the last {@value #CAPACITY} samples in a bounded ring buffer and serves them through
 * {@code get_metric_history} and {@code get_metric_trends}, so the model can answer "is it
 * growing", "when did it start" and "is it getting worse" instead of only "how is it right now".
 * <p>
 * The recorder only observes: one daemon thread, a fixed-size buffer, no allocation proportional
 * to the load of the host, and a collector that throws has its sample dropped instead of
 * propagated. It never keeps the process alive and stops with the host's lifecycle
 * ({@code SmartLifecycle} in the embedded mode, the javaagent bootstrap in the attached mode).
 * <p>
 * Lifecycle: {@link #start(int)} is idempotent - the first start wins, a later call with another
 * interval changes nothing; {@code 0} disables sampling (the tools then say so). The first sample
 * is taken immediately, before the loop thread is even started. Tools that find the recorder
 * not started at all start it lazily with the environment interval
 * ({@link #ensureStarted()}), unless it was explicitly disabled.
 * <p>
 * While the runtime switch ({@link RuntimeSwitch}) is closed no sample is taken, at start or in
 * the loop; the retained history is kept and sampling resumes when the gate opens.
 * <p>
 * The clock and the collector are replaceable so the tools can be tested on synthetic samples
 * without wall time.
 */
public final class MetricRecorder {

    /** Environment variable of the sampling interval (also {@code debug-agent.metrics-interval-seconds} in the embedded mode). */
    public static final String INTERVAL_ENV = "DEBUG_AGENT_METRICS_INTERVAL_SECONDS";
    public static final int DEFAULT_INTERVAL_SECONDS = 10;
    public static final int MAX_INTERVAL_SECONDS = 3600;
    /** Samples kept regardless of the interval: 2 h at the default. */
    public static final int CAPACITY = 720;

    /** Produces one sample; the default is {@link JvmMetricCollector}, tests substitute synthetic ones. */
    @FunctionalInterface
    public interface Collector {
        MetricSample collect();
    }

    /**
     * Cumulative counters of the host, read at every tick. Every value may be {@code null} when that
     * part of the host is absent (no servlet API, no Logback): the metric is then reported as unavailable.
     */
    public interface Counters {
        Double activeRequests();
        Double requestCount();
        Double requestDurationMs();
        Double response5xx();
        Double response4xx();
        Double errorCount();
    }

    /** An immutable copy of the retained samples, oldest first, with the cadence they were taken at. */
    public record Snapshot(List<MetricSample> samples, int intervalSeconds) {
    }

    private static final MetricRecorder INSTANCE = new MetricRecorder();

    public static MetricRecorder getInstance() {
        return INSTANCE;
    }

    private final Object lock = new Object();
    private final MetricSample[] ring = new MetricSample[CAPACITY];
    private int size;
    private int next;

    private volatile int intervalSeconds = DEFAULT_INTERVAL_SECONDS;
    /** Started, or explicitly disabled: the first {@link #start(int)} decided for this process. */
    private volatile boolean started;
    /** A sampler loop thread is alive. */
    private volatile boolean loopRunning;
    private volatile Thread sampler;

    private volatile LongSupplier clock = System::currentTimeMillis;
    private volatile Collector collector;
    private volatile Counters counters;

    private MetricRecorder() {
        collector = new JvmMetricCollector(this);
    }

    // ==================== Lifecycle ====================

    /**
     * Maps the configured interval onto a sane value: {@code 0} disables sampling, anything else
     * outside {@code 1..3600} falls back to the default.
     */
    public static int normalizeInterval(int seconds) {
        if (seconds == 0) {
            return 0;
        }
        if (seconds < 0 || seconds > MAX_INTERVAL_SECONDS) {
            return DEFAULT_INTERVAL_SECONDS;
        }
        return seconds;
    }

    /**
     * Begins sampling once per process. The first start wins: a later call with another interval
     * neither restarts the loop nor changes the reported cadence. {@code 0} (after normalisation)
     * disables the recorder. The first sample is taken immediately, in the calling thread, so there
     * is data right after the mount.
     */
    public void start(int requestedIntervalSeconds) {
        int interval = normalizeInterval(requestedIntervalSeconds);
        Thread toStart;
        synchronized (lock) {
            if (started) {
                return;
            }
            started = true;
            intervalSeconds = interval;
            if (interval == 0) {
                return;
            }
            loopRunning = true;
            toStart = new Thread(this::runLoop, "debug-agent-metric-sampler");
            toStart.setDaemon(true);
            sampler = toStart;
        }
        sampleOnce();
        toStart.start();
    }

    /** Ends a running loop (the host's lifecycle closed); a later {@link #start(int)} may start it again. */
    public void stop() {
        Thread thread;
        synchronized (lock) {
            started = false;
            loopRunning = false;
            thread = sampler;
            sampler = null;
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    /** The recorder was started (or explicitly disabled) for this process. */
    public boolean isStarted() {
        return started;
    }

    /** A sampler loop is alive (started with an interval above zero). */
    public boolean isSampling() {
        return loopRunning;
    }

    public int intervalSeconds() {
        return intervalSeconds;
    }

    /** Starts the recorder lazily with the environment interval when nothing started it; an explicit disable stays. */
    public void ensureStarted() {
        if (!started) {
            start(environmentInterval());
        }
    }

    /** The interval from {@link #INTERVAL_ENV}: blank, unparsable or negative values mean the default; {@code 0} disables. */
    public static int environmentInterval() {
        String value = System.getenv(INTERVAL_ENV);
        if (value == null || value.isBlank()) {
            return DEFAULT_INTERVAL_SECONDS;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed < 0 ? DEFAULT_INTERVAL_SECONDS : parsed;
        } catch (NumberFormatException e) {
            return DEFAULT_INTERVAL_SECONDS;
        }
    }

    private void runLoop() {
        while (loopRunning) {
            try {
                Thread.sleep(intervalSeconds * 1000L);
            } catch (InterruptedException e) {
                return;
            }
            if (!loopRunning) {
                return;
            }
            sampleOnce(true);
        }
    }

    // ==================== Sampling ====================

    /** Takes one sample. A collector that throws has its sample dropped: the recorder must never change how the host fails. */
    public void sampleOnce() {
        sampleOnce(false);
    }

    private void sampleOnce(boolean fromLoop) {
        if (!RuntimeSwitch.isEnabled()) {
            return; // the agent is switched off: pause, keep the history
        }
        try {
            MetricSample sample = collector.collect();
            // A loop that was stopped while collecting must not drop a late real sample into a fresh buffer.
            if (sample != null && !(fromLoop && !loopRunning)) {
                record(sample);
            }
        } catch (Throwable t) {
            // dropped
        }
    }

    /** Appends a sample to the ring buffer, evicting the oldest beyond {@link #CAPACITY}. */
    public void record(MetricSample sample) {
        synchronized (lock) {
            ring[next] = sample;
            next = (next + 1) % CAPACITY;
            if (size < CAPACITY) {
                size++;
            }
        }
    }

    /** Copy of the retained samples, oldest first. */
    public Snapshot snapshot() {
        synchronized (lock) {
            List<MetricSample> out = new ArrayList<>(size);
            int start = (next - size + CAPACITY) % CAPACITY;
            for (int i = 0; i < size; i++) {
                out.add(ring[(start + i) % CAPACITY]);
            }
            return new Snapshot(Collections.unmodifiableList(out), intervalSeconds);
        }
    }

    public int sampleCount() {
        synchronized (lock) {
            return size;
        }
    }

    // ==================== Collaborators ====================

    /** The clock the tools and the collector read (unix milliseconds); replaceable for tests. */
    public long now() {
        return clock.getAsLong();
    }

    public Counters counters() {
        return counters;
    }

    /** Installs the host's counters (the HTTP tracker and the error recorder); the collector reads them every tick. */
    public void setCounters(Counters counters) {
        this.counters = counters;
    }

    public void setClock(LongSupplier clock) {
        this.clock = clock;
    }

    public void setCollector(Collector collector) {
        this.collector = collector;
    }

    /** Restores the wall clock after a test used {@link #setClock(LongSupplier)}. */
    public void resetClock() {
        clock = System::currentTimeMillis;
    }

    /** Restores the default JVM collector after a test used {@link #setCollector(Collector)}. */
    public void resetCollector() {
        collector = new JvmMetricCollector(this);
    }

    /** Empties the buffer (tests); the lifecycle state is unchanged. */
    public void clear() {
        synchronized (lock) {
            size = 0;
            next = 0;
        }
    }

    // ==================== Test support ====================

    /**
     * Detaches a running sampler, empties the buffer and marks the recorder as started at the given
     * interval (0 = disabled), so the tools never start the real sampler lazily and nothing depends on
     * wall time. Tests feed samples through {@link #record(MetricSample)} and drive the clock through
     * {@link #setClock(LongSupplier)}.
     */
    public void resetForTest(int intervalSeconds) {
        stop();
        synchronized (lock) {
            size = 0;
            next = 0;
            this.intervalSeconds = intervalSeconds;
            started = true;
        }
    }
}
