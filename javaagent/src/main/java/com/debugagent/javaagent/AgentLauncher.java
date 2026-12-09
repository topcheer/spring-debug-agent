package com.debugagent.javaagent;

import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.RuntimeSwitch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;

import java.lang.instrument.Instrumentation;
import java.net.BindException;

/**
 * Entry point for agent initialization, loaded by the {@link AgentClassLoader}
 * (child of the app's ClassLoader). This class CAN reference Spring types
 * because they resolve through the parent ClassLoader chain.
 *
 * <p>Called by {@link JavaAgentBootstrap} via reflection after the Spring
 * ApplicationContext has been captured (or after timeout for JVM-only mode).
 *
 * <h3>Flow:</h3>
 * <ol>
 *   <li>Cast captured context to {@link ApplicationContext}</li>
 *   <li>Create {@link StandaloneInspectorFactory} and build engine</li>
 *   <li>Start {@link AgentHttpServer} on the configured port</li>
 * </ol>
 */
public class AgentLauncher {

    private static final Logger log = LoggerFactory.getLogger(AgentLauncher.class);

    /**
     * Initialize the standalone agent.
     *
     * @param context         The captured Spring ApplicationContext (may be null for JVM-only mode)
     * @param config          The agent configuration
     * @param instrumentation JVM Instrumentation (from premain)
     */
    @SuppressWarnings("unused") // called via reflection from JavaAgentBootstrap
    public static void initialize(Object context, AgentConfig config, Instrumentation instrumentation) {
        try {
            // Cast context to ApplicationContext (safe — we verified in SpringRunAdvice)
            ApplicationContext springContext = null;
            if (context instanceof ApplicationContext ac) {
                springContext = ac;
            } else if (context != null) {
                // Try to cast via reflection (handles classloader differences)
                try {
                    springContext = (ApplicationContext) context;
                } catch (ClassCastException e) {
                    log.warn("Captured context is not an ApplicationContext: {}", context.getClass());
                }
            }

            log.info("AgentLauncher initializing. Spring context: {}, LLM configured: {}",
                    springContext != null ? "available" : "null",
                    config.isLlmConfigured());

            // Runtime switch: the same opt-in premain applied. This loader resolves the very same process-wide
            // class (parent-first), so after premain the first configuration wins; on its own (tests, a
            // launcher used without the bootstrap) this is the configuration.
            RuntimeSwitch.configure(config.isEnabled(), config.isRuntimeToggle(), config.getEnabledFile());

            // Create inspector factory and build engine
            StandaloneInspectorFactory factory =
                    new StandaloneInspectorFactory(springContext, instrumentation);
            Object[] result = factory.buildEngineWithToolCount(config);
            DebugAgentEngine engine = (DebugAgentEngine) result[0];
            int toolCount = (Integer) result[1];

            // Start HTTP server (port=0 is supported: report the port actually bound)
            AgentHttpServer server = new AgentHttpServer(engine, config, toolCount);
            server.start();

            int boundPort = server.getBoundPort();
            log.info("Spring Debug Agent javaagent ready on port {}", boundPort);
            System.err.println("[spring-debug-agent] Ready! Chat UI: http://localhost:" + boundPort);
            System.err.println("[spring-debug-agent] Health: http://localhost:" + boundPort + "/api/health");

        } catch (Throwable t) {
            // SWALLOW — must never affect the host application
            log.error("Agent initialization failed (suppressed)", t);
            System.err.println("[spring-debug-agent] Initialization failed (suppressed): "
                    + failureMessage(t, config));
            t.printStackTrace(System.err);
        }
    }

    /** The bind failure gets the fix spelled out; everything else keeps its raw message. */
    static String failureMessage(Throwable t, AgentConfig config) {
        if (hasCause(t, BindException.class)) {
            return "port " + config.getPort() + " is already in use (set port=<free port> via agent args, "
                    + "-Ddebug-agent.port or DEBUG_AGENT_PORT)";
        }
        return t.getMessage() != null ? t.getMessage() : t.toString();
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
