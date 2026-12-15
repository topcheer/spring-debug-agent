package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import net.bytebuddy.matcher.ElementMatchers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.ClassMetadata;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Manages runtime method watch points using ByteBuddy bytecode instrumentation.
 *
 * This is the core "virtual breakpoint" feature. When a watch point is set,
 * ByteBuddy dynamically instruments the target method in the running JVM
 * to capture every invocation's arguments, return value, timing, and exceptions.
 */
@Component
public class WatchPointManager implements ApplicationContextAware {

    private static final Logger log = LoggerFactory.getLogger(WatchPointManager.class);

    private ApplicationContext ctx;
    private Instrumentation instrumentation;
    private final Set<String> instrumentedKeys = ConcurrentHashMap.newKeySet();

    /**
     * Longest class-path scan for one {@code search_loaded_classes}; cut here with a note. Package-visible for
     * tests. The budget covers the enumeration of the class path too (opening every jar: 2.2 to 4.6 s cold
     * on the demo's 559 jars, 0.5 s warm), so a cold first search on a very big class path can end with the
     * note and nothing found; the next one has the jars open.
     */
    static volatile long classpathScanBudgetMillis = 5_000;

    /** Reads a class file's header (name, flags). Package-private so a test can count the headers read. */
    interface ClassHeaderReader {
        ClassMetadata read(Resource resource) throws Exception;
    }

    /** The header reader of the class-path scan; null means Spring's caching metadata reader of the scan. */
    private ClassHeaderReader headerReader;

    /** Tests plug in a counting reader; null restores the default. */
    void setClassHeaderReader(ClassHeaderReader headerReader) {
        this.headerReader = headerReader;
    }

    /** Class entries at most per search; the answer then says it was truncated. */
    private static final int MAX_SEARCH_RESULTS = 30;
    private final Map<String, FieldWatchInfo> fieldWatchPoints = new ConcurrentHashMap<>();

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    // ==================== Watch Point Tools ====================

    @DebugTool(mutating = true, description = "Set a watch point (virtual breakpoint) on a method. When the method is called, its arguments, return value, and timing will be captured automatically. After setting this, ask the user to trigger the method, then use get_watch_results to see captured data.")
    public Map<String, Object> addWatchPoint(
            @ToolParam(description = "Fully qualified class name, e.g. 'com.example.service.OrderService'", required = true) String className,
            @ToolParam(description = "Method name to watch, e.g. 'createOrder'", required = true) String methodName
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            installAgentIfNeeded();

            String wpId = className + "#" + methodName;
            String instrumentationKey = wpId;

            // Activate in holder (makes the advice record)
            WatchPointHolder.activate(wpId, className, methodName);

            // Only instrument once per class+method
            if (!instrumentedKeys.contains(instrumentationKey)) {
                // Classes that are loaded already - every class of a running application - get the advice
                // through the redefinition API, before the load-time transformer below exists: the
                // AgentBuilder transformation adds a static initializer (ByteBuddy's Nexus) to the type, which
                // a JVMTI retransformation rejects ("class redefinition failed: attempted to add a method"),
                // so the class kept its old bytecode and the watch point never recorded (M8 step 2; located
                // with a minimal program on JDK 17 and 27).
                int retransformed = retransformLoadedClasses(instrumentation, className, methodName);

                // Classes loaded after this point get the advice at load time.
                new net.bytebuddy.agent.builder.AgentBuilder.Default()
                        .with(net.bytebuddy.agent.builder.AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                        .with(net.bytebuddy.agent.builder.AgentBuilder.TypeStrategy.Default.REDEFINE)
                        .type(ElementMatchers.named(className).or(ElementMatchers.nameStartsWith(className + "$")))
                        .transform((builder, td, cl, module, pd) ->
                                builder.visit(Advice.to(WatchAdvice.class)
                                        .on(ElementMatchers.named(methodName)))
                        )
                        .installOn(instrumentation);

                instrumentedKeys.add(instrumentationKey);
                log.info("ByteBuddy instrumentation installed for {}.{} ({} loaded class(es) retransformed)",
                        className, methodName, retransformed);
                result.put("instrumentedLoadedClasses", retransformed);
            } else {
                log.info("Watch point re-activated for {}.{} (instrumentation already in place)", className, methodName);
            }

            result.put("status", "active");
            result.put("watchPointId", wpId);
            result.put("message", "Watch point set on " + className + "." + methodName
                    + ". Trigger the method, then call get_watch_results to see captured data.");
            String warning = byteBuddyVersionWarning();
            if (warning != null) {
                result.put("warning", warning);
            }

        } catch (Exception e) {
            log.error("Failed to set watch point on {}.{}", className, methodName, e);
            result.put("error", e.getMessage());
            result.put("hint", "Make sure the class name is correct and the method exists. "
                    + "Use search_loaded_classes to find the correct class name.");
        }

        return result;
    }

