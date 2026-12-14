package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Where the process allocates memory (contract {@code get_alloc_profile}, docs/design/m8-rules.md). The tool
 * records a window of its own with JDK Flight Recorder - the allocation sample events, nothing else - and
 * stops it when the window ends. It does not depend on the host's JFR configuration and leaves no file
 * behind ({@link JfrWindow}).
 *
 * <p>The figures are sampled and scaled: {@code total_bytes} is the sum of the sample weights. {@code sites}
 * are grouped by the first frame outside the JDK ({@code function} is the fully qualified {@code Class.method},
 * {@code file} is null because JFR frames carry no source file name, {@code line} the line number or null);
 * samples without
 * a stack trace make {@code sites} null and {@code message} say so, {@code total_bytes} is still given. The
 * agent's own allocation - sites in {@code com.debugagent} - is kept out of {@code sites} and counted under
 * {@code agent_bytes} / {@code agent_samples} unless {@code include_agent} is true, because the agent
 * allocates during the window too. {@code object_classes} are the types with the most bytes.
 *
 * <p>JDK 16 and later sample with {@code jdk.ObjectAllocationSample}; JDK 14 and 15 with the TLAB events;
 * earlier JDKs answer {@code available: false}.
 */
public class AllocProfileInspector {

    /** ByteBuddy-free constant so the answer can name the JDK limit without a runtime lookup. */
    static final int MIN_JDK = 14;
    static final int SAMPLE_EVENT_JDK = 16;
    static final String AGENT_PACKAGE = "com.debugagent";
    /** Package prefixes of the JDK: a site is the first frame outside these. */
    static final List<String> JDK_PACKAGES = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.");

    @DebugTool(timeoutSeconds = 35, description = "Where the process allocates over a window: sites (function, line) with the most bytes, most first, from the JDK's allocation sampling (sampled, scaled). The agent's own allocation stays out unless include_agent.")
    public Map<String, Object> getAllocProfile(
            @ToolParam(description = "Window in seconds, 1 to 30 (default 5)") Integer durationSeconds,
            @ToolParam(description = "Sites to return, 1 to 200 (default 20)") Integer limit,
            @ToolParam(description = "Include the agent's own sites (default false)") Boolean includeAgent
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("error", null);
        int seconds = clamp(durationSeconds == null ? 5 : durationSeconds, 1, 30);
        int maxSites = clamp(limit == null ? 20 : limit, 1, 200);
        boolean withAgent = Boolean.TRUE.equals(includeAgent);

        int jdk = Runtime.version().feature();
        result.put("jdk_version", jdk);
        if (jdk < MIN_JDK) {
            return unavailable(result, "This JVM is Java " + jdk + "; the allocation sampling of JDK Flight Recorder"
                    + " needs Java " + MIN_JDK + " or later. Upgrade the JVM to profile allocations.");
        }
        if (!JfrWindow.isAvailable()) {
            return unavailable(result, "JDK Flight Recorder is switched off in this JVM (-XX:-FlightRecorder): start"
                    + " the JVM without that flag to profile allocations.");
        }

        Map<String, Map<String, String>> events = new LinkedHashMap<>();
        if (jdk >= SAMPLE_EVENT_JDK) {
            events.put("jdk.ObjectAllocationSample", JfrWindow.settings("throttle", "500/s", "stackTrace", "true"));
        } else {
            events.put("jdk.ObjectAllocationInNewTLAB", JfrWindow.settings("stackTrace", "true"));
            events.put("jdk.ObjectAllocationOutsideTLAB", JfrWindow.settings("stackTrace", "true"));
        }

        final JfrWindow.Events window;
        try {
            window = JfrWindow.record(events, seconds);
        } catch (JfrWindow.Unavailable e) {
            return unavailable(result, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result.put("available", true);
            result.put("error", "The window was interrupted before it ended.");
            return result;
        }

        // Group the samples.
        Map<String, Site> sites = new LinkedHashMap<>();
        Map<String, long[]> classes = new LinkedHashMap<>();   // class name -> {bytes, samples}
        long totalBytes = 0;
        int samples = 0;
        int noStack = 0;
        long agentBytes = 0;
        int agentSamples = 0;
        long jdkOnlyBytes = 0;
        for (RecordedEvent event : window.events()) {
            long weight = event.getLong("weight");
            RecordedClass type = event.getClass("objectClass");
            totalBytes += weight;
            samples++;
            if (type != null) {
                long[] c = classes.computeIfAbsent(type.getName(), k -> new long[2]);
                c[0] += weight;
                c[1]++;
            }
            RecordedStackTrace stack = event.getStackTrace();
            if (stack == null || stack.getFrames().isEmpty()) {
                noStack++;
                continue;
            }
            RecordedFrame site = firstOutsideJdk(stack);
            if (site == null) {
                jdkOnlyBytes += weight;
                continue;
            }
            String className = site.getMethod().getType().getName();
            if (isAgent(className)) {
                agentBytes += weight;
                agentSamples++;
                if (!withAgent) {
                    continue;
                }
            }
            // JFR frames carry the class, the method and the line, but no source file name: file is null.
            String key = className + "." + site.getMethod().getName() + ":" + site.getLineNumber();
            Site s = sites.computeIfAbsent(key, k -> new Site(className + "." + site.getMethod().getName(),
                    site.getLineNumber() > 0 ? site.getLineNumber() : null));
            s.bytes += weight;
            s.count++;
        }

        result.put("available", true);
        result.put("window_seconds", seconds);
        result.put("since", window.since().toString());
        result.put("total_bytes", totalBytes);
        result.put("sampled", true);
        List<Map<String, Object>> siteList = new ArrayList<>();
        List<Site> ordered = new ArrayList<>(sites.values());
        ordered.sort((a, b) -> Long.compare(b.bytes, a.bytes));
        for (Site s : ordered.subList(0, Math.min(maxSites, ordered.size()))) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("function", s.function);
            entry.put("file", null);   // JFR frames carry no source file name
            entry.put("line", s.line);
            entry.put("bytes", s.bytes);
            entry.put("count", s.count);
            siteList.add(entry);
        }
        boolean noStacks = samples > 0 && noStack == samples;
        result.put("sites", noStacks ? null : siteList);
        result.put("truncated", ordered.size() > maxSites);
        result.put("sample_count", samples);
        result.put("samples_without_stack", noStack);
        result.put("agent_bytes", agentBytes);
        result.put("agent_samples", agentSamples);
        result.put("event", jdk >= SAMPLE_EVENT_JDK ? "jdk.ObjectAllocationSample"
                : "jdk.ObjectAllocationInNewTLAB, jdk.ObjectAllocationOutsideTLAB");
        result.put("object_classes", topClasses(classes, 10));
        result.put("message", message(samples, noStack, noStacks, jdkOnlyBytes, withAgent, agentSamples, seconds,
                totalBytes, agentBytes));
        return result;
    }

