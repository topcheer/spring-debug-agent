package com.debugagent.autoconfigure;

import com.debugagent.metrics.MetricRecorder;
import org.springframework.context.SmartLifecycle;

/**
 * Starts the flight recorder once with the application context (embedded mode) and stops it
 * when the context closes: the first sample is taken immediately, then one every
 * {@code debug-agent.metrics-interval-seconds} ({@code DEBUG_AGENT_METRICS_INTERVAL_SECONDS};
 * {@code 0} disables). The recorder is per process, so the first start wins when several
 * contexts (or the javaagent) start it; {@link #isRunning()} reports "started or explicitly
 * disabled" so that the lifecycle also stops a disabled recorder on close, which lets a
 * restarted context decide again.
 */
public class MetricSamplerLifecycle implements SmartLifecycle {

    private final int intervalSeconds;

    public MetricSamplerLifecycle(int intervalSeconds) {
        this.intervalSeconds = intervalSeconds;
    }

    @Override
    public void start() {
        MetricRecorder.getInstance().start(intervalSeconds);
    }

    @Override
    public void stop() {
        MetricRecorder.getInstance().stop();
    }

    @Override
    public boolean isRunning() {
        return MetricRecorder.getInstance().isStarted();
    }
}
