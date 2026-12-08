package com.debugagent.inspector;

import com.debugagent.metrics.MetricDef;
import com.debugagent.metrics.MetricMath;
import com.debugagent.metrics.MetricRecorder;
import com.debugagent.metrics.MetricSample;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Flight recorder tools (read-only, registered in the embedded and the javaagent mode):
 * {@code get_metric_trends} shows which sampled process metric changed over a window and
 * {@code get_metric_history} returns one metric's time series. The samples come from
 * {@link MetricRecorder}, which the lifecycle starts once per process; metric names, kinds,
 * units and the trend rule are shared verbatim with the other debug-agent ports.
 * <p>
 * Both tools answer with plain result objects for a missing/unknown metric, no samples yet,
 * a disabled recorder and a metric the platform cannot measure - never an exception.
 * Creating the inspector also connects the recorder to the host's request and error counters
 * ({@link MetricCounters}).
 */
@Component
public class MetricHistoryInspector {

    /** Embedded mode: requests pass through the host's RequestCaptureFilter bean when it is registered. */
    public MetricHistoryInspector() {
        this(true);
    }

    /**
     * @param requestTracking whether HTTP requests of the host pass through {@link RequestCaptureFilter}; the
     *        javaagent cannot insert the filter into the host's filter chain, so it passes {@code false} and
     *        the request metrics are reported as unavailable instead of reading as "no traffic".
     */
    public MetricHistoryInspector(boolean requestTracking) {
        MetricCounters.install(requestTracking);
    }

    @DebugTool(description = "Time series of one process metric sampled by the agent's flight recorder every "
            + "DEBUG_AGENT_METRICS_INTERVAL_SECONDS (default 10 s, up to 2 h kept): " + MetricDef.NAMES + ". "
            + "Returns points (oldest first, averaged when there are more than max_points) and a summary with a "
            + "trend: rising/falling when the last third of the window differs from the first third by 10% or more. "
            + "Use it to answer \"is it growing\", \"when did it start\" and \"is it getting worse\"; "
            + "start with get_metric_trends to see which metric changed.")
    public Map<String, Object> getMetricHistory(
            @ToolParam(description = "Metric name (required); one of: " + MetricDef.NAMES) String metric,
            @ToolParam(description = "Window ending now, in minutes (default 10, capped at the retention)") Double lastMinutes,
            @ToolParam(description = "Max points returned; older points are averaged into buckets (default 60, max 300)") Integer maxPoints
    ) {
        MetricRecorder recorder = MetricRecorder.getInstance();
        recorder.ensureStarted();
        String name = metric == null ? "" : metric.trim();
        if (name.isEmpty()) {
            return error("metric is required; one of: " + MetricDef.NAMES);
        }
        MetricDef def = MetricDef.find(name);
        if (def == null) {
            return error("unknown metric \"" + name + "\"; one of: " + MetricDef.NAMES);
        }

        MetricRecorder.Snapshot snap = recorder.snapshot();
        List<MetricSample> samples = snap.samples();
        int interval = snap.intervalSeconds();
        double window = MetricMath.historyWindow(lastMinutes, interval);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("metric", def.name);
        out.put("kind", def.kind);
        out.put("unit", def.unit);
        out.put("description", def.description);
        out.put("window_minutes", window);
        out.put("sampling_interval_seconds", interval);
        out.put("retention_minutes", MetricMath.retentionMinutes(interval));
        out.put("total_samples", samples.size());
        if (interval == 0) {
            out.put("error", MetricMath.DISABLED_ERROR);
            return out;
        }
        if (samples.isEmpty()) {
            out.put("message", MetricMath.NO_SAMPLES_MESSAGE);
            out.put("sample_count", 0);
            out.put("points", List.of());
            out.put("summary", MetricMath.summarize(List.of()));
            return out;
        }

        long now = recorder.now();
        long cutoff = now - (long) (window * 60000);
        List<MetricMath.Point> pts = MetricMath.windowOf(MetricMath.seriesOf(def, samples), cutoff);
        List<Double> vals = MetricMath.valuesOf(pts);
        int maxPts = MetricMath.DEFAULT_POINTS;
        if (maxPoints != null && maxPoints >= 1) {
            maxPts = Math.min(maxPoints, MetricMath.MAX_POINTS);
        }

        out.put("sample_count", pts.size());
        out.put("latest_sample_age_seconds", MetricMath.round4((now - samples.get(samples.size() - 1).tsMillis) / 1000.0));
        out.put("points", MetricMath.pointsJson(MetricMath.downsample(pts, maxPts)));
        out.put("summary", MetricMath.summarize(vals));

        boolean available = false;
        for (MetricSample s : samples) {
            if (def.isPresent(s)) {
                available = true;
                break;
            }
        }
        out.put("available", available);
        List<String> notes = new ArrayList<>();
        if (!available) {
            out.put("message", def.name + " is not available on this platform or runtime");
        } else if (vals.isEmpty()) {
            notes.add("no value in the window: " + def.description);
        } else if (vals.size() < 3) {
            notes.add(MetricMath.fewSamplesNote(vals.size()));
        }
        String young = MetricMath.youngHistoryNote(samples, now);
        if (!young.isEmpty()) {
            notes.add(young);
        }
        String note = MetricMath.joinNotes(notes);
        if (note != null) {
            out.put("note", note);
        }
        return out;
    }