    /** The top-level message; says it in so many words when most of total_bytes is the agent's own (K15). */
    static String message(int samples, int noStack, boolean noStacks, long jdkOnlyBytes, boolean withAgent,
                          int agentSamples, int seconds, long totalBytes, long agentBytes) {
        if (samples == 0) {
            return "No allocation was sampled in the " + seconds + " s window: the process allocated little in it"
                    + " (the sampler sees one allocation in many), so the sites are empty and total_bytes is 0."
                    + " Call again while the workload runs, or with a longer duration_seconds.";
        }
        if (noStacks) {
            return noStack + " allocation samples carry no stack trace, so no site can be attributed: total_bytes is"
                    + " the sum of the sample weights, sites is null. Start the JVM with -XX:+FlightRecorder (the"
                    + " stack depth of the sampling events is 64 by default) or remove -XX:FlightRecorderOptions=stackdepth=0.";
        }
        StringBuilder m = new StringBuilder();
        if (totalBytes > 0 && agentBytes * 2 >= totalBytes) {
            m.append("Most of total_bytes (").append(Math.round(100.0 * agentBytes / totalBytes)).append(" %) is the")
                    .append(" debug agent's own allocation in this window: the host allocated little in it. ");
        }
        m.append("Sampled and scaled: the JDK saw one allocation in many and scaled the weights up; the figures are")
                .append(" estimates for the ").append(seconds).append(" s window, sites are grouped by the first frame")
                .append(" outside the JDK");
        if (jdkOnlyBytes > 0) {
            m.append(", ").append(jdkOnlyBytes).append(" bytes were attributed to JDK frames only and have no site");
        }
        if (!withAgent && agentSamples > 0) {
            m.append("; the agent's own ").append(agentSamples).append(" samples are kept out of sites")
                    .append(" (agent_bytes counts them, include_agent lists them)");
        }
        return m.append('.').toString();
    }

    private static List<Map<String, Object>> topClasses(Map<String, long[]> classes, int max) {
        List<Map.Entry<String, long[]>> ordered = new ArrayList<>(classes.entrySet());
        ordered.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> c : ordered.subList(0, Math.min(max, ordered.size()))) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("class", c.getKey());
            entry.put("bytes", c.getValue()[0]);
            entry.put("count", c.getValue()[1]);
            out.add(entry);
        }
        return out;
    }

    /** The first frame whose class is outside the JDK; null when every frame is JDK. */
    static RecordedFrame firstOutsideJdk(RecordedStackTrace stack) {
        for (RecordedFrame frame : stack.getFrames()) {
            if (!frame.isJavaFrame()) {
                continue;
            }
            String name = frame.getMethod().getType().getName();
            boolean jdk = false;
            for (String prefix : JDK_PACKAGES) {
                if (name.startsWith(prefix)) {
                    jdk = true;
                    break;
                }
            }
            if (!jdk) {
                return frame;
            }
        }
        return null;
    }

    static boolean isAgent(String className) {
        return className.startsWith(AGENT_PACKAGE + ".");
    }

    private static Map<String, Object> unavailable(Map<String, Object> result, String why) {
        result.put("available", false);
        result.put("window_seconds", null);
        result.put("since", null);
        result.put("total_bytes", 0);
        result.put("sampled", true);
        result.put("sites", null);
        result.put("truncated", false);
        result.put("message", why);
        return result;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static final class Site {
        final String function;
        final Integer line;
        long bytes;
        long count;

        Site(String function, Integer line) {
            this.function = function;
            this.line = line;
        }
    }
}
