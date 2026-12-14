package com.debugagent.javaagent;

import java.net.URL;
import java.util.List;
import java.net.URLClassLoader;

/**
 * Custom ClassLoader that loads {@code com.debugagent.internal.*} (the agent's relocated packages
 * and its relocated copies of ByteBuddy and Jackson) from itself first (child-first), while delegating
 * everything else (Spring, JDK, SLF4J, the host's own libraries) to the parent ClassLoader.
 *
 * <h3>Why child-first for agent classes?</h3>
 * The javaagent JAR is loaded by the System ClassLoader. When the agent captures
 * the Spring {@code ApplicationContext} and wants to create inspectors, those
 * inspector classes reference Spring types (e.g. {@code ApplicationContext},
 * {@code @Component}). Spring types live in the app's ClassLoader (e.g. Spring
 * Boot's {@code LaunchedURLClassLoader}), not the System ClassLoader.
 *
 * <p>If we loaded inspector classes from the System ClassLoader, they would fail
 * with {@code NoClassDefFoundError} because Spring isn't visible there. By using
 * a child-first CL whose parent is the <em>app's</em> ClassLoader, the inspector
 * classes resolve Spring types through the parent.
 *
 * <h3>What stays parent-first, and what the agent keeps to itself</h3>
 * Spring, the JDK, SLF4J and every other host library are shared with the app's ClassLoader
 * through parent-first delegation, so the agent and the host see one class identity for them.
 * The two libraries the agent JAR bundles are a different matter (M8 old defect 5): ByteBuddy and
 * Jackson are relocated by the shade plugin to {@code com.debugagent.internal.bytebuddy} and
 * {@code com.debugagent.internal.jackson} and therefore child-first here. The agent JAR sits on the
 * system class path, so without the relocation a parent-first host (a Spring Boot fat JAR) resolved
 * Jackson from the agent JAR and silently ran the agent's 2.17.2 instead of its own, while on a
 * plain class path the agent ran on the host's version. Nobody depends on the shared identity: the
 * agent never takes a Jackson object from the host (it renders host values with {@code toString()}),
 * and the bootstrap classes that use ByteBuddy from the system ClassLoader
 * ({@link JavaAgentBootstrap}, {@link SpringRunAdvice}) find the relocated classes in the same JAR.
 * The agent's own {@code WatchPointManager} then works with a second copy of ByteBuddy loaded here;
 * the two copies never exchange ByteBuddy types (they only share the JVM's {@code Instrumentation}).
 * {@code AgentClassLoaderRelocationM8Test} and {@code JavaAgentRelocationConflictM8Test} pin this.
 *
 * <h3>The flight recorder is deliberately not relocated</h3>
 * {@code com.debugagent.metrics.*} stays un-relocated and is therefore parent-first here: the
 * {@link JavaAgentBootstrap} starts {@code MetricRecorder} at premain through the System
 * ClassLoader, and the inspector classes this loader loads later resolve the same class (one
 * ring buffer) instead of a private copy. The package is JDK-only for that reason. The runtime
 * switch ({@code com.debugagent.RuntimeSwitch}) is shared the same way for the same reason.
 */
public class AgentClassLoader extends URLClassLoader {

    /**
     * The relocated watch point registry and its record type, shared with the host class loader (see
     * {@link #loadClass}): the inlined advice creates the records through the host's loader, the manager
     * reads them through this one - they must be the same classes.
     */
    private static final List<String> WATCH_POINT_REGISTRY = List.of(
            "com.debugagent.internal.inspector.WatchPointHolder",
            "com.debugagent.internal.inspector.WatchPointRecord");

    static {
        // Ensure ClassLoader.registerAsParallelCapable for thread safety
        try {
            ClassLoader.registerAsParallelCapable();
        } catch (Throwable ignored) {
        }
    }

    public AgentClassLoader(URL[] urls, ClassLoader parent) {
        super(urls, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            // 1. Check if already loaded
            Class<?> c = findLoadedClass(name);
            if (c != null) {
                if (resolve) resolveClass(c);
                return c;
            }

            // 2. For relocated agent classes and agent launcher classes — child-first
            //    (load from our own JAR so Spring types resolve through parent app CL)
            //
            //    Relocated packages: com.debugagent.internal.* (shaded from com.debugagent.engine/inspector/etc.,
            //    and since M8 the agent's private copies of net.bytebuddy and com.fasterxml.jackson)
            //    Non-relocated classes that need Spring visibility (and their inner classes):
            //      - AgentLauncher, StandaloneInspectorFactory, AgentHttpServer
            //
            //    Bootstrap classes stay parent-first (only exist in system CL):
            //      - JavaAgentBootstrap, AgentConfig, AgentClassLoader, SpringRunAdvice
            //    Note: AgentConfig MUST stay parent-first so it's the same Class object
            //    in both system CL and child CL (passed as parameter across CLs).
            //
            //    Un-relocated JDK-only classes take the parent-first road (rule 3) and are therefore
            //    shared between the child CL and the system CL: com.debugagent.metrics.MetricRecorder
            //    (one ring buffer) and com.debugagent.RuntimeSwitch (one on/off gate for the HTTP server
            //    and the sampler).
            //
            //    One relocated class is parent-first for the same reason (M8 step 2): the watch point holder.
            //    WatchAdvice is inlined into host classes, so its code resolves WatchPointHolder through the
            //    host's class loader - the system CL's copy. The manager in this child CL must read the very
            //    same static registry, or add_watch_point says "active" and get_watch_results stays at 0
            //    (two registries). The holder is JDK-only, so sharing it is safe; its inner classes go with it.
            if (name.startsWith("com.debugagent.internal.") && WATCH_POINT_REGISTRY.stream().noneMatch(name::startsWith)) {
                try {
                    c = findClass(name);
                    if (resolve) resolveClass(c);
                    return c;
                } catch (ClassNotFoundException e) {
                    // Not in our JAR — fall through to parent
                }
            }
            if (name.startsWith("com.debugagent.javaagent.") &&
                !name.startsWith("com.debugagent.javaagent.JavaAgentBootstrap") &&
                !name.startsWith("com.debugagent.javaagent.AgentConfig") &&
                !name.startsWith("com.debugagent.javaagent.AgentClassLoader") &&
                !name.startsWith("com.debugagent.javaagent.SpringRunAdvice")) {
                try {
                    c = findClass(name);
                    if (resolve) resolveClass(c);
                    return c;
                } catch (ClassNotFoundException e) {
                    // Not in our JAR — fall through to parent
                }
            }

            // 3. For everything else — parent-first (standard delegation)
            return super.loadClass(name, resolve);
        }
    }
}
