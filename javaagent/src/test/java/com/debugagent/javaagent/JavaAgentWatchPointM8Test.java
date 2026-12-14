package com.debugagent.javaagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * M8 step 2 addition: a watch point set with the javaagent attached must record. {@code add_watch_point}
 * answers "active" and {@code get_watch_results} stayed at 0 forever: the advice ByteBuddy inlines into
 * the host class could not be applied at all ({@code @Advice.Thrown} without {@code onThrowable}), and in
 * javaagent mode the inlined code resolves the holder through the host's class loader while the manager
 * used its own copy - two registries. Real path: the conflict-host fixture with {@code -javaagent}, the
 * scripted streaming model, {@code add_watch_point} on {@code PingController.ping}, two HTTP calls to the
 * host, then {@code get_watch_results}. Needs the shaded JAR (javaagent/scripts/relocation-evidence.sh
 * builds it); skipped without it. Ports are chosen at run time, outside the leader's reserved ranges (K13).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JavaAgentWatchPointM8Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path JAR = Paths.get("target", "spring-debug-agent-javaagent.jar");
    private static final Path FIXTURE = Paths.get("src", "test", "conflict-host");
    private static final String CONTROLLER = "conflict.ConflictHostApplication$PingController";
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(90);

    @Test
    void aWatchPointSetThroughTheJavaagentRecordsTheCalls() throws Exception {
        String classpath = FIXTURE.resolve("target/classes").toAbsolutePath() + File.pathSeparator
                + Files.readString(FIXTURE.resolve("target/conflict-host.classpath")).trim();
        watchPointRecords(List.of("java", "-cp", classpath, "-javaagent:" + JAR.toAbsolutePath() + "={agentArgs}",
                "conflict.ConflictHostApplication", "--server.port={hostPort}"));
    }

    @Test
    void aWatchPointRecordsInsideABootFatJar() throws Exception {
        // Boot's launcher loads the controller through its child-first LaunchedURLClassLoader from a
        // jar:nested: resource: the class file must be located through that loader.
        watchPointRecords(List.of("java", "-javaagent:" + JAR.toAbsolutePath() + "={agentArgs}", "-jar",
                FIXTURE.resolve("target/conflict-host-1.0.jar").toAbsolutePath().toString(), "--server.port={hostPort}"));
    }

    private void watchPointRecords(List<String> command) throws Exception {
        Assumptions.assumeTrue(Files.isRegularFile(JAR),
                "needs the shaded JAR: mvn -q -B -pl javaagent -am package -DskipTests (see javaagent/scripts/relocation-evidence.sh)");
        Assumptions.assumeTrue(Files.isRegularFile(FIXTURE.resolve("target/conflict-host.classpath"))
                        && Files.isRegularFile(FIXTURE.resolve("target/conflict-host-1.0.jar")),
                "the conflict fixture is not built (JavaAgentRelocationConflictM8Test builds it)");
        // The JVM on PATH must be one ByteBuddy 1.15.4 can transform (class files up to Java 24); Maven's own
        // JVM does not matter, the host is launched with "java" from PATH.
        try (ScriptedModelServer model = new ScriptedModelServer()) {
            int agentPort = TestPorts.freePort();
            int hostPort = TestPorts.freePort();
            String agentArgs = "port=" + agentPort + ",api-key=mock,base-url=" + model.baseUrl()
                    + ",model=mock,allow-mutating-tools=true";
            List<Line> lines = new ArrayList<>();
            long start = System.nanoTime();
            List<String> finalCommand = new ArrayList<>();
            for (String part : command) {
                finalCommand.add(part.replace("{agentArgs}", agentArgs).replace("{hostPort}", String.valueOf(hostPort)));
            }
            Process host = new ProcessBuilder(finalCommand).redirectErrorStream(true).start();
            try {
                Thread reader = new Thread(() -> {
                    try (BufferedReader in = new BufferedReader(
                            new InputStreamReader(host.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        try (java.io.PrintWriter dump = new java.io.PrintWriter(new java.io.FileWriter(
                                new File("target", "watch-host-output-" + (command.get(1).startsWith("-javaagent") ? "boot-jar" : "plain") + ".txt")))) {
                            while ((line = in.readLine()) != null) {
                                dump.println(line);
                                dump.flush();
                                synchronized (lines) {
                                    lines.add(new Line((System.nanoTime() - start) / 1_000_000, line));
                                }
                            }
                        }
                    } catch (IOException ignored) {
                        // the process ended
                    }
                }, "watch-host-output");
                reader.setDaemon(true);
                reader.start();
                waitFor(lines, "[spring-debug-agent] Ready!", READY_TIMEOUT.toMillis(),
                        "the agent never reported Ready; host output:\n" + lines);
                Line javaLine = first(lines, "using Java ");
                Assumptions.assumeTrue(javaLine != null && ByteBuddyCanTransform(javaLine.text()),
                        "the JVM on PATH is newer than ByteBuddy 1.15.4 supports (see the step-1 report, 6.6): "
                                + (javaLine == null ? "no start-up line" : javaLine.text()));

                HttpClient http = HttpClient.newHttpClient();
                // add_watch_point on the controller's ping method ...
                JsonNode added = tool(http, model, agentPort, new ScriptedModelServer.ToolCall("add_watch_point",
                        "{\"class_name\":\"" + CONTROLLER + "\",\"method_name\":\"ping\"}"));
                assertEquals("active", added.path("status").asText(), added.toString());
                // ... the host method runs twice ...
                for (int i = 0; i < 2; i++) {
                    HttpResponse<String> ping = http.send(HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + hostPort + "/api/ping")).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, ping.statusCode(), ping.body());
                }
                // ... and the results are there.
                JsonNode results = tool(http, model, agentPort, new ScriptedModelServer.ToolCall("get_watch_results",
                        "{\"class_name\":\"" + CONTROLLER + "\",\"method_name\":\"ping\"}"));
                System.out.println("EVIDENCE watch point via javaagent: " + results);
                assertTrue(results.path("totalCapturedCalls").asInt() >= 1,
                        "the watch point recorded nothing: " + results + "\nhost lines:\n" + interesting(lines));
                assertTrue(results.path("totalCapturedCalls").asInt() <= 2, results.toString());
            } finally {
                host.destroyForcibly();
                host.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    /** ByteBuddy 1.15.4 transforms class files up to Java 24 (unless its experimental flag is set). */
    private static boolean ByteBuddyCanTransform(String javaLine) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("using Java (\\d+)").matcher(javaLine);
        if (!m.find()) {
            return false;
        }
        try {
            return Integer.parseInt(m.group(1)) <= 24;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** One chat turn that calls the scripted tool; returns the tool result the engine sent back to the model. */
    private static JsonNode tool(HttpClient http, ScriptedModelServer model, int agentPort,
                                 ScriptedModelServer.ToolCall call) throws Exception {
        model.script(call);
        HttpResponse<java.io.InputStream> response = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + agentPort + "/api/chat"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(
                        Map.of("message", "run the tool", "sessionId", "watch-" + model.requests().size()))))
                .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        StringBuilder errors = new StringBuilder();
        boolean done = false;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String event = null;
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:") && "error".equals(event)) {
                    errors.append(line.substring(5).trim()).append('\n');
                } else if (line.isEmpty() && "done".equals(event)) {
                    done = true;
                }
            }
        }
        assertTrue(done, "the chat stream must end with a done event; errors: " + errors);
        assertEquals("", errors.toString().trim(), "the chat stream reported an error");
        JsonNode last = model.requests().get(model.requests().size() - 1);
        for (JsonNode message : last.get("messages")) {
            if ("tool".equals(message.path("role").asText())) {
                return MAPPER.readTree(message.path("content").asText());
            }
        }
        return fail("no tool result reached the model; last request: " + last);
    }

    private record Line(long ms, String text) {
    }

    private static void waitFor(List<Line> lines, String needle, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (first(lines, needle) != null) {
                return;
            }
            Thread.sleep(25);
        }
        fail(message);
    }

    /** The host's lines about instrumentation and errors, for a failure message. */
    private static String interesting(List<Line> lines) {
        StringBuilder out = new StringBuilder();
        synchronized (lines) {
            for (Line line : lines) {
                String text = line.text();
                if (text.contains("Byte Buddy") || text.contains("ByteBuddy") || text.contains("WatchPoint")
                        || text.contains("instrumentation") || text.contains("Exception") || text.contains("ERROR")) {
                    out.append(text, 0, Math.min(300, text.length())).append('\n');
                }
            }
        }
        return out.toString();
    }

    private static Line first(List<Line> lines, String needle) {
        synchronized (lines) {
            return lines.stream().filter(l -> l.text().contains(needle)).findFirst().orElse(null);
        }
    }
}
