package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contract {@code detect_deadlock}, tool name {@code detect_deadlocks} in Spring (docs/design/m8-rules.md). */
class DetectDeadlocksContractM8Test {

    private static final List<String> COMMON = List.of("deadlock_detected", "detection", "blocked_thread_count",
            "deadlocked_threads", "waiting_threads", "cycle_count", "risk_level", "recommendation");

    @Test
    void withDefaultArgumentsAndNothingWrongEveryCommonKeyIsThere() throws Exception {
        JsonNode r = M8ToolCalls.call(new JvmInspector(), "detect_deadlocks");
        for (String key : COMMON) {
            assertTrue(r.has(key), "common key " + key + " missing: " + r);
        }
        // The camelCase keys stay.
        assertTrue(r.has("deadlockDetected") && r.has("message") && r.has("deadlockedThreads"), r.toString());

        assertEquals("runtime", r.get("detection").asText(), "the JVM has its own lock graph: " + r);
        assertEquals(false, r.get("deadlock_detected").asBoolean(), r.toString());
        assertEquals(r.get("deadlockDetected").asBoolean(), r.get("deadlock_detected").asBoolean());
        assertTrue(r.get("deadlocked_threads").isArray() && r.get("deadlocked_threads").isEmpty(), r.toString());
        assertEquals(0, r.get("cycle_count").asInt(), r.toString());
        int blocked = r.get("blocked_thread_count").asInt();
        // Another test's blocked thread can still be in BLOCKED when this runs: then the risk is "elevated".
        assertEquals(blocked == 0 ? "none" : "elevated", r.get("risk_level").asText(), r.toString());
        assertTrue(r.get("waiting_threads").isArray(), "one entry per thread waiting for a lock, empty when none: " + r);
        assertEquals(blocked, r.get("waiting_threads").size(), r.toString());
        assertTrue(r.get("recommendation").isTextual(), r.toString());
    }

    @Test
    void aRealDeadlockIsOneCycleWithEveryThreadListed() throws Exception {
        // A monitor deadlock cannot be dissolved, so it lives in a JVM of its own that prints the tool's answer.
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process child = new ProcessBuilder("java", "-cp", classpath, DeadlockedProcess.class.getName()).start();
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        try (BufferedReader outReader = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
             BufferedReader errReader = new BufferedReader(new InputStreamReader(child.getErrorStream(), StandardCharsets.UTF_8))) {
            Thread pump = new Thread(() -> {
                try {
                    String line;
                    while ((line = errReader.readLine()) != null) {
                        err.append(line).append('\n');
                    }
                } catch (Exception ignored) {
                    // the process ended
                }
            });
            pump.setDaemon(true);
            pump.start();
            String line;
            while ((line = outReader.readLine()) != null) {
                out.append(line).append('\n');
            }
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "the deadlocked child JVM did not finish");
        }
        assertEquals(0, child.exitValue(), "child stderr:\n" + err);
        String marked = out.toString().lines().filter(l -> l.startsWith("M8_JSON=")).findFirst()
                .orElseThrow(() -> new AssertionError("no answer from the child; stdout:\n" + out + "\nstderr:\n" + err));
        JsonNode r = new ObjectMapper().readTree(marked.substring("M8_JSON=".length()));

