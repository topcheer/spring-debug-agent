package com.debugagent.engine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One-time startup warnings shared by the embedded auto-configuration and the javaagent
 * engine bootstrap (same behaviour as the Go reference's {@code warnIfUnauthenticated}).
 *
 * <p>A warning never changes behaviour - only the operator can decide whether the agent's
 * port is reachable. Each warning is emitted at most once per JVM (per class loader) through
 * slf4j; nothing is ever printed to {@code System.out}.
 */
public final class StartupWarnings {

    /** Logged (WARN) when the agent starts without an API key. */
    public static final String UNAUTHENTICATED_MESSAGE = "[debug-agent] WARNING: DEBUG_AGENT_API_KEY is not set"
            + " - the agent UI and API are unauthenticated; anyone who can reach this port can drive the LLM"
            + " and diagnostic tools (safe on localhost only).";

    private static final Logger log = LoggerFactory.getLogger(StartupWarnings.class);

    private static final AtomicBoolean unauthenticatedWarned = new AtomicBoolean();

    private StartupWarnings() {
    }

    /**
     * Emits {@link #UNAUTHENTICATED_MESSAGE} once per JVM when the agent API key is empty.
     * Nothing is logged when a key is configured.
     */
    public static void warnIfUnauthenticated(String apiKey) {
        if (apiKey != null && !apiKey.isEmpty()) {
            return;
        }
        if (unauthenticatedWarned.compareAndSet(false, true)) {
            log.warn(UNAUTHENTICATED_MESSAGE);
        }
    }

    /** Whether the unauthenticated warning has already been emitted in this JVM. */
    static boolean unauthenticatedWarningEmitted() {
        return unauthenticatedWarned.get();
    }

    /** Tests only: forgets that the warning was emitted. */
    static void reset() {
        unauthenticatedWarned.set(false);
    }
}