    @DebugTool(description = "Trends of every sampled process metric over a window: current, min, max, average, "
            + "change percent and trend (rising/falling at 10%, flat), most changed first. One call shows what is "
            + "abnormal before drilling in with get_metric_history. Trends need a few minutes of samples after the "
            + "agent was mounted.")
    public Map<String, Object> getMetricTrends(
            @ToolParam(description = "Window ending now, in minutes (default 10, capped at the retention)") Double lastMinutes
    ) {
        MetricRecorder recorder = MetricRecorder.getInstance();
        recorder.ensureStarted();
        MetricRecorder.Snapshot snap = recorder.snapshot();
        List<MetricSample> samples = snap.samples();
        int interval = snap.intervalSeconds();
        double window = MetricMath.historyWindow(lastMinutes, interval);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("window_minutes", window);
        out.put("sampling_interval_seconds", interval);
        out.put("retention_minutes", MetricMath.retentionMinutes(interval));
        out.put("total_samples", samples.size());
        out.put("trend_threshold_percent", MetricMath.TREND_THRESHOLD_PERCENT);
        out.put("trends", List.of());
        if (interval == 0) {
            out.put("error", MetricMath.DISABLED_ERROR);
            return out;
        }
        if (samples.isEmpty()) {
            out.put("message", MetricMath.NO_SAMPLES_MESSAGE);
            out.put("sample_count", 0);
            return out;
        }

        long now = recorder.now();
        long cutoff = now - (long) (window * 60000);
        int inWindow = 0;
        for (MetricSample s : samples) {
            if (s.tsMillis >= cutoff) {
                inWindow++;
            }
        }
        out.put("sample_count", inWindow);
        out.put("latest_sample_age_seconds", MetricMath.round4((now - samples.get(samples.size() - 1).tsMillis) / 1000.0));

        List<Row> rows = new ArrayList<>();
        List<String> unavailable = new ArrayList<>();
        for (MetricDef def : MetricDef.ALL) {
            boolean available = false;
            for (MetricSample s : samples) {
                if (def.isPresent(s)) {
                    available = true;
                    break;
                }
            }
            if (!available) {
                unavailable.add(def.name);
                continue;
            }
            List<Double> vals = MetricMath.valuesOf(MetricMath.windowOf(MetricMath.seriesOf(def, samples), cutoff));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("metric", def.name);
            row.put("kind", def.kind);
            row.put("unit", def.unit);
            row.put("description", def.description);
            if (!vals.isEmpty()) {
                row.put("current", MetricMath.round4(vals.get(vals.size() - 1)));
            }
            Map<String, Object> summary = MetricMath.summarize(vals);
            row.putAll(summary);
            rows.add(new Row(MetricMath.sortKey(summary), def.name, row));
        }
        // Most changed first; a metric rising from zero counts as a 100% change; then by metric name.
        rows.sort(Comparator.comparingDouble(Row::key).reversed().thenComparing(Row::name));
        List<Map<String, Object>> trends = new ArrayList<>(rows.size());
        for (Row r : rows) {
            trends.add(r.row());
        }
        out.put("trends", trends);
        if (!unavailable.isEmpty()) {
            out.put("unavailable_metrics", unavailable);
        }
        List<String> notes = new ArrayList<>();
        if (inWindow < 3) {
            notes.add(MetricMath.fewSamplesNote(inWindow));
        }
        String young = MetricMath.youngHistoryNote(samples, now);
        if (!young.isEmpty()) {
            notes.add(young);
        }
        String note = MetricMath.joinNotes(notes);
        if (note != null) {
            out.put("note", note);
        }
        return out;
    }

    /** A trend row with its sort key (absolute change percent, 100 for a rise from zero). */
    private record Row(double key, String name, Map<String, Object> row) {
    }

    private static Map<String, Object> error(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", message);
        return out;
    }
}