        for (String key : COMMON) {
            assertTrue(r.has(key), "common key " + key + " missing: " + r);
        }
        assertEquals(true, r.get("deadlockDetected").asBoolean(), r.toString());
        assertEquals(1, r.get("cycle_count").asInt(), "one cycle: " + r);
        assertEquals("high", r.get("risk_level").asText(), r.toString());
        JsonNode threads = r.get("deadlocked_threads");
        assertEquals(2, threads.size(), r.toString());
        Set<String> names = new TreeSet<>();
        for (JsonNode t : threads) {
            names.add(t.get("name").asText());
            assertEquals("BLOCKED", t.get("state").asText(), "a monitor wait is BLOCKED: " + t);
            assertTrue(t.get("waiting_on_lock").isTextual() && t.get("lock_owner").isTextual(), t.toString());
            assertTrue(t.get("stack_trace").isArray() && t.get("stack_trace").size() <= 20, t.toString());
        }
        assertEquals(new TreeSet<>(List.of("m8-deadlock-A", "m8-deadlock-B")), names, r.toString());
        assertEquals(threads.size(), r.get("deadlockedThreads").size(), "the camelCase list stays: " + r);
        assertTrue(r.get("recommendation").asText().contains("1 deadlock cycle"), r.toString());
        // The two threads are blocked on monitors, so they are in the waiting list too, with their owners.
        Set<String> owners = new TreeSet<>();
        for (JsonNode w : r.get("waiting_threads")) {
            if (w.get("thread_name").asText().startsWith("m8-deadlock-")) {
                owners.add(w.get("lock_owner").asText());
                assertTrue(w.has("wait_ms"), w.toString());
            }
        }
        assertEquals(new TreeSet<>(List.of("m8-deadlock-A", "m8-deadlock-B")), owners, r.toString());
    }

    @Test
    void aBlockedThreadIsListedWithItsLockAndOwner() throws Exception {
        Object lock = new Object();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread owner = new Thread(() -> {
            synchronized (lock) {
                held.countDown();
                await(release);
            }
        }, "m8-lock-owner");
        owner.setDaemon(true);
        owner.start();
        await(held);
        Thread blocked = new Thread(() -> {
            synchronized (lock) { /* reached only after the release */ }
        }, "m8-blocked-thread");
        blocked.setDaemon(true);
        blocked.start();
        try {
            JsonNode r = waitFor(() -> M8ToolCalls.call(new JvmInspector(), "detect_deadlocks"), node -> {
                for (JsonNode w : node.get("waiting_threads")) {
                    if ("m8-blocked-thread".equals(w.get("thread_name").asText())) {
                        return true;
                    }
                }
                return false;
            });
            assertEquals(false, r.get("deadlock_detected").asBoolean(), r.toString());
            assertTrue(r.get("blocked_thread_count").asInt() >= 1, r.toString());
            assertEquals("elevated", r.get("risk_level").asText(), "blocked, but no cycle: " + r);
            assertTrue(r.get("recommendation").asText().contains("not a deadlock"), r.toString());
            JsonNode entry = null;
            for (JsonNode w : r.get("waiting_threads")) {
                if ("m8-blocked-thread".equals(w.get("thread_name").asText())) {
                    entry = w;
                }
            }
            assertTrue(entry != null, r.toString());
            assertEquals("m8-lock-owner", entry.get("lock_owner").asText(), entry.toString());
            assertTrue(entry.get("waiting_on_lock").isTextual(), entry.toString());
            assertTrue(entry.get("thread_id").isIntegralNumber(), entry.toString());
            assertTrue(entry.has("wait_ms"), "wait_ms is there, null when the JVM cannot measure it: " + entry);
        } finally {
            release.countDown();
        }
    }

    /** A JVM with two threads deadlocked on two monitors that prints the tool's answer and exits. */
    public static final class DeadlockedProcess {

        public static void main(String[] args) throws Exception {
            Object lockA = new Object();
            Object lockB = new Object();
            CountDownLatch aHoldsA = new CountDownLatch(1);
            CountDownLatch bHoldsB = new CountDownLatch(1);
            Thread a = new Thread(() -> {
                synchronized (lockA) {
                    aHoldsA.countDown();
                    await(bHoldsB);
                    synchronized (lockB) { /* never reached */ }
                }
            }, "m8-deadlock-A");
            Thread b = new Thread(() -> {
                synchronized (lockB) {
                    bHoldsB.countDown();
                    await(aHoldsA);
                    synchronized (lockA) { /* never reached */ }
                }
            }, "m8-deadlock-B");
            a.setDaemon(true);
            b.setDaemon(true);
            a.start();
            b.start();
            java.lang.management.ThreadMXBean tb = java.lang.management.ManagementFactory.getThreadMXBean();
            long deadline = System.currentTimeMillis() + 15_000;
            while (tb.findDeadlockedThreads() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            String json = new ObjectMapper().writeValueAsString(
                    M8ToolCalls.call(new JvmInspector(), "detect_deadlocks"));
            System.out.println("M8_JSON=" + json);
            System.out.flush();
            // The executor's pool threads are not daemons: leave regardless.
            System.exit(0);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private interface Condition {
        boolean holds(JsonNode node);
    }

    /** Polls the read-only call until the JVM's thread bookkeeping shows the situation (it is not instantaneous). */
    private static JsonNode waitFor(Callable<JsonNode> call, Condition condition) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        JsonNode last = call.call();
        while (!condition.holds(last) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            last = call.call();
        }
        return last;
    }
}
