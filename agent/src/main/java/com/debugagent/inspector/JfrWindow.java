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

    /** Settings for an event. */
    static Map<String, String> settings(String... pairs) {
        Map<String, String> settings = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            settings.put(pairs[i], pairs[i + 1]);
        }
        return settings;
    }
}
