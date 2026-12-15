package com.debugagent.javaagent;

import com.debugagent.autoconfigure.AgentRequestGuard;
import com.debugagent.RuntimeSwitch;
import com.debugagent.engine.ChatCallback;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.web.ChatPageHtml;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lightweight standalone HTTP server using JDK's built-in {@link com.sun.net.httpserver.HttpServer}.
 *
 * <p>Zero Spring MVC dependency — serves the same chat UI and SSE streaming API
 * as the embedded {@code AgentController}, but on a separate port (default 9900).
 *
 * <h3>Endpoints:</h3>
 * <ul>
 *   <li>{@code GET /} — Chat UI HTML page</li>
 *   <li>{@code POST /api/chat} — SSE streaming chat (same protocol as AgentController)</li>
 *   <li>{@code POST /api/clear} — Clear conversation session</li>
 *   <li>{@code GET /api/health} — Health check with tool count</li>
 * </ul>
 *
 * <p>All request handling runs on a daemon thread pool — won't block JVM shutdown.
 */
public class AgentHttpServer {

    /** Default SSE heartbeat interval while generating (C1.5). */
    public static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 15_000L;

    private static final Logger log = LoggerFactory.getLogger(AgentHttpServer.class);
    private static final ScheduledExecutorService heartbeatScheduler = createHeartbeatScheduler();
    private static final byte[] SSE_PING_BYTES = ": ping\n\n".getBytes(StandardCharsets.UTF_8);

    private volatile long heartbeatIntervalMs = DEFAULT_HEARTBEAT_INTERVAL_MS;

