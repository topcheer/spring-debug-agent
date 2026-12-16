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
public class WebSocketInspector implements ApplicationContextAware, org.springframework.context.ApplicationListener<org.springframework.context.ApplicationEvent> {

    /**
     * Subscriptions per destination from Spring's own session events (SessionSubscribeEvent,
     * SessionUnsubscribeEvent, SessionDisconnectEvent). Spring's SimpUserRegistry never records an
     * anonymous session (DefaultSimpUserRegistry returns on a null user), so rooms with anonymous
     * subscribers can only be counted here; the registry's named users are merged in.
     */
    static final java.util.Map<String, java.util.Map<String, String>> SUBSCRIPTIONS = new java.util.concurrent.ConcurrentHashMap<>();   // sessionId -> subscriptionId -> destination
    static final java.util.Map<String, String> SESSION_USERS = new java.util.concurrent.ConcurrentHashMap<>();                          // sessionId -> user name, "" for anonymous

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
        // listen to the STOMP session events from now on (works on a running context too: javaagent mode)
        if (ctx instanceof org.springframework.context.ConfigurableApplicationContext configurable) {
            configurable.addApplicationListener(this);
        }
    }

    /** SessionSubscribeEvent / SessionUnsubscribeEvent / SessionDisconnectEvent, by name: no hard dependency on spring-websocket. */
    @Override
    public void onApplicationEvent(org.springframework.context.ApplicationEvent event) {
        String type = event.getClass().getSimpleName();
        if (!type.equals("SessionSubscribeEvent") && !type.equals("SessionUnsubscribeEvent") && !type.equals("SessionDisconnectEvent")) {
            return;
        }
        try {
            Object message = event.getClass().getMethod("getMessage").invoke(event);
            Class<?> accessorClass = Class.forName("org.springframework.messaging.simp.SimpMessageHeaderAccessor", false, event.getClass().getClassLoader());
            Object accessor = accessorClass.getMethod("wrap", org.springframework.messaging.Message.class).invoke(null, message);
            String sessionId = (String) accessorClass.getMethod("getSessionId").invoke(accessor);
            if (sessionId == null) {
                return;
            }
            if (type.equals("SessionDisconnectEvent")) {
                SUBSCRIPTIONS.remove(sessionId);
                SESSION_USERS.remove(sessionId);
                return;
            }
            Object user = event.getClass().getMethod("getUser").invoke(event);
            SESSION_USERS.put(sessionId, user == null ? "" : (String) user.getClass().getMethod("getName").invoke(user));
            String subscriptionId = (String) accessorClass.getMethod("getSubscriptionId").invoke(accessor);
            if (type.equals("SessionUnsubscribeEvent")) {
                java.util.Map<String, String> subs = SUBSCRIPTIONS.get(sessionId);
                if (subs != null) {
                    subs.remove(subscriptionId);
                }
                return;
            }
            String destination = (String) accessorClass.getMethod("getDestination").invoke(accessor);
            if (subscriptionId != null && destination != null) {
                SUBSCRIPTIONS.computeIfAbsent(sessionId, k -> new java.util.concurrent.ConcurrentHashMap<>()).put(subscriptionId, destination);
            }
        } catch (Exception ignored) {
            // an event of another shape: nothing to record
        }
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
            Map<String, java.util.Set<String>> membersByDestination = new java.util.TreeMap<>();
            List<String> sources = new ArrayList<>();
            // 1. the simple broker's own subscription registry: every subscription, anonymous or logged in,
            //    including those made before this agent listened (the classes are package-private: reflective)
            boolean simpleBroker = false;
            boolean relay = false;
            try {
                ClassLoader loader = ctx.getClassLoader();
                Class<?> handlerClass = Class.forName("org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler", false, loader);
                simpleBroker = !ctx.getBeansOfType(handlerClass).isEmpty();
                try {
                    Class<?> relayClass = Class.forName("org.springframework.web.socket.messaging.StompBrokerRelayMessageHandler", false, loader);
                    relay = !ctx.getBeansOfType(relayClass).isEmpty();
                } catch (ClassNotFoundException notOnClasspath) {
                    relay = false;
                }
                for (Object handler : ctx.getBeansOfType(handlerClass).values()) {
                    Object subRegistry = handlerClass.getMethod("getSubscriptionRegistry").invoke(handler);
                    if (!subRegistry.getClass().getName().endsWith("DefaultSubscriptionRegistry")) {
                        continue;
                    }
                    java.lang.reflect.Field sessionRegistryField = subRegistry.getClass().getDeclaredField("sessionRegistry");
                    sessionRegistryField.setAccessible(true);
                    Object sessionRegistry = sessionRegistryField.get(subRegistry);
                    java.lang.reflect.Method forEach = sessionRegistry.getClass().getDeclaredMethod("forEachSubscription", java.util.function.BiConsumer.class);
                    forEach.setAccessible(true);
                    Class<?> subscriptionClass = Class.forName("org.springframework.messaging.simp.broker.DefaultSubscriptionRegistry$Subscription", false, loader);
                    java.lang.reflect.Method getDestination = subscriptionClass.getDeclaredMethod("getDestination");
                    getDestination.setAccessible(true);
                    forEach.invoke(sessionRegistry, (java.util.function.BiConsumer<String, Object>) (sessionId, subscription) -> {
                        try {
                            String destination = (String) getDestination.invoke(subscription);
                            if (destination != null) {
                                membersByDestination.computeIfAbsent(destination, k -> new java.util.HashSet<>()).add("session:" + sessionId);
                            }
                        } catch (Exception ignored) {
                            // one unreadable subscription does not stop the count
                        }
                    });
                    sources.add("SimpleBrokerMessageHandler subscription registry");
                }
            } catch (Exception ignored) {
                // no simple broker on the classpath: the session events below still count what they see
            }
            // 2. the STOMP session events: the only source with an external broker (StompBrokerRelay), and
            //    for subscriptions this agent has seen since it listened
            if (!simpleBroker) {
                for (Map.Entry<String, java.util.Map<String, String>> session : SUBSCRIPTIONS.entrySet()) {
                    String user = SESSION_USERS.getOrDefault(session.getKey(), "");
                    String member = user.isEmpty() ? "session:" + session.getKey() : user;
                    for (String destination : session.getValue().values()) {
                        membersByDestination.computeIfAbsent(destination, k -> new java.util.HashSet<>()).add(member);
                    }
                }
                if (!SUBSCRIPTIONS.isEmpty()) {
                    sources.add("STOMP session events");
                }
            }
            int usersSeen = 0;
            // 3. the registry of named users (the only source in javaagent mode before any event); only when
            //    the broker registry did not already count those sessions
            List<Object> registries = ReflectionHelper.getBeansOfType(ctx, "org.springframework.messaging.simp.user.SimpUserRegistry");
            if (!simpleBroker && !registries.isEmpty()) {
                Object users = ReflectionHelper.invokeMethod(registries.get(0), "getUsers");
                if (users instanceof java.util.Set<?> userSet) {
                    for (Object user : userSet) {
                        usersSeen++;
                        Object sessions = ReflectionHelper.invokeMethod(user, "getSessions");
                        if (!(sessions instanceof java.util.Set<?> sessionSet)) {
                            continue;
                        }
                        Object userName = ReflectionHelper.invokeMethod(user, "getName");
                        for (Object session : sessionSet) {
                            Object subscriptions = ReflectionHelper.invokeMethod(session, "getSubscriptions");
                            if (!(subscriptions instanceof java.util.Set<?> subscriptionSet)) {
                                continue;
                            }
                            for (Object subscription : subscriptionSet) {
                                Object destination = ReflectionHelper.invokeMethod(subscription, "getDestination");
                                membersByDestination.computeIfAbsent(String.valueOf(destination), k -> new java.util.HashSet<>())
                                        .add(String.valueOf(userName));
                            }
                        }
                    }
                    if (usersSeen > 0) {
                        sources.add("SimpUserRegistry (named users)");
                    }
                }
            }
            for (Map.Entry<String, java.util.Set<String>> entry : membersByDestination.entrySet()) {
                Map<String, Object> room = new LinkedHashMap<>();
                room.put("room", entry.getKey());
                room.put("member_count", entry.getValue().size());   // distinct sessions (or users) subscribed
                rooms.add(room);
            }
            out.put("users", usersSeen);
            boolean stomp = simpleBroker || relay || !registries.isEmpty();
            out.put("registry", sources.isEmpty() ? (simpleBroker ? "SimpleBrokerMessageHandler subscription registry" : "STOMP session events + SimpUserRegistry") : String.join(" + ", sources));
            if (!stomp) {
                out.put("available", false);
                out.put("reason", "No SimpUserRegistry bean and no STOMP broker: this application has no STOMP"
                        + " (WebSocket message broker) endpoint; plain WebSocket sessions are get_websocket(view=sessions).");
                out.put("registry", null);
                rooms.clear();
            } else if (!simpleBroker) {
                // an external broker (StompBrokerRelayMessageHandler) keeps the subscriptions: the local
                // session events only see what happened since this agent listened, so the answer says so
                // instead of reporting a count that is certainly incomplete (the leader's ruling)
                out.put("available", false);
                out.put("reason", "The subscriptions live on an external message broker (StompBrokerRelayMessageHandler),"
                        + " not in this application's simple broker; get_ws_rooms counts only what a SimpleBrokerMessageHandler"
                        + " holds. " + (SUBSCRIPTIONS.isEmpty() ? "No STOMP subscription was seen since this agent listened."
                        : SUBSCRIPTIONS.size() + " STOMP session(s) were seen since this agent listened; that is not the whole picture."));
                rooms.clear();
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
