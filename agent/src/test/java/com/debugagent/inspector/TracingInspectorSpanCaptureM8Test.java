package com.debugagent.inspector;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 old defect 4: {@code get_recent_spans}, {@code get_slow_spans} and {@code get_trace_dependencies}
 * always returned an empty list because nothing ever wrote into {@link TracingInspector}'s ring buffer.
 * The buffer is now fed from Micrometer observations through {@link TracingObservationCollector}.
 */
class TracingInspectorSpanCaptureM8Test {

    private static ObservationRegistry registryWith(TracingInspector inspector) {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new TracingObservationCollector(inspector, "orders-service"));
        return registry;
    }

    @Test
    void oldDefect4_recentSpansSlowSpansAndDependenciesComeFromFinishedObservations() {
        TracingInspector inspector = new TracingInspector();
        ObservationRegistry registry = registryWith(inspector);
        assertTrue(inspector.getRecentSpans(10).isEmpty(), "nothing recorded before any observation");

        Observation server = Observation.createNotStarted("http.server.requests", registry)
                .contextualName("GET /orders")
                .lowCardinalityKeyValue("traceId", "4bf92f3577b34da6a3ce929d0e0e4736")
                .lowCardinalityKeyValue("spanId", "00f067aa0ba902b7")
                .start();
        sleep(30);
        server.stop();

        Observation client = Observation.createNotStarted("http.client.requests", registry)
                .contextualName("GET /api/items")
                .lowCardinalityKeyValue("traceId", "4bf92f3577b34da6a3ce929d0e0e4736")
                .lowCardinalityKeyValue("spanId", "83c93a3c4a1b4e2d")
                .highCardinalityKeyValue("http.url", "http://items.example.com/api/items?token=abc123")
                .start();
        sleep(5);
        client.error(new IllegalStateException("downstream failed?token=zzz999"));
        client.stop();

        // get_recent_spans: newest first, with the ids, duration and status the description promises.
        List<Map<String, Object>> recent = inspector.getRecentSpans(10);
        assertEquals(2, recent.size(), "both finished observations are spans: " + recent);

        Map<String, Object> clientSpan = recent.get(0);
        assertEquals("GET /api/items", clientSpan.get("name"));
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", clientSpan.get("traceId"));
        assertEquals("83c93a3c4a1b4e2d", clientSpan.get("spanId"));
        assertEquals("ERROR", clientSpan.get("status"));
        assertTrue(String.valueOf(clientSpan.get("error")).contains("downstream failed"), String.valueOf(clientSpan));
        assertEquals("client", clientSpan.get("kind"));
        assertEquals("orders-service", clientSpan.get("sourceService"));
        assertEquals("items.example.com", clientSpan.get("targetService"));
        assertTrue(((Number) clientSpan.get("durationMs")).longValue() >= 5L, String.valueOf(clientSpan.get("durationMs")));

        Map<String, Object> serverSpan = recent.get(1);
        assertEquals("GET /orders", serverSpan.get("name"));
        assertEquals("00f067aa0ba902b7", serverSpan.get("spanId"));
        assertEquals("OK", serverSpan.get("status"));
        assertEquals("server", serverSpan.get("kind"));
        assertEquals("self", serverSpan.get("targetService"));
        assertTrue(((Number) serverSpan.get("durationMs")).longValue() >= 30L, String.valueOf(serverSpan.get("durationMs")));

        // Secrets in tags and error text are redacted before they reach the model.
        @SuppressWarnings("unchecked")
        Map<String, String> tags = (Map<String, String>) clientSpan.get("tags");
        assertEquals("http://items.example.com/api/items?token=[REDACTED]", tags.get("http.url"));
        assertTrue(!String.valueOf(clientSpan.get("error")).contains("zzz999"), "error text is redacted");

        // get_slow_spans: the threshold filters, the order is slowest first.
        assertEquals(1, inspector.getSlowSpans(20).size(), "only the server span took 20 ms or more");
        assertEquals("GET /orders", inspector.getSlowSpans(20).get(0).get("name"));
        List<Map<String, Object>> all = inspector.getSlowSpans(0);
        assertEquals(2, all.size());
        assertTrue(((Number) all.get(0).get("durationMs")).longValue() >= ((Number) all.get(1).get("durationMs")).longValue());

        // get_trace_dependencies: one edge to the remote host, one to self.
        List<Map<String, Object>> deps = inspector.getTraceDependencies();
        assertEquals(2, deps.size(), deps.toString());
        Map<String, Object> remote = deps.stream().filter(d -> "items.example.com".equals(d.get("target"))).findFirst().orElseThrow();
        assertEquals("orders-service", remote.get("source"));
        assertEquals(1L, ((Number) remote.get("spanCount")).longValue());

        // get_trace_info reports the buffer size it promises.
        assertEquals(2, inspector.getTraceInfo().get("bufferedSpans"));
    }

    @Test
    void oldDefect4_ringBufferKeepsTheNewest500Spans() {
        TracingInspector inspector = new TracingInspector();
        for (int i = 0; i < 600; i++) {
            inspector.recordSpan(Map.of("name", "span-" + i, "durationMs", i));
        }
        List<Map<String, Object>> all = inspector.getRecentSpans(500);
        assertEquals(500, all.size());
        assertEquals("span-599", all.get(0).get("name"), "newest first");
        assertEquals("span-100", all.get(499).get("name"), "the oldest 100 were dropped");
    }

    @Test
    void oldDefect4_hostOfKeepsTheAuthorityAndDropsThePath() {
        assertEquals("h:8080", TracingObservationCollector.hostOf("http://h:8080/p?q=1#f"));
        assertEquals("h", TracingObservationCollector.hostOf("h/p"));
        assertEquals("h", TracingObservationCollector.hostOf("user:pw@h/p"));
        assertEquals("items.example.com", TracingObservationCollector.hostOf("https://items.example.com/api/items?token=abc123"));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
