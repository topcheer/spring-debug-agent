package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * HTTP request tracing inspector.
 * Reads from the RequestCaptureFilter's in-memory ring buffer
 * to show recent/slow HTTP requests, and from its in-flight table to show the
 * requests that are running right now.
 * <p>
 * Only available when Spring Web MVC is on the classpath
 * (because RequestCaptureFilter depends on jakarta.servlet).
 */
@Component
public class RequestInspector {

    @DebugTool(description = "Get recent HTTP requests from in-memory ring buffer. Shows method, path, status code, duration, client IP, and exception info.")
    public Map<String, Object> getRecentRequests(
            @ToolParam(description = "Filter by path prefix (e.g., '/api/'). Leave empty for all.") String pathFilter,
            @ToolParam(description = "Filter by HTTP status code range (e.g., '5xx', '4xx', '2xx'). Leave empty for all.") String statusFilter,
            @ToolParam(description = "Maximum number of requests to return (default 30)") Integer limit
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        int max = limit != null && limit > 0 ? limit : 30;

        List<Map<String, Object>> requests = new ArrayList<>();
        for (Map<String, Object> req : RequestCaptureFilter.recentRequests) {
            // Path filter
            String path = (String) req.get("path");
            if (pathFilter != null && !pathFilter.isBlank()
                    && !path.toLowerCase().contains(pathFilter.toLowerCase())) {
                continue;
            }

            // Status filter
            if (statusFilter != null && !statusFilter.isBlank()) {
                int status = (Integer) req.getOrDefault("status", 0);
                String prefix = statusFilter.toLowerCase().replaceAll("xx", "");
                if (!String.valueOf(status).startsWith(prefix)) {
                    continue;
                }
            }

            requests.add(req);
            if (requests.size() >= max) break;
        }

        result.put("requests", requests);
        result.put("returnedCount", requests.size());
        result.put("totalCaptured", RequestCaptureFilter.recentRequests.size());

        // Summary stats
        if (!requests.isEmpty()) {
            result.put("summary", computeSummary(requests));
        }
        return result;
    }

    @DebugTool(description = "Get the slowest HTTP requests. Sorted by duration descending. Useful for finding performance bottlenecks in API endpoints.")
    public Map<String, Object> getSlowRequests(
            @ToolParam(description = "Filter by path prefix. Leave empty for all.") String pathFilter,
            @ToolParam(description = "Maximum number of requests to return (default 20)") Integer limit
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        int max = limit != null && limit > 0 ? limit : 20;

        List<Map<String, Object>> all = new ArrayList<>();
        for (Map<String, Object> req : RequestCaptureFilter.recentRequests) {
            String path = (String) req.get("path");
            if (pathFilter != null && !pathFilter.isBlank()
                    && !path.toLowerCase().contains(pathFilter.toLowerCase())) {
                continue;
            }
            all.add(new LinkedHashMap<>(req));
        }

        // Sort by duration descending
        all.sort((a, b) -> {
            Long da = ((Number) a.getOrDefault("durationMs", 0)).longValue();
            Long db = ((Number) b.getOrDefault("durationMs", 0)).longValue();
            return db.compareTo(da);
        });

        List<Map<String, Object>> top = all.size() > max ? all.subList(0, max) : all;

        result.put("slowestRequests", top);
        result.put("returnedCount", top.size());

        // Stats
        if (!top.isEmpty()) {
            Map<String, Object> stats = new LinkedHashMap<>();
            Long maxDur = ((Number) top.get(0).get("durationMs")).longValue();
            Long minDur = ((Number) top.get(top.size() - 1).get("durationMs")).longValue();
            double avgDur = top.stream()
                    .mapToDouble(r -> ((Number) r.getOrDefault("durationMs", 0)).doubleValue())
                    .average().orElse(0);
            stats.put("maxDurationMs", maxDur);
            stats.put("minDurationMs", minDur);
            stats.put("avgDurationMs", String.format("%.1f", avgDur));
            result.put("stats", stats);
        }

        return result;
    }