    private static ScheduledExecutorService createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "spring-debug-agent-sse-heartbeat");
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    /** Package-private test hook for faster heartbeat assertions; defaults to 15 seconds. */
    void setHeartbeatIntervalMs(long heartbeatIntervalMs) {
        this.heartbeatIntervalMs = heartbeatIntervalMs;
    }

    private final DebugAgentEngine engine;
    private final AgentConfig config;
    /** Same guard as the embedded mode: auth + CORS + body limit + rate limit. */
    private final AgentRequestGuard guard;
    /** {@code enabled=false}: a hard-off agent answers 404 whatever the runtime switch says. */
    private final boolean enabled;
    private final int toolCount;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final com.sun.net.httpserver.HttpServer server;
    private final AtomicBoolean started = new AtomicBoolean(false);

    public AgentHttpServer(DebugAgentEngine engine, AgentConfig config, int toolCount) throws IOException {
        this.engine = engine;
        this.config = config;
        this.toolCount = toolCount;
        this.enabled = config.isEnabled();
        AgentRequestGuard.setTrustedProxies(config.getTrustedProxies());
        this.guard = new AgentRequestGuard(config.getAgentApiKey(), config.getCorsOrigin(),
                config.getMaxBodyBytes(), config.getRateLimitPerMinute(), config.getTrustedProxies());
        // Default: all interfaces (container port mappings rely on it). Set
        // debug-agent.host=127.0.0.1 (agent arg host=..., env DEBUG_AGENT_HOST) to keep the
        // UI and API off the network.
        String bindHost = config.getHost();
        InetSocketAddress address = (bindHost == null || bindHost.isBlank())
                ? new InetSocketAddress(config.getPort())
                : new InetSocketAddress(bindHost.trim(), config.getPort());
        this.server = com.sun.net.httpserver.HttpServer.create(address, 0);

        Executor executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "spring-debug-agent-http");
            t.setDaemon(true);
            return t;
        });

        // Single root context: every request passes the guard, then is routed.
        server.createContext("/", this::handle);

        server.setExecutor(executor);
    }

    public void start() {
        if (started.compareAndSet(false, true)) {
            server.start();
            log.info("Agent HTTP server started on port {} (configured {})", getBoundPort(), config.getPort());
        }
    }

    public void stop() {
        if (started.compareAndSet(true, false)) {
            server.stop(0);
        }
    }

    /** Port the server is bound to (useful when configured with port 0 in tests). */
    public int getBoundPort() {
        return server.getAddress().getPort();
    }

    // ==================== Handlers ====================

    /**
     * Entry point for every request. The runtime switch comes first: while the agent is switched off the
     * server answers 404 before CORS, auth or anything else of the agent is visible. Then CORS headers are
     * applied, OPTIONS preflights are answered 204 without credentials, and everything else must pass the
     * API-key check (401) before being routed.
     */
    private void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (!enabled || !RuntimeSwitch.isEnabled()) {
            sendResponse(exchange, 404, "{\"error\":\"not found\"}");
            return;
        }
        guard.corsHeaders().forEach(exchange.getResponseHeaders()::set);

        AgentRequestGuard.Decision decision = guard.check(new ExchangeRequest(exchange));
        if (!decision.allowed()) {
            if (decision.body() == null) {
                exchange.sendResponseHeaders(decision.status(), -1);
                exchange.close();
            } else {
                sendResponse(exchange, decision.status(), decision.body());
            }
            return;
        }

        String path = exchange.getRequestURI().getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            handleRoot(exchange);
        } else if ("/api/chat".equals(path)) {
            handleChat(exchange);
        } else if ("/api/clear".equals(path)) {
            handleClear(exchange);
        } else if ("/api/health".equals(path)) {
            handleHealth(exchange);
        } else {
            sendResponse(exchange, 404, "{\"error\":\"not found\"}");
        }
    }

    /** Transport-neutral view of an exchange for {@link AgentRequestGuard}. */
    private static final class ExchangeRequest implements AgentRequestGuard.Request {
        private final com.sun.net.httpserver.HttpExchange exchange;

        ExchangeRequest(com.sun.net.httpserver.HttpExchange exchange) {
            this.exchange = exchange;
        }

        @Override
        public String method() {
            return exchange.getRequestMethod();
        }

        @Override
        public String header(String name) {
            return exchange.getRequestHeaders().getFirst(name);
        }

        @Override
        public String queryParameter(String name) {
            return AgentRequestGuard.queryParameter(exchange.getRequestURI().getRawQuery(), name);
        }

        @Override
        public String remoteAddress() {
            InetAddress address = exchange.getRemoteAddress() != null ? exchange.getRemoteAddress().getAddress() : null;
            return address != null ? address.getHostAddress() : "";
        }
    }

    /** Client IP for rate limiting via the shared trusted-proxy resolver. */
    private String clientIp(com.sun.net.httpserver.HttpExchange exchange) {
        return guard.resolveClientIp(
                new ExchangeRequest(exchange).remoteAddress(),
                AgentRequestGuard.joinHeaderValues(exchange.getRequestHeaders().get("X-Forwarded-For")));
    }

    /**
     * Reads the request body with the configured size limit. Returns null after answering
     * 413 when it is too large.
     */
    private String readBoundedBody(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        long contentLength = -1;
        String header = exchange.getRequestHeaders().getFirst("Content-Length");
        if (header != null && !header.isBlank()) {
            try {
                contentLength = Long.parseLong(header.trim());
            } catch (NumberFormatException ignored) {
                // unknown length - the bounded read below still applies
            }
        }
        try (InputStream is = exchange.getRequestBody()) {
            return guard.readBody(is, contentLength);
        } catch (AgentRequestGuard.BodyTooLargeException e) {
            sendResponse(exchange, 413, AgentRequestGuard.BODY_TOO_LARGE_BODY);
            return null;
        }
    }

    /**
     * Serve the chat UI HTML.
     */
    private void handleRoot(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method Not Allowed");
            return;
        }

        String html = ChatPageHtml.render("");
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * SSE streaming chat — same event protocol as AgentController.
     *
     * Events:
     *   event: content       data: "text chunk" (JSON-escaped)
     *   event: tool_start    data: tool_name
     *   event: tool_result   data: tool_name:result_summary
     *   event: context_compressed  data: {originalTokens, compressedTokens, removedRounds}
     *   event: error         data: error message
     *   event: done          data:
     */
    private void handleChat(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method Not Allowed");
            return;
        }

        // Order: method -> rate limit -> body limit/parse -> engine (same as the embedded mode).
        if (!guard.tryAcquire(clientIp(exchange))) {
            sendResponse(exchange, 429, AgentRequestGuard.TOO_MANY_REQUESTS_BODY);
            return;
        }

        String requestBody = readBoundedBody(exchange);
        if (requestBody == null) {
            return; // 413 already sent
        }

        String message;
        String sessionId;
        try {
            JsonNode node = objectMapper.readTree(requestBody);
            message = node.has("message") ? node.get("message").asText() : "";
            sessionId = node.has("sessionId") ? node.get("sessionId").asText() : "default";
        } catch (Exception e) {
            sendResponse(exchange, 400, AgentRequestGuard.INVALID_JSON_BODY);
            return;
        }

        if (message.isBlank()) {
            sendResponse(exchange, 400, "{\"error\":\"Message is empty\"}");
            return;
        }

        // Check LLM configuration
        if (!config.isLlmConfigured()) {
            // Start SSE response with error
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.getResponseHeaders().set("Connection", "keep-alive");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSseEvent(os, "error", "LLM API key not configured. Set -Ddebug-agent.llm.api-key or LLM_API_KEY env var.");
                writeSseEvent(os, "done", "");
                os.flush();
            }
            return;
        }

        // Set up SSE streaming
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);

        OutputStream os = exchange.getResponseBody();
        String escapedMessage = message;
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Object writeLock = new Object();
        AtomicReference<ScheduledFuture<?>> heartbeatRef = new AtomicReference<>();

        long intervalMs = heartbeatIntervalMs;
        if (intervalMs > 0) {
            ScheduledFuture<?> heartbeat = heartbeatScheduler.scheduleAtFixedRate(() -> {
                if (cancelled.get()) {
                    return;
                }
                synchronized (writeLock) {
                    if (cancelled.get()) {
                        return;
                    }
                    try {
                        os.write(SSE_PING_BYTES);
                        os.flush();
                    } catch (IOException e) {
                        cancelled.set(true);
                        log.debug("SSE heartbeat write failed (client disconnected?): {}", e.getMessage());
                        ScheduledFuture<?> h = heartbeatRef.get();
                        if (h != null) {
                            h.cancel(false);
                        }
                    }
                }
            }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
            heartbeatRef.set(heartbeat);
        }

        try {
            // Create streaming callback that writes SSE events; failed writes set the cancel flag (C1.4, C1.5).
            ChatCallback callback = new ChatCallback() {
                @Override
                public void onContent(String chunk) {
                    try {
                        // Send as JSON-escaped string (same as AgentController)
                        String jsonChunk = objectMapper.writeValueAsString(chunk);
                        sendSse(os, writeLock, cancelled, "content", jsonChunk);
                    } catch (IOException e) {
                        cancelled.set(true);
                        log.debug("Stream write error (client disconnected?): {}", e.getMessage());
                    }
                }

                @Override
                public void onToolStart(String toolName, String arguments) {
                    sendSse(os, writeLock, cancelled, "tool_start", toolName);
                }

                @Override
                public void onToolResult(String toolName, String result) {
                    // Same format as AgentController: "toolName: result" (full result)
                    sendSse(os, writeLock, cancelled, "tool_result", toolName + ": " + result);
                }

                @Override
                public void onContextCompressed(int originalTokens, int compressedTokens, int removedRounds) {
                    try {
                        String data = objectMapper.writeValueAsString(Map.of(
                                "originalTokens", originalTokens,
                                "compressedTokens", compressedTokens,
                                "removedRounds", removedRounds));
                        sendSse(os, writeLock, cancelled, "context_compressed", data);
                    } catch (IOException e) {
                        cancelled.set(true);
                        log.debug("Stream write error", e);
                    }
                }

                @Override
                public void onComplete() {
                    sendSse(os, writeLock, cancelled, "done", "");
                }

                @Override
                public void onError(String error) {
                    if (sendSse(os, writeLock, cancelled, "error", error)) {
                        sendSse(os, writeLock, cancelled, "done", "");
                    }
                }
            };

            // Run the agent engine (blocking — streams via callback, stops at checkpoints when cancelled)
            engine.chat(escapedMessage, sessionId, callback, cancelled::get);

        } catch (Exception e) {
            log.error("Chat error", e);
            if (sendSse(os, writeLock, cancelled, "error", e.getMessage() != null ? e.getMessage() : "Internal error")) {
                sendSse(os, writeLock, cancelled, "done", "");
            }
        } finally {
            ScheduledFuture<?> h = heartbeatRef.get();
            if (h != null) {
                h.cancel(false);
            }
            synchronized (writeLock) {
                try {
                    os.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean sendSse(OutputStream os, Object writeLock, AtomicBoolean cancelled,
                                   String event, String data) {
        if (cancelled.get()) {
            return false;
        }
        synchronized (writeLock) {
            if (cancelled.get()) {
                return false;
            }
            try {
                writeSseEvent(os, event, data);
                os.flush();
                return true;
            } catch (IOException e) {
                cancelled.set(true);
                log.debug("Stream write error (client disconnected?): {}", e.getMessage());
                return false;
            }
        }
    }

    /**
     * Clear a chat session.
     */
    private void handleClear(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method Not Allowed");
            return;
        }

        String requestBody = readBoundedBody(exchange);
        if (requestBody == null) {
            return; // 413 already sent
        }

        JsonNode node;
        try {
            node = objectMapper.readTree(requestBody);
        } catch (Exception e) {
            sendResponse(exchange, 400, AgentRequestGuard.INVALID_JSON_BODY);
            return;
        }

        String sessionId = node.has("sessionId") ? node.get("sessionId").asText() : "default";
        try {
            engine.clearSession(sessionId);
        } catch (Exception e) {
            // Clearing is best-effort; never take the request down because of it.
            log.warn("Failed to clear session {}", sessionId, e);
        }

        sendResponse(exchange, 200, "{\"status\":\"cleared\"}");
    }

    /**
     * Health check endpoint.
     */
    private void handleHealth(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method Not Allowed");
            return;
        }

        String health = objectMapper.writeValueAsString(Map.of(
                "status", "UP",
                "mode", "javaagent",
                "port", config.getPort(),
                "llmConfigured", config.isLlmConfigured(),
                "model", config.getModel(),
                "toolCount", toolCount,
                "offeredToolCount", com.debugagent.tool.ToolRegistry.lastOffering().offered(),
                "notOfferedToolCount", com.debugagent.tool.ToolRegistry.lastOffering().notOffered(),
                "maxToolsPerRequest", com.debugagent.tool.ToolRegistry.getMaxToolsPerRequest()));
        sendResponse(exchange, 200, health);
    }

    // ==================== SSE Helpers ====================

    /**
     * Write a single SSE event to the output stream.
     *
     * @param os       The output stream
     * @param event    Event type (content, tool_start, tool_result, done, error)
     * @param data     Event data (raw string, NOT JSON-escaped — caller must escape as needed)
     */
    static void writeSseEvent(OutputStream os, String event, String data) throws IOException {
        String safeEvent = event == null ? "" : event.replace("\r", "").replace("\n", "");
        String safeData = data == null ? "" : data.replace("\r\n", "\n").replace("\r", "\n");
        StringBuilder sb = new StringBuilder();
        sb.append("event: ").append(safeEvent).append('\n');
        for (String line : safeData.split("\n", -1)) {
            sb.append("data: ").append(line).append('\n');
        }
        sb.append('\n');
        os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void sendResponse(com.sun.net.httpserver.HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
