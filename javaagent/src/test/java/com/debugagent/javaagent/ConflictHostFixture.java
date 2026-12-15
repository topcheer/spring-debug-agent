package com.debugagent.javaagent;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * What the tests of this module need from the build: the shaded JAR and the conflict-host fixture.
 *
 * <p>The shaded JAR is produced by the {@code package} phase, so this module's tests run in the
 * {@code integration-test} phase (see the surefire plugin in the pom), i.e. with {@code mvn verify}.
 * A missing JAR is a failure, not a skip: the tests that were skipped for a missing JAR are the reason
 * the watch point defect went unnoticed (M8 step 3, item 0). The fixture ({@code src/test/conflict-host})
 * is built by whichever test needs it first, with its own Maven run, into the export's own tree.
 */
final class ConflictHostFixture {

    static final Path JAR = Paths.get("target", "spring-debug-agent-javaagent.jar");
    static final Path FIXTURE = Paths.get("src", "test", "conflict-host");
    static final Path FIXTURE_CLASSPATH = FIXTURE.resolve("target/conflict-host.classpath");
    static final Path FIXTURE_JAR = FIXTURE.resolve("target/conflict-host-1.0.jar");

    private static boolean built;

    private ConflictHostFixture() {
    }

    /** The shaded JAR must exist: fails with the way to run the tests when it does not. */
    static void requireShadedJar() {
        if (!Files.isRegularFile(JAR)) {
            fail("the shaded JAR " + JAR.toAbsolutePath() + " is missing: this module's tests run after the"
                    + " package phase, so run them with 'mvn verify' (or 'mvn -pl javaagent -am verify')"
                    + " - they no longer skip for a missing build product");
        }
    }

    /** Builds the conflict-host fixture once per JVM if it is not built yet, then checks its products. */
    static synchronized void ensureBuilt() throws Exception {
        requireShadedJar();
        if (built && Files.isRegularFile(FIXTURE_CLASSPATH) && Files.isRegularFile(FIXTURE_JAR)) {
            return;
        }
        Path fixture = FIXTURE.toAbsolutePath();
        Process process = new ProcessBuilder("mvn", "-q", "-B", "-f", fixture.resolve("pom.xml").toString(),
                "-DskipTests", "package", "dependency:build-classpath",
                "-Dmdep.outputFile=" + FIXTURE_CLASSPATH.toAbsolutePath())
                .directory(fixture.toFile()).redirectErrorStream(true).start();
        byte[] output;
        try (var in = process.getInputStream()) {
            output = in.readAllBytes();
        }
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.MINUTES), "the fixture build did not end");
        assertTrue(process.exitValue() == 0, "the conflict fixture did not build (exit " + process.exitValue()
                + "):\n" + new String(output, java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(FIXTURE_CLASSPATH) && Files.isRegularFile(FIXTURE_JAR),
                "the conflict fixture did not produce its JAR and class path file");
        built = true;
    }

    /** The class path of the fixture's plain-classpath launch. */
    static String plainClasspath() throws IOException {
        return FIXTURE.resolve("target/classes").toAbsolutePath() + File.pathSeparator
                + Files.readString(FIXTURE_CLASSPATH).trim();
    }

    private static final Pattern JAVA_VERSION = Pattern.compile("using Java (\\d+)");

    /**
     * Whether the {@code java} on PATH is one the bundled ByteBuddy 1.18.17 transforms without its
     * experimental flag (class files up to Java 28). The hosts of these tests are launched with that
     * {@code java}; Maven's own JVM does not matter. Null when the line was not found.
     */
    static Boolean javaOnPathCanTransform(String startUpLine) {
        if (startUpLine == null) {
            return null;
        }
        Matcher m = JAVA_VERSION.matcher(startUpLine);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.parseInt(m.group(1)) <= 28;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Replaces the placeholders of a command line: {@code {agentArgs}} and {@code {hostPort}}. */
    static List<String> fill(List<String> command, String agentArgs, int hostPort) {
        return command.stream()
                .map(part -> part.replace("{agentArgs}", agentArgs).replace("{hostPort}", String.valueOf(hostPort)))
                .toList();
    }
}