    @DebugTool(description = "Get HTTP request statistics summary: total requests, status code distribution, average/p95/p99 latency, and error rate.")
    public Map<String, Object> getRequestStats(
            @ToolParam(description = "Filter by path prefix. Leave empty for all.") String pathFilter
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        List<Long> durations = new ArrayList<>();
        Map<String, Integer> statusDistribution = new TreeMap<>();
        Map<String, Integer> methodDistribution = new TreeMap<>();
        int errorCount = 0;
        int slowCount = 0;
        Set<String> uniquePaths = new HashSet<>();

        for (Map<String, Object> req : RequestCaptureFilter.recentRequests) {
            String path = (String) req.get("path");
            if (pathFilter != null && !pathFilter.isBlank()
                    && !path.toLowerCase().contains(pathFilter.toLowerCase())) {
                continue;
            }

            durations.add(((Number) req.getOrDefault("durationMs", 0)).longValue());
            uniquePaths.add(path);

            int status = (Integer) req.getOrDefault("status", 0);
            String statusKey = (status / 100) + "xx";
            statusDistribution.merge(statusKey, 1, Integer::sum);
            if (status >= 400) errorCount++;

            String method = (String) req.getOrDefault("method", "UNKNOWN");
            methodDistribution.merge(method, 1, Integer::sum);

            if (req.containsKey("slow")) slowCount++;
        }

        if (durations.isEmpty()) {
            result.put("message", "No requests captured yet.");
            result.put("note", "Requests are captured by RequestCaptureFilter (max 500 in memory).");
            return result;
        }

        Collections.sort(durations);

        result.put("totalRequests", durations.size());
        result.put("uniquePaths", uniquePaths.size());
        result.put("statusDistribution", statusDistribution);
        result.put("methodDistribution", methodDistribution);
        result.put("errorCount", errorCount);
        result.put("errorRate", String.format("%.1f%%", errorCount * 100.0 / durations.size()));
        result.put("slowRequestCount", slowCount);

        // Latency stats
        Map<String, Object> latency = new LinkedHashMap<>();
        latency.put("minMs", durations.get(0));
        latency.put("maxMs", durations.get(durations.size() - 1));
        latency.put("avgMs", String.format("%.1f", durations.stream().mapToLong(l -> l).average().orElse(0)));
        latency.put("p50Ms", percentile(durations, 50));
        latency.put("p95Ms", percentile(durations, 95));
        latency.put("p99Ms", percentile(durations, 99));
        result.put("latency", latency);

        return result;
    }

    // ==================== Helpers ====================

    private Map<String, Object> computeSummary(List<Map<String, Object>> requests) {
        Map<String, Object> summary = new LinkedHashMap<>();
        Map<String, Integer> statusDist = new TreeMap<>();
        for (Map<String, Object> r : requests) {
            int status = (Integer) r.getOrDefault("status", 0);
            String key = (status / 100) + "xx";
            statusDist.merge(key, 1, Integer::sum);
        }
        summary.put("statusDistribution", statusDist);
        return summary;
    }

