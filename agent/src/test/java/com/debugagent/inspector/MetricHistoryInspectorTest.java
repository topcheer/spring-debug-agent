package com.debugagent.inspector;

import com.debugagent.metrics.MetricDef;
import com.debugagent.metrics.MetricMath;
import com.debugagent.metrics.MetricRecorder;
import com.debugagent.metrics.MetricSample;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolMethodInfo;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Flight-recorder tools through the REGISTRY path ({@link ToolExecutor}, the way the engine calls
 * them), mirroring the Go {@code inspector_history_test.go}: windows, downsampling, the trend rule,
 * the notes, counters-derived rates, the disabled/unavailable/no-samples answers, the ring capacity,
 * collector failures, interval normalisation and the idempotent start. Everything runs on a
 * synthetic clock with hand-made samples - no dependence on wall time.
 */
class MetricHistoryInspectorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long BASE = 1_767_742_400_000L; // 2026-01-06T12:00:00Z, arbitrary

    private final MetricRecorder recorder = MetricRecorder.getInstance();
    private ToolExecutor executor;

    @BeforeEach
    void registryPath() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new MetricHistoryInspector());
        executor = new ToolExecutor(registry);
    }

    /** Detaches the real sampler: the tools must never start it lazily during a test. */
    private void resetHistory(int intervalSeconds) {
        recorder.resetForTest(intervalSeconds);
    }

    @AfterEach
    void leaveProductionStateBehind() {
        recorder.stop();          // started = false: the next context / tool call starts it like in production
        recorder.clear();
        recorder.resetClock();
        recorder.resetCollector();
        RequestCaptureFilter.inFlight.clear();
        RequestCaptureFilter.recentRequests.clear();
    }

    /** A sample at the i-th tick of a 10 s cadence. */
    private static MetricSample at(long i) {
        return new MetricSample(BASE + i * 10_000L);
    }

    private void clockAt(long i) {
        recorder.setClock(() -> BASE + i * 10_000L);
    }

    /** Executes a tool like the engine and parses the JSON result. */
    private JsonNode call(String tool, String args) throws Exception {
        return JSON.readTree(executor.execute(tool, args));
    }

    private JsonNode ok(String tool, String args) throws Exception {
        JsonNode res = call(tool, args);
        assertFalse(res.has("error"), tool + " returned error " + res.get("error") + ": " + res);
        return res;
    }

    private static void wantNumber(String what, JsonNode got, double want) {
        assertTrue(got != null && got.isNumber(), what + " = " + got + ", want " + want);
        assertEquals(want, got.asDouble(), 1e-3, what);
    }

    // ==================== get_metric_history ====================

    @Test
    void gaugeWindowDownsamplingAndRisingTrend() throws Exception {
        resetHistory(10);
        for (int i = 0; i < 120; i++) {
            MetricSample s = at(i);
            s.rssBytes = 100.0 + i;
            recorder.record(s);
        }
        clockAt(120);

        JsonNode res = ok("get_metric_history",
                "{\"metric\":\"rss_bytes\",\"last_minutes\":10,\"max_points\":30}");
        // The window covers the last 10 of the 20 minutes: samples 60..119.
        assertEquals(60, res.get("sample_count").asInt(), res.toString());
        assertEquals(120, res.get("total_samples").asInt(), res.toString());
        JsonNode pts = res.get("points");
        assertEquals(30, pts.size(), "downsampled to max_points: " + pts);
        assertTrue(pts.get(0).get(0).asLong() < pts.get(pts.size() - 1).get(0).asLong(), "oldest first: " + pts);
        assertTrue(pts.get(0).get(1).asDouble() < pts.get(pts.size() - 1).get(1).asDouble(), "increasing: " + pts);
        // Every bucket is the average of its two samples: first bucket (160, 161) -> 160.5, last (218, 219) -> 218.5.
        wantNumber("points[0]", pts.get(0).get(1), 160.5);
        wantNumber("points[29]", pts.get(29).get(1), 218.5);

        JsonNode summary = res.get("summary");
        assertEquals("rising", summary.get("trend").asText(), summary.toString());
        // First third of the window averages 169.5, last third 209.5: +23.6%.
        wantNumber("change_percent", summary.get("change_percent"), 23.5988);
        wantNumber("summary.first", summary.get("first"), 160);
        wantNumber("summary.last", summary.get("last"), 219);
        wantNumber("summary.min", summary.get("min"), 160);
        wantNumber("summary.max", summary.get("max"), 219);
        wantNumber("summary.avg", summary.get("avg"), 189.5);
        wantNumber("window_minutes", res.get("window_minutes"), 10);
        wantNumber("retention_minutes", res.get("retention_minutes"), 120);
        assertEquals(10, res.get("sampling_interval_seconds").asInt());
        assertTrue(res.get("available").asBoolean());
        assertEquals("bytes", res.get("unit").asText());
        assertEquals("gauge", res.get("kind").asText());
        assertEquals("rss_bytes", res.get("metric").asText());
        assertFalse(res.has("note"), "sixty samples over more than two minutes need no note: " + res.get("note"));
    }

    @Test
    void intervalMetricsComeFromTheCountersIncludingANullLatency() throws Exception {
        resetHistory(10);
        double[] counts = {0, 6, 6, 18};
        double[] durations = {0, 600, 600, 5400};
        double[] e5 = {0, 1, 1, 1};
        double[] errs = {0, 0, 5, 5};
        for (int i = 0; i < counts.length; i++) {
            MetricSample s = at(i);
            s.requestCount = counts[i];
            s.requestMsTotal = durations[i];
            s.response5xx = e5[i];
            s.errorCount = errs[i];
            recorder.record(s);
        }
        clockAt(3);

        String[][] cases = {
                {"request_rate", "0.6", "0", "1.2"},
                {"request_latency_ms", "100", "null", "400"}, // no request completed in the second interval
                {"response_5xx_rate", "0.1", "0", "0"},
                {"error_rate", "0", "0.5", "0"},
        };
        for (String[] c : cases) {
            JsonNode res = ok("get_metric_history", "{\"metric\":\"" + c[0] + "\"}");
            JsonNode pts = res.get("points");
            assertEquals(3, pts.size(), c[0] + ": a per-interval series omits the first sample: " + pts);
            for (int i = 0; i < 3; i++) {
                JsonNode value = pts.get(i).get(1);
                if ("null".equals(c[i + 1])) {
                    assertTrue(value.isNull(), c[0] + "[" + i + "] = " + value + ", want null");
                } else {
                    wantNumber(c[0] + "[" + i + "]", value, Double.parseDouble(c[i + 1]));
                }
            }
            assertEquals("per_interval", res.get("kind").asText(), c[0]);
            assertEquals(3, res.get("sample_count").asInt(), c[0]);
        }
        // Latency summary: the non-null values only (100, 400): +300% -> rising.
        JsonNode latency = ok("get_metric_history", "{\"metric\":\"request_latency_ms\"}");
        wantNumber("latency avg", latency.get("summary").get("avg"), 250);
        assertEquals("rising", latency.get("summary").get("trend").asText(), latency.toString());
    }

    @Test
    void requiredAndUnknownMetricArePlainErrorsNamingTheMetrics() throws Exception {
        resetHistory(10);
        JsonNode missing = call("get_metric_history", "{}");
        assertEquals("metric is required; one of: " + MetricDef.NAMES, missing.get("error").asText());
        assertEquals(1, missing.size());

        JsonNode unknown = call("get_metric_history", "{\"metric\":\"nope\"}");
        assertEquals("unknown metric \"nope\"; one of: " + MetricDef.NAMES, unknown.get("error").asText());
        assertTrue(unknown.get("error").asText().contains("gc_pause_ms"));
    }

    @Test
    void beforeTheFirstSampleBothToolsSaySo() throws Exception {
        resetHistory(10);
        JsonNode res = ok("get_metric_history", "{\"metric\":\"heap_used_bytes\"}");
        assertTrue(res.get("message").asText().startsWith("No metric samples yet"), res.toString());
        assertEquals(0, res.get("sample_count").asInt());
        assertEquals(0, res.get("points").size());
        assertEquals("unknown", res.get("summary").get("trend").asText());
        assertEquals(0, res.get("total_samples").asInt());

        JsonNode trends = ok("get_metric_trends", "{}");
        assertTrue(trends.get("message").asText().startsWith("No metric samples yet"), trends.toString());
        assertEquals(0, trends.get("trends").size());
        assertEquals(0, trends.get("sample_count").asInt());
    }

    @Test
    void disabledRecorderAnswersWithTheVariableInBothTools() throws Exception {
        resetHistory(0);
        JsonNode history = call("get_metric_history", "{\"metric\":\"rss_bytes\"}");
        assertEquals("metric history is disabled: DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0", history.get("error").asText());
        assertEquals(0, history.get("sampling_interval_seconds").asInt());
        JsonNode trends = call("get_metric_trends", "{}");
        assertEquals("metric history is disabled: DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0", trends.get("error").asText());
        assertEquals(0, trends.get("trends").size());
    }

    @Test
    void aMetricThePlatformNeverMeasuredIsUnavailable() throws Exception {
        resetHistory(10);
        for (int i = 0; i < 3; i++) {
            MetricSample s = at(i);
            s.heapUsedBytes = 1.0;
            recorder.record(s);
        }
        JsonNode res = ok("get_metric_history", "{\"metric\":\"rss_bytes\"}");
        assertFalse(res.get("available").asBoolean());
        assertEquals("rss_bytes is not available on this platform or runtime", res.get("message").asText());
        assertEquals("unknown", res.get("summary").get("trend").asText());
    }

    @Test
    void noValueInTheWindowIsANoteNotAnError() throws Exception {
        resetHistory(10);
        for (int i = 0; i < 6; i++) {
            MetricSample s = at(i);
            s.threadCount = 7.0 + i;              // only in samples 0..2 ...
            s.heapUsedBytes = 50.0 + i;
            if (i > 2) {
                s.threadCount = null;            // ... a platform gap afterwards
            }
            recorder.record(s);
        }
        clockAt(5);
        JsonNode res = ok("get_metric_history", "{\"metric\":\"thread_count\",\"last_minutes\":0.25}");
        assertTrue(res.get("available").asBoolean(), "it was measurable earlier in the buffer");
        assertEquals(2, res.get("sample_count").asInt(), "the window holds samples 4 and 5");
        assertEquals(2, res.get("points").size());
        assertTrue(res.get("points").get(0).get(1).isNull() && res.get("points").get(1).get(1).isNull(), res.toString());
        assertEquals("unknown", res.get("summary").get("trend").asText());
        assertEquals("no value in the window: " + MetricDef.find("thread_count").description,
                res.get("note").asText().split("; ")[0], res.toString());
    }

    // ==================== get_metric_trends ====================

    @Test
    void trendsAreMostChangedFirstWithUnavailableMetricsAndTheShortWindowNote() throws Exception {
        resetHistory(10);
        for (int i = 0; i < 6; i++) {
            MetricSample s = at(i);
            s.rssBytes = 100.0 + 20 * i;
            s.heapUsedBytes = 50.0;
            recorder.record(s);
        }
        clockAt(5);

        JsonNode res = ok("get_metric_trends", "{}");
        JsonNode trends = res.get("trends");
        assertEquals(2, trends.size(), trends.toString());
        JsonNode top = trends.get(0);
        assertEquals("rss_bytes", top.get("metric").asText());
        assertEquals("rising", top.get("trend").asText());
        // First third of the window averages 110, last third 190: +72.7%.
        wantNumber("rss change_percent", top.get("change_percent"), 72.7273);
        wantNumber("rss current", top.get("current"), 200);
        wantNumber("rss min", top.get("min"), 100);
        wantNumber("rss max", top.get("max"), 200);
        assertEquals("bytes", top.get("unit").asText());
        assertEquals("gauge", top.get("kind").asText());
        assertFalse(top.get("description").asText().isBlank());
        JsonNode calm = trends.get(1);
        assertEquals("heap_used_bytes", calm.get("metric").asText());
        assertEquals("flat", calm.get("trend").asText());
        wantNumber("heap change_percent", calm.get("change_percent"), 0);
        assertFalse(calm.has("note"));

        StringBuilder unavailable = new StringBuilder();
        res.get("unavailable_metrics").forEach(n -> unavailable.append(n.asText()).append(' '));
        for (String name : new String[]{"cpu_percent", "request_rate", "loaded_classes"}) {
            assertTrue(unavailable.toString().contains(name), "unavailable_metrics = " + unavailable + ", want " + name);
        }
        assertFalse(unavailable.toString().contains("rss_bytes"), "a measured metric is never unavailable: " + unavailable);
        assertEquals(6, res.get("sample_count").asInt());
        wantNumber("trend_threshold_percent", res.get("trend_threshold_percent"), 10);
        wantNumber("window_minutes", res.get("window_minutes"), 10);
        wantNumber("latest_sample_age_seconds", res.get("latest_sample_age_seconds"), 0);

        // A window that only covers the last two samples says so instead of presenting a two-point trend as a finding.
        JsonNode shortWindow = ok("get_metric_trends", "{\"last_minutes\":0.25}");
        assertEquals(2, shortWindow.get("sample_count").asInt());
        assertTrue(shortWindow.get("note").asText().startsWith("only 2 sample(s) in the window: trends become "
                + "meaningful after a few minutes"), shortWindow.get("note").asText());
        assertEquals(2, shortWindow.get("trends").size(), "rows still describe the two points");
        wantNumber("rss current in the short window", shortWindow.get("trends").get(0).get("current"), 200);
    }

    @Test
    void aMetricRisingFromZeroSortsAsAHundredPercentChangeWithoutOne() throws Exception {
        resetHistory(10);
        for (int i = 0; i < 6; i++) {
            MetricSample s = at(i);
            s.threadCount = i < 3 ? 0.0 : 4.0;
            s.heapUsedBytes = 100.0 + 5 * i;      // +25%: would outrank a zero start if it had a percent
            recorder.record(s);
        }
        clockAt(5);
        JsonNode trends = ok("get_metric_trends", "{}").get("trends");
        JsonNode top = trends.get(0);
        assertEquals("thread_count", top.get("metric").asText());
        assertEquals("rising", top.get("trend").asText());
        assertTrue(top.get("change_percent").isNull(), "change_percent must be null: " + top);
        assertEquals("was zero at the start of the window", top.get("note").asText());
        assertEquals("heap_used_bytes", trends.get(1).get("metric").asText());
        // First third averages 102.5, last third 122.5: +19.5%, below the 100 of a rise from zero.
        wantNumber("heap change", trends.get(1).get("change_percent"), 19.5122);
    }

    @Test
    void youngHistoryCarriesTheStartUpWarningUntilItReachesTwoMinutes() throws Exception {
        resetHistory(10);
        for (int i = 0; i < 6; i++) {
            MetricSample s = at(i);
            s.heapUsedBytes = (double) i;
            recorder.record(s);
        }
        clockAt(5); // 50 s after mount
        String expected = "history covers only 50 s since the agent was mounted: start-up effects can dominate trends";
        JsonNode history = ok("get_metric_history", "{\"metric\":\"heap_used_bytes\"}");
        assertEquals(expected, history.get("note").asText(), "six values need no few-samples note");
        JsonNode trends = ok("get_metric_trends", "{}");
        assertEquals(expected, trends.get("note").asText());

        // Once the buffer reaches back beyond two minutes the warning disappears.
        clockAt(5 + 12);
        JsonNode old = ok("get_metric_trends", "{}");
        assertEquals(6, old.get("sample_count").asInt());
        assertFalse(old.has("note"), "old buffer: " + old.get("note"));
    }

    // ==================== ring buffer / window ====================

    @Test
    void ringKeepsTheLastCapacitySamplesAndClampsTheWindowToTheRetention() throws Exception {
        resetHistory(10);
        for (int i = 0; i < MetricRecorder.CAPACITY + 10; i++) {
            MetricSample s = at(i);
            s.heapUsedBytes = (double) i;
            recorder.record(s);
        }
        List<MetricSample> samples = recorder.snapshot().samples();
        assertEquals(MetricRecorder.CAPACITY, samples.size());
        assertEquals(at(10).tsMillis, samples.get(0).tsMillis);
        assertEquals(at(MetricRecorder.CAPACITY + 9).tsMillis, samples.get(samples.size() - 1).tsMillis);
        clockAt(MetricRecorder.CAPACITY + 9);

        JsonNode res = ok("get_metric_history", "{\"metric\":\"heap_used_bytes\",\"last_minutes\":100000}");
        wantNumber("window_minutes", res.get("window_minutes"), 120);
        assertEquals(MetricRecorder.CAPACITY, res.get("sample_count").asInt());
        assertEquals(MetricMath.DEFAULT_POINTS, res.get("points").size(), "default max_points: " + res.get("points").size());
        JsonNode first = res.get("points").get(0);
        assertEquals(at(10).tsMillis, first.get(0).asLong());
        // Every bucket carries the timestamp of its first sample: 720 points in 60 buckets = 12 per bucket.
        assertEquals(at(718).tsMillis, res.get("points").get(res.get("points").size() - 1).get(0).asLong());
        wantNumber("last bucket average", res.get("points").get(res.get("points").size() - 1).get(1), 723.5);
    }

    @Test
    void maxPointsIsCappedAtThreeHundred() throws Exception {
        resetHistory(10);
        for (int i = 0; i < 400; i++) {
            MetricSample s = at(i);
            s.heapUsedBytes = (double) i;
            recorder.record(s);
        }
        clockAt(399);
        JsonNode res = ok("get_metric_history", "{\"metric\":\"heap_used_bytes\",\"last_minutes\":120,\"max_points\":5000}");
        assertEquals(MetricMath.MAX_POINTS, res.get("points").size());
        // Below the cap the points are returned as they are (a 10 minute window ending at sample 399 = samples 339..399).
        JsonNode raw = ok("get_metric_history", "{\"metric\":\"heap_used_bytes\",\"last_minutes\":10,\"max_points\":400}");
        assertEquals(61, raw.get("points").size());
        assertEquals(339, raw.get("points").get(0).get(1).asInt(), "first point is the oldest in the window: " + raw.get("points").get(0));
    }

    // ==================== sampler ====================

    @Test
    void aFailingCollectorDropsTheSampleAndTheLoopContinues() {
        resetHistory(10);
        recorder.setCollector(() -> {
            throw new IllegalStateException("collector exploded");
        });
        recorder.sampleOnce();
        assertEquals(0, recorder.sampleCount(), "a failing collector recorded a sample");

        MetricSample s = at(0);
        s.heapUsedBytes = 1.0;
        recorder.setCollector(() -> s);
        recorder.sampleOnce();
        assertEquals(1, recorder.sampleCount(), "the recorder must continue after a dropped sample");
        // A collector returning null is a dropped sample too.
        recorder.setCollector(() -> null);
        recorder.sampleOnce();
        assertEquals(1, recorder.sampleCount());
    }

    @Test
    void intervalNormalisationMirrorsTheReference() {
        assertEquals(0, MetricRecorder.normalizeInterval(0));
        assertEquals(10, MetricRecorder.normalizeInterval(-5));
        assertEquals(5, MetricRecorder.normalizeInterval(5));
        assertEquals(10, MetricRecorder.normalizeInterval(5000));
        assertEquals(3600, MetricRecorder.normalizeInterval(3600));
        assertEquals(10, MetricRecorder.normalizeInterval(3601));
    }

    @Test
    void firstStartWinsAndTheFirstSampleIsImmediate() throws Exception {
        recorder.stop();
        recorder.clear();
        try {
            recorder.start(3600);
            recorder.start(1); // ignored: the first start wins
            assertEquals(3600, recorder.intervalSeconds());
            assertTrue(recorder.isStarted());
            assertTrue(recorder.isSampling(), "a sampler loop must be alive");
            assertTrue(Thread.getAllStackTraces().keySet().stream()
                            .anyMatch(t -> "debug-agent-metric-sampler".equals(t.getName()) && t.isDaemon()),
                    "the sampler must be a daemon thread: it may never keep the process alive");
            assertEquals(1, recorder.sampleCount(), "the first sample is taken before start() returns");
            MetricSample first = recorder.snapshot().samples().get(0);
            assertNotNull(first.heapUsedBytes, "the real collector recorded no heap value: " + first);
            assertNotNull(first.gcCount);
            assertNotNull(first.loadedClasses);
            assertTrue(first.cpuPercent == null || first.cpuPercent >= 0, "cpu_percent = " + first.cpuPercent);
            assertTrue(first.cpuPercent == null || first.cpuPercent < 1000, "an idle JVM is not at " + first.cpuPercent + "%");

            // The loop ticks at its cadence: with a 1 s interval a second sample arrives within a few seconds.
            recorder.stop();
            recorder.clear();
            recorder.resetCollector();
            recorder.start(1);
            long deadline = System.currentTimeMillis() + 4_000;
            while (recorder.sampleCount() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertTrue(recorder.sampleCount() >= 2, "the sampler loop took no second sample within 4 s");
        } finally {
            recorder.stop();
            recorder.clear();
            recorder.resetCollector();
        }

        // The disabled recorder never starts a loop and says so through the tools.
        recorder.start(0);
        assertTrue(recorder.isStarted());
        assertFalse(recorder.isSampling());
        assertEquals(0, recorder.intervalSeconds());
        assertEquals(0, recorder.sampleCount());
        recorder.stop();
        assertFalse(recorder.isStarted(), "stop() lets a restarted context decide again");
    }

    // ==================== registration ====================

    @Test
    void bothToolsAreReadOnlyAndOfferedToTheModel() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new MetricHistoryInspector());
        List<String> offered = registry.getAllToolDefinitions().stream()
                .map(d -> d.getFunction().getName()).toList();
        for (String name : new String[]{"get_metric_history", "get_metric_trends"}) {
            ToolMethodInfo info = registry.getTool(name);
            assertNotNull(info, name + " is not registered");
            assertFalse(info.isMutating(), name + " must never be mutating");
            assertTrue(offered.contains(name), name + " is not offered to the model: " + offered);
        }
        // Parameter names are snake_case in the schema the LLM sees.
        Map<String, Object> historyProps = properties(registry, "get_metric_history");
        assertEquals(List.of("metric", "last_minutes", "max_points"), new ArrayList<>(historyProps.keySet()));
        assertEquals("string", ((Map<?, ?>) historyProps.get("metric")).get("type"));
        assertEquals("number", ((Map<?, ?>) historyProps.get("last_minutes")).get("type"));
        assertEquals("integer", ((Map<?, ?>) historyProps.get("max_points")).get("type"));
        assertEquals(List.of("last_minutes"), new ArrayList<>(properties(registry, "get_metric_trends").keySet()),
                "get_metric_trends takes only last_minutes");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> properties(ToolRegistry registry, String tool) {
        Map<String, Object> schema = (Map<String, Object>) registry.getTool(tool).getToolDefinition().getFunction().getParameters();
        return (Map<String, Object>) schema.get("properties");
    }

    @Test
    void withoutTheCaptureFilterInTheHostChainRequestMetricsAreUnavailableNotZero() {
        // The javaagent's inspector: the host's filter chain is not wrapped (servlet API present on this classpath).
        recorder.setCounters(null);
        new MetricHistoryInspector(false);
        assertNull(recorder.counters().requestCount(), "no request tracker: null, not 0");
        assertNull(recorder.counters().activeRequests());
        assertNull(recorder.counters().response5xx());
        assertNotNull(recorder.counters().errorCount(), "the ERROR counter (Logback) is independent of the servlet API");

        // The embedded inspector joins the request part to the existing counters.
        new MetricHistoryInspector();
        assertNotNull(recorder.counters().requestCount());
        assertNotNull(recorder.counters().errorCount());
    }

    @Test
    void countersAdvanceByTheExpectedDeltas() throws Exception {
        resetHistory(10);
        recorder.resetCollector();
        LogInspector logInspector = new LogInspector(); // attaches the appender that counts ERROR events
        recorder.sampleOnce();
        MetricSample before = recorder.snapshot().samples().get(0);

        RequestCaptureFilter.beginRequest("GET", "/ok", "c").end(200);
        RequestCaptureFilter.beginRequest("GET", "/boom", "c").end(500);
        RequestCaptureFilter.beginRequest("GET", "/nf", "c").end(404);
        LoggerFactory.getLogger("com.debugagent.inspector.flightrecorder.test").error("captured");
        RequestCaptureFilter.RequestEnd inFlight = RequestCaptureFilter.beginRequest("GET", "/slow", "c");
        try {
            recorder.sampleOnce();
        } finally {
            inFlight.end(200);
        }
        MetricSample after = recorder.snapshot().samples().get(1);

        assertNotNull(after.requestCount, "the HTTP tracker is on this classpath: request metrics must be measured");
        assertEquals(3, after.requestCount - before.requestCount, 1e-9, "request count delta");
        assertEquals(1, after.response5xx - before.response5xx, 1e-9, "5xx delta");
        assertEquals(1, after.response4xx - before.response4xx, 1e-9, "4xx delta");
        assertTrue(after.requestMsTotal > before.requestMsTotal, "duration delta " + before.requestMsTotal + " -> " + after.requestMsTotal);
        assertEquals(1, after.errorCount - before.errorCount, 1e-9, "error delta");
        assertEquals(1, after.activeRequests - before.activeRequests, 1e-9, "active delta (one request in flight)");
        assertNotNull(after.heapUsedBytes);
        assertNotNull(after.gcCount);
        assertTrue(after.gcCount >= before.gcCount, "gc_count went backwards: " + before.gcCount + " -> " + after.gcCount);

        // The counter is the one next to the error ring buffer the existing tools read.
        assertTrue(logInspector.errorCountTotal() >= 1, "the appender did not count the ERROR event");
        assertNull(ok("get_metric_history", "{\"metric\":\"request_rate\",\"last_minutes\":1}").get("error"));
    }

    @Test
    void errorCounterCountsEachEventOnceHoweverManyAppendersAreAttached() {
        resetHistory(10);
        recorder.resetCollector();
        // Earlier contexts in this JVM left their appenders attached (several contexts, a devtools
        // restart, other tests). Each of them still receives every event; only the newest one counts.
        for (int i = 0; i < 5; i++) {
            new LogInspector();
        }
        new LogInspector(); // the newest appender feeds the recorder's ERROR counter

        recorder.sampleOnce();
        MetricSample before = recorder.snapshot().samples().get(0);
        LoggerFactory.getLogger("com.debugagent.inspector.flightrecorder.test").error("captured once");
        recorder.sampleOnce();
        MetricSample after = recorder.snapshot().samples().get(1);

        assertNotNull(after.errorCount);
        assertEquals(1, after.errorCount - before.errorCount, 1e-9,
                "one ERROR event is counted once, whatever the number of attached appenders");
    }
}