    @DebugTool(description = "Get all captured invocations for a watch point. Returns the arguments, return value, and timing for each call that was made after the watch point was set.")
    public Map<String, Object> getWatchResults(
            @ToolParam(description = "Fully qualified class name", required = true) String className,
            @ToolParam(description = "Method name", required = true) String methodName
    ) {
        String wpId = className + "#" + methodName;
        Map<String, Object> result = new LinkedHashMap<>();

        List<WatchPointRecord> records = WatchPointHolder.getRecords(wpId);

        result.put("watchPointId", wpId);
        result.put("totalCapturedCalls", records.size());

        if (records.isEmpty()) {
            result.put("message", "No calls captured yet. Make sure the method has been invoked "
                    + "after the watch point was set. Ask the user to trigger the method.");
            return result;
        }

        List<Map<String, Object>> captures = new ArrayList<>();
        for (WatchPointRecord rec : records) {
            Map<String, Object> capture = new LinkedHashMap<>();
            capture.put("args", rec.getArgs());
            if (rec.getThrown() != null) {
                capture.put("thrown", rec.getThrown().getClass().getName()
                        + ": " + rec.getThrown().getMessage());
            } else {
                capture.put("returnValue", rec.getReturnValue());
            }
            capture.put("durationMs", rec.getDurationMs());
            captures.add(capture);
        }

        result.put("captures", captures);
        // Clear records after reading so subsequent calls get fresh data
        WatchPointHolder.clearRecords(wpId);
        return result;
    }