    private long percentile(List<Long> sorted, int pct) {
        if (sorted.isEmpty()) return 0;
        int index = (int) Math.ceil(pct / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    @DebugTool(description = "Search HTTP request history by exact or partial path match. Returns all matching requests with full details including headers and exception traces.")
    public Map<String, Object> getRequestByPath(
            @ToolParam(description = "Path to search for (partial match, case-insensitive)", required = true) String path,
            @ToolParam(description = "Maximum results (default 20)") Integer limit
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        int max = limit != null && limit > 0 ? limit : 20;

        List<Map<String, Object>> matches = new ArrayList<>();
        for (Map<String, Object> req : RequestCaptureFilter.recentRequests) {
            String reqPath = (String) req.get("path");
            if (reqPath != null && reqPath.toLowerCase().contains(path.toLowerCase())) {
                matches.add(req);
                if (matches.size() >= max) break;
            }
        }

        result.put("searchPath", path);
        result.put("matches", matches);
        result.put("matchCount", matches.size());

        if (!matches.isEmpty()) {
            result.put("summary", computeSummary(matches));
        }

        return result;
    }

    @DebugTool(description = "Get all error HTTP requests (4xx and 5xx status codes). Shows status code, path, exception, and duration. Useful for finding failing endpoints.")
    public Map<String, Object> getErrorRequests(
            @ToolParam(description = "Filter by path prefix. Leave empty for all.") String pathFilter,
            @ToolParam(description = "Error type: '4xx', '5xx', or empty for all errors") String errorType,
            @ToolParam(description = "Maximum results (default 50)") Integer limit
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        int max = limit != null && limit > 0 ? limit : 50;

        List<Map<String, Object>> errors = new ArrayList<>();
        for (Map<String, Object> req : RequestCaptureFilter.recentRequests) {
            int status = (Integer) req.getOrDefault("status", 0);
            if (status < 400) continue;

            // Filter by error type
            if (errorType != null && !errorType.isBlank()) {
                String prefix = errorType.replaceAll("xx", "");
                if (!String.valueOf(status).startsWith(prefix)) continue;
            }

            // Filter by path
            String reqPath = (String) req.get("path");
            if (pathFilter != null && !pathFilter.isBlank()
                    && !reqPath.toLowerCase().contains(pathFilter.toLowerCase())) {
                continue;
            }

            errors.add(req);
            if (errors.size() >= max) break;
        }

        result.put("errors", errors);
        result.put("errorCount", errors.size());

        // Group by status code
        Map<Integer, Integer> byStatus = new TreeMap<>();
        Map<String, Integer> byPath = new TreeMap<>();
        for (Map<String, Object> e : errors) {
            int s = (Integer) e.getOrDefault("status", 0);
            byStatus.merge(s, 1, Integer::sum);
            String p = (String) e.get("path");
            byPath.merge(p, 1, Integer::sum);
        }
        result.put("byStatus", byStatus);
        result.put("byPath", byPath);

        return result;
    }

    // ==================== In-flight requests ====================

    @DebugTool(description = "HTTP requests in flight right now, oldest first, with age. Requests seen by RequestCaptureFilter are tracked automatically; other handlers must be wrapped with RequestCaptureFilter.beginRequest. Long-lived entries point at stuck handlers or slow downstream calls.")
    public Map<String, Object> getActiveRequests(
            @ToolParam(description = "Max requests to return (default 20)") Integer limit,
            @ToolParam(description = "Only requests in flight for at least this long, in milliseconds (default 0)") Long minDurationMs
    ) {
        int max = limit != null && limit > 0 ? limit : 20;
        long minMs = minDurationMs != null && minDurationMs > 0 ? minDurationMs : 0;

        long now = System.nanoTime();
        List<RequestCaptureFilter.InFlightRequest> active = RequestCaptureFilter.inFlightSnapshot();
        int total = active.size();
        double oldest = 0.0;
        int stuck = 0;
        List<Map<String, Object>> entries = new ArrayList<>();
        for (RequestCaptureFilter.InFlightRequest r : active) {
            double age = r.ageMs(now);
            if (age > oldest) {
                oldest = age;
            }
            if (age > 30000) {
                stuck++;
            }
            if (age >= minMs) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("method", r.method());
                e.put("path", r.path());
                e.put("client", r.client());
                e.put("age_ms", age);
                e.put("started_at", r.startedAt().toString());
                entries.add(e);
            }
        }
        // Oldest first
        entries.sort((a, b) -> Double.compare((Double) b.get("age_ms"), (Double) a.get("age_ms")));
        if (entries.size() > max) {
            entries = new ArrayList<>(entries.subList(0, max));
        }

        List<String> warnings = new ArrayList<>();
        if (stuck > 0) {
            warnings.add(stuck + " request(s) in flight for more than 30 s");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("oldest_age_ms", oldest);
        result.put("requests", entries);
        result.put("tracking_hint", "in-flight tracking needs handlers wrapped with "
                + "RequestCaptureFilter.beginRequest (requests through the agent's RequestCaptureFilter are tracked automatically)");
        result.put("warnings", warnings);
        return result;
    }
}
