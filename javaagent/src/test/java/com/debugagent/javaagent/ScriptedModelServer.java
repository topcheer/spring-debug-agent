package com.debugagent.javaagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A scripted OpenAI-compatible model for the real-service tests of the javaagent (the Java twin of the
 * leader's {@code docs/design/probes/m7/mock_model.py}): streaming {@code chat/completions} over SSE.
 *
 * <p>One tool call per scripted step: a request whose last message is not a tool result gets the next
 * step of the script as a streamed {@code tool_calls} answer; a request that carries a tool result (the
 * engine's next round) gets a final text answer with {@code finish_reason: stop}. Every request body is
 * recorded so the test can read the full tool results the engine sent back to the model.
 */
final class ScriptedModelServer implements AutoCloseable {

    /** A scripted step: the tool the model calls and the JSON string of its arguments. */
    record ToolCall(String name, String arguments) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;
    private final Deque<ToolCall> script = new ArrayDeque<>();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();

    ScriptedModelServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port() + "/v1";
    }

    void script(ToolCall... calls) {
        script.clear();
        script.addAll(List.of(calls));
    }

    /** The bodies of the chat/completions requests received so far, oldest first. */
    List<JsonNode> requests() {
        return requests;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestURI().getPath().endsWith("/chat/completions")) {
                sendJson(exchange, 404, "{\"error\":\"not found\"}");
                return;
            }
            JsonNode body = MAPPER.readTree(exchange.getRequestBody());
            requests.add(body);
            boolean lastIsToolResult = false;
            JsonNode messages = body.get("messages");
            if (messages != null && messages.isArray() && !messages.isEmpty()) {
                JsonNode last = messages.get(messages.size() - 1);
                lastIsToolResult = last != null && "tool".equals(last.path("role").asText());
            }
            ToolCall call = lastIsToolResult ? null : script.pollFirst();
            stream(exchange, call, "mock answer " + requests.size());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            sendJson(exchange, 500, "{\"error\":\"" + e.getMessage() + "\"}");
        } finally {
            exchange.close();
        }
    }

    /** Streams one tool call (or a final text) in the chunk format of mock_model.py, then {@code [DONE]}. */
    private static void stream(HttpExchange exchange, ToolCall call, String text) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, 0);
        List<String> lines = new ArrayList<>();
        if (call != null) {
            lines.add(chunk("{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_0\",\"type\":\"function\","
                    + "\"function\":{\"name\":" + quote(call.name()) + ",\"arguments\":" + quote(call.arguments()) + "}}]}", null));
            lines.add(chunk("{}", "tool_calls"));
        } else {
            lines.add(chunk("{\"role\":\"assistant\",\"content\":" + quote(text) + "}", "stop"));
        }
        lines.add("data: [DONE]");
        try (OutputStream out = exchange.getResponseBody()) {
            for (String line : lines) {
                out.write((line + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }
    }

    private static String chunk(String delta, String finish) {
        return "data: {\"id\":\"chatcmpl-scripted\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"mock\","
                + "\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + (finish == null ? "null" : quote(finish)) + "}]}";
    }

    private static String quote(String value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