    @DebugTool(description = "List all currently active watch points.")
    public List<Map<String, Object>> listWatchPoints() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (String wpId : WatchPointHolder.getActiveWatchPointIds()) {
            WatchPointHolder.WatchPointInfo info = WatchPointHolder.getWatchPointInfo(wpId);
            if (info != null) {
                Map<String, Object> wp = new LinkedHashMap<>();
                wp.put("watchPointId", wpId);
                wp.put("className", info.getClassName());
                wp.put("methodName", info.getMethodName());
                wp.put("activeSince", new Date(info.getCreatedAt()).toString());
                result.add(wp);
            }
        }
        return result;
    }

    @DebugTool(mutating = true, description = "Remove a watch point. The method will no longer be monitored.")
    public Map<String, Object> removeWatchPoint(
            @ToolParam(description = "Fully qualified class name", required = true) String className,
            @ToolParam(description = "Method name", required = true) String methodName
    ) {
        String wpId = className + "#" + methodName;
        WatchPointHolder.deactivate(wpId);
        WatchPointHolder.clearRecords(wpId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "removed");
        result.put("watchPointId", wpId);
        return result;
    }

    // ==================== Variable / Field Tools ====================

    @DebugTool(description = "Read the current value of a specific field on a Spring bean. Useful for inspecting runtime state of injected services.")
    public Map<String, Object> getBeanFieldValue(
            @ToolParam(description = "Bean name or simple class name", required = true) String beanName,
            @ToolParam(description = "Field name to read", required = true) String fieldName
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        Object bean = resolveBean(beanName);

        if (bean == null) {
            result.put("error", "Bean not found: " + beanName);
            return result;
        }

        try {
            Class<?> clazz = bean.getClass();
            while (clazz != null && clazz != Object.class) {
                try {
                    Field field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    Object value = field.get(bean);
                    result.put("bean", bean.getClass().getSimpleName());
                    result.put("field", fieldName);
                    result.put("type", field.getType().getSimpleName());
                    if (SensitiveDataMasker.isSensitiveKey(fieldName) && value != null) {
                        result.put("value", SensitiveDataMasker.REDACTED);
                    } else if (value instanceof Map<?, ?> map) {
                        result.put("value", safeToString(SensitiveDataMasker.maskMap(map)));
                    } else {
                        result.put("value", SensitiveDataMasker.redactString(safeToString(value)));
                    }
                    return result;
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }
            result.put("error", "Field '" + fieldName + "' not found on bean " + beanName);
        } catch (Exception e) {
            result.put("error", e.getMessage());
        }

        return result;
    }

    // ==================== Class Discovery ====================

    @DebugTool(description = "Search for loaded classes by name pattern. Use this to find the correct fully-qualified class name before setting a watch point.")
    public List<Map<String, Object>> searchLoadedClasses(
            @ToolParam(description = "Search pattern (case-insensitive partial match)", required = true) String pattern
    ) {
        // A read-only tool never installs the ByteBuddy agent (M8, old defect 3): the Instrumentation is
        // the one the javaagent injected at premain, or the one a mutating watch point installed.
        Instrumentation current = instrumentation;
        if (current != null) {
            return searchLoadedClassesWithInstrumentation(current, pattern);
        }
        return searchClasspathClasses(pattern);
    }

    private List<Map<String, Object>> searchLoadedClassesWithInstrumentation(Instrumentation current, String pattern) {
        List<Map<String, Object>> result = new ArrayList<>();
        long start = System.nanoTime();
        Class<?>[] allClasses = current.getAllLoadedClasses();
        String lowerPattern = pattern.toLowerCase();
        int count = 0;
        boolean complete = true;

        for (Class<?> clazz : allClasses) {
            if (clazz.getName().toLowerCase().contains(lowerPattern)) {
                result.add(describeClass(clazz.getName(), clazz));
                count++;
                if (count >= MAX_SEARCH_RESULTS) {
                    result.add(truncatedNote());
                    complete = false;
                    break;
                }
            }
        }
        result.add(searchInfo("instrumentation", allClasses.length, -1, count, complete, elapsedMs(start),
                complete ? null : "at the cap of " + MAX_SEARCH_RESULTS + " matches"));
        return result;
    }

    /**
     * Class search without an Instrumentation (embedded mode before any watch point was set): the
     * classes are enumerated from the class path - directories and jars, including the nested jars of
     * a Boot fat jar - and the matching ones are loaded without initialization to list their methods.
     * Class names come from the class file headers, so nothing is loaded for the non-matching classes.
     *
     * <p>Three things keep this cheap on a big class path (the demo's: 143,000 class files in 559 jars took
     * 4.5 s per search when every file was opened and parsed):
     * <ul>
     *   <li>a pre-filter: a file whose path cannot contain the pattern is skipped unread. The JVM loads a
     *       class from the file of its own name, so the path is trusted; a pattern with other characters
     *       than letters, digits, {@code _ . $} gets no pre-filter;</li>
     *   <li>a time budget, {@link #classpathScanBudgetMillis}: the scan stops with a note that says so;</li>
     *   <li>a last entry with the source ({@code classpath} or {@code instrumentation}), the files seen,
     *       skipped and matched, the time taken and whether the list is complete.</li>
     * </ul>
     */
    private List<Map<String, Object>> searchClasspathClasses(String pattern) {
        List<Map<String, Object>> result = new ArrayList<>();
        String lowerPattern = pattern == null ? "" : pattern.toLowerCase();
        ClassLoader loader = ctx != null ? ctx.getClassLoader() : ClassUtils.getDefaultClassLoader();
        if (loader == null) {
            result.add(Map.of("error", "No class loader available to scan the class path."));
            return result;
        }
        long start = System.nanoTime();
        String probe = preFilterProbe(pattern);
        String probePath = probe == null ? null : probe.replace('.', '/');
        int scanned = 0;
        int skipped = 0;
        int skippedMultiRelease = 0;
        int matched = 0;
        int unreadable = 0;
        String firstUnreadable = null;
        boolean complete = true;
        String stopped = null;
        long budgetNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, classpathScanBudgetMillis));
        try {
            PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(loader);
            CachingMetadataReaderFactory readers = new CachingMetadataReaderFactory(resolver);
            ClassHeaderReader headerReader = this.headerReader != null ? this.headerReader
                    : resource -> readers.getMetadataReader(resource).getClassMetadata();
            for (Resource resource : resolver.getResources("classpath*:**/*.class")) {
                if ((scanned & 0xFF) == 0 && System.nanoTime() - start > budgetNanos) {
                    result.add(timeLimitNote(elapsedMs(start), scanned));
                    complete = false;
                    stopped = "before the time limit";
                    break;
                }
                // Multi-release shadow copies (META-INF/versions/N/...) are the same classes as the base path,
                // compiled for other Java versions; the class loader would never load them for this JVM, and
                // the metadata reader may not be able to read them (M10: ByteBuddy 1.18.17 ships Java 24 ones).
                if (isMultiReleaseCopy(resource)) {
                    skippedMultiRelease++;
                    continue;
                }
                scanned++;
                if (probe != null && !mayMatch(resource, probe, probePath)) {
                    skipped++;
                    continue;
                }
                ClassMetadata metadata;
                try {
                    metadata = headerReader.read(resource);
                } catch (Exception e) {
                    // One unreadable class file must neither hide the classes behind it nor pass for a complete
                    // scan: count it, keep going, and say so at the end.
                    unreadable++;
                    if (firstUnreadable == null) {
                        firstUnreadable = ReflectionHelper.describe(e);
                    }
                    continue;
                }
                String className = metadata.getClassName();
                if (!className.toLowerCase().contains(lowerPattern)) {
                    continue;
                }
                result.add(describeClass(className, metadata, loader));
                matched++;
                if (matched >= MAX_SEARCH_RESULTS) {
                    result.add(truncatedNote());
                    complete = false;
                    stopped = "at the cap of " + MAX_SEARCH_RESULTS + " matches";
                    break;
                }
            }
        } catch (Exception e) {
            result.add(Map.of("error", ReflectionHelper.describe(e)));
            complete = false;
            stopped = "at an error";
        }
        if (unreadable > 0) {
            complete = false;
            stopped = "at " + unreadable + " unreadable class file(s)";
            result.add(Map.of("note", unreadable + " class file(s) on the class path could not be read and are not"
                    + " in this list; the first: " + firstUnreadable));
        }
        Map<String, Object> info = searchInfo("classpath", scanned, skipped, matched, complete, elapsedMs(start), stopped);
        if (skippedMultiRelease > 0) {
            info.put("skippedMultiRelease", skippedMultiRelease);
        }
        result.add(info);
        return result;
    }

    /** Whether the resource is a multi-release copy under {@code META-INF/versions/<n>/}. */
    private static boolean isMultiReleaseCopy(Resource resource) {
        try {
            String path = resource.getURL().getPath();
            return path.contains("META-INF/versions/") || path.contains("META-INF\\versions\\");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The pattern as a path fragment to look for in a resource location, or null when it is not a plain class-name fragment. */
    private static String preFilterProbe(String pattern) {
        if (pattern == null || pattern.isEmpty()) {
            return null;
        }
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            boolean plain = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == '$';
            if (!plain) {
                return null;
            }
        }
        return pattern.toLowerCase();
    }

    /** Whether the resource's location can hold the pattern: as written, or with dots as path separators. */
    private static boolean mayMatch(Resource resource, String probe, String probePath) {
        String location;
        try {
            location = resource.getURL().toString().toLowerCase();
        } catch (IOException | RuntimeException e) {
            return true;
        }
        return location.contains(probe) || location.contains(probePath);
    }

    private static long elapsedMs(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    /** The last entry of every search: where the list came from and how complete it is. */
    private static Map<String, Object> searchInfo(String source, int scanned, int skipped, int matched,
                                                  boolean complete, long timeMs, String stopped) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("source", source);
        info.put("scannedClasses", scanned);
        if (skipped >= 0) {
            info.put("skippedByPreFilter", skipped);
        }
        info.put("matchedClasses", matched);
        info.put("timeMs", timeMs);
        info.put("complete", complete);
        if (stopped != null) {
            info.put("stopped", stopped);
        }
        if ("classpath".equals(source)) {
            info.put("note", "Classes enumerated from the class path, not the loaded classes: no Instrumentation is"
                    + " attached (the javaagent supplies one). Scanned " + scanned + " class files"
                    + (complete ? "." : " " + stopped + "; the list is incomplete.") + " Attach the javaagent"
                    + " (-javaagent) to search the loaded classes instead.");
        }
        return info;
    }

    private static Map<String, Object> timeLimitNote(long timeMs, int scanned) {
        Map<String, Object> note = new LinkedHashMap<>();
        note.put("note", "Scan stopped after " + timeMs + " ms (" + scanned
                + " class files seen): the class path holds more files than the time budget allows. Refine the pattern"
                + " (a longer name skips files without opening them), try again now that the jars are open, or"
                + " attach the javaagent, which lists the loaded classes instead of scanning the class path.");
        note.put("truncated", true);
        return note;
    }

    private static Map<String, Object> truncatedNote() {
        Map<String, Object> truncated = new LinkedHashMap<>();
        truncated.put("note", "Results truncated. Refine your search pattern for more specific results.");
        return truncated;
    }

    private static Map<String, Object> describeClass(String className, Class<?> clazz) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("className", className);
        info.put("simpleName", clazz.getSimpleName());
        info.put("isInterface", clazz.isInterface());
        info.put("isAnnotation", clazz.isAnnotation());
        try {
            info.put("methods", Arrays.stream(clazz.getDeclaredMethods())
                    .filter(m -> !m.isSynthetic())

                            // The public API first: a class with more than 20 methods keeps its tools and handlers in the list.

                    .sorted(Comparator.comparing(m -> !java.lang.reflect.Modifier.isPublic(m.getModifiers())))
                    .map(m -> m.getName() + "("
                            + Arrays.stream(m.getParameterTypes())
                            .map(Class::getSimpleName)
                            .reduce((a, b) -> a + ", " + b)
                            .orElse("")
                            + ")")
                    .limit(20)
                    .toList());
        } catch (Exception ignored) {
        }
        return info;
    }

    private static Map<String, Object> describeClass(String className, ClassMetadata metadata, ClassLoader loader) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("className", className);
        info.put("isInterface", metadata.isInterface());
        info.put("isAnnotation", metadata.isAnnotation());
        info.put("simpleName", className.substring(className.lastIndexOf('.') + 1));
        try {
            Class<?> clazz = Class.forName(className, false, loader);
            info.put("simpleName", clazz.getSimpleName());
            info.put("methods", Arrays.stream(clazz.getDeclaredMethods())
                    .filter(m -> !m.isSynthetic())

                            // The public API first: a class with more than 20 methods keeps its tools and handlers in the list.

                    .sorted(Comparator.comparing(m -> !java.lang.reflect.Modifier.isPublic(m.getModifiers())))
                    .map(m -> m.getName() + "("
                            + Arrays.stream(m.getParameterTypes())
                            .map(Class::getSimpleName)
                            .reduce((a, b) -> a + ", " + b)
                            .orElse("")
                            + ")")
                    .limit(20)
                    .toList());
        } catch (Throwable t) {
            info.put("methodsNote", "methods unavailable: " + ReflectionHelper.describe(t));
        }
        return info;
    }

    // ==================== Helpers ====================

    /**
     * Applies the watch advice to the classes that are loaded already: the named class and its nested classes.
     * ByteBuddy's redefinition API retransforms each class without changing its shape (the AgentBuilder
     * transformer adds a static initializer, which a retransformation cannot do), so the advice runs from
     * the next call on. Returns how many classes were retransformed; a class it cannot redefine (no class
     * file to read) is logged and skipped, and still gets the advice when it is loaded again.
     */
    /**
     * The warning for a JVM newer than the bundled ByteBuddy supports; the flag name and the text live in
     * {@link com.debugagent.ByteBuddyMode}, outside the relocated packages (the launcher side keeps the
     * documented names).
     */
    static String byteBuddyVersionWarning() {
        return com.debugagent.ByteBuddyMode.warningForThisJvm();
    }

    static int retransformLoadedClasses(Instrumentation instrumentation, String className, String methodName) {
        int retransformed = 0;
        for (Class<?> clazz : instrumentation.getAllLoadedClasses()) {
            String name = clazz.getName();
            if (!name.equals(className) && !name.startsWith(className + "$")) {
                continue;
            }
            try {
                ClassReloadingStrategy reloading = new ClassReloadingStrategy(instrumentation,
                        ClassReloadingStrategy.Strategy.RETRANSFORMATION);
                net.bytebuddy.dynamic.DynamicType.Unloaded<?> redefined;
                try {
                    redefined = new ByteBuddy().redefine(clazz)
                            .visit(Advice.to(WatchAdvice.class).on(ElementMatchers.named(methodName)))
                            .make();
                } catch (Exception noClassFile) {
                    // A class generated at runtime has no class file for its loader; the Instrumentation keeps it.
                    redefined = new ByteBuddy().redefine(clazz, ClassFileLocator.ForInstrumentation.of(instrumentation, clazz))
                            .visit(Advice.to(WatchAdvice.class).on(ElementMatchers.named(methodName)))
                            .make();
                }
                redefined.load(clazz.getClassLoader(), reloading);
                retransformed++;
            } catch (Exception e) {
                log.warn("Could not instrument the loaded class {} for the watch point on {}: {}",
                        name, methodName, e.toString());
            }
        }
        return retransformed;
    }

    private synchronized void installAgentIfNeeded() {
        if (instrumentation == null) {
            log.info("Installing ByteBuddy agent into current JVM...");
            instrumentation = ByteBuddyAgent.install();
            log.info("ByteBuddy agent installed successfully.");
        }
    }

    private Object resolveBean(String nameOrType) {
        // Try by bean name
        try {
            return ctx.getBean(nameOrType);
        } catch (Exception ignored) {
        }
        // Try by simple type name
        for (String beanName : ctx.getBeanDefinitionNames()) {
            Class<?> type = ctx.getType(beanName);
            if (type != null && type.getSimpleName().equalsIgnoreCase(nameOrType)) {
                try {
                    return ctx.getBean(beanName);
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private String safeToString(Object value) {
        if (value == null) return "null";
        String str = value.toString();
        if (str.length() > 500) {
            return str.substring(0, 500) + "... (truncated)";
        }
        return str;
    }

    @DebugTool(mutating = true, description = "Monitor a specific field on a bean for value changes. Each time the field value changes, the old value, new value, thread, and timestamp are captured. Useful for finding unexpected mutations.")
    public Map<String, Object> addFieldWatchPoint(
            @ToolParam(description = "Bean name", required = true) String beanName,
            @ToolParam(description = "Field name to monitor", required = true) String fieldName
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            if (ctx == null) {
                return ReflectionHelper.noSpringContext(); // javaagent JVM-only mode
            }
            Object bean = ctx.getBean(beanName);
            if (bean == null) {
                return Map.of("error", "Bean not found: " + beanName);
            }

            // Find the field in class hierarchy
            Class<?> clazz = bean.getClass();
            java.lang.reflect.Field field = null;
            while (clazz != null && field == null) {
                try {
                    field = clazz.getDeclaredField(fieldName);
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }

            if (field == null) {
                return Map.of("error", "Field '" + fieldName + "' not found on bean '" + beanName + "'");
            }

            field.setAccessible(true);
            Object currentValue = field.get(bean);

            String watchId = "field-" + beanName + "-" + fieldName;
            fieldWatchPoints.put(watchId, new FieldWatchInfo(beanName, fieldName, bean, field, currentValue));

            result.put("watchId", watchId);
            result.put("beanName", beanName);
            result.put("fieldName", fieldName);
            result.put("fieldType", field.getType().getSimpleName());
            result.put("currentValue", safeToString(currentValue));
            result.put("message", "Field watch point set. Use get_watch_results to see value changes. " +
                    "Note: field values are polled on each get_watch_results call.");

        } catch (Exception e) {
            result.put("error", ReflectionHelper.describe(e));
        }

        return result;
    }

    private static class FieldWatchInfo {
        final String beanName;
        final String fieldName;
        final Object bean;
        final java.lang.reflect.Field field;
        Object lastValue;
        final List<Map<String, Object>> changes = Collections.synchronizedList(new ArrayList<>());

        FieldWatchInfo(String beanName, String fieldName, Object bean, java.lang.reflect.Field field, Object initialValue) {
            this.beanName = beanName;
            this.fieldName = fieldName;
            this.bean = bean;
            this.field = field;
            this.lastValue = initialValue;
        }
    }
}
