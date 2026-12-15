package com.debugagent.web;

import java.util.LinkedHashMap;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.debugagent.engine.ChatCallback;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.RuntimeSwitch;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * REST controller for the embedded debug agent chat UI.
 *
 * Serves a chat page at /agent and provides SSE streaming endpoints.
 *
 * <p>When the runtime switch ({@link RuntimeSwitch}) is closed every mapping declines with
 * {@code sendError(404)}, so the host application's own not-found handling answers and nothing
 * of the agent is visible. The agent's request filter already lets the request pass in that state.
 */
@RestController
@RequestMapping("${debug-agent.base-path:/agent}")
public class AgentController {

    /** Default SSE heartbeat interval while generating (C1.5). */
    public static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 15_000L;

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);
    private static final Executor executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "debug-agent-chat");
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService heartbeatScheduler = createHeartbeatScheduler();
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private volatile long heartbeatIntervalMs = DEFAULT_HEARTBEAT_INTERVAL_MS;

    private static ScheduledExecutorService createHeartbeatScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "debug-agent-sse-heartbeat");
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

    @Autowired
    private DebugAgentEngine engine;

    @Value("${debug-agent.base-path:/agent}")
    private String basePath;

    /**
     * Serve the embedded chat UI.
     */
    // Served as text/html whatever the Accept header says, and on the base path
    // with and without a trailing slash like the other ports.
    @GetMapping(value = {"", "/"}, produces = MediaType.TEXT_HTML_VALUE)
    public String chatPage(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (switchedOff(response)) {
            return null;
        }
        String contextPath = request.getContextPath();
        String base = (contextPath + basePath).replaceAll("/+", "/");
        return ChatPageHtml.render(base);
    }

    /**
     * Streaming chat endpoint via SSE.
     *
     * Sends events: content, tool_start, tool_result, done, error
     */
    @PostMapping(value = "/api/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody(required = false) String body, HttpServletResponse response) throws IOException {
        if (switchedOff(response)) {
            return null;
        }
        ChatRequestDto request = read(body, ChatRequestDto.class, response);
        if (request == null) {
            return null;
        }
        SseEmitter emitter = new SseEmitter(300_000L); // 5 min timeout
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Object sendLock = new Object();
        AtomicReference<ScheduledFuture<?>> heartbeatRef = new AtomicReference<>();

        Runnable markCancelled = () -> {
            cancelled.set(true);
            ScheduledFuture<?> h = heartbeatRef.get();
            if (h != null) {
                h.cancel(false);
            }
        };
        // C1.4: emitter completion, timeout, and error callbacks all set the per-request cancel flag.
        emitter.onCompletion(markCancelled);
        emitter.onTimeout(markCancelled);
        emitter.onError(ex -> markCancelled.run());

        // C1.5: write ": ping" SSE comment every 15s while generating; failed write sets cancel flag too.
        long intervalMs = heartbeatIntervalMs;
        if (intervalMs > 0) {
            ScheduledFuture<?> heartbeat = heartbeatScheduler.scheduleAtFixedRate(() -> {
                if (!sendEvent(emitter, sendLock, cancelled, SseEmitter.event().comment(" ping"))) {
                    ScheduledFuture<?> h = heartbeatRef.get();
                    if (h != null) {
                        h.cancel(false);
                    }
                }
            }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
            heartbeatRef.set(heartbeat);
            if (cancelled.get()) {
                heartbeat.cancel(false);
            }
        }

        String sessionId = request.sessionId() != null && !request.sessionId().isBlank()
                ? request.sessionId()
                : UUID.randomUUID().toString();

        executor.execute(() -> {
            try {
                engine.chat(request.message(), sessionId, new ChatCallback() {
                    @Override
                    public void onContent(String chunk) {
                        try {
                            // JSON-encode so newlines survive SSE transport.
                            // Without this, \n in content breaks the SSE line protocol.
                            String json = objectMapper.writeValueAsString(chunk);
                            sendEvent(emitter, sendLock, cancelled, SseEmitter.event()
                                    .name("content")
                                    .data(json, MediaType.TEXT_PLAIN));
                        } catch (Exception e) {
                            cancelled.set(true);
                            log.debug("SSE send error (client likely disconnected)", e);
                        }
                    }

                    @Override
                    public void onToolStart(String toolName, String arguments) {
                        sendEvent(emitter, sendLock, cancelled, SseEmitter.event()
                                .name("tool_start")
                                .data(toolName));
                    }

                    @Override
                    public void onToolResult(String toolName, String result) {
                        // Send full result — SSE can handle large payloads
                        // (LLM needs complete data to provide accurate analysis)
                        sendEvent(emitter, sendLock, cancelled, SseEmitter.event()
                                .name("tool_result")
                                .data(toolName + ": " + result));
                    }

                    @Override
                    public void onComplete() {
                        if (sendEvent(emitter, sendLock, cancelled, SseEmitter.event()
                                .name("done")
                                .data(""))) {
                            completeQuietly(emitter, sendLock);
                        }
                    }

                    @Override
                    public void onContextCompressed(int originalTokens, int compressedTokens, int removedRounds) {
                        String msg = String.format(
                                "{\"originalTokens\":%d,\"compressedTokens\":%d,\"removedRounds\":%d}",
                                originalTokens, compressedTokens, removedRounds);
                        sendEvent(emitter, sendLock, cancelled, SseEmitter.event()
                                .name("context_compressed")
                                .data(msg));
                    }

                    @Override
                    public void onError(String message) {
                        if (sendEvent(emitter, sendLock, cancelled, SseEmitter.event()
                                .name("error")
                                .data(message))) {
                            completeQuietly(emitter, sendLock);
                        }
                    }
                }, cancelled::get);
            } catch (Exception e) {
                log.error("Agent chat error", e);
                sendEvent(emitter, sendLock, cancelled, SseEmitter.event()
                        .name("error")
                        .data("Internal error: " + e.getMessage()));
            } finally {
                ScheduledFuture<?> h = heartbeatRef.get();
                if (h != null) {
                    h.cancel(false);
                }
                completeQuietly(emitter, sendLock);
            }
        });

        return emitter;
    }

    private boolean sendEvent(SseEmitter emitter, Object sendLock, AtomicBoolean cancelled,
                              SseEmitter.SseEventBuilder event) {
        if (cancelled.get()) {
            return false;
        }
        synchronized (sendLock) {
            if (cancelled.get()) {
                return false;
            }
            try {
                emitter.send(event);
                return true;
            } catch (Exception e) {
                cancelled.set(true);
                log.debug("SSE send error (client likely disconnected)", e);
                return false;
            }
        }
    }

    private void completeQuietly(SseEmitter emitter, Object sendLock) {
        synchronized (sendLock) {
            try {
                emitter.complete();
            } catch (Exception e) {
                log.debug("SSE complete error", e);
            }
        }
    }

    /**
     * Clear conversation history for a session.
     */
    @PostMapping("/api/clear")
    public String clear(@RequestBody(required = false) String body, HttpServletResponse response) throws IOException {
        if (switchedOff(response)) {
            return null;
        }
        ClearRequestDto request = read(body, ClearRequestDto.class, response);
        if (request == null) {
            return null;
        }
        String sessionId = request.sessionId();
        if (sessionId != null) {
            engine.clearSession(sessionId);
        }
        return "{\"status\":\"cleared\"}";
    }

    /**
     * Health check endpoint.
     */
    @GetMapping("/api/health")
    public String health(HttpServletResponse response) throws IOException {
        if (switchedOff(response)) {
            return null;
        }
        com.debugagent.tool.ToolRegistry.Offering offering = com.debugagent.tool.ToolRegistry.lastOffering();
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("status", "ok");
        health.put("agent", "spring-debug-agent");
        health.put("toolCount", offering.registered());
        health.put("offeredToolCount", offering.offered());
        health.put("notOfferedToolCount", offering.notOffered());
        health.put("maxToolsPerRequest", offering.maxToolsPerRequest());
        response.setContentType("application/json");
        return objectMapper.writeValueAsString(health);
    }

    /**
     * Runtime switch: while the agent is switched off this mapping does not answer. It hands the
     * request back with {@code 404}, which the container turns into the host's own not-found page.
     */
    private static boolean switchedOff(HttpServletResponse response) throws IOException {
        if (RuntimeSwitch.isEnabled()) {
            return false;
        }
        response.sendError(HttpServletResponse.SC_NOT_FOUND);
        return true;
    }

    /**
     * Parses a JSON body after the runtime gate. The POST endpoints take the raw body rather than a
     * bound parameter on purpose: Spring resolves a bound parameter before the method runs, so a
     * malformed body was answered with 400 - and a missing content type with 415 - even while the
     * agent was switched off. With the raw body a switched-off agent answers 404 to every request,
     * whatever it carries; the same bodies are still refused with 400 while it is open. Unknown
     * properties are ignored, exactly as Spring MVC's message converter does.
     */
    private <T> T read(String body, Class<T> type, HttpServletResponse response) throws IOException {
        T parsed = null;
        try {
            parsed = body == null || body.isBlank() ? null
                    : objectMapper.readerFor(type).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                            .readValue(body);
        } catch (JsonProcessingException e) {
            parsed = null;
        }
        if (parsed == null) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
        }
        return parsed;
    }

    // ==================== DTOs ====================

    public record ChatRequestDto(String message, String sessionId) {}

    public record ClearRequestDto(String sessionId) {}
}
