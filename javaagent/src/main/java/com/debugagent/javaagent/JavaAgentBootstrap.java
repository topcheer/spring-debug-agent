package com.debugagent.javaagent;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.concurrent.TimeUnit;

import net.bytebuddy.asm.Advice;

/**
 * The javaagent entry point — called by the JVM when the agent is loaded via
 * {@code -javaagent:agent.jar} (premain) or via dynamic attach (agentmain).
 *
 * <p><b>CRITICAL: This class runs in the System ClassLoader and must NEVER
 * reference Spring types.</b> All Spring interaction is deferred to
 * {@link AgentLauncher} which is loaded in an isolated child ClassLoader.
 *
 * <h3>Lifecycle:</h3>
 * <ol>
 *   <li>{@code premain()} or {@code agentmain()} is called</li>
 *   <li>Saves {@link Instrumentation} and {@link AgentConfig}</li>
 *   <li>Configures the runtime switch (the process-wide on/off gate)</li>
 *   <li>Starts the flight recorder ({@code get_metric_history} / {@code get_metric_trends}; first sample immediately)</li>
 *   <li>Installs ByteBuddy {@link SpringRunAdvice} on {@code SpringApplication.run()}</li>
 *   <li>Starts a daemon watcher thread</li>
 * </ol>
 *
 * <p>When Spring's {@code run()} returns, the advice stores the context in
 * {@link #capturedContext}. The watcher thread detects this, creates an
 * {@link AgentClassLoader}, loads {@link AgentLauncher}, and delegates
 * initialization.
 *
 * <h3>Safety:</h3>
 * Everything is wrapped in try-catch. Any failure is logged to stderr and
 * swallowed. The host application is NEVER affected.
 */
public class JavaAgentBootstrap {

    /** Captured Spring ApplicationContext (stored as Object — no Spring type reference). */
    static volatile Object capturedContext;

    /** The ClassLoader that loaded the Spring app (used as parent for AgentClassLoader). */
    static volatile ClassLoader appClassLoader;

    /** Instrumentation from the JVM (premain or agentmain). */
    private static volatile Instrumentation instrumentation;

    /** Parsed agent configuration. */
    private static volatile AgentConfig config;

    /** The agent JAR URL (for creating AgentClassLoader). */
    private static volatile URL agentJarUrl;

    // ==================== JVM Entry Points ====================

    /**
     * Called by JVM when agent is loaded via -javaagent before main().
     */
    public static void premain(String agentArgs, Instrumentation inst) {
        bootstrap(agentArgs, inst);
    }

    /**
     * Called by JVM when agent is attached dynamically at runtime.
     */
    public static void agentmain(String agentArgs, Instrumentation inst) {
        bootstrap(agentArgs, inst);
    }

    // ==================== Bootstrap Logic ====================

    private static void bootstrap(String agentArgs, Instrumentation inst) {
        // Everything in try-catch — NEVER affect the host app
        try {
            System.err.println("[spring-debug-agent] Javaagent starting...");

            instrumentation = inst;
            config = AgentConfig.parse(agentArgs);
            agentJarUrl = JavaAgentBootstrap.class.getProtectionDomain()
                    .getCodeSource().getLocation();

            if (isDisabledByConfiguration(config)) {
                // DEBUG_AGENT_ENABLED=false / -Ddebug-agent.enabled=false without the runtime toggle: fully off.
                System.err.println("[spring-debug-agent] Disabled by configuration (debug-agent.enabled=false). Nothing will be started.");
                return;
            }

            // Runtime switch: configured before anything observes the gate, so a closed one also skips the
            // recorder's first sample. Same opt-in as the embedded mode's debug-agent.runtime-toggle.
            configureRuntimeSwitch(config);
            if (!config.isEnabled()) {
                System.err.println("[spring-debug-agent] debug-agent.enabled=false with the runtime toggle on: "
                        + "the agent starts switched off and every request answers 404.");
            }

            // Install ByteBuddy transformer to capture Spring context
            mapByteBuddySystemProperties();
            installSpringContextInterceptor();

            // Flight recorder: sampling starts at premain, not when the Spring context shows up, so the
            // start-up phase is in the history too. Safe to do before anything else: it only observes.
            startFlightRecorder(config.getMetricsIntervalSeconds());

            // Start watcher thread (daemon, won't block JVM shutdown)
            startWatcherThread();

            System.err.println("[spring-debug-agent] Javaagent loaded. "
                    + "Port: " + config.getPort()
                    + ", LLM configured: " + config.isLlmConfigured()
                    + ", Waiting for Spring context...");

        } catch (Throwable t) {
            // SWALLOW — must never affect the host application
            System.err.println("[spring-debug-agent] FATAL: Bootstrap failed (suppressed): " + t.getMessage());
            t.printStackTrace(System.err);
        }
    }

