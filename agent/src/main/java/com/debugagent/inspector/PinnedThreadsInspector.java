package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedThread;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The virtual threads that pinned their carrier thread during a window (platform-specific tool
 * {@code get_pinned_threads}, no contract): the JDK Flight Recorder events {@code jdk.VirtualThreadPinned},
 * which the JVM emits when a virtual thread blocks while it cannot unmount - inside a {@code synchronized}
 * block or a native frame - for {@code threshold} milliseconds or longer (20 ms by default). The window is a
 * recording the tool starts and stops itself ({@link JfrWindow}); nothing is left on disk. JDK 21 and later
 * answer, earlier JDKs {@code available: false}. When the host has no virtual threads, or none pinned its
 * carrier long enough, the list is empty and {@code message} says so.
 */
public class PinnedThreadsInspector {

    static final int MIN_JDK = 21;
    static final String EVENT = "jdk.VirtualThreadPinned";

    @DebugTool(timeoutSeconds = 35, description = "Virtual threads that pinned their carrier in a window (JFR jdk.VirtualThreadPinned): thread, carrier, duration, reason, frame. Java 21+; empty when none pinned.")
    public Map<String, Object> getPinnedThreads(
            @ToolParam(description = "Window in seconds, 1 to 30 (default 5)") Integer durationSeconds,
            @ToolParam(description = "Count pins of at least this many ms (default 20; 0 = every pin)") Integer thresholdMs,
            @ToolParam(description = "Events to return, longest first, 1 to 200 (default 50)") Integer limit
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("error", null);
        JfrWindow.CostMeter cost = JfrWindow.CostMeter.start();   // K15: what the call itself costs
        int seconds = clamp(durationSeconds == null ? 5 : durationSeconds, 1, 30);
        int threshold = Math.max(0, thresholdMs == null ? 20 : thresholdMs);
        int maxEvents = clamp(limit == null ? 50 : limit, 1, 200);

        int jdk = Runtime.version().feature();
        result.put("jdk_version", jdk);
        result.put("event", EVENT);
        if (jdk < MIN_JDK) {
            cost.put(result);
            return unavailable(result, "This JVM is Java " + jdk + "; virtual threads and their pinning events exist"
                    + " from Java " + MIN_JDK + " on, so there is nothing to measure here.");
        }
        if (!JfrWindow.isAvailable()) {
            cost.put(result);
            return unavailable(result, "JDK Flight Recorder is switched off in this JVM (-XX:-FlightRecorder): start"
                    + " the JVM without that flag to see the pinning events.");
        }

        final JfrWindow.Events window;
        try {
            Map<String, Map<String, String>> events = new LinkedHashMap<>();
            events.put(JfrWindow.LOSS_EVENT, JfrWindow.lossSettings());   // K15: a loss is reported, never silent
            events.put(EVENT, JfrWindow.settings("threshold", threshold + " ms"));
            window = JfrWindow.record(events, seconds);
        } catch (JfrWindow.Unavailable e) {
            cost.put(result);
            return unavailable(result, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cost.put(result);
            result.put("events_lost_bytes", 0);
            result.put("loss_events", 0);
            result.put("available", true);
            result.put("error", "The window was interrupted before it ended.");
            return result;
        }

        result.putAll(summarize(window.events(), threshold, maxEvents, seconds, window.since()));
        // K15: the loss figures, the truncated flag that covers a loss too, the own cost.
        long lostBytes = JfrWindow.lostBytes(window.events());
        int lossEvents = 0;
        for (RecordedEvent event : window.events()) {
            if (JfrWindow.LOSS_EVENT.equals(event.getEventType().getName())) {
                lossEvents++;
            }
        }
        boolean eventsTruncated = Boolean.TRUE.equals(result.get("truncated"));
        result.put("events_truncated", eventsTruncated);
        result.put("events_lost_bytes", lostBytes);
        result.put("loss_events", lossEvents);
        result.put("truncated", eventsTruncated || lossEvents > 0);
        String message = (String) result.get("message");
        if (lossEvents > 0) {
            message = (message == null ? "" : message + " ") + "JFR lost " + lostBytes + " bytes of event data in the"
                    + " window (" + lossEvents + " loss event(s)), so the list may be incomplete: truncated is true for"
                    + " that reason.";
        } else if (eventsTruncated) {
            message = (message == null ? "" : message + " ") + "Events are truncated to limit " + maxEvents + " of "
                    + result.get("total_events") + ".";
        }
        result.put("message", message);
        cost.put(result);
        return result;
    }

    /**
     * The answer's window figures from the events of a window: the events, longest first, the totals and the
     * per-thread sums. Package-private so a test can feed it the events of a recorded file.
     */
    static Map<String, Object> summarize(List<RecordedEvent> recorded, int threshold, int maxEvents, int seconds,
                                         java.time.Instant since) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> events = new ArrayList<>();
        Map<String, long[]> byThread = new LinkedHashMap<>();   // virtual thread name -> {events, pinned ms}
        long totalMs = 0;
        long maxMs = 0;
        for (RecordedEvent event : recorded) {
            if (!EVENT.equals(event.getEventType().getName())) {
                continue;
            }
            long ms = event.getDuration().toMillis();
            long us = event.getDuration().toNanos() / 1_000;   // a pin can be shorter than a millisecond
            RecordedThread virtual = event.getThread();
            RecordedThread carrier = event.getValue("carrierThread");
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("virtual_thread", virtual == null ? null : virtual.getJavaName());
            entry.put("virtual_thread_id", virtual == null ? null : virtual.getJavaThreadId());
            entry.put("carrier_thread", carrier == null ? null : carrier.getJavaName());
            entry.put("pinned_ms", ms);
            entry.put("pinned_us", us);
            entry.put("pinned_reason", string(event, "pinnedReason"));
            entry.put("blocking_operation", string(event, "blockingOperation"));
            entry.put("site", site(event));
            events.add(entry);
            totalMs += ms;
            maxMs = Math.max(maxMs, ms);
            long[] t = byThread.computeIfAbsent(virtual == null ? "(unknown)" : virtual.getJavaName(), k -> new long[2]);
            t[0]++;
            t[1] += ms;
        }
        events.sort((a, b) -> Long.compare((Long) b.get("pinned_ms"), (Long) a.get("pinned_ms")));
        boolean truncated = events.size() > maxEvents;
        List<Map<String, Object>> shown = new ArrayList<>(events.subList(0, Math.min(maxEvents, events.size())));

        result.put("available", true);
        result.put("window_seconds", seconds);
        result.put("since", since.toString());
        result.put("threshold_ms", threshold);
        result.put("events", shown);
        result.put("total_events", events.size());
        result.put("truncated", truncated);
        result.put("total_pinned_ms", totalMs);
        result.put("max_pinned_ms", events.isEmpty() ? 0 : maxMs);
        result.put("by_thread", topThreads(byThread, 20));
        result.put("message", events.isEmpty()
                ? "No pinning event in the " + seconds + " s window: either no virtual thread pinned its carrier for "
                  + threshold + " ms or longer, or the process has no virtual threads (they are created by the host, e.g."
                  + " spring.threads.virtual.enabled=true, Executors.newVirtualThreadPerTaskExecutor or Thread.ofVirtual())."
                  + " Since Java 24 a synchronized block no longer pins; what still pins is a native or VM frame"
                  + " on the stack while the thread blocks (see pinned_reason)."
                : null);
        return result;
    }

