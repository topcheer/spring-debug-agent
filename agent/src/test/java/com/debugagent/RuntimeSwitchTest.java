package com.debugagent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runtime switch itself (the gate every mode shares): the opt-in, the hard-off, the switch
 * file as the second source, and the rule that one process has exactly one gate and one poller.
 */
class RuntimeSwitchTest {

    @TempDir
    Path dir;

    @BeforeEach
    @AfterEach
    void reset() {
        RuntimeSwitch.resetForTest();
    }

    private Path write(String name, String content) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static boolean pollerAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> "debug-agent-runtime-switch".equals(t.getName()) && t.isAlive());
    }

    private static long pollerCount() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> "debug-agent-runtime-switch".equals(t.getName()) && t.isAlive())
                .count();
    }

    // ==================== Opt-in / hard-off ====================

    @Test
    void nobodyConfiguredTheGateItIsOpenAndInert() {
        assertTrue(RuntimeSwitch.isEnabled());
        assertFalse(RuntimeSwitch.isToggleable());
        assertFalse(RuntimeSwitch.setEnabled(false), "the switch must be inert without the opt-in");
        assertTrue(RuntimeSwitch.isEnabled());
    }

    @Test
    void needsOptIn() {
        RuntimeSwitch.configure(true, false, null);
        assertFalse(RuntimeSwitch.isToggleable());
        assertFalse(RuntimeSwitch.setEnabled(false), "setEnabled reported an effect without the opt-in");
        assertTrue(RuntimeSwitch.isEnabled(), "agent switched off without the opt-in");
        assertFalse(pollerAlive(), "no opt-in, no poller");
    }

    @Test
    void optsInAndToggles() {
        RuntimeSwitch.configure(true, true, "");
        assertTrue(RuntimeSwitch.isToggleable());

        assertTrue(RuntimeSwitch.setEnabled(false), "setEnabled(false) had no effect with the opt-in");
        assertFalse(RuntimeSwitch.isEnabled());
        assertTrue(RuntimeSwitch.setEnabled(true), "setEnabled(true) had no effect");
        assertTrue(RuntimeSwitch.isEnabled());
        // Like the reference: the call reports "applied", also when the state was already the requested one.
        assertTrue(RuntimeSwitch.setEnabled(true));
    }

    @Test
    void hardOffIgnoresTheRuntimeSwitchEvenWhenTheFileSaysTrue() throws IOException {
        Path file = write("on", "true\n");
        RuntimeSwitch.configure(false, true, file.toString());

        assertFalse(RuntimeSwitch.isEnabled());
        assertFalse(RuntimeSwitch.isToggleable());
        assertFalse(RuntimeSwitch.setEnabled(true), "a hard-off agent could be switched on from inside the process");
        assertFalse(RuntimeSwitch.isEnabled());
        assertFalse(pollerAlive(), "a hard-off agent polls nothing");
    }

    @Test
    void firstConfigurationWins() throws IOException {
        Path first = write("first", "false\n");
        RuntimeSwitch.configure(true, true, first.toString());
        assertFalse(RuntimeSwitch.isEnabled(), "the first file decides the initial state");

        // A second configuration (another context, the javaagent launcher after premain) changes
        // nothing: it neither swaps the file, reopens the gate nor turns an opt-in into a hard-off.
        RuntimeSwitch.configure(true, true, write("second", "true\n").toString());
        RuntimeSwitch.configure(false, true, null);
        assertFalse(RuntimeSwitch.isEnabled());
        assertTrue(RuntimeSwitch.isToggleable());

        Files.writeString(first, "on");
        RuntimeSwitch.pollSwitchFile();
        assertTrue(RuntimeSwitch.isEnabled(), "the first file must still be the one polled: " + first);
        assertEquals(1, pollerCount());
    }

    @Test
    void severalInstancesShareOneGateOnePollerAndOneLogLinePerChange() throws IOException {
        Path file = write("on", "true\n");
        List<String> lines = new ArrayList<>();
        RuntimeSwitch.useLogger(lines::add);

        // What premain and the launcher (or two application contexts) do: configure twice.
        RuntimeSwitch.configure(true, true, file.toString());
        RuntimeSwitch.configure(true, true, file.toString());
        assertEquals(1, pollerCount(), "exactly one poller may exist for the process-wide gate");

        assertTrue(RuntimeSwitch.setEnabled(false));
        assertTrue(RuntimeSwitch.setEnabled(false)); // no state change: no second line
        Files.writeString(file, "on");
        RuntimeSwitch.pollSwitchFile();
        assertEquals(List.of("[debug-agent] runtime switch: agent disabled (API)",
                "[debug-agent] runtime switch: agent enabled (file " + file + ")"), lines);
    }

    @Test
    void resetStopsThePoller() throws Exception {
        RuntimeSwitch.configure(true, true, write("on", "true").toString());
        assertTrue(pollerAlive());
        RuntimeSwitch.resetForTest();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (pollerAlive() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(pollerAlive(), "the poller outlived the reset");
        assertFalse(RuntimeSwitch.isToggleable());
    }

    // ==================== Switch file ====================

    @Test
    void fileIsTheSourceOfTruthAndDoesNotOverrideTheApiWhileUnchanged() throws IOException {
        Path file = write("enabled", "false\n");
        RuntimeSwitch.configure(true, true, file.toString());
        assertFalse(RuntimeSwitch.isEnabled(), "agent started open although the switch file said false");

        Files.writeString(file, "on");
        RuntimeSwitch.pollSwitchFile();
        assertTrue(RuntimeSwitch.isEnabled(), "switch file \"on\" did not open the gate");

        // A programmatic change sticks while the file content stays the same.
        RuntimeSwitch.setEnabled(false);
        RuntimeSwitch.pollSwitchFile();
        assertFalse(RuntimeSwitch.isEnabled(), "an unchanged switch file overrode setEnabled(false)");

        // Missing, empty and unparsable files keep the last state.
        for (String content : new String[]{"", "maybe", "   "}) {
            Files.writeString(file, content);
            RuntimeSwitch.pollSwitchFile();
            assertFalse(RuntimeSwitch.isEnabled(), "switch file \"" + content + "\" (state was closed) opened the gate");
        }
        Files.delete(file);
        RuntimeSwitch.pollSwitchFile();
        assertFalse(RuntimeSwitch.isEnabled(), "a removed switch file opened the gate");

        Files.writeString(file, "1");
        RuntimeSwitch.pollSwitchFile();
        assertTrue(RuntimeSwitch.isEnabled(), "switch file \"1\" did not open the gate");

        // A directory is unreadable: keeps the state too.
        Path notAFile = Files.createDirectory(dir.resolve("directory"));
        RuntimeSwitch.resetForTest();
        RuntimeSwitch.configure(true, true, notAFile.toString());
        assertTrue(RuntimeSwitch.isEnabled(), "an unreadable switch file must leave the agent open");
    }

    @Test
    void startsOpenWithoutAFileAndWithoutAParsableOne() throws IOException {
        RuntimeSwitch.configure(true, true, dir.resolve("not-yet").toString());
        assertTrue(RuntimeSwitch.isEnabled(), "agent started closed with a switch file that does not exist yet");
        assertTrue(RuntimeSwitch.isToggleable());
        assertEquals(1, pollerCount(), "the missing file is polled from the start");

        RuntimeSwitch.resetForTest();
        RuntimeSwitch.configure(true, true, write("junk", "later").toString());
        assertTrue(RuntimeSwitch.isEnabled(), "the operator asked for a toggle, not for \"off\"");
    }

    @Test
    void pollerNoticesTheFileWithinTheInterval() throws Exception {
        Path file = dir.resolve("enabled");
        RuntimeSwitch.configure(true, true, file.toString());

        Files.writeString(file, "off\n");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (RuntimeSwitch.isEnabled()) {
            assertTrue(System.nanoTime() < deadline, "the poller did not notice the switch file within 3 s");
            Thread.sleep(20);
        }

        Files.writeString(file, "yes\n");
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!RuntimeSwitch.isEnabled()) {
            assertTrue(System.nanoTime() < deadline, "the poller did not notice the file turning the agent back on within 3 s");
            Thread.sleep(20);
        }
    }

    @Test
    void blankAndMalformedProblemsAreLoggedOnceUntilAValidChange() throws IOException {
        Path file = write("on", "true\n");
        List<String> lines = new ArrayList<>();
        RuntimeSwitch.useLogger(lines::add);
        RuntimeSwitch.configure(true, true, file.toString());

        Files.writeString(file, "maybe");
        RuntimeSwitch.pollSwitchFile();
        RuntimeSwitch.pollSwitchFile();
        Files.writeString(file, "perhaps");
        RuntimeSwitch.pollSwitchFile();
        assertEquals(1, lines.size(), "a second unparsable content must not log again: " + lines);
        assertTrue(lines.get(0).contains("holds \"maybe\""), lines.get(0));

        Files.writeString(file, "false");
        RuntimeSwitch.pollSwitchFile();
        assertEquals(2, lines.size(), lines.toString());
        assertFalse(RuntimeSwitch.isEnabled());
        RuntimeSwitch.setEnabled(true);

        // A valid change reset the once-only warning: the next problem is reported again.
        Files.writeString(file, "junk");
        RuntimeSwitch.pollSwitchFile();
        assertEquals(4, lines.size(), lines.toString());
        Files.writeString(file, "0");
        RuntimeSwitch.pollSwitchFile();
        assertEquals(5, lines.size(), lines.toString());
        assertFalse(RuntimeSwitch.isEnabled());
    }

    @Test
    void everyAcceptedWordIsTrimmedAndCaseInsensitive() throws IOException {
        Path file = write("words", "");
        RuntimeSwitch.configure(true, true, file.toString());
        for (String on : new String[]{"true", "TRUE", "1", "Yes", "ON", "enabled", "  Enabled  ", "\nOn\n"}) {
            Files.writeString(file, on);
            RuntimeSwitch.pollSwitchFile();
            assertTrue(RuntimeSwitch.isEnabled(), "switch file \"" + on + "\" did not open the gate");
        }
        for (String off : new String[]{"false", "FALSE", "0", "No", "OFF", "disabled", " Disabled "}) {
            Files.writeString(file, off);
            RuntimeSwitch.pollSwitchFile();
            assertFalse(RuntimeSwitch.isEnabled(), "switch file \"" + off + "\" did not close the gate");
        }
        for (String junk : new String[]{"", "  ", "maybe", "2", "true false"}) {
            assertNull(RuntimeSwitch.parseSwitchContent(junk), "\"" + junk + "\" is not an accepted word");
        }
        assertNull(RuntimeSwitch.parseSwitchContent(null));
    }

    @Test
    void aThrowingLoggerNeverChangesTheGate() {
        RuntimeSwitch.useLogger(line -> {
            throw new IllegalStateException("logger exploded");
        });
        RuntimeSwitch.configure(true, true, "");
        assertTrue(RuntimeSwitch.setEnabled(false));
        assertFalse(RuntimeSwitch.isEnabled());
    }
}
