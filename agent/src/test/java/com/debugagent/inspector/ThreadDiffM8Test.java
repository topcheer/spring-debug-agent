package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 step 3, platform-specific {@code diff_threads} (no contract): the first call has nothing to compare
 * with and says so; the second call reports the threads that appeared, how long the blocked one was blocked,
 * and the third the threads that ended. Through the registry path.
 */
class ThreadDiffM8Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> KEYS = List.of("thread_count_now", "thread_states_now",
            "contention_monitoring_enabled", "blocked_times_available", "contention_monitoring_switched_on_now",
            "previous", "interval_ms", "new_threads", "ended_threads", "blocked", "message", "error");

    private static JsonNode call(ThreadDiffInspector inspector) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(inspector);
        return MAPPER.readTree(new ToolExecutor(registry).execute("diff_threads", "{}"));
    }

    @Test
    void theFirstCallHasNoPreviousSnapshot() throws Exception {
        JsonNode r = call(new ThreadDiffInspector());
        for (String key : KEYS) {
            assertTrue(r.has(key), "key " + key + " missing: " + r);
        }
        assertTrue(r.get("previous").isNull() && r.get("new_threads").isNull(), r.toString());
        assertTrue(r.get("message").asText().startsWith("No previous snapshot"), r.toString());
        // The call says what it changed: when it switched contention monitoring on, the message says so; the
        // JVM of an earlier test may have it on already, then it says nothing about switching.
        if (r.get("contention_monitoring_switched_on_now").asBoolean()) {
            assertTrue(r.get("message").asText().contains("This call switched thread contention monitoring on"),
                    "says it switched it on: " + r.get("message"));
        } else {
            assertFalse(r.get("message").asText().contains("switched thread contention monitoring on"), r.get("message").asText());
        }
        System.out.println("EVIDENCE diff_threads first call: switched_on_now=" + r.get("contention_monitoring_switched_on_now")
                + " message=" + r.get("message").asText());
        assertEquals(true, r.get("contention_monitoring_enabled").asBoolean(), "switched on once, said in the answer: " + r);
        assertTrue(r.get("error").isNull(), r.toString());
    }

    @Test
    void theSecondCallReportsAppearedAndBlockedThreadsTheThirdTheEndedOnes() throws Exception {
        ThreadDiffInspector inspector = new ThreadDiffInspector();
        call(inspector);
        Thread blocker = new Thread(() -> {
            synchronized (ThreadDiffM8Test.class) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ignored) {
                    // ends the block
                }
            }
        }, "diff-blocker");
        Thread blocked = new Thread(() -> {
            synchronized (ThreadDiffM8Test.class) {
                // waits for the blocker
            }
        }, "diff-blocked");
        blocker.start();
        Thread.sleep(100);
        blocked.start();
        Thread.sleep(400);

        JsonNode second = call(inspector);
        System.out.println("EVIDENCE diff_threads second call: " + second);
        assertTrue(second.get("interval_ms").asLong() > 0, second.toString());
        List<String> appeared = names(second.get("new_threads"));
        assertTrue(appeared.contains("diff-blocker") && appeared.contains("diff-blocked"), "the new threads: " + appeared);
        JsonNode blockedEntry = null;
        for (JsonNode b : second.get("blocked")) {
            if ("diff-blocked".equals(b.get("thread_name").asText())) {
                blockedEntry = b;
            }
        }
        assertTrue(blockedEntry != null, "the blocked thread is reported with its blocked time: " + second.get("blocked"));
        assertTrue(blockedEntry.get("blocked_ms").asLong() > 0, blockedEntry.toString());
        assertEquals(true, blockedEntry.get("blocked_now").asBoolean(), blockedEntry.toString());
        assertTrue(blockedEntry.get("lock").asText().startsWith("java.lang.Class@"), "the monitor is named: " + blockedEntry);
        // Other threads of the test JVM may end in between (on a slow runner: HttpClient selectors of other
        // tests); the two of this test must not be among them yet.
        List<String> endedEarly = names(second.get("ended_threads"));
        assertFalse(endedEarly.contains("diff-blocker") || endedEarly.contains("diff-blocked"),
                "the two threads are still alive at the second call: " + second.get("ended_threads"));

        blocker.interrupt();
        blocker.join(5000);
        blocked.join(5000);
        JsonNode third = call(inspector);
        System.out.println("EVIDENCE diff_threads third call: " + third);
        List<String> ended = names(third.get("ended_threads"));
        assertTrue(ended.contains("diff-blocker") && ended.contains("diff-blocked"), "the ended threads: " + ended);
        // The agent's own tool thread is new on every call; apart from it nothing appeared.
        for (String name : names(third.get("new_threads"))) {
            assertTrue(name.startsWith("debug-agent-") || name.startsWith("HttpClient-") || name.startsWith("ForkJoinPool"),
                    "no other new thread of this test: " + third.get("new_threads"));
        }
        assertTrue(third.get("error").isNull(), third.toString());
    }

    private static List<String> names(JsonNode array) {
        List<String> names = new ArrayList<>();
        for (JsonNode t : array) {
            names.add(t.get("thread_name").asText());
        }
        return names;
    }
}
