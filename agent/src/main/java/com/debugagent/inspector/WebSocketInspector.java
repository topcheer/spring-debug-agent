package com.debugagent.inspector;

import com.debugagent.tool.SecretRedactor;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.web.socket.WebSocketSession;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * WebSocket session diagnostic tools.
 * Tracks active sessions, statistics, and recent messages in-memory.
 * Conditional on spring-websocket being on classpath.
 */
public class WebSocketInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    /** Active session registry: sessionId -> session descriptor. */
    private final Map<String, Map<String, Object>> sessionRegistry = new ConcurrentHashMap<>();

    /** Recent messages per session (capped). */
    private final Map<String, List<Map<String, Object>>> messageBuffer = new ConcurrentHashMap<>();
    private static final int MAX_MESSAGES_PER_SESSION = 100;

    /** Aggregate counters. */
    private final AtomicLong totalSessionsCreated = new AtomicLong();
    private final AtomicLong messagesSent = new AtomicLong();
    private final AtomicLong messagesReceived = new AtomicLong();

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "STOMP rooms of this server: subscriptions per destination and how many users hold them.")
    public Map<String, Object> getWsRooms() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rooms = new ArrayList<>();
        out.put("total_rooms", 0);
        out.put("rooms", rooms);
        out.put("servers_checked", 1);
        out.put("message", null);
        out.put("available", true);
        out.put("reason", null);
        out.put("registry", "SimpUserRegistry");
        try {
            List<Object> registries = ReflectionHelper.getBeansOfType(ctx, "org.springframework.messaging.simp.user.SimpUserRegistry");
            if (registries.isEmpty()) {
                out.put("available", false);
                out.put("reason", "No SimpUserRegistry bean: this application has no STOMP (WebSocket message broker)"
                        + " endpoint; plain WebSocket sessions are get_websocket(view=sessions).");
                out.put("registry", null);
                return out;
            }
            Object registry = registries.get(0);
            Object users = ReflectionHelper.invokeMethod(registry, "getUsers");
            Map<String, java.util.Set<String>> usersByDestination = new java.util.TreeMap<>();
            if (users instanceof java.util.Set<?> userSet) {
                for (Object user : userSet) {
                    Object subscriptions = ReflectionHelper.invokeMethod(user, "getSubscriptions");
                    if (!(subscriptions instanceof java.util.Set<?> subscriptionSet)) {
                        continue;
                    }
                    Object userName = ReflectionHelper.invokeMethod(user, "getName");
                    for (Object subscription : subscriptionSet) {
                        Object destination = ReflectionHelper.invokeMethod(subscription, "getDestination");
                        usersByDestination.computeIfAbsent(String.valueOf(destination), k -> new java.util.HashSet<>())
                                .add(String.valueOf(userName));
                    }
                }
            }
            for (Map.Entry<String, java.util.Set<String>> entry : usersByDestination.entrySet()) {
                Map<String, Object> room = new LinkedHashMap<>();
                room.put("room", entry.getKey());
                room.put("member_count", entry.getValue().size());   // users, not subscriptions
                rooms.add(room);
            }
            out.put("total_rooms", rooms.size());
            out.put("message", rooms.isEmpty() ? "No STOMP subscription at the moment (a room here is a subscription destination)." : null);
        } catch (Exception e) {
            out.put("available", false);
            out.put("reason", ReflectionHelper.describe(e));
        }
        return out;
    }

    @DebugTool(description = "Count and list active WebSocket sessions.")
    public List<Map<String, Object>> getWebsocketSessions() {
        List<Map<String, Object>> sessions = new ArrayList<>();
        try {
            sessions.addAll(discoverLiveSessions());
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "Failed to discover live sessions: "
                    + ReflectionHelper.describe(e));
            sessions.add(err);
        }

        // Merge with registry (registry may have entries that discovery misses)
        for (Map.Entry<String, Map<String, Object>> entry : sessionRegistry.entrySet()) {
            String hashed = SecretRedactor.hashSessionId(entry.getKey());
            if (sessions.stream().noneMatch(s -> entry.getKey().equals(s.get("sessionId")) || hashed.equals(s.get("sessionId")))) {
                Map<String, Object> copy = new LinkedHashMap<>(entry.getValue());
                copy.put("sessionId", hashed);
                sessions.add(copy);
            }
        }
        for (Map<String, Object> s : sessions) {
            Object rawId = s.get("sessionId");
            if (rawId != null) {
                s.put("sessionId", SecretRedactor.hashSessionId(String.valueOf(rawId)));
            }
        }

        if (sessions.isEmpty()) {
            sessions.add(Map.of(
                    "note", "No WebSocket sessions tracked.",
                    "hint", "Sessions are tracked when WebSocketHandler registration is detected, " +
                            "or when applications call recordSession()/recordMessage()."
            ));
        }
        return sessions;
    }

    @DebugTool(description = "WebSocket statistics: total sessions created, currently active sessions, and messages sent/received counters.")
    public Map<String, Object> getWebsocketStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("activeSessions", sessionRegistry.size());
        stats.put("totalSessionsCreated", totalSessionsCreated.get());
        stats.put("messagesSent", messagesSent.get());
        stats.put("messagesReceived", messagesReceived.get());
        stats.put("trackedSessionBuffer", messageBuffer.size());

        // Endpoint configuration
        try {
            String endpoint = ctx.getEnvironment()
                    .getProperty("spring.websocket.enabled");
            if (endpoint != null) stats.put("websocketEnabled", endpoint);
        } catch (Exception ignored) {}

        // Handler count via Spring WebSocketHandlerRegistry if available
        try {
            List<Object> registries = ReflectionHelper.getBeansOfType(ctx,
                    "org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry");
            if (!registries.isEmpty()) {
                stats.put("handlerRegistries", registries.size());
            }
        } catch (Exception ignored) {}

        return stats;
    }

    @DebugTool(description = "Recent in-memory messages for a specific WebSocket session.")
    public Map<String, Object> getWebsocketMessages(
            @ToolParam(description = "Session ID (leave empty for summary across all sessions).", required = false) String sessionId
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        if (sessionId == null || sessionId.isBlank()) {
            List<Map<String, Object>> summary = new ArrayList<>();
            for (Map.Entry<String, List<Map<String, Object>>> entry : messageBuffer.entrySet()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sessionId", SecretRedactor.hashSessionId(entry.getKey()));
                row.put("messageCount", entry.getValue().size());
                row.put("registeredAt", sessionRegistry.containsKey(entry.getKey())
                        ? sessionRegistry.get(entry.getKey()).get("createdAt") : null);
                summary.add(row);
            }
            result.put("sessions", summary);
            result.put("totalSessionsWithMessages", summary.size());
            return result;
        }

        String matchedKey = messageBuffer.containsKey(sessionId) ? sessionId : null;
        if (matchedKey == null) {
            for (String key : messageBuffer.keySet()) {
                String hashed = SecretRedactor.hashSessionId(key);
                if (hashed.equals(sessionId) || hashed.endsWith(":" + sessionId)) {
                    matchedKey = key;
                    break;
                }
            }
        }
        List<Map<String, Object>> messages = matchedKey != null ? messageBuffer.get(matchedKey) : null;
        if (messages == null) {
            result.put("error", "No messages tracked for session: " + SecretRedactor.hashSessionId(sessionId));
            result.put("hint", "Use getWebsocketSessions to list active sessions with tracked messages.");
            return result;
        }

        synchronized (messages) {
            result.put("sessionId", SecretRedactor.hashSessionId(matchedKey));
            result.put("messageCount", messages.size());
            result.put("messages", new ArrayList<>(messages));
        }
        return result;
    }

    // ---- Public recording API (called by application interceptors/handlers) ----

    public void recordSession(WebSocketSession session) {
        if (session == null) return;
        Map<String, Object> descriptor = new LinkedHashMap<>();
        descriptor.put("sessionId", session.getId());
        try {
            descriptor.put("uri", session.getUri() != null ? session.getUri().toString() : null);
        } catch (Exception ignored) { descriptor.put("uri", null); }
        try {
            descriptor.put("remoteAddress",
                    session.getRemoteAddress() != null ? session.getRemoteAddress().toString() : null);
        } catch (Exception ignored) { descriptor.put("remoteAddress", null); }
        try {
            descriptor.put("principal",
                    session.getPrincipal() != null ? session.getPrincipal().getName() : null);
        } catch (Exception ignored) { descriptor.put("principal", null); }
        try {
            descriptor.put("open", session.isOpen());
        } catch (Exception ignored) {}
        try {
            descriptor.put("acceptedProtocol", session.getAcceptedProtocol());
        } catch (Exception ignored) {}
        descriptor.put("createdAt", new Date());
        sessionRegistry.put(session.getId(), descriptor);
        totalSessionsCreated.incrementAndGet();
    }

    public void recordSessionClosed(String sessionId) {
        sessionRegistry.remove(sessionId);
    }

    public void recordMessage(String sessionId, String direction, Object payload) {
        if (sessionId == null) return;
        List<Map<String, Object>> messages = messageBuffer
                .computeIfAbsent(sessionId, k -> Collections.synchronizedList(new ArrayList<>()));

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("timestamp", new Date());
        entry.put("direction", direction != null ? direction : "in");
        entry.put("type", payload != null ? payload.getClass().getSimpleName() : "null");
        String preview;
        if (payload == null) {
            preview = "null";
        } else {
            preview = String.valueOf(payload);
            if (preview.length() > 500) preview = preview.substring(0, 500) + "... (truncated)";
        }
        entry.put("preview", preview);

        synchronized (messages) {
            messages.add(entry);
            while (messages.size() > MAX_MESSAGES_PER_SESSION) {
                messages.remove(0);
            }
        }

        if ("out".equalsIgnoreCase(direction)) {
            messagesSent.incrementAndGet();
        } else {
            messagesReceived.incrementAndGet();
        }
    }

    // ---- Live session discovery from Spring handlers ----

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> discoverLiveSessions() {
        List<Map<String, Object>> discovered = new ArrayList<>();

        // Look for WebSocketHandler beans; some implementations expose active sessions
        List<Object> handlers = ReflectionHelper.getBeansOfType(ctx,
                "org.springframework.web.socket.handler.SessionTrackingWebSocketHandler");
        if (handlers.isEmpty()) {
            handlers = ReflectionHelper.getBeansOfType(ctx,
                    "org.springframework.web.socket.WebSocketHandler");
        }
        for (Object handler : handlers) {
            Object liveField = ReflectionHelper.invokeMethod(handler, "getSessions");
            if (liveField instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    Object value = entry.getValue();
                    if (value instanceof WebSocketSession session) {
                        discovered.add(describe(session));
                    }
                }
            } else if (liveField instanceof Collection<?> coll) {
                for (Object value : coll) {
                    if (value instanceof WebSocketSession session) {
                        discovered.add(describe(session));
                    }
                }
            }
        }
        return discovered;
    }

    private Map<String, Object> describe(WebSocketSession session) {
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            info.put("sessionId", session.getId());
            info.put("open", session.isOpen());
            info.put("uri", session.getUri() != null ? session.getUri().toString() : null);
            info.put("remoteAddress",
                    session.getRemoteAddress() != null ? session.getRemoteAddress().toString() : null);
            info.put("principal",
                    session.getPrincipal() != null ? session.getPrincipal().getName() : null);
            info.put("acceptedProtocol", session.getAcceptedProtocol());
        } catch (Exception e) {
            info.put("error", ReflectionHelper.describe(e));
        }
        return info;
    }
}