    /**
     * Starts the flight recorder the way premain does, through the system class loader. The recorder lives in
     * {@code com.debugagent.metrics}, which the shade leaves un-relocated, so the tools the agent's child-first
     * {@link AgentClassLoader} loads later resolve the very same class (parent-first) and read this buffer.
     * Idempotent: the first start wins, {@code 0} disables. Never affects the host application.
     * Package-visible for tests.
     */
    static void startFlightRecorder(int intervalSeconds) {
        try {
            Class<?> recorder = Class.forName("com.debugagent.metrics.MetricRecorder");
            Object instance = recorder.getMethod("getInstance").invoke(null);
            recorder.getMethod("start", int.class).invoke(instance, intervalSeconds);
            int effective = (Integer) recorder.getMethod("intervalSeconds").invoke(instance);
            String cadence = effective == 0 ? "disabled" : "sampling every " + effective + " s";
            System.err.println("[spring-debug-agent] Flight recorder started (" + cadence
                    + "; DEBUG_AGENT_METRICS_INTERVAL_SECONDS=" + intervalSeconds + ", 720 samples kept)");
        } catch (Throwable t) {
            System.err.println("[spring-debug-agent] Flight recorder not started (suppressed): " + t);
        }
    }

    /**
     * {@code enabled=false} without the runtime toggle: nothing is started at all (hard-off). With the
     * toggle on the agent is started behind a closed gate instead. Package-visible for tests.
     */
    static boolean isDisabledByConfiguration(AgentConfig config) {
        return !config.isEnabled() && !config.isRuntimeToggle();
    }

    /**
     * Configures the runtime switch the way premain does, through the system class loader: {@code enabled=false}
     * closes the gate for good, the opt-in makes it toggleable and the switch file is polled once a second.
     * {@code com.debugagent.RuntimeSwitch} is deliberately un-relocated, like the recorder, so the sampler
     * started here and the HTTP server the launcher starts later read the very same gate. Never affects the
     * host application. Package-visible for tests.
     */
    static void configureRuntimeSwitch(AgentConfig config) {
        try {
            Class<?> gate = Class.forName("com.debugagent.RuntimeSwitch");
            gate.getMethod("configure", boolean.class, boolean.class, String.class)
                    .invoke(null, config.isEnabled(), config.isRuntimeToggle(), config.getEnabledFile());
        } catch (Throwable t) {
            System.err.println("[spring-debug-agent] Runtime switch not configured (suppressed): " + t);
        }
    }

    /**
     * The system properties the bundled ByteBuddy reads, by their documented names without the
     * {@code net.bytebuddy.} prefix - every {@code System.getProperty}/{@code getBoolean} on such a name in
     * the shaded JAR, found by disassembling it (M10; {@code AgentClassLoaderRelocationM8Test} checks that
     * the relocated constant of each is in the JAR). {@code experimental} accepts class files newer than
     * ByteBuddy knows; {@code naming} is the naming strategy for auxiliary types; {@code agent.attacher.dump}
     * dumps the self-attach output; the rest are ByteBuddy's own switches (ASM implementation, type pool
     * depth, injection safety, dumping of created classes, a Security Manager, and so on).
     */
    static final String[] BYTE_BUDDY_PROPERTIES = {
            "agent.attacher.dump",
            "agent.latent",
            "agent.toolsjar",
            "createJavaDispatcher",
            "depth",
            "dump",
            "experimental",
            "generate",
            "library.name",
            "naming",
            "processor",
            "raw",
            "reproducible",
            "safe",
            "securitymanager",
            "unadjusted",
            "validation"
    };

