package com.debugagent.tool;

import com.debugagent.tool.annotation.DebugTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.support.GenericApplicationContext;

import java.lang.reflect.Method;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Registry-path smoke test: every tool the engine offers (the list the LLM sees) is executed
 * through {@link ToolExecutor} with empty string-keyed arguments, exactly like a model that
 * omits every parameter, and no result may carry an exception-style error.
 *
 * <p>Before this test the tool bodies were only called directly with hand-made arguments, so a
 * tool that crashed with {@code {}} (or that only worked because its inspector was a Spring
 * bean) stayed green. The registry here is built the way {@code StandaloneInspectorFactory}
 * does it (no Spring Boot context, no auto-configuration, {@code new Inspector()} plus the
 * {@code ApplicationContextAware} callback), so this is the path the javaagent takes as well.
 *
 * <p>Two registries are covered:
 * <ul>
 *   <li>every inspector, context-aware ones given an empty {@code GenericApplicationContext}
 *       (embedded mode and javaagent mode inside a Spring app);</li>
 *   <li>the always-available inspectors of the JVM-only javaagent mode with NO context at all
 *       ({@code new StandaloneInspectorFactory(null, null)}).</li>
 * </ul>
 *
 * <p>Tools may answer with plain validation/dependency messages ("x is required", "not
 * available", "No ... beans registered"); they may never leak exception text. The offered count
 * is pinned so a newly added tool is executed automatically.
 */
class OfferedToolsSmokeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Everything the executor catches comes back as {@code {"error": "Error executing tool <name>: ..."}}. */
    private static final String EXECUTOR_EXCEPTION_PREFIX = "Error executing tool";

    /** Exception-style markers from the round contract (case-insensitive), plus Java-specific ones. */
    private static final List<String> FORBIDDEN = List.of(
            "ToolParam", "unhashable", "unexpected return", "LocalJumpError", "nil pointer",
            "null reference", "Object reference not set", "IndexOutOfRange", "KeyError",
            "AttributeError", "TypeError", "ValueError", "ArgumentNull", "InvalidCast", "StackTrace",
            "Exception", "undefined local variable", "NoMethodError", "NameError", "panic",
            // Java-specific exception text that does not contain the word "Exception"
            "cannot be cast", "because \"this.", "is null");

    /**
     * Tool count registered today: 109 after the M10 merges (261 tools; 83 + 132 slice tools replaced by
     * 24 + 39 merged tools). Raise the floor with every tool: a floor that stays lets a whole inspector
     * disappear unnoticed.
     */
    private static final int MIN_REGISTERED_TOOLS = 123;

    /** Offered = registered minus the 10 mutating tools hidden while the gate is off: 113 today (README). */
    private static final int MIN_OFFERED_TOOLS = 113;

    private static final long TOOL_TIMEOUT_SECONDS = 30;

    /** Inspector simple names {@code StandaloneInspectorFactory} creates without any Spring context. */
    private static final Set<String> ALWAYS_AVAILABLE = Set.of(
            "JvmInspector", "CompilationInspector", "ClassloadingInspector", "SystemControlInspector",
            "MBeanInspector", "EventInspector", "BeanGraphInspector", "ProfilingInspector",
            "ThreadPoolInspector", "TlsInspector", "OpenApiInspector", "ResourceLimitsInspector",
            "NetworkConfigInspector", "MetricHistoryInspector", "WatchPointManager");

    @Test
    void everyOfferedToolSurvivesEmptyArgumentsWithAnEmptySpringContext() throws Exception {
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            ToolRegistry registry = new ToolRegistry();
            for (Class<?> inspector : inspectorClasses()) {
                registry.register(newInspector(inspector, ctx));
            }
            // M10: the production registry merges the slice tools; without the merges this would count them.
            registry.applyMerges(MergedTools.ALL);

            assertTrue(registry.toolCount() >= MIN_REGISTERED_TOOLS,
                    "registered " + registry.toolCount() + " tools, expected at least " + MIN_REGISTERED_TOOLS);
            int offered = registry.getAllToolDefinitions().size();
            assertTrue(offered >= MIN_OFFERED_TOOLS,
                    "offered " + offered + " tools, expected at least " + MIN_OFFERED_TOOLS);

            smoke(registry, "all inspectors + empty Spring context");
        } finally {
            ToolRegistry.setAllowMutatingTools(false);
        }
    }

    @Test
    void toolsAvailableWithoutAnySpringContextAnswerWithPlainMessages() throws Exception {
        ToolRegistry.setAllowMutatingTools(false);
        try {
            ToolRegistry registry = new ToolRegistry();
            int inspectors = 0;
            for (Class<?> inspector : inspectorClasses()) {
                if (ALWAYS_AVAILABLE.contains(inspector.getSimpleName())) {
                    registry.register(newInspector(inspector, null));
                    inspectors++;
                }
            }
            assertTrue(inspectors == ALWAYS_AVAILABLE.size(),
                    "always-available inspectors found: " + inspectors + ", expected " + ALWAYS_AVAILABLE.size());
            smoke(registry, "javaagent JVM-only mode (no Spring context)");
        } finally {
            ToolRegistry.setAllowMutatingTools(false);
        }
    }

    // ==================== Harness ====================

    /** Executes every offered tool with {@code {}} and fails listing each exception-style answer. */
    private static void smoke(ToolRegistry registry, String label) {
        ToolExecutor executor = new ToolExecutor(registry);
        List<String> names = new ArrayList<>(registry.getAllToolNames());
        Collections.sort(names);
        List<String> violations = new ArrayList<>();
        int executed = 0;
        int errorAnswers = 0;
        for (String name : names) {
            ToolMethodInfo info = registry.getTool(name);
            if (info.isMutating()) {
                continue; // refused by the executor while the gate is off - covered by MutatingToolsGateTest
            }
            executed++;
            String result;
            try {
                result = execute(executor, name);
            } catch (Exception e) {
                violations.add(name + " -> " + e);
                continue;
            }
            for (String error : errorValues(result)) {
                errorAnswers++;
                System.out.println("[smoke] " + name + " -> " + error);
                if (isExceptionStyle(error)) {
                    violations.add(name + " -> " + error);
                }
            }
        }
        System.out.println("[smoke] " + label + ": " + executed + " offered tools executed, "
                + errorAnswers + " plain error answers, " + violations.size() + " violations");
        if (!violations.isEmpty()) {
            fail(violations.size() + " tool(s) answered with an exception-style error (" + label + "):\n  "
                    + String.join("\n  ", violations));
        }
    }

    private static boolean isExceptionStyle(String error) {
        if (error.startsWith(EXECUTOR_EXCEPTION_PREFIX)) {
            return true; // the tool threw - whatever the message says
        }
        String lower = error.toLowerCase(Locale.ROOT);
        for (String marker : FORBIDDEN) {
            if (lower.contains(marker.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** Runs one tool on a daemon thread so a hanging tool cannot hang the suite. */
    private static String execute(ToolExecutor executor, String name) throws Exception {
        FutureTask<String> task = new FutureTask<>(() -> executor.execute(name, "{}"));
        Thread thread = new Thread(task, "smoke-" + name);
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(TOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            task.cancel(true);
            throw new IllegalStateException("did not finish within " + TOOL_TIMEOUT_SECONDS + "s with {} "
                    + "(" + e.getClass().getSimpleName() + ")");
        }
    }

    /** Every textual {@code error} field anywhere in the result (top-level and nested per-item errors). */
    private static List<String> errorValues(String json) {
        List<String> out = new ArrayList<>();
        if (json == null) {
            return out;
        }
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (Exception truncated) {
            // Results over the budget are trimmed by the executor into valid JSON; an executor error never is.
            return json.startsWith("{\"error\":") ? List.of(json) : out;
        }
        collectErrors(root, out);
        return out;
    }

    private static void collectErrors(JsonNode node, List<String> out) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if ("error".equals(field.getKey()) && field.getValue().isTextual()) {
                    out.add(field.getValue().asText());
                } else {
                    collectErrors(field.getValue(), out);
                }
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                collectErrors(item, out);
            }
        }
    }

    // ==================== Registry built like StandaloneInspectorFactory ====================

    static Object newInspector(Class<?> inspector, org.springframework.context.ApplicationContext ctx)
            throws Exception {
        Object instance = inspector.getDeclaredConstructor().newInstance();
        if (ctx != null && instance instanceof ApplicationContextAware aware) {
            aware.setApplicationContext(ctx);
        }
        return instance;
    }

    /** Every concrete class of the inspector package that declares at least one {@code @DebugTool}. */
    static List<Class<?>> inspectorClasses() throws Exception {
        String pkg = "com.debugagent.inspector";
        String dir = pkg.replace('.', '/');
        ClassLoader cl = OfferedToolsSmokeTest.class.getClassLoader();
        Set<String> names = new TreeSet<>();
        for (URL url : Collections.list(cl.getResources(dir))) {
            if ("file".equals(url.getProtocol())) {
                try (Stream<Path> files = Files.list(Path.of(url.toURI()))) {
                    files.map(p -> p.getFileName().toString())
                            .filter(n -> n.endsWith(".class") && !n.contains("$"))
                            .map(n -> n.substring(0, n.length() - ".class".length()))
                            .forEach(names::add);
                }
            } else if ("jar".equals(url.getProtocol())) {
                try (JarFile jar = ((JarURLConnection) url.openConnection()).getJarFile()) {
                    for (JarEntry entry : Collections.list(jar.entries())) {
                        String entryName = entry.getName();
                        if (entryName.startsWith(dir + "/") && entryName.endsWith(".class")
                                && !entryName.substring(dir.length() + 1).contains("$")) {
                            int start = dir.length() + 1;
                            names.add(entryName.substring(start, entryName.length() - ".class".length()));
                        }
                    }
                }
            }
        }
        List<Class<?>> out = new ArrayList<>();
        for (String name : names) {
            Class<?> clazz = Class.forName(pkg + "." + name, false, cl);
            for (Method method : clazz.getDeclaredMethods()) {
                if (method.isAnnotationPresent(DebugTool.class)) {
                    out.add(clazz);
                    break;
                }
            }
        }
        return out;
    }
}
