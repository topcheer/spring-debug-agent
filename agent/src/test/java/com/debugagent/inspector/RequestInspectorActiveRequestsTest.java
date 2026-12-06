package com.debugagent.inspector;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * In-flight request lifecycle (mirrors the Go {@code TestActiveRequests*}): the begin/end
 * API, {@code get_active_requests} filtering and ordering, and the stuck-request warning.
 * The tracker state is module-level, so it is reset around every test.
 */
class RequestInspectorActiveRequestsTest {

    private final RequestInspector inspector = new RequestInspector();

    @BeforeEach
    @AfterEach
    void resetTracker() {
        RequestCaptureFilter.inFlight.clear();
        RequestCaptureFilter.recentRequests.clear();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> res) {
        return (List<Map<String, Object>>) res.get("requests");
    }

    @Test
    void twoBeginsAndOneEndLeaveOneInFlightRequestWithAnAdvancingAge() throws Exception {
        RequestCaptureFilter.RequestEnd endA = RequestCaptureFilter.beginRequest("GET", "/slow", "10.0.0.1");
        RequestCaptureFilter.RequestEnd endB = RequestCaptureFilter.beginRequest("POST", "/fast", "10.0.0.2");
        Thread.sleep(20);
        endB.end(200);

        Map<String, Object> res = inspector.getActiveRequests(null, null);
        assertEquals(1, res.get("total"), "the finished request must be gone: " + res);
        List<Map<String, Object>> reqs = entries(res);
        assertEquals(1, reqs.size());
        assertEquals("/slow", reqs.get(0).get("path"));
        assertEquals("GET", reqs.get(0).get("method"));
        assertEquals("10.0.0.1", reqs.get(0).get("client"));
        double age = (Double) reqs.get(0).get("age_ms");
        assertTrue(age >= 15, "age not advancing: " + reqs.get(0));
        assertTrue(age <= (Double) res.get("oldest_age_ms"), "oldest_age_ms must cover the oldest entry");
        assertTrue(Duration.between(Instant.parse((String) reqs.get(0).get("started_at")), Instant.now())
                .toMillis() >= 15, "started_at must be the real start time");
        assertTrue(res.containsKey("tracking_hint"));
        assertEquals(List.of(), res.get("warnings"));

        // min_duration_ms filters the list but keeps the real total.
        Map<String, Object> filtered = inspector.getActiveRequests(null, 3_600_000L);
        assertEquals(0, entries(filtered).size(), filtered.toString());
        assertEquals(1, filtered.get("total"));

        // Ending twice records once; the ring buffer receives the real duration.
        int before = RequestCaptureFilter.recentRequests.size();
        endA.end(500);
        endA.end(500);
        List<Map<String, Object>> recent = RequestCaptureFilter.recentRequests.stream().toList();
        assertEquals(before + 1, recent.size(), "ring buffer grew by " + (recent.size() - before));
        Map<String, Object> last = recent.get(0); // newest first
        assertEquals("/slow", last.get("path"));
        assertEquals(500, last.get("status"));
        assertTrue(((Number) last.get("durationMs")).doubleValue() >= 15, "recorded " + last);

        Map<String, Object> empty = inspector.getActiveRequests(null, null);
        assertEquals(0, empty.get("total"));
        assertEquals(0.0, empty.get("oldest_age_ms"));
        assertEquals(List.of(), empty.get("warnings"));
    }

    @Test
    void oldestRequestsComeFirstAndTheLimitTruncatesTheListOnly() {
        RequestCaptureFilter.RequestEnd a = RequestCaptureFilter.beginRequest("GET", "/oldest", "c1");
        RequestCaptureFilter.RequestEnd b = RequestCaptureFilter.beginRequest("GET", "/middle", "c2");
        RequestCaptureFilter.RequestEnd c = RequestCaptureFilter.beginRequest("GET", "/newest", "c3");
        try {
            Map<String, Object> res = inspector.getActiveRequests(2, 0L);
            assertEquals(3, res.get("total"), "total counts everything in flight");
            List<Map<String, Object>> reqs = entries(res);
            assertEquals(List.of("/oldest", "/middle"), reqs.stream().map(r -> r.get("path")).toList());
            double previous = Double.MAX_VALUE;
            for (Map<String, Object> r : reqs) {
                double age = (Double) r.get("age_ms");
                assertTrue(age <= previous, "not oldest first: " + reqs);
                previous = age;
            }
        } finally {
            a.end(200);
            b.end(200);
            c.end(200);
        }
        assertEquals(0, inspector.getActiveRequests(null, null).get("total"));
    }

    @Test
    void aFortyFiveSecondOldEntryTriggersTheStuckWarning() {
        RequestCaptureFilter.InFlightRequest hung = new RequestCaptureFilter.InFlightRequest(
                999L, "GET", "/hung", "10.0.0.9", System.nanoTime() - 45_000_000_000L, Instant.now().minusSeconds(45));
        RequestCaptureFilter.inFlight.put(999L, hung);

        Map<String, Object> res = inspector.getActiveRequests(null, null);
        assertEquals(1, res.get("total"));
        assertTrue(((Double) res.get("oldest_age_ms")) >= 45_000, res.toString());
        assertEquals("/hung", entries(res).get(0).get("path"));
        assertEquals(List.of("1 request(s) in flight for more than 30 s"), res.get("warnings"));

        // The warning counts stuck requests only; a young one next to it does not change the count.
        RequestCaptureFilter.RequestEnd young = RequestCaptureFilter.beginRequest("GET", "/quick", "10.0.0.10");
        try {
            assertEquals(2, inspector.getActiveRequests(null, null).get("total"));
            assertEquals(List.of("1 request(s) in flight for more than 30 s"),
                    inspector.getActiveRequests(null, null).get("warnings"));
        } finally {
            young.end(200);
        }
    }

    @Test
    void concurrentBeginsAndEndsNeverLeaveAnEntryBehind() throws Exception {
        int threads = 8;
        int perThread = 200;
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            workers[t] = new Thread(() -> {
                for (int i = 0; i < perThread; i++) {
                    RequestCaptureFilter.RequestEnd end = RequestCaptureFilter.beginRequest("GET", "/p", "c");
                    end.end(200);
                    end.end(500); // second call is a no-op
                }
            });
            workers[t].start();
        }
        for (Thread w : workers) {
            w.join();
        }
        assertEquals(0, inspector.getActiveRequests(null, null).get("total"));
        // The ring buffer keeps the newest 500; every completed begin must be in it, none duplicated.
        long recorded = RequestCaptureFilter.recentRequests.stream()
                .filter(r -> "/p".equals(r.get("path")) && Integer.valueOf(200).equals(r.get("status"))).count();
        assertTrue(recorded > 0 && recorded <= 500, "recorded " + recorded);
        assertEquals(recorded, RequestCaptureFilter.recentRequests.size());
    }
}
