package com.debugagent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The process-wide on/off gate of the agent (the runtime switch).
 *
 * <p>Without the opt-in ({@code debug-agent.runtime-toggle} / {@code DEBUG_AGENT_RUNTIME_TOGGLE},
 * {@code runtime-toggle=true} as a javaagent agent arg) the gate is always open and the agent
 * behaves exactly as before: {@code debug-agent.enabled=false} at start-up is a hard-off that
 * nothing can undo while the process runs.
 *
 * <p>With the opt-in the gate can be closed and opened while the process runs, from two sources
 * that drive the same state:
 * <ul>
 *   <li>a switch file ({@code debug-agent.enabled-file} / {@code DEBUG_AGENT_ENABLED_FILE}) polled
 *       once a second - content {@code true/false}, {@code 1/0}, {@code yes/no}, {@code on/off},
 *       {@code enabled/disabled}, trimmed and case-insensitive; a missing, unreadable or
 *       unparsable file keeps the last state. The file decides the initial state too;</li>
 *   <li>{@link #setEnabled(boolean)}, for applications that drive the switch from their own admin
 *       UI or config centre. The result sticks until the file content changes.</li>
 * </ul>
 *
 * <p>While the gate is closed the agent's request path does not answer (embedded mode: the host
 * application answers its own 404; javaagent mode: the agent's own server answers 404) and the
 * flight recorder takes no sample. A request that already passed the gate finishes; sessions,
 * history and the ring buffers are kept for when the gate reopens. There is deliberately no HTTP
 * endpoint for the switch.
 *
 * <p>The state is static because the gate is per process (per class loader): the embedded
 * auto-configuration registers an instance as a bean so the configuration is applied once per
 * application context and applications can inject the switch; the javaagent applies the same
 * configuration at {@code premain} and again where its HTTP server is created, which resolves
 * the very same class. The first configuration wins, like the flight recorder: a second one
 * neither reopens a closed gate nor starts a second poller.
 *
 * <p>This class must stay JDK-only and un-relocated: in javaagent mode it is loaded by the
 * system class loader, where neither Spring nor an SLF4J implementation exists.
 */
public final class RuntimeSwitch {

    /** How often the switch file is re-read. */
    public static final long POLL_INTERVAL_MILLIS = 1_000L;

    private static final Consumer<String> STDERR = System.err::println;

    /** The opt-in was configured: {@link #setEnabled(boolean)} has an effect. */
    private static final AtomicBoolean toggleable = new AtomicBoolean();
    /** False while the agent is switched off. Starts open: a gate nobody configured blocks nothing. */
    private static final AtomicBoolean open = new AtomicBoolean(true);

    /** Guards the configuration, the file state and the poller reference. */
    private static final Object lock = new Object();
    private static boolean configured;
    private static String file = "";
    /** Last content applied from the file; an unchanged file does not override {@link #setEnabled}. */
    private static String lastContent = "";
    private static String warned = "";
    private static Thread poller;
    private static volatile Consumer<String> logger = STDERR;

    /** The switch has no instance state; the auto-configuration exposes one as a bean. */
    public RuntimeSwitch() {
    }

    /**
     * Applies the opt-in and the switch file. The first call decides for the process: later calls
     * (another application context, the javaagent launcher after {@code premain}) change nothing.
     *
     * @param enabled      {@code debug-agent.enabled}: {@code false} is a hard-off - the gate is
     *                     closed and cannot be opened
     * @param runtimeToggle the opt-in; without it the switch is inert and the gate stays open
     * @param enabledFile  switch file to poll, or {@code null}/empty for none. When the file
     *                     cannot be read or parsed the agent starts open
     */
    public static void configure(boolean enabled, boolean runtimeToggle, String enabledFile) {
        synchronized (lock) {
            if (configured) {
                return;
            }
            configured = true;
            if (!enabled) {
                toggleable.set(false);
                open.set(false);
                return;
            }
            if (!runtimeToggle) {
                return;
            }
            toggleable.set(true);
            String path = enabledFile == null ? "" : enabledFile.trim();
            if (path.isEmpty()) {
                return;
            }
            file = path;
            String content = readSwitchFile(file);
            Boolean state = content != null ? parseSwitchContent(content) : null;
            if (state != null) {
                lastContent = content;
                open.set(state);
            }
            Thread thread = new Thread(RuntimeSwitch::runPoller, "debug-agent-runtime-switch");
            thread.setDaemon(true);
            thread.setContextClassLoader(RuntimeSwitch.class.getClassLoader());
            poller = thread;
            thread.start();
        }
    }

    /** Whether the agent currently answers requests and samples. */
    public static boolean isEnabled() {
        return open.get();
    }

    /** Whether the opt-in was configured: only then does {@link #setEnabled(boolean)} have an effect. */
    public static boolean isToggleable() {
        return toggleable.get();
    }

    /**
     * Closes or opens the gate and reports whether the call had an effect. It is a no-op
     * ({@code false}) unless the runtime switch was opted into: a hard-off agent
     * ({@code debug-agent.enabled=false}) can then also never be switched on from inside the
     * process. The result sticks until the switch file content changes.
     */
    public static boolean setEnabled(boolean enabled) {
        if (!toggleable.get()) {
            return false;
        }
        apply(enabled, "API");
        return true;
    }

    /**
     * Routes the one-line state changes through the given sink instead of stderr. The embedded
     * mode installs the application's logger here; the javaagent's system class loader has no
     * logger implementation and keeps the default.
     */
    public static void useLogger(Consumer<String> sink) {
        logger = sink == null ? STDERR : sink;
    }

    /** Restores the unconfigured, open state between tests: stops the poller and forgets the opt-in and the file. */
    public static void resetForTest() {
        Thread thread;
        synchronized (lock) {
            thread = poller;
            poller = null;
            configured = false;
            file = "";
            lastContent = "";
            warned = "";
            toggleable.set(false);
            open.set(true);
            logger = STDERR;
        }
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void runPoller() {
        while (true) {
            try {
                Thread.sleep(POLL_INTERVAL_MILLIS);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (lock) {
                if (poller != Thread.currentThread()) {
                    return;
                }
                pollSwitchFile();
            }
        }
    }

    /**
     * Applies the switch file only when its content changed since the last application, so a
     * programmatic {@link #setEnabled(boolean)} is not overwritten every second. Package-visible
     * so tests can poll without wall time; callers hold {@link #lock}.
     */
    static void pollSwitchFile() {
        if (file.isEmpty()) {
            return;
        }
        String content = readSwitchFile(file);
        if (content == null) {
            warnOnce("read", "switch file " + file + " cannot be read; the last state is kept");
            return;
        }
        if (content.equals(lastContent)) {
            return;
        }
        Boolean enabled = parseSwitchContent(content);
        if (enabled == null) {
            warnOnce("parse", "switch file " + file + " holds \"" + content + "\" (want true/false); the last state is kept");
            return;
        }
        lastContent = content;
        warned = "";
        apply(enabled, "file " + file);
    }

    private static void apply(boolean enabled, String source) {
        if (open.getAndSet(enabled) != enabled) {
            log("[debug-agent] runtime switch: agent " + onOff(enabled) + " (" + source + ")");
        }
    }

    /** Logs each kind of problem once until a valid change is applied. Callers hold {@link #lock}. */
    private static void warnOnce(String kind, String message) {
        if (warned.equals(kind)) {
            return;
        }
        warned = kind;
        log("[debug-agent] runtime switch: " + message);
    }

    private static void log(String line) {
        try {
            logger.accept(line);
        } catch (Throwable ignored) {
            // Logging must never change how the host behaves.
        }
    }

    /** The trimmed content, or null when the file cannot be read. */
    private static String readSwitchFile(String path) {
        try {
            return new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8).strip();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Maps the file content onto on/off; null when it is empty or none of the accepted words. */
    static Boolean parseSwitchContent(String content) {
        if (content == null) {
            return null;
        }
        switch (content.toLowerCase(Locale.ROOT)) {
            case "true":
            case "1":
            case "yes":
            case "on":
            case "enabled":
                return Boolean.TRUE;
            case "false":
            case "0":
            case "no":
            case "off":
            case "disabled":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    private static String onOff(boolean enabled) {
        return enabled ? "enabled" : "disabled";
    }
}
