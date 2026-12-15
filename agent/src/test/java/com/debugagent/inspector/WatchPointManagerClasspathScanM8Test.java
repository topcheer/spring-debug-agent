package com.debugagent.inspector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 step 1, addition (b): the read-only {@code search_loaded_classes} without an Instrumentation scans
 * the class path. On the demo's class path (143,000 class files in 559 jars) one search took 4.5 s
 * because every class file was opened and parsed to read its name. Now:
 *
 * <ul>
 *   <li><b>pre-filter</b>: a class file whose path cannot contain the pattern is skipped without
 *       opening it (the JVM loads a class from the file of its own name, so the path is trusted);</li>
 *   <li><b>time limit</b>: the scan stops after {@link WatchPointManager#classpathScanBudgetMillis} and
 *       says so;</li>
 *   <li><b>source</b>: every answer ends with an entry that says where the list came from
 *       ({@code instrumentation} or {@code classpath}), how many files were seen, skipped and matched,
 *       how long it took and whether it is complete.</li>
 * </ul>
 */
class WatchPointManagerClasspathScanM8Test {

    private static final Path REAL_CLASSES = Path.of("target/classes");
    private static final Path SAMPLE_CLASS = REAL_CLASSES.resolve("com/debugagent/inspector/WatchPointManager.class");

    @TempDir
    Path dir;

    private static WatchPointManager over(Path classesDir) throws Exception {
        URLClassLoader loader = new URLClassLoader(new URL[]{classesDir.toUri().toURL()}, ClassUtils.getDefaultClassLoader());
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.setClassLoader(loader);
            ctx.refresh();
            WatchPointManager manager = new WatchPointManager();
            manager.setApplicationContext(ctx);
            return manager;
        }
    }

    /** {@code count} copies of one class file under names that cannot match any real class name. */
    private int scatter(int count, String namePattern) throws IOException {
        Path target = dir.resolve("com/gen");
        Files.createDirectories(target);
        for (int i = 0; i < count; i++) {
            Files.copy(SAMPLE_CLASS, target.resolve(String.format(namePattern, i)), StandardCopyOption.REPLACE_EXISTING);
        }
        return count;
    }

    private static Map<String, Object> infoOf(List<Map<String, Object>> result) {
        Map<String, Object> last = result.get(result.size() - 1);
        assertNotNull(last.get("source"), "the last entry must be the search info: " + result);
        return last;
    }

    @Test
    void headersReadStayWithinTheHitsForAPatternWithoutDots() throws Exception {
        WatchPointManager manager = over(REAL_CLASSES);
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.core.type.classreading.CachingMetadataReaderFactory readers =
                new org.springframework.core.type.classreading.CachingMetadataReaderFactory();
        manager.setClassHeaderReader(resource -> {
            reads.incrementAndGet();
            return readers.getMetadataReader(resource).getClassMetadata();
        });

        List<Map<String, Object>> result = manager.searchLoadedClasses("WatchPointManager");

        long hits = result.stream().filter(r -> r.containsKey("className")).count();
        assertTrue(hits >= 1, result.toString());
        assertTrue(reads.get() <= hits + 2,
                "with a pattern without dots the class headers read (" + reads.get() + ") must stay within the hits ("
                        + hits + ") plus a small constant: " + result);
        // The answer says where the list came from.
        Map<String, Object> info = infoOf(result);
        assertEquals("classpath", info.get("source"));
        assertTrue(info.get("note").toString().contains("class path"), info.toString());
        assertTrue(info.get("note").toString().contains("not the loaded classes"), info.toString());
        assertEquals(true, info.get("complete"), result.toString());
        assertEquals(reads.get() + ((Number) info.get("skippedByPreFilter")).longValue(),
                ((Number) info.get("scannedClasses")).longValue(),
                "every file seen is either skipped by the pre-filter or read: " + result);
    }

    /** A class whose name exists nowhere else on the test class path, compiled into {@code dir} at test time. */
    private Path uniqueClass() throws IOException {
        Path src = dir.resolve("src/m10scan/UniqueScanned.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, "package m10scan; public class UniqueScanned { }");
        // --release 17: the test JVM's own compiler would write a class file of the running JDK's version, and
        // on JDK 24+ Spring 6.1's metadata reader cannot read it (ASM knows class files up to Java 23).
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17", "-d", dir.toString(), src.toString()));
        return dir.resolve("m10scan/UniqueScanned.class");
    }

    /** Copies of the class under {@code com/gen/<n>/}, each named like the class so the pre-filter lets it through. */
    private int scatterUnique(Path unique, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            Path target = dir.resolve(String.format("com/gen/%03d", i));
            Files.createDirectories(target);
            Files.copy(unique, target.resolve("UniqueScanned.class"), StandardCopyOption.REPLACE_EXISTING);
        }
        return count;
    }

    @Test
    void anUnreadableClassFileIsCountedAndTheScanGoesOn() throws Exception {
        Path unique = uniqueClass();
        int files = 6;
        scatterUnique(unique, files);
        WatchPointManager manager = over(dir);
        org.springframework.core.type.classreading.CachingMetadataReaderFactory readers =
                new org.springframework.core.type.classreading.CachingMetadataReaderFactory();
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        manager.setClassHeaderReader(resource -> {
            String url = resource.getURL().toString();
            if (!url.contains("/com/gen/")) {
                return readers.getMetadataReader(resource).getClassMetadata();
            }
            reads.incrementAndGet();
            if (url.contains("/com/gen/002/")) {
                throw new IllegalStateException("ASM ClassReader failed to parse class file (simulated)");
            }
            return readers.getMetadataReader(resource).getClassMetadata();
        });

        List<Map<String, Object>> result = manager.searchLoadedClasses("UniqueScanned");

        long hits = result.stream().filter(r -> r.containsKey("className")).count();
        assertEquals(files - 1 + 1, hits, "the original plus the copies behind the unreadable file: " + result);
        assertEquals(files, reads.get(), "every copy was offered to the reader: " + result);
        Map<String, Object> info = infoOf(result);
        assertEquals(false, info.get("complete"), "an unreadable file makes the scan incomplete: " + result);
        assertTrue(String.valueOf(info.get("stopped")).contains("1 unreadable class file"), info.toString());
        assertTrue(result.stream().anyMatch(r -> String.valueOf(r.get("note")).contains("could not be read")
                        && String.valueOf(r.get("note")).contains("simulated")),
                "the answer says what it could not read: " + result);
    }

    @Test
    void multiReleaseCopiesAreNotScanned() throws Exception {
        Path unique = uniqueClass();
        int files = 3;
        scatterUnique(unique, files);
        Path shadow = dir.resolve("META-INF/versions/24/com/gen");
        Files.createDirectories(shadow);
        Files.copy(unique, shadow.resolve("UniqueScanned.class"), StandardCopyOption.REPLACE_EXISTING);
        WatchPointManager manager = over(dir);
        org.springframework.core.type.classreading.CachingMetadataReaderFactory readers =
                new org.springframework.core.type.classreading.CachingMetadataReaderFactory();
        java.util.concurrent.atomic.AtomicInteger shadowReads = new java.util.concurrent.atomic.AtomicInteger();
        manager.setClassHeaderReader(resource -> {
            if (resource.getURL().toString().contains("META-INF/versions/")) {
                shadowReads.incrementAndGet();
            }
            return readers.getMetadataReader(resource).getClassMetadata();
        });

        List<Map<String, Object>> result = manager.searchLoadedClasses("UniqueScanned");

        assertEquals(0, shadowReads.get(), "the multi-release copy is never read: " + result);
        assertEquals(files + 1, result.stream().filter(r -> r.containsKey("className")).count(),
                "the original and the copies, not the shadow: " + result);
        Map<String, Object> info = infoOf(result);
        // The test class path's own jars carry multi-release copies too (80 of them), plus the one planted here.
        assertTrue(((Number) info.get("skippedMultiRelease")).intValue() >= 1, info.toString());
        assertEquals(true, info.get("complete"), result.toString());
    }

    @Test
    void thePartialScanIsSaidToBePartial() throws Exception {
        int files = scatter(3_000, "Class%05d.class");
        long saved = WatchPointManager.classpathScanBudgetMillis;
        WatchPointManager.classpathScanBudgetMillis = 1;
        try {
            List<Map<String, Object>> result = over(dir).searchLoadedClasses("class");
            Map<String, Object> info = infoOf(result);
            assertEquals(false, info.get("complete"), result.toString());
            assertTrue(info.get("note").toString().contains("is incomplete"), result.toString());
            assertEquals("before the time limit", info.get("stopped"), result.toString());
            assertTrue(info.get("note").toString().contains("Scanned " + ((Number) info.get("scannedClasses")).longValue()
                    + " class files"), "the note says how many files were seen: " + info);
            assertTrue(result.stream().anyMatch(r -> r.containsKey("note") && r.get("note").toString().contains("stopped")),
                    result.toString());
        } finally {
            WatchPointManager.classpathScanBudgetMillis = saved;
        }
    }

    private static long timed(Runnable action) {
        long t0 = System.nanoTime();
        action.run();
        return (System.nanoTime() - t0) / 1_000_000;
    }

    @Test
    void searchSaysWhereTheListCameFrom() throws Exception {
        List<Map<String, Object>> classpath = over(REAL_CLASSES).searchLoadedClasses("WatchPointManager");
        Map<String, Object> info = infoOf(classpath);
        assertEquals("classpath", info.get("source"));
        assertEquals(true, info.get("complete"), classpath.toString());
        assertTrue(((Number) info.get("scannedClasses")).longValue() > 0, classpath.toString());
        assertTrue(((Number) info.get("matchedClasses")).longValue() >= 1, classpath.toString());
        assertTrue(((Number) info.get("timeMs")).longValue() >= 0, classpath.toString());

        WatchPointManager manager = new WatchPointManager();
        Field field = WatchPointManager.class.getDeclaredField("instrumentation");
        field.setAccessible(true);
        field.set(manager, Proxy.newProxyInstance(Instrumentation.class.getClassLoader(), new Class<?>[]{Instrumentation.class},
                (proxy, method, args) -> "getAllLoadedClasses".equals(method.getName())
                        ? new Class<?>[]{String.class, WatchPointManager.class}
                        : null));
        List<Map<String, Object>> loaded = manager.searchLoadedClasses("WatchPointManager");
        Map<String, Object> loadedInfo = infoOf(loaded);
        assertEquals("instrumentation", loadedInfo.get("source"));
        assertEquals(2, ((Number) loadedInfo.get("scannedClasses")).longValue(), loaded.toString());
        assertEquals(1, ((Number) loadedInfo.get("matchedClasses")).longValue(), loaded.toString());
    }

    @Test
    void preFilterSkipsFilesThatCannotMatchWithoutOpeningThem() throws Exception {
        int files = scatter(2_000, "Class%05d.class");
        WatchPointManager manager = over(dir);

        long ms = timed(() -> {
            List<Map<String, Object>> result = manager.searchLoadedClasses("zzznomatch");
            Map<String, Object> info = infoOf(result);
            assertEquals(0, ((Number) info.get("matchedClasses")).longValue(), result.toString());
            assertEquals(true, info.get("complete"), result.toString());
            assertEquals(1, result.size(), "no class entry for a pattern that matches nothing: " + result);
            // The parent class path is searched too, so more files are seen; none of them may be opened.
            long scanned = ((Number) info.get("scannedClasses")).longValue();
            assertTrue(scanned >= files, "the " + files + " scattered files must be among those seen: " + result);
            assertEquals(scanned, ((Number) info.get("skippedByPreFilter")).longValue(),
                    "every file whose name cannot hold the pattern is skipped unread: " + result);
        });
        assertTrue(ms < 2_000, "2,000 files that are never opened must not take " + ms + " ms");
    }

    @Test
    void preFilterKeepsEveryRealMatch() throws Exception {
        WatchPointManager manager = over(REAL_CLASSES);
        for (String pattern : new String[]{"WatchPointManager", "watchpointmanager", "debugagent.inspector.WatchPointManager",
                "inspector.WatchPoint", ".WatchPointManager"}) {
            List<Map<String, Object>> result = manager.searchLoadedClasses(pattern);
            assertTrue(result.stream().anyMatch(r -> "com.debugagent.inspector.WatchPointManager".equals(r.get("className"))),
                    "pattern " + pattern + " must still find the class: " + result);
            assertEquals(true, infoOf(result).get("complete"), pattern + ": " + result);
        }
        // A pattern with characters that cannot occur in a class name disables the pre-filter (nothing matches, nothing breaks).
        List<Map<String, Object>> odd = manager.searchLoadedClasses("Watch Point");
        assertEquals(0, ((Number) infoOf(odd).get("matchedClasses")).longValue(), odd.toString());
        assertEquals(0, ((Number) infoOf(odd).get("skippedByPreFilter")).longValue(), odd.toString());
        assertNull(odd.stream().filter(r -> r.containsKey("error")).findFirst().orElse(null), odd.toString());
    }

    @Test
    void scanStopsAtTheTimeBudgetAndSaysSo() throws Exception {
        int files = scatter(3_000, "Class%05d.class");
        long saved = WatchPointManager.classpathScanBudgetMillis;
        WatchPointManager.classpathScanBudgetMillis = 1;
        try {
            WatchPointManager manager = over(dir);
            // "class" is in every file name, so the pre-filter lets every file through to be opened.
            long ms = timed(() -> {
                List<Map<String, Object>> result = manager.searchLoadedClasses("class");
                Map<String, Object> info = infoOf(result);
                assertEquals(false, info.get("complete"), "the budget must cut the scan: " + result);
                assertTrue(((Number) info.get("scannedClasses")).longValue() < files,
                        "the scan must stop before the last file: " + result);
                assertTrue(result.stream().anyMatch(r -> r.containsKey("note")
                                && r.get("note").toString().contains("stopped")),
                        "a note must say the scan was stopped: " + result);
                assertEquals("classpath", info.get("source"));
            });
            assertTrue(ms < 10_000, "a cut scan must not read every file anyway (took " + ms + " ms)");
        } finally {
            WatchPointManager.classpathScanBudgetMillis = saved;
        }
    }
}
