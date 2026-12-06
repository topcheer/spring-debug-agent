package com.debugagent.engine;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The startup warning: exactly once per JVM without an API key, never with one. */
class StartupWarningsTest {

    private static final String EXPECTED = "[debug-agent] WARNING: DEBUG_AGENT_API_KEY is not set"
            + " - the agent UI and API are unauthenticated; anyone who can reach this port can drive the LLM"
            + " and diagnostic tools (safe on localhost only).";

    private final Logger warningLogger = (Logger) LoggerFactory.getLogger(StartupWarnings.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void capture() {
        StartupWarnings.reset();
        appender.start();
        warningLogger.addAppender(appender);
    }

    @AfterEach
    void release() {
        warningLogger.detachAppender(appender);
        StartupWarnings.reset();
    }

    private List<String> warnings() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN
                        && StartupWarnings.class.getName().equals(event.getLoggerName()))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    void messageIsTheDocumentedOne() {
        assertEquals(EXPECTED, StartupWarnings.UNAUTHENTICATED_MESSAGE);
    }

    @Test
    void warnsExactlyOncePerJvmWhenTheKeyIsEmpty() {
        StartupWarnings.warnIfUnauthenticated("");
        StartupWarnings.warnIfUnauthenticated("");
        StartupWarnings.warnIfUnauthenticated(null);
        StartupWarnings.warnIfUnauthenticated("");

        assertEquals(List.of(EXPECTED), warnings());
        assertTrue(StartupWarnings.unauthenticatedWarningEmitted());
    }

    @Test
    void neverWarnsWhenAKeyIsConfigured() {
        StartupWarnings.warnIfUnauthenticated("secret");
        StartupWarnings.warnIfUnauthenticated("secret");

        assertEquals(List.of(), warnings());
        assertFalse(StartupWarnings.unauthenticatedWarningEmitted());
    }

    @Test
    void aConfiguredKeyAfterTheWarningAddsNothing() {
        StartupWarnings.warnIfUnauthenticated(""); // consumes the once
        StartupWarnings.warnIfUnauthenticated("secret");
        StartupWarnings.warnIfUnauthenticated("");

        assertEquals(List.of(EXPECTED), warnings());
    }
}
