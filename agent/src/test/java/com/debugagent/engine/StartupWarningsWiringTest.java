package com.debugagent.engine;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.debugagent.autoconfigure.DebugAgentAutoConfiguration;
import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.support.StaticApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The embedded wiring: building the engine bean from the auto-configuration emits the
 * unauthenticated warning once per JVM, and not at all when an API key is configured.
 */
class StartupWarningsWiringTest {

    private final Logger warningLogger = (Logger) LoggerFactory.getLogger(StartupWarnings.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void capture() {
        StartupWarnings.reset();
        appender.start();
        warningLogger.addAppender(appender);
        ToolRegistry.setAllowMutatingTools(false);
    }

    @AfterEach
    void release() {
        warningLogger.detachAppender(appender);
        StartupWarnings.reset();
        ToolRegistry.setAllowMutatingTools(false);
    }

    private long warnings() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN
                        && StartupWarnings.class.getName().equals(event.getLoggerName()))
                .count();
    }

    @Test
    void engineBeanWarnsOnceWhenUnauthenticatedAndNeverWithAKey() {
        DebugAgentAutoConfiguration auto = new DebugAgentAutoConfiguration();
        OpenAiClient client = new OpenAiClient("http://127.0.0.1:1/v1", "llm-key", 1);

        // An explicit key keeps the auto-config deterministic whatever the real environment holds.
        DebugAgentProperties anonymous = new DebugAgentProperties();
        anonymous.setApiKey("");
        ToolRegistry first = auto.toolRegistry(new StaticApplicationContext(), anonymous,
                new com.debugagent.inspector.JvmInspector(), new com.debugagent.inspector.SpringInspector(),
                new com.debugagent.inspector.WatchPointManager(), new com.debugagent.inspector.LogInspector(),
                new com.debugagent.inspector.EnvironmentInspector(), new com.debugagent.inspector.ClassloadingInspector(),
                new com.debugagent.inspector.SystemControlInspector(), new com.debugagent.inspector.MBeanInspector(),
                new com.debugagent.inspector.CompilationInspector(), new com.debugagent.inspector.EventInspector(),
                new com.debugagent.inspector.BeanGraphInspector());
        auto.debugAgentEngine(client, first, new ToolExecutor(first), anonymous);
        auto.debugAgentEngine(client, first, new ToolExecutor(first), anonymous);
        assertEquals(1, warnings(), "two engine builds without a key must still warn exactly once");

        DebugAgentProperties authenticated = new DebugAgentProperties();
        authenticated.setApiKey("agent-secret");
        ToolRegistry second = auto.toolRegistry(new StaticApplicationContext(), authenticated,
                new com.debugagent.inspector.JvmInspector(), new com.debugagent.inspector.SpringInspector(),
                new com.debugagent.inspector.WatchPointManager(), new com.debugagent.inspector.LogInspector(),
                new com.debugagent.inspector.EnvironmentInspector(), new com.debugagent.inspector.ClassloadingInspector(),
                new com.debugagent.inspector.SystemControlInspector(), new com.debugagent.inspector.MBeanInspector(),
                new com.debugagent.inspector.CompilationInspector(), new com.debugagent.inspector.EventInspector(),
                new com.debugagent.inspector.BeanGraphInspector());
        auto.debugAgentEngine(client, second, new ToolExecutor(second), authenticated);

        assertEquals(1, warnings(), "a configured key must not add another warning");
        assertEquals(StartupWarnings.UNAUTHENTICATED_MESSAGE,
                appender.list.get(0).getFormattedMessage());
        assertTrue(StartupWarnings.unauthenticatedWarningEmitted());
    }

    @Test
    void nothingIsWarnedWhenTheFirstBuildAlreadyHasAKey() {
        DebugAgentAutoConfiguration auto = new DebugAgentAutoConfiguration();
        OpenAiClient client = new OpenAiClient("http://127.0.0.1:1/v1", "llm-key", 1);
        DebugAgentProperties authenticated = new DebugAgentProperties();
        authenticated.setApiKey("agent-secret");
        ToolRegistry registry = auto.toolRegistry(new StaticApplicationContext(), authenticated,
                new com.debugagent.inspector.JvmInspector(), new com.debugagent.inspector.SpringInspector(),
                new com.debugagent.inspector.WatchPointManager(), new com.debugagent.inspector.LogInspector(),
                new com.debugagent.inspector.EnvironmentInspector(), new com.debugagent.inspector.ClassloadingInspector(),
                new com.debugagent.inspector.SystemControlInspector(), new com.debugagent.inspector.MBeanInspector(),
                new com.debugagent.inspector.CompilationInspector(), new com.debugagent.inspector.EventInspector(),
                new com.debugagent.inspector.BeanGraphInspector());
        auto.debugAgentEngine(client, registry, new ToolExecutor(registry), authenticated);

        assertEquals(0, warnings());
    }
}
