package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contract {@code get_thread_summary} (docs/design/m8-rules.md). */
class ThreadSummaryContractM8Test {

    private static final List<String> COMMON = List.of("total_threads", "threads", "threads_truncated",
            "thread_states", "daemon_threads", "peak_threads");

    @Test
    void everyCommonKeyIsThereNextToTheCamelCaseKeys() throws Exception {
        JsonNode r = M8ToolCalls.call(new JvmInspector(), "get_thread_summary");
        for (String key : COMMON) {
            assertTrue(r.has(key), "common key " + key + " missing: " + r);
        }
        for (String camel : List.of("totalThreadCount", "daemonThreadCount", "peakThreadCount", "threadStates",
                "deadlockedThreads")) {
            assertTrue(r.has(camel), "the camelCase key " + camel + " stays: " + r);
        }
        assertEquals(r.get("totalThreadCount").asLong(), r.get("total_threads").asLong(), r.toString());
        assertTrue(r.get("total_threads").asLong() > 0, r.toString());
        assertTrue(r.get("threads").isNull(), "the JVM gives states and counts, not names, unless asked: " + r);
        assertTrue(r.get("threads_truncated").isNull(), r.toString());
        assertEquals(r.get("threadStates"), r.get("thread_states"), r.toString());
        long sum = 0;
        for (JsonNode count : r.get("thread_states")) {
            sum += count.asLong();
        }
        // Background threads come and go between the two reads.
        assertTrue(Math.abs(r.get("total_threads").asLong() - sum) <= 2,
                "thread_states sums to the thread count: " + r);
        assertEquals(r.get("daemonThreadCount").asLong(), r.get("daemon_threads").asLong(), r.toString());
        assertEquals(r.get("peakThreadCount").asLong(), r.get("peak_threads").asLong(), r.toString());
    }
}
