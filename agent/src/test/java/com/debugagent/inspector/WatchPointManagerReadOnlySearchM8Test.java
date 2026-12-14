package com.debugagent.inspector;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.util.ClassUtils;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 old defect 3: {@code search_loaded_classes} is a read-only tool but called
 * {@code ByteBuddyAgent.install()}, self-attaching an agent into the JVM the first time it ran. It now
 * only uses an Instrumentation that is already there (the javaagent's, or the one a mutating watch
 * point installed) and otherwise scans the class path.
 */
class WatchPointManagerReadOnlySearchM8Test {

    private static Instrumentation instrumentationOf(WatchPointManager manager) throws Exception {
        Field field = WatchPointManager.class.getDeclaredField("instrumentation");
        field.setAccessible(true);
        return (Instrumentation) field.get(manager);
    }

    private static WatchPointManager managerOverTestClassPath() throws Exception {
        URL classes = Path.of("target/classes").toUri().toURL();
        URLClassLoader loader = new URLClassLoader(new URL[]{classes}, ClassUtils.getDefaultClassLoader());
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.setClassLoader(loader);
            ctx.refresh();
            WatchPointManager manager = new WatchPointManager();
            manager.setApplicationContext(ctx);
            return manager;
        }
    }

    @Test
    void oldDefect3_searchLoadedClassesNeverInstallsTheByteBuddyAgent() throws Exception {
        WatchPointManager manager = new WatchPointManager();
        assertNull(instrumentationOf(manager), "a fresh manager has no Instrumentation");

        manager.searchLoadedClasses("WatchPointManager");

        assertNull(instrumentationOf(manager),
                "a read-only tool must not self-attach the ByteBuddy agent into the JVM");
    }

    @Test
    @SuppressWarnings("unchecked")
    void oldDefect3_withoutInstrumentationTheClassPathIsSearchedInstead() throws Exception {
        WatchPointManager manager = managerOverTestClassPath();

        List<Map<String, Object>> result = manager.searchLoadedClasses("WatchPointManager");

        Map<String, Object> hit = result.stream()
                .filter(r -> "com.debugagent.inspector.WatchPointManager".equals(r.get("className")))
                .findFirst().orElseThrow(() -> new AssertionError("WatchPointManager not found in " + result));
        assertEquals("WatchPointManager", hit.get("simpleName"));
        assertEquals(false, hit.get("isInterface"));
        assertEquals(false, hit.get("isAnnotation"));
        List<String> methods = (List<String>) hit.get("methods");
        assertTrue(methods.contains("addWatchPoint(String, String)"), methods.toString());
        assertTrue(methods.contains("searchLoadedClasses(String)"), methods.toString());
        // Only matching class names are listed (plus the closing entry that names the source).
        assertTrue(result.stream().allMatch(r -> r.containsKey("note") || r.containsKey("source")
                || r.get("className").toString().toLowerCase().contains("watchpointmanager")), result.toString());
        assertEquals("classpath", result.get(result.size() - 1).get("source"), result.toString());
        assertNull(instrumentationOf(manager));
    }

    @Test
    void oldDefect3_instrumentationBranchIsUnchangedWhenTheJavaagentInjectsOne() throws Exception {
        // The javaagent injects its premain Instrumentation into the manager: that path still lists
        // loaded classes and never scans the class path (the injected instance is a stand-in here).
        WatchPointManager manager = new WatchPointManager();
        Field field = WatchPointManager.class.getDeclaredField("instrumentation");
        field.setAccessible(true);
        Instrumentation standIn = (Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(), new Class<?>[]{Instrumentation.class},
                (proxy, method, args) -> {
                    if ("getAllLoadedClasses".equals(method.getName())) {
                        return new Class<?>[]{String.class, WatchPointManager.class, java.util.List.class};
                    }
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) {
                        return false;
                    }
                    return null;
                });
        field.set(manager, standIn);

        List<Map<String, Object>> result = manager.searchLoadedClasses("WatchPointManager");

        assertEquals(2, result.size(), "one class and the closing source entry: " + result);
        assertEquals("com.debugagent.inspector.WatchPointManager", result.get(0).get("className"));
        assertFalse(result.get(0).containsKey("methodsNote"), result.toString());
        assertEquals("instrumentation", result.get(1).get("source"), result.toString());
    }
}
