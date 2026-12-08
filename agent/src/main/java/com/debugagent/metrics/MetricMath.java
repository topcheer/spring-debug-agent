package com.debugagent.metrics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure series mathematics of the flight-recorder tools (mirrors the Go reference
 * {@code inspector_history.go}): windowing, downsampling, the summary/trend rule and the
 * notes. No clock, no state - everything is derived from the retained samples.
 */
public final class MetricMath {

    /** Default window of both tools, in minutes. */
    public static final double DEFAULT_WINDOW_MINUTES = 10.0;
    /** Largest window the tools report, in minutes. */
    public static final double MAX_WINDOW_MINUTES = 1440.0;
    /** Default / maximum number of points get_metric_history returns. */
    public static final int DEFAULT_POINTS = 60;
    public static final int MAX_POINTS = 300;
    /** A change of at least this many percent (in absolute value) between the first and the last third of the window is a trend. */
    public static final double TREND_THRESHOLD_PERCENT = 10.0;
    /** Below this age (seconds) the buffer still starts at the agent's mount. */
    public static final long YOUNG_HISTORY_SECONDS = 120;

    public static final String NO_SAMPLES_MESSAGE = "No metric samples yet: the flight recorder takes its first sample "
            + "when the agent is mounted and then every sampling_interval_seconds.";
    public static final String DISABLED_ERROR = "metric history is disabled: DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0";
    public static final String ZERO_START_NOTE = "was zero at the start of the window";

    private MetricMath() {
    }

    /** One point of a series: a timestamp and a value that may be missing ({@code null}). */
    public static final class Point {
        public final long ts;
        public final Double value;

        Point(long ts, Double value) {
            this.ts = ts;
            this.value = value;
        }
    }

    /** The series of a metric over the retained samples. A per-interval metric has no value before the second sample. */
    public static List<Point> seriesOf(MetricDef def, List<MetricSample> samples) {
        List<Point> pts = new ArrayList<>(samples.size());
        for (int i = 0; i < samples.size(); i++) {
            if (i == 0 && MetricDef.PER_INTERVAL.equals(def.kind)) {
                continue; // no predecessor: not a point at all (only a platform gap leaves a null inside a series)
            }
            pts.add(new Point(samples.get(i).tsMillis, def.valueAt(i, samples)));
        }
        return pts;
    }

    /** The points at or after {@code cutoffMs}. */
    public static List<Point> windowOf(List<Point> pts, long cutoffMs) {
        List<Point> out = new ArrayList<>(pts.size());
        for (Point p : pts) {
            if (p.ts >= cutoffMs) {
                out.add(p);
            }
        }
        return out;
    }

    /** The non-null values of the points, in order. */
    public static List<Double> valuesOf(List<Point> pts) {
        List<Double> vals = new ArrayList<>(pts.size());
        for (Point p : pts) {
            if (p.value != null) {
                vals.add(p.value);
            }
        }
        return vals;
    }

    /**
     * Averages the points into at most {@code maxPoints} time buckets over the window so the model never
     * receives more than a few hundred numbers. A bucket without any value keeps its place on the time
     * axis with a null at its first timestamp.
     */
    public static List<Point> downsample(List<Point> pts, int maxPoints) {
        if (pts.size() <= maxPoints) {
            return pts;
        }
        List<Point> out = new ArrayList<>(maxPoints);
        long t0 = pts.get(0).ts;
        long t1 = pts.get(pts.size() - 1).ts;
        double span = (double) (t1 - t0) + 1;
        int i = 0;
        for (int b = 0; b < maxPoints && i < pts.size(); b++) {
            long end = t0 + (long) (span * (b + 1) / maxPoints);
            Point first = pts.get(i);
            double sum = 0;
            int n = 0;
            while (i < pts.size() && pts.get(i).ts < end) {
                Double v = pts.get(i).value;
                if (v != null) {
                    sum += v;
                    n++;
                }
                i++;
            }
            out.add(n > 0 ? new Point(first.ts, sum / n) : new Point(first.ts, null));
        }
        return out;
    }

    public static double round4(double v) {
        return Math.round(v * 1e4) / 1e4;
    }

