package com.debugagent.inspector;

import com.debugagent.metrics.MetricRecorder;

/**
 * Feeds the flight recorder ({@code get_metric_history} / {@code get_metric_trends}) with the
 * cumulative counters of this host: the request counters and in-flight table of
 * {@link RequestCaptureFilter} and the ERROR counter of the Logback ring buffer
 * ({@link LogInspector}). Installed by {@link MetricHistoryInspector} in both the embedded and
 * the javaagent mode.
 * <p>
 * Each part is only loaded when its dependency is on the classpath (the servlet API, Logback);
 * without it the corresponding metrics are {@code null} and the tools report them as unavailable
 * rather than as a flat zero. Installing twice is a no-op. The request part is only installed where
 * HTTP requests really pass through the filter (embedded mode with the filter registered): the
 * javaagent cannot insert the filter into the host's filter chain, so its request metrics stay
 * unavailable instead of reading as "no traffic".
 */
final class MetricCounters {

    private MetricCounters() {
    }

    static synchronized void install(boolean requestTracking) {
        MetricRecorder recorder = MetricRecorder.getInstance();
        Composite composite;
        if (recorder.counters() instanceof Composite existing) {
            composite = existing;
        } else {
            composite = new Composite();
            recorder.setCounters(composite);
        }
        if (requestTracking && composite.requests == null && present("jakarta.servlet.http.HttpServletRequest")) {
            composite.requests = new RequestCounters();
        }
        if (composite.errors == null && present("ch.qos.logback.classic.Logger")) {
            composite.errors = new ErrorCounters();
        }
    }

    private static boolean present(String className) {
        try {
            Class.forName(className, false, MetricCounters.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** JDK-only holder of the two optional parts, so one missing dependency never hides the other. */
    private static final class Composite implements MetricRecorder.Counters {
        volatile RequestCounters requests;
        volatile ErrorCounters errors;

        @Override public Double activeRequests() { return requests == null ? null : requests.activeRequests(); }
        @Override public Double requestCount() { return requests == null ? null : requests.requestCount(); }
        @Override public Double requestDurationMs() { return requests == null ? null : requests.requestDurationMs(); }
        @Override public Double response5xx() { return requests == null ? null : requests.response5xx(); }
        @Override public Double response4xx() { return requests == null ? null : requests.response4xx(); }
        @Override public Double errorCount() { return errors == null ? null : errors.errorCount(); }
    }

    /** The request tracker's cumulative counters (needs the servlet API: RequestCaptureFilter is a Filter). */
    static final class RequestCounters implements MetricRecorder.Counters {
        @Override public Double activeRequests() { return (double) RequestCaptureFilter.inFlightCount(); }
        @Override public Double requestCount() { return (double) RequestCaptureFilter.requestCountTotal(); }
        @Override public Double requestDurationMs() { return RequestCaptureFilter.requestDurationMsTotal(); }
        @Override public Double response5xx() { return (double) RequestCaptureFilter.response5xxTotal(); }
        @Override public Double response4xx() { return (double) RequestCaptureFilter.response4xxTotal(); }
        @Override public Double errorCount() { return null; }
    }

    /** The error recorder's cumulative counter (needs Logback: LogInspector's appender). */
    static final class ErrorCounters implements MetricRecorder.Counters {
        @Override public Double activeRequests() { return null; }
        @Override public Double requestCount() { return null; }
        @Override public Double requestDurationMs() { return null; }
        @Override public Double response5xx() { return null; }
        @Override public Double response4xx() { return null; }
        @Override public Double errorCount() { return (double) LogInspector.errorCountTotal(); }
    }
}
