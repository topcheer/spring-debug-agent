package com.debugagent.javaagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * M8 old defect 5, the conflict test: a host whose Jackson (2.15.4) differs from the one the javaagent
 * fat JAR bundles (2.17.2), the javaagent attached with {@code -javaagent}, and three tools that lean
 * on Jackson through the real path: the chat request, the streamed model answer, the tool call, the
 * tool result back to the model, the SSE events. Runs once per deployment style of the README: a plain
 * class path ({@code java -cp ... -javaagent:agent.jar Main}) and a Boot fat JAR
 * ({@code java -javaagent:agent.jar -jar app.jar}).
 *
 * <p>Needs the shaded JAR: this module's tests run in the integration-test phase ({@code mvn verify}),
 * after the JAR is built; without it they fail instead of skipping (M8 step 3, item 0). The fixture is
 * built by {@link ConflictHostFixture} with its own Maven run ({@code src/test/conflict-host}). The test
 * prints an {@code EVIDENCE} block: the Jackson the host really loads, and the times from process start
 * to the agent's first line, to the end of premain, to the agent's Ready banner and to the first
 * request served - the numbers reported before and after the relocation.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JavaAgentRelocationConflictM8Test {

    /** One output line of the host with the time it was read, in milliseconds after the process started. */
    private record Line(long ms, String text) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path JAR = ConflictHostFixture.JAR;
    private static final Path FIXTURE = ConflictHostFixture.FIXTURE;
    private static final Path FIXTURE_CLASSPATH = ConflictHostFixture.FIXTURE_CLASSPATH;
    private static final Path FIXTURE_JAR = ConflictHostFixture.FIXTURE_JAR;
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(90);

    private HttpClient http;

    @BeforeAll
    void buildFixture() throws Exception {
        ConflictHostFixture.ensureBuilt();   // fails without the shaded JAR: no silent skip (M8 step 3, item 0)
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Test
    void plainClasspathHostKeepsItsJacksonAndTheToolsWork() throws Exception {
        String classpath = ConflictHostFixture.plainClasspath();
        scenario("plain", List.of("java", "-cp", classpath,
                "-javaagent:" + JAR.toAbsolutePath() + "={agentArgs}", "conflict.ConflictHostApplication",
                "--server.port={hostPort}"));
    }

    @Test
    void bootFatJarHostKeepsItsJacksonAndTheToolsWork() throws Exception {
        scenario("boot-jar", List.of("java",
                "-javaagent:" + JAR.toAbsolutePath() + "={agentArgs}", "-jar",
                FIXTURE_JAR.toAbsolutePath().toString(), "--server.port={hostPort}"));
    }

    /** Launches the host with the agent, runs the three tools through /api/chat, prints the evidence. */
    private void scenario(String mode, List<String> command) throws Exception {
        try (ScriptedModelServer model = new ScriptedModelServer()) {
            int agentPort = TestPorts.freePort();
            int hostPort = TestPorts.freePort();
            String agentArgs = "port=" + agentPort + ",api-key=mock,base-url=" + model.baseUrl() + ",model=mock";
            List<String> finalCommand = new ArrayList<>();
            for (String part : command) {
                finalCommand.add(part.replace("{agentArgs}", agentArgs).replace("{hostPort}", String.valueOf(hostPort)));
            }
            long start = System.nanoTime();
            Process host = new ProcessBuilder(finalCommand).redirectErrorStream(true).start();
            try {
                List<Line> lines = Collections.synchronizedList(new ArrayList<>());
                Thread reader = new Thread(() -> {
                    try (BufferedReader in = new BufferedReader(
                            new InputStreamReader(host.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = in.readLine()) != null) {
                            lines.add(new Line(ms(start), line));
                        }
                    } catch (IOException ignored) {
                        // the process ended
                    }
                }, "conflict-host-output");
                reader.setDaemon(true);
                reader.start();

                waitFor(lines, "[spring-debug-agent] Ready!", READY_TIMEOUT.toMillis(),
                        "the agent never reported Ready; host output:\n" + text(lines));
                // The reason this agent exists in javaagent mode: the Spring context is captured - asserted
                // explicitly since M10 (before, only a Spring-dependent tool's answer implied it). The capture is
                // ByteBuddy's transformation of SpringApplication; on a JDK the bundled ByteBuddy does not read,
                // the agent falls back to JVM-only mode after 120 s and this line never appears.
                Line contextCaptured = first(lines, "[spring-debug-agent] Spring context captured");
                assertNotNull(contextCaptured, "the agent must capture the Spring context on the PATH JVM ("
                        + javaVersionLine(lines) + "), not fall back to JVM-only mode; host output:\n" + text(lines));
                Line ready = first(lines, "[spring-debug-agent] Ready!");
                Line agentFirst = first(lines, "[spring-debug-agent] Javaagent starting...");
                Line premainDone = first(lines, "[spring-debug-agent] Javaagent loaded.");
                Line hostJacksonLine = first(lines, "HOST_JACKSON");
                assertNotNull(hostJacksonLine, "the host must print the Jackson it loads");
                String hostJackson = hostJacksonLine.text().substring("HOST_JACKSON".length()).trim();

                long firstRequestMs = -1;
                for (int i = 0; i < 400; i++) {
                    if (get(agentPort, "/api/health") == 200) {
                        firstRequestMs = ms(start);
                        break;
                    }
                    Thread.sleep(25);
                }
                assertTrue(firstRequestMs >= 0, "the agent never answered /api/health");

                System.out.println("EVIDENCE mode=" + mode + " jarBytes=" + Files.size(JAR)
                        + " agentFirstLineMs=" + (agentFirst == null ? -1 : agentFirst.ms())
                        + " premainDoneMs=" + (premainDone == null ? -1 : premainDone.ms())
                        + " readyMs=" + ready.ms() + " firstRequestMs=" + firstRequestMs
                        + " hostJacksonMs=" + hostJacksonLine.ms());
                System.out.println("EVIDENCE mode=" + mode + " hostJackson=" + hostJackson);

                // Three Jackson-heavy tools through the real path (chat -> model -> tool -> result -> model).
                String result = runTool(model, agentPort, "s-" + mode + "-1", new ScriptedModelServer.ToolCall(
                        "test_endpoint", "{\"method\":\"GET\",\"path\":\"/api/ping\",\"body\":\"\","
                                + "\"content_type\":\"application/json\",\"port\":" + hostPort + "}"));
                assertTrue(result.contains("\"status\":200"), result);
                // The body is a JSON string inside the result, so its quotes are escaped.
                assertTrue(result.contains("from") && result.contains("host"), result);

                result = runTool(model, agentPort, "s-" + mode + "-2",
                        new ScriptedModelServer.ToolCall("get_beans",
                                "{\"view\":\"details\",\"bean_name\":\"conflictPayload\"}"));
                assertTrue(result.contains("nested"), result);
                assertTrue(result.contains("list"), result);

                result = runTool(model, agentPort, "s-" + mode + "-3",
                        new ScriptedModelServer.ToolCall("get_config",
                                "{\"view\":\"properties\",\"source_filter\":\"\"}"));
                assertTrue(result.contains("systemEnvironment") || result.contains("java.version"), result);

                // The point of the relocation: the host application keeps its own Jackson.
                assertFalse(hostJackson.contains("spring-debug-agent-javaagent"),
                        "the host must not load Jackson from the agent JAR: " + hostJackson);
            } finally {
                host.destroyForcibly();
                host.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    /** One chat turn that must call the scripted tool; returns the tool result the engine sent to the model. */
    private String runTool(ScriptedModelServer model, int agentPort, String session,
                           ScriptedModelServer.ToolCall call) throws Exception {
        model.script(call);
        int before = model.requests().size();
        HttpResponse<java.io.InputStream> response = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + agentPort + "/api/chat"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        MAPPER.writeValueAsString(Map.of("message", "run the tool", "sessionId", session))))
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

        List<JsonNode> requests = model.requests();
        assertTrue(requests.size() > before, "the engine must have asked the model again after the tool call");
        JsonNode last = requests.get(requests.size() - 1);
        for (JsonNode message : last.get("messages")) {
            if ("tool".equals(message.path("role").asText())) {
                return message.path("content").asText();
            }
        }
        return fail("no tool result reached the model; last request: " + last);
    }

    private int get(int port, String path) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode();
        } catch (IOException | InterruptedException e) {
            return -1;
        }
    }

    private static long ms(long start) {
        return (System.nanoTime() - start) / 1_000_000;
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

    private static String javaVersionLine(List<Line> lines) {
        Line line = first(lines, "using Java ");
        return line == null ? "Java version unknown" : line.text().replaceAll(".*using Java (\\S+).*", "$1");
    }

    private static Line first(List<Line> lines, String needle) {
        synchronized (lines) {
            return lines.stream().filter(l -> l.text().contains(needle)).findFirst().orElse(null);
        }
    }

    private static String text(List<Line> lines) {
        synchronized (lines) {
            return String.join("\n", lines.stream().map(Line::text).toList());
        }
    }

    private static void run(List<String> command, File directory) throws Exception {
        Process process = new ProcessBuilder(command).directory(directory).inheritIO().start();
        assertTrue(process.waitFor(5, TimeUnit.MINUTES), "timed out: " + command);
        assertEquals(0, process.exitValue(), "command failed: " + command);
    }
}
