package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jdk.jfr.consumer.RecordingFile;
import jdk.jfr.consumer.RecordedEvent;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 step 3, platform-specific {@code get_pinned_threads} (no contract): JDK 21+ answers, earlier JDKs say
 * {@code available: false}; with no virtual thread pinning its carrier the list is empty and the message says
 * so. The window's events come from a recording made with the JDK's own tools, because a unit test cannot
 * produce a pin on this JDK: the JVM only emits the event for a blocking operation while pinned, and a
 * synchronized block has not pinned since Java 24. Through the registry path for the answers, directly for
 * the summarising.
 */
class PinnedThreadsM8Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> KEYS = List.of("available", "window_seconds", "since", "threshold_ms",
            "events", "total_events", "truncated", "total_pinned_ms", "max_pinned_ms", "by_thread", "message", "error",
            // K15: what was lost and what the call itself cost
            "events_lost_bytes", "loss_events", "events_truncated", "tool_alloc_bytes", "tool_cpu_ms");

    private static JsonNode call(String arguments) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new PinnedThreadsInspector());
        return MAPPER.readTree(new ToolExecutor(registry).execute("get_pinned_threads", arguments));
    }

    @Test
    void everyKeyIsThereAndAJdkWithoutVirtualThreadsSaysSo() throws Exception {
        JsonNode r = call("{\"duration_seconds\":1}");
        System.out.println("EVIDENCE get_pinned_threads (java " + System.getProperty("java.version") + "): " + r);
        for (String key : KEYS) {
            assertTrue(r.has(key), "key " + key + " missing: " + r);
        }
        assertTrue(r.get("error").isNull(), r.toString());
        assertEquals(0, r.get("events_lost_bytes").asLong(), "no loss in a plain window: " + r);
        assertEquals(0, r.get("loss_events").asInt(), r.toString());
        assertEquals(false, r.get("events_truncated").asBoolean(), r.toString());
        if (r.get("available").asBoolean() && r.get("tool_alloc_bytes").isNumber()) {
            System.out.println("EVIDENCE get_pinned_threads own cost (java " + System.getProperty("java.version") + "): tool_alloc_bytes="
                    + r.get("tool_alloc_bytes") + " tool_cpu_ms=" + r.get("tool_cpu_ms"));
            assertTrue(r.get("tool_alloc_bytes").asLong() >= 0 && r.get("tool_cpu_ms").asDouble() >= 0, r.toString());
        }
        int jdk = Runtime.version().feature();
        if (jdk >= 21 && r.get("tool_alloc_bytes").isNumber()) {
            // K15: the first window of a JVM pays JFR's start-up; the second shows the steady cost.
            JsonNode second = call("{\"duration_seconds\":1}");
            System.out.println("EVIDENCE get_pinned_threads own cost, second window: tool_alloc_bytes="
                    + second.get("tool_alloc_bytes") + " tool_cpu_ms=" + second.get("tool_cpu_ms"));
            assertTrue(second.get("tool_alloc_bytes").asLong() < r.get("tool_alloc_bytes").asLong(),
                    "the first window pays JFR's start-up, the second costs less: first " + r.get("tool_alloc_bytes")
                    + " vs " + second.get("tool_alloc_bytes"));
        }
        if (jdk < 21) {
            assertEquals(false, r.get("available").asBoolean(), r.toString());
            assertTrue(r.get("message").asText().contains("Java 21"), "says since when: " + r);
            assertTrue(r.get("events").isNull(), r.toString());
        } else {
            assertEquals(true, r.get("available").asBoolean(), r.toString());
            assertEquals(1, r.get("window_seconds").asInt(), r.toString());
            assertTrue(r.get("since").asText().endsWith("Z"), r.toString());
            assertEquals(20, r.get("threshold_ms").asInt(), "the JDK's default threshold: " + r);
            assertTrue(r.get("events").isArray(), r.toString());
            if (r.get("events").isEmpty()) {
                assertTrue(r.get("message").asText().startsWith("No pinning event"), r.toString());
            }
        }
    }

    @Test
    void theEventsOfARecordedWindowAreSummarisedWithReasonSiteAndPerThreadSums() throws Exception {
        // A recording made on JDK 27 with the JDK's own tools (-XX:StartFlightRecording): three virtual threads
        // blocked on a monitor while a native frame was on their stack. Kept as a resource so the summarising
        // is tested with real events on every JDK that can read the file (17 can).
        Path file = Path.of(PinnedThreadsM8Test.class.getResource("/m8/pinned-vthreads.jfr").toURI());
        List<RecordedEvent> events = RecordingFile.readAllEvents(file);
        Map<String, Object> r = PinnedThreadsInspector.summarize(events, 0, 50, 1, Instant.parse("2026-12-15T02:23:12Z"));
        JsonNode n = MAPPER.readTree(MAPPER.writeValueAsString(r));
        System.out.println("EVIDENCE get_pinned_threads from the recorded window: " + n);
        assertEquals(3, n.get("total_events").asInt(), n.toString());
        assertEquals(3, n.get("events").size(), n.toString());
        assertEquals(false, n.get("truncated").asBoolean(), n.toString());
        JsonNode first = n.get("events").get(0);
        for (String key : List.of("virtual_thread", "virtual_thread_id", "carrier_thread", "pinned_ms",
                "pinned_us", "pinned_reason", "blocking_operation", "site")) {
            assertTrue(first.has(key), "event key " + key + " missing: " + first);
        }
        assertEquals("ffi-usleep", first.get("virtual_thread").asText(), first.toString());
        assertTrue(first.get("carrier_thread").asText().startsWith("ForkJoinPool-1-worker"), first.toString());
        assertEquals("Native or VM frame on stack", first.get("pinned_reason").asText(), first.toString());
        assertEquals("Contended monitor enter", first.get("blocking_operation").asText(), first.toString());
        assertTrue(first.get("pinned_us").asLong() >= 0, "microseconds keep the sub-millisecond pins: " + first);
        assertTrue(first.get("site").get("function").asText().startsWith("PinProbe5."), first.toString());
        assertTrue(n.get("total_pinned_ms").asLong() >= 0 && n.get("max_pinned_ms").asLong() >= 0, n.toString());
        assertEquals(1, n.get("by_thread").size(), n.toString());
        assertEquals("ffi-usleep", n.get("by_thread").get(0).get("virtual_thread").asText(), n.toString());
        assertEquals(3, n.get("by_thread").get(0).get("events").asInt(), n.toString());
        assertTrue(n.get("message").isNull(), n.toString());

        // longest first, and the limit truncates the list, not the totals
        Map<String, Object> two = PinnedThreadsInspector.summarize(events, 0, 2, 1, Instant.now());
        assertEquals(2, ((List<?>) two.get("events")).size(), two.toString());
        assertEquals(true, two.get("truncated"), two.toString());
        assertEquals(3, two.get("total_events"), "truncated still counts every event: " + two);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> listed = (List<Map<String, Object>>) two.get("events");
        assertTrue((Long) listed.get(0).get("pinned_ms") >= (Long) listed.get(1).get("pinned_ms"), listed.toString());
    }
}
