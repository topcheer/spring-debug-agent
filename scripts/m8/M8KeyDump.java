package com.debugagent.tool;

// M8 step 2, rule K9: the key dump of spring-debug-agent.
//
// Lives in scripts/m8/M8KeyDump.java; scripts/m8_key_dump.sh copies it into the agent test tree of a
// throwaway export as ZzM8KeyDump.java, runs only this test with M8_CONTRACTS and DEBUG_AGENT_KEYS_OUT set,
// and deletes the copy again. Never commit the copy. Without the two variables the test does nothing.
//
// Every contract of the file (all 19) is a key, named by the CONTRACT tool name (an aliased tool is filed a
// second time under the name Spring registers it with, for the leader's checker, which looks the alias up); a
// contract tool Spring does not have is null. The tools Spring has run once with the sample_args of their contract (or {}), through the
// path DebugAgentEngine uses: the embedded mode's ToolRegistry (DebugAgentAutoConfiguration.toolRegistry with
// every inspector of the agent module, as the leader's inventory collector builds it) ->
// ToolExecutor.execute (M5 timeout, M3 redaction, M6 budget) -> SecretRedactor.redactToolOutput, exactly
// invokeAndRedact. The file DEBUG_AGENT_KEYS_OUT names gets {"<tool name Spring registers>": [top-level
// keys of the answer]} in the order the keys appear; an answer that is not a JSON object is recorded as
// ["<array>"], ["<string>"] and so on, never as an empty list.

import com.debugagent.autoconfigure.DebugAgentAutoConfiguration;
import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.inspector.*;
import com.debugagent.tool.annotation.DebugTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.support.GenericApplicationContext;

import java.lang.reflect.Method;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

class ZzM8KeyDump {

    private static final String REPO = "spring-debug-agent";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void dump() throws Exception {
        String contractsPath = System.getenv("M8_CONTRACTS");
        String outPath = System.getenv("DEBUG_AGENT_KEYS_OUT");
        if (contractsPath == null || contractsPath.isEmpty() || outPath == null || outPath.isEmpty()) {
            return;
        }
        JsonNode contracts = MAPPER.readTree(Files.readString(Paths.get(contractsPath), StandardCharsets.UTF_8));

        // The engine's configuration: property -> documented environment variable -> default.
        DebugAgentProperties props = new DebugAgentProperties();
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();

        ToolRegistry registry;
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            List<Object> inspectors = new ArrayList<>();
            for (Class<?> inspectorClass : inspectorClasses()) {
                Object inspector = inspectorClass.getDeclaredConstructor().newInstance();
                ctx.getBeanFactory().registerSingleton(inspectorClass.getName(), inspector);
                inspectors.add(inspector);
            }
            registerAHealthCheck(ctx);
            ctx.refresh();
            for (Object inspector : inspectors) {
                if (inspector instanceof ApplicationContextAware aware) {
                    aware.setApplicationContext(ctx);
                }
            }
            registry = new DebugAgentAutoConfiguration().toolRegistry(
                    ctx, props,
                    ctx.getBean(JvmInspector.class),
                    ctx.getBean(SpringInspector.class),
                    ctx.getBean(WatchPointManager.class),
                    ctx.getBean(EnvironmentInspector.class),
                    ctx.getBean(ClassloadingInspector.class),
                    ctx.getBean(SystemControlInspector.class),
                    ctx.getBean(MBeanInspector.class),
                    ctx.getBean(CompilationInspector.class),
                    ctx.getBean(EventInspector.class),
                    ctx.getBean(BeanGraphInspector.class));
        }
        ToolExecutor executor = new ToolExecutor(registry, props.getToolTimeoutSeconds(), props.getToolResultMaxChars());

