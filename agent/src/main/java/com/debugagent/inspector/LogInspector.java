package com.debugagent.inspector;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * In-memory log capture via a real Logback appender.
 * <p>
 * Uses a ring buffer appender that is attached to the root logger
 * at construction time. Requires Logback on the classpath
 * (the default logging backend in Spring Boot).
 */
public class LogInspector {

    private static final int MAX_ENTRIES = 500;
    /** Flight recorder: ERROR events that reached this ring buffer, cumulative (the buffer itself keeps only the last 500). */
    private static final LongAdder errorCountTotal = new LongAdder();
    /**
     * The appender that currently feeds {@link #errorCountTotal}: the newest one. Every LogInspector attaches
     * its own appender to the root logger, and several instances can live in one JVM (several contexts, a
     * devtools restart, tests); with every appender counting, one ERROR event would be counted once per
     * attached appender and the flight recorder's error_rate would read that many times too high.
     */
    private static final AtomicReference<InMemoryAppender> countingAppender = new AtomicReference<>();
    private final List<Map<String, Object>> ringBuffer = Collections.synchronizedList(new LinkedList<>());
    private boolean appenderRegistered = false;

    /** ERROR log events captured by the appender, cumulative since the appender attached. */
    public static long errorCountTotal() {
        return errorCountTotal.sum();
    }

    public LogInspector() {
        tryRegisterAppender();
    }

    private void tryRegisterAppender() {
        try {
            org.slf4j.Logger root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            if (!(root instanceof Logger logbackLogger)) return;

            InMemoryAppender appender = new InMemoryAppender();
            appender.setContext(logbackLogger.getLoggerContext());
            appender.setName("DEBUG_AGENT_IN_MEMORY");
            appender.start();
            // Newest appender counts: set before attaching so no ERROR event slips between the two.
            countingAppender.set(appender);
            logbackLogger.addAppender(appender);
            appenderRegistered = true;
        } catch (Throwable e) {
            // Logback not on classpath — skip silently
        }
    }

    /**
     * Logback appender that stores events in an in-memory ring buffer.
     */
    private class InMemoryAppender extends UnsynchronizedAppenderBase<ILoggingEvent> {
        @Override
        protected void append(ILoggingEvent event) {
            try {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("timestamp", Instant.ofEpochMilli(event.getTimeStamp()).toString());
                entry.put("level", event.getLevel() != null ? event.getLevel().toString() : "UNKNOWN");
                entry.put("logger", event.getLoggerName());
                entry.put("thread", event.getThreadName());
                entry.put("message", event.getFormattedMessage());
                if (event.getLevel() != null && event.getLevel().isGreaterOrEqual(Level.ERROR)
                        && countingAppender.get() == this) {
                    errorCountTotal.increment();
                }

                if (event.getThrowableProxy() != null) {
                    entry.put("exception", event.getThrowableProxy().getClassName()
                            + ": " + event.getThrowableProxy().getMessage());
                }

                // MDC properties
                Map<String, String> mdc = event.getMDCPropertyMap();
                if (mdc != null && !mdc.isEmpty()) {
                    entry.put("mdc", mdc);
                }

                ringBuffer.add(entry);
                while (ringBuffer.size() > MAX_ENTRIES) {
                    ringBuffer.remove(0);
                }
            } catch (Exception ignored) {
                // Never let appender errors propagate
            }
        }
    }

    @DebugTool(description = "Recent log entries from memory, newest first, filtered by level, logger, text and age.")
    public Map<String, Object> getRecentLogs(
            @ToolParam(description = "Entries to return, 1 to 200 (default 20)") Integer limit,
            @ToolParam(description = "Lowest level: DEBUG, INFO, WARN, ERROR (default WARN)") String level,
            @ToolParam(description = "Only this logger") String source,
            @ToolParam(description = "Only messages holding this text") String contains,
            @ToolParam(description = "Only entries newer than this many seconds") Integer sinceSeconds,
            @ToolParam(description = "Same as limit") Integer maxEntries
    ) {
        // Contract get_log_buffer (docs/design/m8-rules.md): the top-level array the tool returned before M8
        // becomes an object; the parameters of the contract are added and the old ones (max_entries, level) stay.
        // limit defaults to 20 (contract correction of 2026-12-14: 50 overran the M6 budget on chatty hosts).
        int effectiveLimit = limit != null ? limit : maxEntries != null ? maxEntries : 20;
        effectiveLimit = Math.max(1, Math.min(effectiveLimit, 200));
        String minLevel = level != null && !level.isBlank() ? level.trim().toUpperCase() : "WARN";
        String loggerName = source != null && !source.isBlank() ? source.trim() : null;
        String needle = contains != null && !contains.isBlank() ? contains.toLowerCase() : null;
        long sinceMillis = sinceSeconds != null && sinceSeconds > 0
                ? System.currentTimeMillis() - sinceSeconds * 1000L : 0L;

        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("level", minLevel.toLowerCase());
        filters.put("source", loggerName);
        filters.put("contains", needle != null ? contains.trim() : null);
        filters.put("since_seconds", sinceSeconds != null && sinceSeconds > 0 ? sinceSeconds : null);
        filters.put("limit", effectiveLimit);

        Map<String, Object> result = new LinkedHashMap<>();
        int total;
        List<Map<String, Object>> snapshot;
        synchronized (ringBuffer) {
            total = ringBuffer.size();
            snapshot = new ArrayList<>(ringBuffer);
        }
        result.put("total", total);

        if (!appenderRegistered) {
            result.put("returned", 0);
            result.put("entries", List.of());
            result.put("filters", filters);
            result.put("error", "In-memory log appender not available. Logback is required on classpath.");
            return result;
        }
        // Newest first
        Collections.reverse(snapshot);

        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> entry : snapshot) {
            if (!matchesLevel((String) entry.get("level"), minLevel)) {
                continue;
            }
            if (loggerName != null && !loggerName.equals(entry.get("logger"))) {
                continue;
            }
            if (needle != null) {
                String msg = String.valueOf(entry.getOrDefault("message", "")).toLowerCase();
                String exc = String.valueOf(entry.getOrDefault("exception", "")).toLowerCase();
                if (!msg.contains(needle) && !exc.contains(needle)) {
                    continue;
                }
            }
            if (sinceMillis > 0) {
                Object timestamp = entry.get("timestamp");
                long millis = timestamp instanceof Number n ? n.longValue()
                        : parseMillis(String.valueOf(timestamp));
                if (millis > 0 && millis < sinceMillis) {
                    continue;
                }
            }
            filtered.add(withContractKeys(entry));
            if (filtered.size() >= effectiveLimit) {
                break;
            }
        }

