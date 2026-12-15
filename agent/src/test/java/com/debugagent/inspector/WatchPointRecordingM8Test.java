package com.debugagent.inspector;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 step 2 addition: a watch point records the calls of a class that was loaded before the watch point was
 * set - which is every class of a running application, and the only case that matters. Until the fix the
 * advice never ran: ByteBuddy refused it ({@code @Advice.Thrown} without {@code onThrowable}), and the
 * AgentBuilder's transformation of a loaded class adds a static initializer that a retransformation cannot
 * apply; the loaded class is now retransformed through ByteBuddy's redefinition API.
 *
 * <p>Runs in-process: the manager self-attaches ByteBuddy, which needs {@code -DargLine=-Djdk.attach.allowAttachSelf=true}
 * in the test JVM and a JDK whose class files the bundled ByteBuddy 1.18.17 reads (up to Java 28, or its experimental flag);
 * otherwise skipped (on JDK 25+ without the flag, e.g. Maven's JVM here). The javaagent-mode proof is
 * {@code JavaAgentWatchPointM8Test} in the javaagent module.
 */
class WatchPointRecordingM8Test {

    /** The manager self-attaches ByteBuddy: the JVM must allow it at start-up (-Djdk.attach.allowAttachSelf=true). */
    private static void assumeSelfAttachAndByteBuddy() {
        Assumptions.assumeTrue(Boolean.getBoolean("jdk.attach.allowAttachSelf"),
                "run with -DargLine=-Djdk.attach.allowAttachSelf=true (the embedded manager self-attaches ByteBuddy)");
        // No version assumption on purpose: the redefinition path is measured on JDK 25+ as well (see the
        // report); the load-time AgentBuilder path needs ByteBuddy's experimental flag there.
    }

    /** Loaded before the watch point is set, like every real class. */
    public static class Target {
        public String work(String input) {
            return "done:" + input;
        }

        public String fail() {
            throw new IllegalStateException("boom");
        }
    }

    @Test
    void aClassLoadedBeforeTheWatchPointRecordsItsCalls() {
        assumeSelfAttachAndByteBuddy();

        // Load and run the target first.
        assertEquals("done:pre", new Target().work("pre"));

        WatchPointManager manager = new WatchPointManager();
        Map<String, Object> added = manager.addWatchPoint(Target.class.getName(), "work");
        assertEquals("active", added.get("status"), added.toString());
        assertTrue(((Number) added.get("instrumentedLoadedClasses")).intValue() >= 1,
                "the loaded class must be retransformed: " + added);

        assertEquals("done:x", new Target().work("x"));
        assertEquals("done:y", new Target().work("y"));

        @SuppressWarnings("unchecked")
        Map<String, Object> results = manager.getWatchResults(Target.class.getName(), "work");
        assertEquals(2, ((Number) results.get("totalCapturedCalls")).intValue(), results.toString());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> captures = (List<Map<String, Object>>) results.get("captures");
        // Captures come oldest first.
        assertEquals("done:x", String.valueOf(captures.get(0).get("returnValue")), captures.get(0).toString());
        assertEquals("done:y", String.valueOf(captures.get(1).get("returnValue")), captures.get(1).toString());
        assertNull(captures.get(1).get("thrown"), captures.get(1).toString());
    }

    @Test
    void theDocumentedFlagIsWhatByteBuddyModeReads() {
        String relocated = "com.debugagent.internal.bytebuddy.experimental";
        String savedDocumented = System.getProperty(com.debugagent.ByteBuddyMode.EXPERIMENTAL_FLAG);
        String savedRelocated = System.getProperty(relocated);
        try {
            System.clearProperty(com.debugagent.ByteBuddyMode.EXPERIMENTAL_FLAG);
            System.clearProperty(relocated);
            assertFalse(com.debugagent.ByteBuddyMode.requested());
            System.setProperty(relocated, "true");
            assertFalse(com.debugagent.ByteBuddyMode.requested(), "the relocated name is not the documented flag");
            System.setProperty(com.debugagent.ByteBuddyMode.EXPERIMENTAL_FLAG, "true");
            assertTrue(com.debugagent.ByteBuddyMode.requested());
            assertEquals("net.bytebuddy.experimental", com.debugagent.ByteBuddyMode.EXPERIMENTAL_FLAG);
        } finally {
            if (savedDocumented == null) System.clearProperty(com.debugagent.ByteBuddyMode.EXPERIMENTAL_FLAG); else System.setProperty(com.debugagent.ByteBuddyMode.EXPERIMENTAL_FLAG, savedDocumented);
            if (savedRelocated == null) System.clearProperty(relocated); else System.setProperty(relocated, savedRelocated);
        }
    }

    @Test
    void aJvmNewerThanTheBundledByteBuddyIsSaidInAddWatchPoint() {
        int version = Integer.parseInt(System.getProperty("java.specification.version"));
        boolean experimental = com.debugagent.ByteBuddyMode.requested();
        String warning = WatchPointManager.byteBuddyVersionWarning();
        if (version <= com.debugagent.ByteBuddyMode.MAX_JAVA || experimental) {
            assertNull(warning, "a supported JVM gets no warning: " + warning);
            return;
        }
        assertTrue(warning.contains("Java " + version) && warning.contains(com.debugagent.ByteBuddyMode.EXPERIMENTAL_FLAG),
                "the warning names the JVM and the flag: " + warning);
        // The answer of add_watch_point carries it, next to "active".
        if (Boolean.getBoolean("jdk.attach.allowAttachSelf")) {
            assertEquals("done:pre", new Target().work("pre"));
            Map<String, Object> added = new WatchPointManager().addWatchPoint(Target.class.getName(), "work");
            assertEquals("active", added.get("status"), added.toString());
            assertEquals(warning, added.get("warning"), added.toString());
        }
    }

    @Test
    void aThrownExceptionIsRecordedToo() {
        assumeSelfAttachAndByteBuddy();
        try {
            new Target().fail();
        } catch (IllegalStateException expected) {
            // loads and links the method
        }

        WatchPointManager manager = new WatchPointManager();
        manager.addWatchPoint(Target.class.getName(), "fail");
        try {
            new Target().fail();
        } catch (IllegalStateException expected) {
            // the advice must not swallow it
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> results = manager.getWatchResults(Target.class.getName(), "fail");
        assertEquals(1, ((Number) results.get("totalCapturedCalls")).intValue(), results.toString());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> captures = (List<Map<String, Object>>) results.get("captures");
        Object exception = captures.get(0).get("thrown");
        assertTrue(String.valueOf(exception).contains("boom"), captures.get(0).toString());
    }
}