    /** A string field of the event, null when this JDK's event has no such field. */
    private static String string(RecordedEvent event, String name) {
        try {
            return event.getString(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The frame where the pin happened: the first frame outside the JDK, else the top frame. */
    private static Map<String, Object> site(RecordedEvent event) {
        if (event.getStackTrace() == null || event.getStackTrace().getFrames().isEmpty()) {
            return null;
        }
        RecordedFrame frame = AllocProfileInspector.firstOutsideJdk(event.getStackTrace());
        if (frame == null) {
            frame = event.getStackTrace().getFrames().get(0);
        }
        Map<String, Object> site = new LinkedHashMap<>();
        site.put("function", frame.getMethod().getType().getName() + "." + frame.getMethod().getName());
        site.put("line", frame.getLineNumber() > 0 ? frame.getLineNumber() : null);
        return site;
    }

    private static List<Map<String, Object>> topThreads(Map<String, long[]> byThread, int max) {
        List<Map.Entry<String, long[]>> ordered = new ArrayList<>(byThread.entrySet());
        ordered.sort((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> t : ordered.subList(0, Math.min(max, ordered.size()))) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("virtual_thread", t.getKey());
            entry.put("events", t.getValue()[0]);
            entry.put("pinned_ms", t.getValue()[1]);
            out.add(entry);
        }
        return out;
    }

    private static Map<String, Object> unavailable(Map<String, Object> result, String why) {
        result.put("events_lost_bytes", 0);
        result.put("loss_events", 0);
        result.put("events_truncated", false);
        if (!result.containsKey("tool_alloc_bytes")) {
            result.put("tool_alloc_bytes", null);
            result.put("tool_cpu_ms", null);
        }
        result.put("available", false);
        result.put("window_seconds", null);
        result.put("since", null);
        result.put("threshold_ms", null);
        result.put("events", null);
        result.put("total_events", 0);
        result.put("truncated", false);
        result.put("total_pinned_ms", 0);
        result.put("max_pinned_ms", 0);
        result.put("by_thread", null);
        result.put("message", why);
        return result;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