        result.put("returned", filtered.size());
        result.put("entries", filtered);
        result.put("filters", filters);
        return result;
    }

    /** The entry as before, plus the contract's keys: source (the logger) and exception (null when there was none). */
    private static Map<String, Object> withContractKeys(Map<String, Object> entry) {
        Map<String, Object> copy = new LinkedHashMap<>(entry);
        copy.put("source", entry.get("logger"));
        copy.putIfAbsent("exception", null);
        return copy;
    }

    private static long parseMillis(String rfc3339) {
        try {
            return java.time.Instant.parse(rfc3339).toEpochMilli();
        } catch (Exception e) {
            return 0L;
        }
    }

    private boolean matchesLevel(String entryLevel, String minLevel) {
        if (minLevel == null || minLevel.isBlank()) return true;
        Map<String, Integer> priority = Map.of(
                "ERROR", 4, "FATAL", 4, "WARN", 3, "INFO", 2, "DEBUG", 1, "TRACE", 0);
        int entryPri = priority.getOrDefault(entryLevel, 2);
        int minPri = priority.getOrDefault(minLevel, 3);
        return entryPri >= minPri;
    }

    @DebugTool(description = "Search log entries by keyword. Searches message and exception text. Returns matching entries with context.")
    public Map<String, Object> searchLogs(
            @ToolParam(description = "Search keyword (case-insensitive)", required = true) String keyword,
            @ToolParam(description = "Maximum results (default 50)") Integer maxEntries
    ) {
        if (!appenderRegistered) {
            return Map.of("error", "In-memory log appender not available. Logback is required on classpath.");
        }

        int max = maxEntries != null ? Math.min(maxEntries, 100) : 50;
        String kw = keyword.toLowerCase();

        List<Map<String, Object>> matches = new ArrayList<>();
        List<Map<String, Object>> snapshot;
        synchronized (ringBuffer) {
            snapshot = new ArrayList<>(ringBuffer);
        }
        Collections.reverse(snapshot);

        for (Map<String, Object> entry : snapshot) {
            String msg = ((String) entry.getOrDefault("message", "")).toLowerCase();
            String exc = ((String) entry.getOrDefault("exception", "")).toLowerCase();
            if (msg.contains(kw) || exc.contains(kw)) {
                matches.add(entry);
                if (matches.size() >= max) break;
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("keyword", keyword);
        result.put("matchCount", matches.size());
        result.put("matches", matches);
        return result;
    }

    @DebugTool(description = "Get log statistics: count per level, most active loggers, error rate trend. Useful for spotting anomalies in log patterns.")
    public Map<String, Object> getLogStats(
            @ToolParam(description = "Number of recent entries to analyze (default 500, max 2000)") Integer sampleSize
    ) {
        if (!appenderRegistered) {
            return Map.of("error", "In-memory log appender not available. Logback is required on classpath.");
        }

        int sample = sampleSize != null ? Math.min(sampleSize, 2000) : 500;

        List<Map<String, Object>> snapshot;
        synchronized (ringBuffer) {
            int start = Math.max(0, ringBuffer.size() - sample);
            snapshot = new ArrayList<>(ringBuffer.subList(start, ringBuffer.size()));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sampleSize", snapshot.size());

        // Count by level
        Map<String, Integer> byLevel = new LinkedHashMap<>();
        Map<String, Integer> byLogger = new HashMap<>();
        int errorCount = 0;

        for (Map<String, Object> entry : snapshot) {
            String level = (String) entry.getOrDefault("level", "UNKNOWN");
            byLevel.merge(level, 1, Integer::sum);
            if ("ERROR".equals(level)) errorCount++;

            String logger = (String) entry.getOrDefault("logger", "unknown");
            // Simplify logger name to last 2 segments
            String shortLogger = logger;
            int lastDot = logger.lastIndexOf('.');
            if (lastDot > 0) {
                int prevDot = logger.lastIndexOf('.', lastDot - 1);
                if (prevDot > 0) shortLogger = logger.substring(prevDot + 1);
            }
            byLogger.merge(shortLogger, 1, Integer::sum);
        }

        result.put("countByLevel", byLevel);
        result.put("totalEntries", snapshot.size());
        result.put("errorCount", errorCount);
        result.put("errorRate", String.format("%.1f%%",
                snapshot.isEmpty() ? 0 : (errorCount * 100.0 / snapshot.size())));

        // Top 10 most active loggers
        List<Map<String, Object>> topLoggers = byLogger.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(10)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("logger", e.getKey());
                    m.put("count", e.getValue());
                    return m;
                })
                .toList();
        result.put("topLoggers", topLoggers);

        return result;
    }
}
