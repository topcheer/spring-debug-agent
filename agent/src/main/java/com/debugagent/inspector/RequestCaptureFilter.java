package com.debugagent.inspector;

import com.debugagent.autoconfigure.AgentRequestGuard;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/**
 * HTTP filter that captures request metadata into an in-memory ring buffer
 * for later inspection by RequestInspector tools, and tracks the requests that are
 * currently in flight (registered on entry, removed in a {@code finally} block) so that
 * {@code get_active_requests} can show stuck handlers. Handlers outside the filter chain
 * can join the same table with {@link #beginRequest}.
 * <p>
 * Registered only when Spring Web MVC (DispatcherServlet) is on the classpath.
 * <p>
 * Registered at a very high precedence (runs early) to capture accurate timing.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestCaptureFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(RequestCaptureFilter.class);
    private static final int MAX_REQUESTS = 500;

    public static final Deque<Map<String, Object>> recentRequests = new ConcurrentLinkedDeque<>();

    /** In-flight requests keyed by {@link InFlightRequest#id}. */
    static final ConcurrentHashMap<Long, InFlightRequest> inFlight = new ConcurrentHashMap<>();
    private static final AtomicLong inFlightSequence = new AtomicLong();

    // Flight recorder: cumulative counters next to the ring buffer, so rates (get_metric_history /
    // get_metric_trends) do not depend on the buffer's capacity. Advanced exactly where a request is recorded.
    private static final LongAdder requestCountTotal = new LongAdder();
    private static final DoubleAdder requestDurationMsTotal = new DoubleAdder();
    private static final LongAdder response5xxTotal = new LongAdder();
    private static final LongAdder response4xxTotal = new LongAdder();

    /** Requests recorded by this filter and {@link #beginRequest}, cumulative. */
    public static long requestCountTotal() { return requestCountTotal.sum(); }
    /** Their total duration in milliseconds, cumulative. */
    public static double requestDurationMsTotal() { return requestDurationMsTotal.sum(); }
    /** Recorded responses with status >= 500, cumulative. */
    public static long response5xxTotal() { return response5xxTotal.sum(); }
    /** Recorded responses with status 400..499, cumulative. */
    public static long response4xxTotal() { return response4xxTotal.sum(); }
    /** Requests in flight right now. */
    public static int inFlightCount() { return inFlight.size(); }

    private static void countRequest(int status, double durationMs) {
        requestCountTotal.increment();
        requestDurationMsTotal.add(durationMs);
        if (status >= 500) {
            response5xxTotal.increment();
        } else if (status >= 400 && status <= 499) {
            response4xxTotal.increment();
        }
    }

    /** Callback returned by {@link #beginRequest}; call it once with the response status. */
    @FunctionalInterface
    public interface RequestEnd {
        void end(int status);
    }

    /** One in-flight request, between {@link #beginRequest} (or filter entry) and the end callback. */
    public static final class InFlightRequest {
        private final long id;
        private final String method;
        private final String path;
        private final String client;
        private final long startedNanos;
        private final Instant startedAt;
        private final AtomicBoolean ended = new AtomicBoolean(false);

        InFlightRequest(long id, String method, String path, String client, long startedNanos, Instant startedAt) {
            this.id = id;
            this.method = method;
            this.path = path;
            this.client = client;
            this.startedNanos = startedNanos;
            this.startedAt = startedAt;
        }

        public String method() { return method; }
        public String path() { return path; }
        public String client() { return client; }
        public Instant startedAt() { return startedAt; }

        /** Age in milliseconds at the given {@link System#nanoTime()} reference point. */
        double ageMs(long nowNanos) {
            return (nowNanos - startedNanos) / 1_000_000.0;
        }

        /** Removes the entry from the in-flight table; idempotent, true on the first call only. */
        boolean complete() {
            if (!ended.compareAndSet(false, true)) {
                return false;
            }
            inFlight.remove(id);
            return true;
        }
    }

    /**
     * Registers an in-flight HTTP request and returns the callback to invoke when it completes.
     * The callback removes the request from the in-flight table and records it in the ring
     * buffer with its real duration; calling it more than once is a no-op. Thread-safe.
     * Wrap any handler that is not served through this filter with it:
     * <pre>{@code
     * RequestEnd end = RequestCaptureFilter.beginRequest(request.getMethod(), path, clientIp);
     * try { ... } finally { end.end(status); }
     * }</pre>
     */
    public static RequestEnd beginRequest(String method, String path, String client) {
        InFlightRequest rec = trackRequest(method, path, client);
        return status -> {
            if (rec.complete()) {
                recordRequest(method, path, status, rec.ageMs(System.nanoTime()), client);
            }
        };
    }

    /** Registers an in-flight request (the filter records its own richer entry on completion). */
    static InFlightRequest trackRequest(String method, String path, String client) {
        long id = inFlightSequence.incrementAndGet();
        InFlightRequest rec = new InFlightRequest(id, method, path, client, System.nanoTime(), Instant.now());
        inFlight.put(id, rec);
        return rec;
    }

    /** Copy of the in-flight table (the entries themselves are immutable). */
    static List<InFlightRequest> inFlightSnapshot() {
        return new ArrayList<>(inFlight.values());
    }

    /** Adds a completed request to the ring buffer (the end callback of {@link #beginRequest} uses this). */
    public static void recordRequest(String method, String path, int status, double durationMs, String client) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("timestamp", Instant.now().toString());
        entry.put("method", method);
        entry.put("path", path);
        entry.put("status", status);
        entry.put("durationMs", Math.round(durationMs * 1000.0) / 1000.0);
        entry.put("clientIp", client);
        countRequest(status, durationMs);
        addRecent(entry);
    }

    private static void addRecent(Map<String, Object> entry) {
        recentRequests.addFirst(entry);
        while (recentRequests.size() > MAX_REQUESTS) {
            recentRequests.removeLast();
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {

        if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse resp)) {
            chain.doFilter(request, response);
            return;
        }

        // Skip agent's own endpoints
        String path = req.getRequestURI();
        if (path != null && path.startsWith("/agent")) {
            chain.doFilter(request, response);
            return;
        }

        long startTime = System.nanoTime();
        Throwable error = null;
        String clientIp = AgentRequestGuard.clientIp(
                AgentRequestGuard.joinHeaderValues(req.getHeaders("X-Forwarded-For")),
                req.getRemoteAddr());
        InFlightRequest tracked = trackRequest(req.getMethod(), path, clientIp);

        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException e) {
            error = e;
            throw e;
        } finally {
            try {
                long durationMs = (System.nanoTime() - startTime) / 1_000_000;

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("timestamp", Instant.now().toString());
                entry.put("method", req.getMethod());
                entry.put("path", path);
                entry.put("query", SensitiveDataMasker.redactString(req.getQueryString()));
                entry.put("status", resp.getStatus());
                entry.put("durationMs", durationMs);
                entry.put("clientIp", clientIp);
                entry.put("userAgent", truncate(req.getHeader("User-Agent"), 100));
                entry.put("contentType", req.getContentType());

                // Capture key headers
                Map<String, String> respHeaders = new LinkedHashMap<>();
                for (String header : List.of("Content-Type", "Location", "X-Request-Id", "X-Rate-Limit-Remaining")) {
                    String val = resp.getHeader(header);
                    if (val != null) respHeaders.put(header, val);
                }
                if (!respHeaders.isEmpty()) entry.put("responseHeaders", respHeaders);

                if (error != null) {
                    entry.put("exception", error.getClass().getSimpleName());
                    entry.put("exceptionMessage", truncate(error.getMessage(), 200));
                }

                // Mark slow requests
                if (durationMs > 1000) {
                    entry.put("slow", true);
                }

                countRequest(resp.getStatus(), durationMs);
                addRecent(entry);
            } catch (Exception e) {
                log.debug("Failed to capture request info: {}", e.getMessage());
            } finally {
                // Always leaves the in-flight table, whatever happened above (idempotent, never throws).
                tracked.complete();
            }
        }
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
