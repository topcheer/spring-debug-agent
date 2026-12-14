package com.debugagent.inspector;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A window recording of JDK Flight Recorder that the tool starts and stops itself (M8 step 3:
 * {@code get_alloc_profile}, {@code get_pinned_threads}). Only the events named are enabled, the recording
 * lives in memory, is stopped and closed when the window ends - on the exception path too - and the data is
 * read through a temporary file that is deleted before this returns. Nothing depends on the host's JFR
 * configuration and nothing is left on disk or in {@code FlightRecorder.getFlightRecorder().getRecordings()}.
 */
final class JfrWindow {

    /** Why no window can be recorded: the JDK has no Flight Recorder or the JVM switched it off. */
    static final class Unavailable extends Exception {
        Unavailable(String message) {
            super(message);
        }
    }

    /** The events of the window and when it started. */
    record Events(List<RecordedEvent> events, Instant since, Instant until) {
    }

    private JfrWindow() {
    }

    /** Whether this JDK's Flight Recorder can record at all (JDK 17 and later answer this without starting one). */
    static boolean isAvailable() {
        try {
            return jdk.jfr.FlightRecorder.isAvailable();
        } catch (NoClassDefFoundError e) {
            return false;   // a runtime image without the jdk.jfr module
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Records {@code seconds} seconds with the given events enabled, then stops, closes and reads the
     * recording. {@code settings} maps event name to its settings ({@code throttle}, {@code threshold}, ...).
     */
    static Events record(Map<String, Map<String, String>> events, int seconds) throws Unavailable, InterruptedException {
        Recording recording;
        try {
            recording = new Recording();
        } catch (NoClassDefFoundError e) {
            throw new Unavailable("This runtime has no JDK Flight Recorder (the jdk.jfr module is missing), so no"
                    + " window can be recorded.");
        }
        if (!isAvailable()) {
            throw new Unavailable("JDK Flight Recorder is switched off in this JVM (started with -XX:-FlightRecorder"
                    + " or -XX:+DisableAttachMechanism without jdk.jfr): start it without that flag to record a window.");
        }
        recording.setToDisk(false);   // memory only: no chunk file is written anywhere
        for (Map.Entry<String, Map<String, String>> event : events.entrySet()) {
            var setting = recording.enable(event.getKey());
            for (Map.Entry<String, String> s : event.getValue().entrySet()) {
                setting.with(s.getKey(), s.getValue());
            }
        }
        Instant since = Instant.now();
        recording.start();
        Path file = null;
        try {
            Thread.sleep(seconds * 1000L);
            // Read while the recording still runs: the data of an in-memory recording is gone once it is stopped.
            file = Files.createTempFile("debug-agent-jfr-window-", ".jfr");
            recording.dump(file);
            List<RecordedEvent> recorded = RecordingFile.readAllEvents(file);
            return new Events(recorded, since, Instant.now());
        } catch (IOException e) {
            throw new Unavailable("The window recording could not be read: " + e);
        } finally {
            // Stopped and closed on every path: a recording left behind keeps recording and shows up in
            // FlightRecorder.getFlightRecorder().getRecordings().
            recording.stop();
            recording.close();
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    file.toFile().deleteOnExit();
                }
            }
        }
    }

    /**
     * What a window tool's call costs on its own thread (K15): bytes allocated and CPU time between
     * {@link #start()} and {@link #put(Map)} - the recording's Java-side work, the dump and the parsing.
     * Through {@code com.sun.management.ThreadMXBean}; the keys are null when the JVM cannot tell.
     */
    static final class CostMeter {
        private final com.sun.management.ThreadMXBean bean;
        private final long alloc0;
        private final long cpu0;

        private CostMeter(com.sun.management.ThreadMXBean bean, long alloc0, long cpu0) {
            this.bean = bean;
            this.alloc0 = alloc0;
            this.cpu0 = cpu0;
        }

        static CostMeter start() {
            java.lang.management.ThreadMXBean mx = java.lang.management.ManagementFactory.getThreadMXBean();
            if (!(mx instanceof com.sun.management.ThreadMXBean sun) || !sun.isThreadAllocatedMemorySupported()
                    || !sun.isThreadCpuTimeSupported()) {
                return new CostMeter(null, 0, 0);
            }
            sun.setThreadAllocatedMemoryEnabled(true);
            sun.setThreadCpuTimeEnabled(true);
            return new CostMeter(sun, sun.getThreadAllocatedBytes(Thread.currentThread().getId()),
                    sun.getCurrentThreadCpuTime());
        }

        /** Puts {@code tool_alloc_bytes} and {@code tool_cpu_ms} into the answer. */
        void put(Map<String, Object> result) {
            if (bean == null) {
                result.put("tool_alloc_bytes", null);
                result.put("tool_cpu_ms", null);
                return;
            }
            long alloc = bean.getThreadAllocatedBytes(Thread.currentThread().getId()) - alloc0;
            long cpu = bean.getCurrentThreadCpuTime() - cpu0;
            result.put("tool_alloc_bytes", Math.max(0, alloc));
            result.put("tool_cpu_ms", Math.max(0, cpu) / 1_000_000.0);
        }
    }

    /** JFR's event for data it lost ("Data could not be copied out of a buffer, typically because of contention"). */
    static final String LOSS_EVENT = "jdk.DataLoss";

    /** Settings that switch the loss event on with no threshold. */
    static Map<String, String> lossSettings() {
        return settings("enabled", "true", "threshold", "0 ms");
    }

    /** Bytes of event data JFR reports lost in the window (sum of {@code amount} over {@code jdk.DataLoss}). */
    static long lostBytes(List<RecordedEvent> events) {
        long lost = 0;
        for (RecordedEvent event : events) {
            if (LOSS_EVENT.equals(event.getEventType().getName())) {
                lost += event.getLong("amount");
            }
        }
        return lost;
    }

    /** Settings for an event. */
    static Map<String, String> settings(String... pairs) {
        Map<String, String> settings = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            settings.put(pairs[i], pairs[i + 1]);
        }
        return settings;
    }
}
