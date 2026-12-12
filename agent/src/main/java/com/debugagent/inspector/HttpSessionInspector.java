package com.debugagent.inspector;

import com.debugagent.tool.SecretRedactor;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.util.*;

/**
 * HTTP Session diagnostic tools.
 * Inspects HTTP sessions, their attributes, and allows session management.
 * Conditional on Servlet API being on classpath.
 */
public class HttpSessionInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    // Track sessions created via this inspector
    private final Map<String, Map<String, Object>> sessionRegistry = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "Get HTTP session statistics and configuration: active sessions (with hashed session IDs), session timeout, session cookie config. Useful for understanding session behavior in the application.")
    public Map<String, Object> getHttpSessions() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Session registry info (never expose raw session IDs or raw attribute maps here)
        result.put("trackedSessions", sessionRegistry.size());

        List<Map<String, Object>> sessionList = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : sessionRegistry.entrySet()) {
            Map<String, Object> info = new LinkedHashMap<>(entry.getValue());
            info.remove("attributes");
            info.put("sessionId", SecretRedactor.hashSessionId(entry.getKey()));
            sessionList.add(info);
        }
        result.put("sessions", sessionList);

        // Server session config
        try {
            // Try to read from Environment
            String timeout = ctx.getEnvironment().getProperty("server.servlet.session.timeout");
            result.put("configuredTimeout", timeout != null ? timeout : "default (30m)");

            String cookieName = ctx.getEnvironment().getProperty("server.servlet.session.cookie.name");
            result.put("cookieName", cookieName != null ? cookieName : "JSESSIONID");
        } catch (Exception ignored) {}

        result.put("note", "Session tracking is limited to sessions created during diagnostic tool calls. " +
                "For full session tracking, integrate with Spring Session or HttpSessionEventPublisher.");

        return result;
    }

    @DebugTool(description = "Get attributes of a specific HTTP session by ID or hashed session ID. Sensitive values are redacted and session IDs are returned as SHA-256 prefixes.")
    public Map<String, Object> getSessionAttributes(
            @ToolParam(description = "Session ID or hashed session ID (leave empty to list all tracked sessions)") String sessionId
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        if (sessionId == null || sessionId.isBlank()) {
            // List all tracked sessions with hashed IDs only
            List<Map<String, Object>> sessions = new ArrayList<>();
            for (Map.Entry<String, Map<String, Object>> entry : sessionRegistry.entrySet()) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("sessionId", SecretRedactor.hashSessionId(entry.getKey()));
                info.put("createdTime", entry.getValue().get("createdTime"));
                Map<?, ?> attrs = (Map<?, ?>) entry.getValue().get("attributes");
                info.put("attributeCount", attrs != null ? attrs.size() : 0);
                sessions.add(info);
            }
            result.put("sessions", sessions);
            result.put("count", sessions.size());
            return result;
        }

        String matchedKey = resolveSessionKey(sessionId);
        if (matchedKey == null) {
            result.put("error", "Session not found: " + SecretRedactor.hashSessionId(sessionId));
            result.put("hint", "Use get_http_sessions to list available sessions");
            return result;
        }

        Map<String, Object> sessionData = sessionRegistry.get(matchedKey);
        result.put("sessionId", SecretRedactor.hashSessionId(matchedKey));
        Object attrs = sessionData.get("attributes");
        result.put("attributes", attrs instanceof Map<?, ?> map ? SecretRedactor.redactMap(map) : attrs);
        result.put("createdTime", sessionData.get("createdTime"));
        return result;
    }

    @DebugTool(mutating = true, description = "Invalidate (destroy) an HTTP session by ID or hashed session ID. All session attributes will be removed. Useful for forcing logout or clearing session-scoped state during debugging.")
    public Map<String, Object> invalidateSession(
            @ToolParam(description = "Session ID or hashed session ID to invalidate", required = true) String sessionId
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        String matchedKey = resolveSessionKey(sessionId);
        Map<String, Object> removed = matchedKey != null ? sessionRegistry.remove(matchedKey) : null;
        if (removed != null) {
            result.put("status", "invalidated");
            result.put("sessionId", SecretRedactor.hashSessionId(matchedKey));
            result.put("removedAttributeCount", removed.get("attributes") != null
                    ? ((Map<?, ?>) removed.get("attributes")).size() : 0);
        } else {
            result.put("error", "Session not found: " + SecretRedactor.hashSessionId(sessionId));
        }

        return result;
    }

    private String resolveSessionKey(String idOrHash) {
        if (idOrHash == null || idOrHash.isBlank()) {
            return null;
        }
        if (sessionRegistry.containsKey(idOrHash)) {
            return idOrHash;
        }
        for (String key : sessionRegistry.keySet()) {
            String hashed = SecretRedactor.hashSessionId(key);
            if (hashed.equals(idOrHash) || hashed.endsWith(":" + idOrHash)) {
                return key;
            }
        }
        return null;
    }
}