    /**
     * The documented name of a ByteBuddy system property, {@code net.bytebuddy.<name>}, put together at run
     * time from parts. Written as one literal - or as {@code "net." + "bytebuddy."}, which javac folds into
     * one literal - it would be a constant the shade plugin relocates: in 0.18.0 and 0.18.1 exactly that
     * happened to the mapping below, which then read the relocated name and copied it onto itself, so
     * {@code -Dnet.bytebuddy.experimental=true} never reached the agent's ByteBuddy (M10).
     */
    static String documentedProperty(String name) {
        return String.join("", "net.", "bytebuddy.", name);
    }

    /** The name the same property carries in the agent's relocated copy of ByteBuddy. */
    static String relocatedProperty(String name) {
        return String.join("", "com.debugagent.internal.", "bytebuddy.", name);
    }

    /**
     * The shade plugin relocates ByteBuddy with its package, and with it the string constants of the
     * system properties ByteBuddy reads: the relocated copy looks for
     * {@code com.debugagent.internal.bytebuddy.<name>}. A host that sets a documented name must keep working,
     * so premain copies every {@code net.bytebuddy.*} value onto the relocated name before the first ByteBuddy
     * use (ByteBuddy caches {@code experimental} when {@code OpenedClassReader} initializes, so this must run
     * first); a value set directly under a relocated name is not overridden. Never affects the host application.
     * Package-visible for tests.
     */
    static void mapByteBuddySystemProperties() {
        String documentedPrefix = documentedProperty("");
        for (String name : System.getProperties().stringPropertyNames()) {
            if (!name.startsWith(documentedPrefix) || name.length() == documentedPrefix.length()) {
                continue;
            }
            try {
                String relocated = relocatedProperty(name.substring(documentedPrefix.length()));
                if (System.getProperty(relocated) == null) {
                    System.setProperty(relocated, System.getProperty(name));
                }
            } catch (Throwable t) {
                System.err.println("[spring-debug-agent] ByteBuddy property " + name + " not mapped (suppressed): " + t);
            }
        }
    }

    /**
     * Reports a failed transformation of {@code SpringApplication} on stderr - the one transformation whose
     * failure costs the Spring context, and until M10 the failure was silent (the agent waited 120 s and
     * fell back to JVM-only mode with no word why). ByteBuddy's default listener is replaced, so no other
     * type is reported: a ByteBuddy that rejects a JVM reports every class it sees. Never affects the host.
     */
    static final class SpringContextTransformListener extends net.bytebuddy.agent.builder.AgentBuilder.Listener.Adapter {
        @Override
        public void onError(String typeName, ClassLoader classLoader,
                            net.bytebuddy.utility.JavaModule module, boolean loaded, Throwable throwable) {
            if (!"org.springframework.boot.SpringApplication".equals(typeName)) {
                return;
            }
            try {
                System.err.println("[spring-debug-agent] Spring context interceptor could not transform "
                        + typeName + ": " + throwable.getClass().getName() + ": " + throwable.getMessage());
            } catch (Throwable ignored) {
                // reporting must never affect the host application
            }
        }
    }

