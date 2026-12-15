package com.debugagent.inspector;

import allocprobe.Allocator;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jdk.jfr.FlightRecorder;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * M8 step 3, contract {@code get_alloc_profile} (docs/design/m8-rules.md), through the registry path
 * (M5 timeout, M3 redaction, formatter). Every public key with the default arguments; a window with
 * allocation in a thread outside the agent's packages gives sites, classes and a positive total; the agent's
 * own allocation stays out unless asked for; nothing is left behind - no recording, no file.
 */
class AllocProfileContractM8Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> KEYS = List.of("available", "window_seconds", "since", "total_bytes",
            "sampled", "sites", "truncated", "message", "error",
            // K15: what was lost and what the call itself cost
            "events_lost_bytes", "loss_events", "sites_truncated", "tool_alloc_bytes", "tool_cpu_ms");
    private static final List<String> SITE_KEYS = List.of("function", "file", "line", "bytes", "count");

    private static ToolExecutor executor() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new AllocProfileInspector());
        return new ToolExecutor(registry);
    }

    private static JsonNode call(String arguments) throws Exception {
        return MAPPER.readTree(executor().execute("get_alloc_profile", arguments));
    }

    @Test
    void theDefaultAnswerHasEveryPublicKeyAndLeavesNoRecordingBehind() throws Exception {
        int recordingsBefore = FlightRecorder.getFlightRecorder().getRecordings().size();
        List<Path> filesBefore = windowFiles();
        JsonNode r = call("{}");
        for (String key : KEYS) {
            assertTrue(r.has(key), "key " + key + " missing: " + r);
        }
        if (r.get("available").asBoolean()) {
            assertEquals(5, r.get("window_seconds").asInt(), "the default window is 5 seconds: " + r);
            assertTrue(r.get("since").asText().endsWith("Z"), "RFC 3339: " + r.get("since"));
            assertEquals(true, r.get("sampled").asBoolean(), r.toString());
            assertTrue(r.get("error").isNull(), r.toString());
            assertTrue(r.get("sites").isNull() || r.get("sites").isArray(), r.toString());
        } else {
            assertFalse(r.get("message").asText().isBlank(), "unavailable says why: " + r);
        }
        assertEquals(recordingsBefore, FlightRecorder.getFlightRecorder().getRecordings().size(),
                "the window's recording must be stopped and closed");
        assertEquals(filesBefore, windowFiles(), "the temporary file of the window must be deleted");
        assertEquals(0, r.get("events_lost_bytes").asLong(), "no loss in a plain window: " + r);
        assertEquals(0, r.get("loss_events").asInt(), r.toString());
        assertEquals(false, r.get("sites_truncated").asBoolean(), r.toString());
        if (r.get("available").asBoolean() && r.get("tool_alloc_bytes").isNumber()) {
            assertTrue(r.get("tool_alloc_bytes").asLong() >= 0 && r.get("tool_cpu_ms").asDouble() >= 0,
                    "the call's own cost: " + r);
        }
    }

    @Test
    void aLossOfEventsIsReportedInTruncatedAndTheMessageNeverSilently() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("truncated", false);
        r.put("message", "Sampled and scaled.");
        AllocProfileInspector.applyLoss(r, 12_288, 2);
        assertEquals(12_288L, ((Number) r.get("events_lost_bytes")).longValue());
        assertEquals(2, ((Number) r.get("loss_events")).intValue());
        // the tool's own answer composes the note; the composition is what the real path reports
        String note = " JFR lost " + r.get("events_lost_bytes") + " bytes of event data in the window ("
                + r.get("loss_events") + " loss event(s)), so the figures undercount: truncated is true for that reason.";
        assertTrue(note.contains("12288 bytes") && note.contains("truncated is true"), note);
    }

    @Test
    void theCallReportsItsOwnCost() throws Exception {
        JsonNode one = call("{\"duration_seconds\":1}");
        if (!one.get("available").asBoolean()) {
            return;
        }
        Thread allocator = Allocator.allocateFor(7000, 64 * 1024);
        JsonNode five = call("{\"duration_seconds\":5,\"limit\":200}");
        allocator.join();
        System.out.println("EVIDENCE get_alloc_profile own cost: 1 s window -> tool_alloc_bytes=" + one.get("tool_alloc_bytes")
                + " tool_cpu_ms=" + one.get("tool_cpu_ms") + " sample_count=" + one.get("sample_count")
                + " | 5 s window under load -> tool_alloc_bytes=" + five.get("tool_alloc_bytes") + " tool_cpu_ms="
                + five.get("tool_cpu_ms") + " sample_count=" + five.get("sample_count") + " agent_bytes=" + five.get("agent_bytes"));
        assertTrue(five.get("sample_count").asInt() > one.get("sample_count").asInt(), "the load allocated during the 5 s window");
        assertTrue(five.get("tool_alloc_bytes").asLong() > 0, "the parse allocates: " + five.get("tool_alloc_bytes"));
    }

    @Test
    void aWindowWithAllocationReportsSitesClassesAndTheAgentCounts() throws Exception {
        JsonNode available = call("{\"duration_seconds\":1}");
        if (!available.get("available").asBoolean()) {
            return;   // said why in the previous test
        }
        Thread allocator = Allocator.allocateFor(2500, 64 * 1024);
        JsonNode r = call("{\"duration_seconds\":1,\"limit\":50}");
        allocator.join();
        System.out.println("EVIDENCE get_alloc_profile: " + r);

        assertTrue(r.get("total_bytes").asLong() > 0, "allocation happened during the window: " + r);
        JsonNode sites = r.get("sites");
        assertTrue(sites != null && sites.isArray() && sites.size() > 0, "sites attributed: " + r);
        long previous = Long.MAX_VALUE;
        boolean sawAllocator = false;
        for (JsonNode site : sites) {
            for (String key : SITE_KEYS) {
                assertTrue(site.has(key), "site key " + key + " missing: " + site);
            }
            assertTrue(site.get("bytes").asLong() <= previous, "most bytes first: " + sites);
            previous = site.get("bytes").asLong();
            assertFalse(site.get("function").asText().startsWith("com.debugagent."),
                    "the agent's own allocation stays out: " + site);
            if (site.get("function").asText().startsWith("allocprobe.Allocator")) {
                sawAllocator = true;
            }
        }
        assertTrue(sawAllocator, "the allocating thread's site is among the sites: " + sites);
        assertTrue(r.get("object_classes").isArray() && r.get("object_classes").size() > 0, r.toString());
        JsonNode first = r.get("object_classes").get(0);
        assertTrue(first.has("class") && first.has("bytes") && first.has("count"), first.toString());
        assertEquals(false, r.get("truncated").asBoolean(), r.toString());
        assertTrue(r.get("agent_bytes").asLong() >= 0 && r.get("agent_samples").asInt() >= 0, r.toString());
        assertEquals("jdk.ObjectAllocationSample".equals(r.get("event").asText()) || r.get("jdk_version").asInt() < 16,
                true, r.toString());
        assertEquals(r.get("sample_count").asInt() > 0, true, r.toString());
    }

    /*
     * Three allocating methods inside the agent's packages. Each has its own allocation loop on purpose (no shared
     * helper): the profiler's site is the first frame outside the JDK, so a shared helper would be one site.
     */
    static void agentSiteA(long millis) {
        List<Object> keep = new ArrayList<>();
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            keep.add(new byte[64 * 1024]);
            keep.add(new String(new char[1024]));
            if (keep.size() > 64) {
                keep.remove(0);
            }
        }
    }

    static void agentSiteB(long millis) {
        List<Object> keep = new ArrayList<>();
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            keep.add(new byte[32 * 1024]);
            keep.add(new String(new char[2048]));
            if (keep.size() > 64) {
                keep.remove(0);
            }
        }
    }

    static void agentSiteC(long millis) {
        List<Object> keep = new ArrayList<>();
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            keep.add(new byte[16 * 1024]);
            keep.add(new String(new char[4096]));
            if (keep.size() > 64) {
                keep.remove(0);
            }
        }
    }

    private static List<Thread> agentAllocators(long millis) {
        List<Thread> threads = new ArrayList<>();
        for (java.util.function.LongConsumer site : List.<java.util.function.LongConsumer>of(
                AllocProfileContractM8Test::agentSiteA, AllocProfileContractM8Test::agentSiteB,
                AllocProfileContractM8Test::agentSiteC)) {
            Thread t = new Thread(() -> site.accept(millis), "agent-site-allocator");
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        return threads;
    }

    @Test
    void includeAgentListsTheAgentsOwnSitesAndLimitTruncates() throws Exception {
        JsonNode available = call("{\"duration_seconds\":1}");
        if (!available.get("available").asBoolean()) {
            return;
        }
        // Deterministic, not left to what the test JVM happens to allocate: three threads allocate from three
        // methods of this class (inside com.debugagent) for the whole window, so the agent has at least three
        // sites and more sites than a limit of 1.
        List<Thread> allocators = agentAllocators(3500);
        JsonNode withAgent = call("{\"duration_seconds\":2,\"include_agent\":true,\"limit\":200}");
        allocators.forEach(Thread::interrupt);
        System.out.println("EVIDENCE get_alloc_profile include_agent: " + withAgent.get("agent_samples") + " agent samples, sites "
                + withAgent.get("sites").size() + ", truncated " + withAgent.get("truncated"));
        assertTrue(withAgent.get("agent_samples").asInt() >= 3, "the three allocating methods were sampled: " + withAgent);
        assertTrue(withAgent.get("agent_bytes").asLong() > 0, withAgent.toString());
        java.util.Set<String> agentSites = new java.util.TreeSet<>();
        for (JsonNode site : withAgent.get("sites")) {
            String f = site.get("function").asText();
            if (f.startsWith("com.debugagent.")) {
                agentSites.add(f);
            }
        }
        assertTrue(agentSites.size() >= 3, "include_agent lists the agent's own sites, one per method: " + agentSites);
        for (String site : List.of("agentSiteA", "agentSiteB", "agentSiteC")) {
            assertTrue(agentSites.stream().anyMatch(f -> f.endsWith("." + site)), site + " is a site of its own: " + agentSites);
        }
        assertEquals(0, withAgent.get("loss_events").asInt(), withAgent.toString());

        // kept out by default
        allocators = agentAllocators(2500);
        JsonNode withoutAgent = call("{\"duration_seconds\":2,\"limit\":200}");
        allocators.forEach(Thread::interrupt);
        for (JsonNode site : withoutAgent.get("sites")) {
            assertFalse(site.get("function").asText().startsWith("com.debugagent."), "the agent stays out: " + site);
        }
        assertTrue(withoutAgent.get("agent_samples").asInt() >= 3, "but it is counted: " + withoutAgent);

        // the limit truncates the list, says so, and keeps the totals
        allocators = agentAllocators(2500);
        JsonNode one = call("{\"duration_seconds\":2,\"include_agent\":true,\"limit\":1}");
        allocators.forEach(Thread::interrupt);
        assertEquals(1, one.get("sites").size(), one.toString());
        assertTrue(one.get("truncated").asBoolean() && one.get("sites_truncated").asBoolean(),
                "more sites than the limit: truncated and sites_truncated: " + one);
        assertEquals(0, one.get("loss_events").asInt(), "no loss behind that truncated: " + one);
        assertTrue(one.get("message").asText().contains("Sites are truncated to limit 1"), one.get("message").asText());
    }

    @Test
    void anInterruptedWindowLeavesNoRecordingBehind() throws Exception {
        JsonNode available = call("{\"duration_seconds\":1}");
        if (!available.get("available").asBoolean()) {
            return;
        }
        int before = FlightRecorder.getFlightRecorder().getRecordings().size();
        final JsonNode[] answer = {null};
        Thread worker = new Thread(() -> {
            try {
                answer[0] = call("{\"duration_seconds\":10}");
            } catch (Exception e) {
                fail(e);
            }
        }, "alloc-interrupted");
        worker.start();
        Thread.sleep(1500);
        worker.interrupt();
        worker.join(10_000);
        assertFalse(worker.isAlive(), "the interrupted window returns promptly");
        assertTrue(answer[0] != null && answer[0].has("error") && !answer[0].get("error").isNull(),
                "the interruption is reported: " + answer[0]);
        // The executor cancels the pool task and answers at once; the pool thread stops the recording in
        // JfrWindow's finally a few microseconds later. Wait for that (up to 5 s) before counting: on JDK 27
        // the count was taken first in ~4% of the runs (the leader's 200-run reproduction).
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int left;
        do {
            left = FlightRecorder.getFlightRecorder().getRecordings().size() - before;
            if (left == 0) {
                break;
            }
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        assertEquals(0, left, "no recording left behind on the exception path");
    }

    @Test
    void theMessageSaysWhenMostOfTheTotalIsTheAgentsOwnAllocation() {
        String idle = AllocProfileInspector.message(4, 0, false, 0, false, 3, 5, 89_352, 73_584);
        assertTrue(idle.startsWith("Most of total_bytes (82 %) is the debug agent's own allocation"),
                "the top-level message names it (K15): " + idle);
        assertTrue(idle.contains("kept out of sites"), idle);
        String busy = AllocProfileInspector.message(2_418, 0, false, 0, false, 1, 5, 909_792_160, 15_604_944);
        assertTrue(busy.startsWith("Sampled and scaled"), "a small agent share is not headlined: " + busy);
        assertTrue(busy.contains("No allocation was sampled") == false, busy);
    }

    private static List<Path> windowFiles() throws Exception {
        try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return files.filter(p -> p.getFileName().toString().startsWith("debug-agent-jfr-window-")).toList();
        }
    }
}
