package com.debugagent.javaagent;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10: {@code -Dnet.bytebuddy.experimental=true} works in javaagent mode - the whole path, in a JVM with the
 * shaded JAR as agent: premain maps the documented property onto the relocated name before ByteBuddy
 * initializes, and the relocated {@code OpenedClassReader} caches {@code EXPERIMENTAL} from that name. In
 * 0.18.0 and 0.18.1 the mapping's own name literal had been relocated, so the flag never arrived (the agent
 * then refused every class file newer than it knew, silently). A class file claiming Java 29 stands in for
 * the "JVM newer than ByteBuddy" case, so the test does not need a newer JDK than the one on PATH.
 */
class JavaAgentExperimentalFlagM10Test {

    @Test
    void theDocumentedFlagReachesTheAgentsByteBuddyThroughPremain() throws Exception {
        ConflictHostFixture.requireShadedJar();
        String withFlag = runProbe(List.of("-Dnet.bytebuddy.experimental=true"));
        assertTrue(withFlag.contains("PROBE experimental=true"),
                "with the documented flag the relocated ByteBuddy is experimental:\n" + withFlag);
        assertTrue(withFlag.contains("PROBE java29=accepted")
                        || withFlag.contains("PROBE java29=rejected: java.lang.IllegalArgumentException: Unsupported class file major version"),
                "ByteBuddy no longer refuses the file for being too new (ASM may still not read version 73):\n" + withFlag);

        String without = runProbe(List.of());
        assertTrue(without.contains("PROBE experimental=false"), "no flag: not experimental\n" + without);
        assertTrue(without.contains("is not supported by the current version of Byte Buddy"),
                "no flag: a class file newer than ByteBuddy knows is refused with ByteBuddy's own message\n" + without);
    }

    @Test
    void theRelocatedNameSetDirectlyStillWorks() throws Exception {
        ConflictHostFixture.requireShadedJar();
        String direct = runProbe(List.of("-Dcom.debugagent.internal.bytebuddy.experimental=true"));
        assertTrue(direct.contains("PROBE experimental=true"), "a host may set the relocated name itself\n" + direct);
    }

    private static String runProbe(List<String> jvmArgs) throws Exception {
        Path jar = ConflictHostFixture.JAR.toAbsolutePath();
        Path testClasses = Paths.get("target", "test-classes").toAbsolutePath();
        int port = TestPorts.freePort();
        List<String> command = new ArrayList<>();
        command.add("java");
        command.addAll(jvmArgs);
        command.add("-javaagent:" + jar + "=port=" + port + ",api-key=mock");
        command.add("-cp");
        command.add(testClasses.toString());
        command.add(ExperimentalFlagProbe.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the probe JVM must end (it calls System.exit)");
        assertEquals(0, process.exitValue(), "the probe must run:\n" + out);
        String text = out.toString();
        assertTrue(text.contains("PROBE java="), "the probe must print its results:\n" + text);
        return text;
    }
}