    static double mean(List<Double> vals, int from, int to) {
        double sum = 0;
        for (int i = from; i < to; i++) {
            sum += vals.get(i);
        }
        return sum / (to - from);
    }

    /**
     * Describes a series. The trend compares the average of the first third of the window with the average
     * of the last third: "rising" or "falling" once they differ by at least {@link #TREND_THRESHOLD_PERCENT}
     * percent, "flat" otherwise, "unknown" without any value. A metric that leaves zero is reported as
     * rising without a change percent.
     */
    public static Map<String, Object> summarize(List<Double> vals) {
        Map<String, Object> out = new LinkedHashMap<>();
        int n = vals.size();
        if (n == 0) {
            out.put("trend", "unknown");
            return out;
        }
        double min = vals.get(0), max = vals.get(0);
        for (double v : vals) {
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        double first = vals.get(0);
        double last = vals.get(n - 1);
        int k = n / 3;
        if (k > 0) {
            first = mean(vals, 0, k);
            last = mean(vals, n - k, n);
        }
        out.put("first", round4(vals.get(0)));
        out.put("last", round4(vals.get(n - 1)));
        out.put("min", round4(min));
        out.put("max", round4(max));
        out.put("avg", round4(mean(vals, 0, n)));

        if (first == 0 && last == 0) {
            out.put("change_percent", 0.0);
            out.put("trend", "flat");
        } else if (first == 0) {
            out.put("change_percent", null);
            out.put("trend", "rising");
            out.put("note", ZERO_START_NOTE);
        } else {
            double change = (last - first) / Math.abs(first) * 100;
            out.put("change_percent", round4(change));
            if (change >= TREND_THRESHOLD_PERCENT) {
                out.put("trend", "rising");
            } else if (change <= -TREND_THRESHOLD_PERCENT) {
                out.put("trend", "falling");
            } else {
                out.put("trend", "flat");
            }
        }
        return out;
    }

    /** Sort key of a trend row: most changed first; a metric rising from zero counts as a 100% change. */
    public static double sortKey(Map<String, Object> summary) {
        Object change = summary.get("change_percent");
        if (change instanceof Double d) {
            return Math.abs(d);
        }
        return "rising".equals(summary.get("trend")) ? 100 : 0;
    }

    /** Resolves the requested window (minutes) against the retention; invalid or missing values mean the default. */
    public static double historyWindow(Double lastMinutes, int intervalSeconds) {
        double retentionMin = retentionMinutes(intervalSeconds);
        double window = lastMinutes != null && lastMinutes > 0 && !lastMinutes.isNaN() ? lastMinutes : DEFAULT_WINDOW_MINUTES;
        if (window > MAX_WINDOW_MINUTES) {
            window = MAX_WINDOW_MINUTES;
        }
        if (window > retentionMin) {
            window = retentionMin;
        }
        return window;
    }

    /** {@code interval * 720 / 60}: the span the buffer covers at the given cadence. */
    public static double retentionMinutes(int intervalSeconds) {
        return round4((double) intervalSeconds * MetricRecorder.CAPACITY / 60);
    }

    /** The points as {@code [[ts_unix_ms, value], ...]} lists ({@code null} where the value is missing). */
    public static List<Object> pointsJson(List<Point> pts) {
        List<Object> out = new ArrayList<>(pts.size());
        for (Point p : pts) {
            out.add(java.util.Arrays.asList(p.ts, p.value == null ? null : round4(p.value)));
        }
        return out;
    }

    /** Warns while the buffer still starts at the agent's mount: class loading, JIT and caches warm up in the first minutes. */
    public static String youngHistoryNote(List<MetricSample> samples, long nowMs) {
        if (samples.isEmpty()) {
            return "";
        }
        double age = (nowMs - samples.get(0).tsMillis) / 1000.0;
        if (age >= YOUNG_HISTORY_SECONDS) {
            return "";
        }
        return String.format(Locale.ROOT, "history covers only %.0f s since the agent was mounted: "
                + "start-up effects can dominate trends", age);
    }

    public static String fewSamplesNote(int count) {
        return "only " + count + " sample(s) in the window: trends become meaningful after a few minutes";
    }

    public static String joinNotes(List<String> notes) {
        return notes.isEmpty() ? null : String.join("; ", notes);
    }
}
