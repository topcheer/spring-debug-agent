package com.debugagent.inspector;

import com.debugagent.tool.SecretRedactor;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Feeds {@link TracingInspector}'s span buffer from Micrometer {@link Observation}s (old defect 4 of the
 * M8 plan: the three span tools were always empty because nothing ever recorded a span).
 *
 * <p>Every observation that stops becomes one span: the contextual name, the measured duration, the
 * error, the trace / span / parent ids (from the Micrometer Tracing context of the observation, or from
 * {@code traceId} / {@code spanId} / {@code parentId} key values), the low- and high-cardinality key
 * values as redacted tags, the service name as {@code sourceService} and the remote host of a client
 * observation ({@code http.url}, {@code uri}, {@code net.peer.name} or {@code peer.service}) as
 * {@code targetService}. Without a remote host the target is {@code self}.
 *
 * <p>This class is only loaded when Micrometer Observation is on the class path: the embedded starter
 * registers it as a bean in a configuration guarded by {@code @ConditionalOnClass}, the javaagent
 * registers it on the host's {@code ObservationRegistry} beans only when that class is present.
 */
public final class TracingObservationCollector implements ObservationHandler<Observation.Context> {

    /** Keys of the key values that name the remote side of a client observation. */
    private static final String[] TARGET_KEYS = {"peer.service", "net.peer.name", "http.url", "uri", "url"};
    private static final int MAX_TAGS = 20;

    private final TracingInspector inspector;
    private final String serviceName;

    public TracingObservationCollector(TracingInspector inspector, String serviceName) {
        this.inspector = inspector;
        this.serviceName = serviceName == null || serviceName.isBlank() ? "self" : serviceName;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return true;
    }

    @Override
    public void onStart(Observation.Context context) {
        context.put(TracingObservationCollector.class, System.nanoTime());
    }

    @Override
    public void onStop(Observation.Context context) {
        Object startedAt = context.get(TracingObservationCollector.class);
        long nanos = startedAt instanceof Long start ? Math.max(0L, System.nanoTime() - start) : 0L;
        long durationMs = nanos / 1_000_000L;

        Map<String, Object> span = new LinkedHashMap<>();
        String name = context.getContextualName() != null ? context.getContextualName() : context.getName();
        span.put("traceId", null);
        span.put("spanId", null);
        span.put("parentId", null);
        span.put("name", SecretRedactor.redactString(name));
        span.put("kind", kindOf(context.getName()));
        span.put("startTime", Instant.now().minus(Duration.ofNanos(nanos)).toString());
        span.put("durationMs", durationMs);
        span.put("duration", durationMs + "ms");
        span.put("status", context.getError() != null ? "ERROR" : "OK");
        if (context.getError() != null) {
            span.put("error", SecretRedactor.redactString(ReflectionHelper.describe(context.getError())));
        }
        span.put("sourceService", serviceName);
        span.put("targetService", "self");

        Map<String, String> tags = new LinkedHashMap<>();
        for (KeyValue kv : context.getAllKeyValues()) {
            String key = kv.getKey();
            String value = kv.getValue();
            if ("traceId".equals(key)) {
                span.put("traceId", value);
            } else if ("spanId".equals(key)) {
                span.put("spanId", value);
            } else if ("parentId".equals(key)) {
                span.put("parentId", value);
            } else if (isTargetKey(key) && value != null && !value.isBlank()) {
                span.put("targetService", hostOf(value));
            }
            if (tags.size() < MAX_TAGS) {
                tags.put(key, SecretRedactor.redactString(value));
            }
        }
        // The tracing handler keeps the span of this observation in the context: its ids win.
        TracingObservationHandler.TracingContext tracing = context.get(TracingObservationHandler.TracingContext.class);
        if (tracing != null && tracing.getSpan() != null) {
            TraceContext tc = tracing.getSpan().context();
            if (tc != null) {
                span.put("traceId", tc.traceId());
                span.put("spanId", tc.spanId());
                span.put("parentId", tc.parentId());
            }
        }
        span.put("tags", tags);
        inspector.recordSpan(span);
    }

    private static boolean isTargetKey(String key) {
        for (String candidate : TARGET_KEYS) {
            if (candidate.equals(key)) {
                return true;
            }
        }
        return false;
    }

    /** The host part of a URL or authority ({@code scheme://h:8080/p?q} -> {@code h:8080}; {@code h/p} -> {@code h}). */
    static String hostOf(String value) {
        String v = value.trim();
        int scheme = v.indexOf("://");
        if (scheme >= 0) {
            v = v.substring(scheme + 3);
        }
        int cut = v.length();
        for (char stop : new char[]{'/', '?', '#', ' '}) {
            int idx = v.indexOf(stop);
            if (idx >= 0 && idx < cut) {
                cut = idx;
            }
        }
        v = v.substring(0, cut);
        int at = v.lastIndexOf('@');
        return at >= 0 ? v.substring(at + 1) : v;
    }

    private static String kindOf(String observationName) {
        if (observationName == null) {
            return null;
        }
        if (observationName.startsWith("http.client") || observationName.startsWith("rpc.client")
                || observationName.startsWith("redis") || observationName.startsWith("db")
                || observationName.startsWith("kafka") || observationName.startsWith("rsocket")
                || observationName.contains(".client.")) {
            return "client";
        }
        if (observationName.startsWith("http.server") || observationName.startsWith("rpc.server")
                || observationName.startsWith("rsocket.server") || observationName.contains(".server.")) {
            return "server";
        }
        return null;
    }
}