        // Every contract of the file, keyed by the CONTRACT tool name (the leader's checker looks the
        // contract name up, or the port's alias); a contract tool Spring does not have is null.
        ObjectNode dump = MAPPER.createObjectNode();
        List<String> names = new ArrayList<>();
        contracts.fieldNames().forEachRemaining(names::add);
        names.removeIf(n -> n.startsWith("_"));
        Collections.sort(names);
        for (String name : names) {
            JsonNode contract = contracts.get(name);
            String localName = contract.path("aliases").path(REPO).asText(name);
            if (registry.getTool(localName) == null) {
                dump.putNull(name);
                System.err.println("m8 key dump: " + name + ": Spring does not have this tool (null)"
                        + (localName.equals(name) ? "" : " [alias " + localName + "]"));
                continue;
            }
            JsonNode sampleArgs = contract.path("sample_args");
            String arguments = sampleArgs.isObject() ? MAPPER.writeValueAsString(sampleArgs) : "{}";
            // Exactly DebugAgentEngine.invokeAndRedact: the executor's M5 timeout, M3 redaction and M6
            // budget, then the redaction of the serialized answer.
            String answer = SecretRedactor.redactToolOutput(executor.execute(localName, arguments));
            JsonNode tree = MAPPER.readTree(answer);
            ArrayNode keys = MAPPER.createArrayNode();
            if (tree.isObject()) {
                for (Iterator<String> it = tree.fieldNames(); it.hasNext(); ) {
                    keys.add(it.next());
                }
            } else {
                // Not an object: the shape itself is the finding, never an empty key list.
                keys.add("<" + (tree.isArray() ? "array" : tree.getNodeType().name().toLowerCase(Locale.ROOT)) + ">");
            }
            dump.set(name, keys);
            // An aliased tool is also filed under the name Spring registers it with: the leader's checker looks
            // the alias up (check.py find_tool), the contract name is what one queries by hand.
            if (!localName.equals(name)) {
                dump.set(localName, keys);
            }
            System.err.println("m8 key dump: " + name + (localName.equals(name) ? "" : " -> " + localName)
                    + " args=" + arguments + " keys=" + keys);
        }

        Path out = Paths.get(outPath).toAbsolutePath();
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.write(out, (MAPPER.writeValueAsString(dump) + "\n").getBytes(StandardCharsets.UTF_8));
        System.err.println("m8 key dump: wrote " + dump.size() + " tools to " + out);
    }

    /**
     * One registered health check, so get_health_detail has something to answer beyond "not found" (the leader's
     * baseline rule): Boot's actuator types by name. The agent has no actuator dependency; the test tree of this
     * repository holds stand-ins with the real names (HealthEndpoint, HealthContributorRegistry, Health). On an
     * export without them the tool answers the no-actuator shape, and the log says so.
     */
    private static void registerAHealthCheck(GenericApplicationContext ctx) {
        try {
            ClassLoader cl = ZzM8KeyDump.class.getClassLoader();
            Class<?> health = Class.forName("org.springframework.boot.actuate.health.Health", false, cl);
            Object up = health.getMethod("up").invoke(null);
            Object db = up.getClass().getMethod("withDetail", String.class, Object.class)
                    .invoke(up, "database", "H2 (m8 key dump)");
            Object built = up.getClass().getMethod("build").invoke(db);
            Class<?> registryType = Class.forName("org.springframework.boot.actuate.health.HealthContributorRegistry", false, cl);
            Class<?> endpointType = Class.forName("org.springframework.boot.actuate.health.HealthEndpoint", false, cl);
            Object registry = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[]{registryType},
                    (proxy, method, args) -> "getNames".equals(method.getName())
                            ? java.util.stream.Stream.of("db") : null);
            Object endpoint = endpointType.getConstructor(Map.class)
                    .newInstance(Map.of("db", built));
            ctx.getBeanFactory().registerSingleton("healthContributorRegistry", registry);
            ctx.getBeanFactory().registerSingleton("healthEndpoint", endpoint);
            System.err.println("m8 key dump: registered one health check (db) for get_health_detail");
        } catch (Exception e) {
            System.err.println("m8 key dump: no health check registered (" + e.getClass().getSimpleName()
                    + ": " + e.getMessage() + "); get_health_detail answers its no-actuator shape");
        }
    }

    /** Every concrete class of the inspector package that declares at least one {@code @DebugTool} (as the inventory collector does). */
    private static List<Class<?>> inspectorClasses() throws Exception {
        String pkg = "com.debugagent.inspector";
        String dir = pkg.replace('.', '/');
        ClassLoader cl = ZzM8KeyDump.class.getClassLoader();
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
                try (var jar = ((JarURLConnection) url.openConnection()).getJarFile()) {
                    for (var entry : Collections.list(jar.entries())) {
                        String entryName = entry.getName();
                        if (entryName.startsWith(dir + "/") && entryName.endsWith(".class")
                                && !entryName.substring(dir.length() + 1).contains("$")) {
                            names.add(entryName.substring(dir.length() + 1, entryName.length() - ".class".length()));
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
