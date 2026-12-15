package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The last uncaught exceptions this agent saw (M10): from the default handler, and in embedded mode from the servlet filter chain. */
public class RecentErrorsInspector {

    public RecentErrorsInspector() {
        UncaughtExceptionBuffer.install();
    }

    @DebugTool(description = "The last uncaught exceptions of this process, newest first: message, thread, top of the stack.")
    public Map<String, Object> getRecentErrors(
            @ToolParam(description = "uncaught_exception or servlet; omitted: every source.") String source,
            @ToolParam(description = "How many to return (default 20, max 500).") Integer limit
    ) {
        int max = limit == null ? 20 : Math.min(Math.max(limit, 1), UncaughtExceptionBuffer.MAX_BUFFER);
        List<UncaughtExceptionBuffer.Captured> all = UncaughtExceptionBuffer.copy();
        List<UncaughtExceptionBuffer.Captured> selected = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0 && selected.size() < max; i--) {
            UncaughtExceptionBuffer.Captured captured = all.get(i);
            if (source == null || source.isBlank() || source.equals(captured.source())) {
                selected.add(captured);
            }
        }
        List<Map<String, Object>> errors = new ArrayList<>();
        for (UncaughtExceptionBuffer.Captured c : selected) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("id", c.id());
            error.put("timestamp", c.at().toString());
            error.put("message", c.name() + ": " + c.message());
            error.put("name", c.name());
            error.put("source", c.source());
            error.put("stack", c.stack());
            error.put("thread", c.thread());
            errors.add(error);
        }
        long matching = source == null || source.isBlank() ? all.size() : all.stream().filter(c -> source.equals(c.source())).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total_captured", matching);
        out.put("max_buffer", UncaughtExceptionBuffer.MAX_BUFFER);
        out.put("returned", errors.size());
        out.put("filter", source == null || source.isBlank() ? null : source);
        out.put("errors", errors);
        out.put("message", errors.isEmpty() ? (all.isEmpty()
                ? "No uncaught exception captured since this agent started; the buffer holds the last "
                        + UncaughtExceptionBuffer.MAX_BUFFER + "."
                : "No captured exception from source '" + source + "'; sources: " + sources()) : null);
        out.put("sources", sources());
        return out;
    }

    static List<String> sources() {
        List<String> sources = new ArrayList<>();
        sources.add("uncaught_exception");
        if (UncaughtExceptionBuffer.servletFilterInstalled) {
            sources.add("servlet");
        }
        return sources;
    }
}