    /**
     * Install ByteBuddy AgentBuilder to intercept SpringApplication.run().
     */
    private static void installSpringContextInterceptor() {
        new net.bytebuddy.agent.builder.AgentBuilder.Default()
                .with(net.bytebuddy.agent.builder.AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .with(net.bytebuddy.agent.builder.AgentBuilder.TypeStrategy.Default.REDEFINE)
                .with(new SpringContextTransformListener())
                // Match SpringApplication class
                .type(net.bytebuddy.matcher.ElementMatchers.named(
                        "org.springframework.boot.SpringApplication"))
                .transform((builder, typeDescription, classLoader, module, protectionDomain) ->
                        builder.visit(Advice.to(SpringRunAdvice.class)
                                .on(net.bytebuddy.matcher.ElementMatchers.named("run")
                                        .and(net.bytebuddy.matcher.ElementMatchers.returns(
                                                net.bytebuddy.matcher.ElementMatchers.named(
                                                        "org.springframework.context.ConfigurableApplicationContext")))))
                )
                .installOn(instrumentation);
    }

    /**
     * Watcher thread: waits for Spring context, then initializes the agent.
     */
    private static void startWatcherThread() {
        Thread watcher = new Thread(() -> {
            try {
                // Wait up to 120s for Spring context
                // Even if Spring never starts, we start JVM-only tools
                boolean contextFound = false;
                long deadline = System.currentTimeMillis() + 120_000;

                while (System.currentTimeMillis() < deadline) {
                    if (capturedContext != null) {
                        contextFound = true;
                        break;
                    }
                    TimeUnit.MILLISECONDS.sleep(500);
                }

                if (contextFound) {
                    System.err.println("[spring-debug-agent] Spring context captured, initializing agent...");
                    initializeAgentWithSpring();
                } else {
                    System.err.println("[spring-debug-agent] No Spring context detected within 120s. "
                            + "Starting in JVM-only mode.");
                    initializeAgentJvmOnly();
                }

            } catch (Throwable t) {
                System.err.println("[spring-debug-agent] Watcher thread failed (suppressed): " + t.getMessage());
                t.printStackTrace(System.err);
            }
        }, "spring-debug-agent-watcher");

        watcher.setDaemon(true);
        watcher.setContextClassLoader(ClassLoader.getSystemClassLoader());
        watcher.start();
    }

    // ==================== Agent Initialization ====================

    /**
     * Initialize agent with Spring context available.
     * Creates child ClassLoader, loads AgentLauncher, delegates.
     */
    private static void initializeAgentWithSpring() throws Exception {
        // Determine the app's ClassLoader
        ClassLoader appCL = appClassLoader;
        if (appCL == null) {
            appCL = Thread.currentThread().getContextClassLoader();
        }
        if (appCL == null) {
            appCL = ClassLoader.getSystemClassLoader();
        }

        // Create child-first AgentClassLoader (parent = app CL so Spring resolves)
        URL[] urls = {agentJarUrl};
        AgentClassLoader agentCL = new AgentClassLoader(urls, appCL);

        // Load AgentLauncher via child CL and invoke initialize()
        Class<?> launcherClass = Class.forName(
                "com.debugagent.javaagent.AgentLauncher", true, agentCL);

        Method initMethod = launcherClass.getMethod("initialize",
                Object.class,           // captured Spring context
                AgentConfig.class,      // config
                Instrumentation.class); // instrumentation

        // Use the child CL as TCCL during initialization
        ClassLoader savedTCCL = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(agentCL);
        try {
            initMethod.invoke(null, capturedContext, config, instrumentation);
        } finally {
            Thread.currentThread().setContextClassLoader(savedTCCL);
        }
    }

    /**
     * Initialize agent in JVM-only mode (no Spring context).
     * Same delegation to AgentLauncher, but with null context.
     */
    private static void initializeAgentJvmOnly() throws Exception {
        ClassLoader sysCL = ClassLoader.getSystemClassLoader();
        URL[] urls = {agentJarUrl};
        AgentClassLoader agentCL = new AgentClassLoader(urls, sysCL);

        Class<?> launcherClass = Class.forName(
                "com.debugagent.javaagent.AgentLauncher", true, agentCL);

        Method initMethod = launcherClass.getMethod("initialize",
                Object.class,
                AgentConfig.class,
                Instrumentation.class);

        ClassLoader savedTCCL = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(agentCL);
        try {
            initMethod.invoke(null, null, config, instrumentation);
        } finally {
            Thread.currentThread().setContextClassLoader(savedTCCL);
        }
    }
}
