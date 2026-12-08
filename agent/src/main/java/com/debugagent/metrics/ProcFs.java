package com.debugagent.metrics;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * The procfs readings of the default collector (Linux only): resident set size, OS threads and the
 * page size, plus the open file descriptors (Linux procfs, macOS {@code /dev/fd}). Everything is a small
 * file or a directory listing read directly - never a process spawn - and every failure is "not
 * available" ({@code null}). Paths and the platform flags are package-visible so tests can point the
 * reader at fixtures.
 */
final class ProcFs {

    /** Root of procfs; tests point it at a fixture directory. */
    static volatile String procRoot = "/proc";
    /** Whether the host is Linux; tests flip it to exercise the procfs branch on any OS. */
    static volatile boolean linux = detectLinux();
    /** Whether the host is macOS; {@code /dev/fd} lists the calling process's descriptors there. */
    static volatile boolean darwin = detectDarwin();
    /** The descriptor directory on macOS; tests point it at a fixture. */
    static volatile String devFd = "/dev/fd";

    /** Resolved page size in bytes; 0 = unknown. */
    private static volatile long pageSize;

    private ProcFs() {
    }

    static boolean detectLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    static boolean detectDarwin() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") || os.contains("darwin");
    }

    static boolean available() {
        return linux;
    }

    /** Resident set size from {@code /proc/self/statm} (second field, in pages). */
    static Double residentSetSize() {
        if (!available()) {
            return null;
        }
        try {
            String data = Files.readString(Paths.get(procRoot, "self/statm"));
            String[] fields = data.trim().split("\\s+");
            if (fields.length < 2) {
                return null;
            }
            long pages = Long.parseLong(fields[1]);
            long size = pageSize();
            return size == 0 ? null : (double) (pages * size);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Open file descriptors: {@code /proc/self/fd} on Linux, {@code /dev/fd} on macOS (both list the calling
     * process's descriptors incl. the listing's own, as with {@code ls}); {@code null} on Windows and on any
     * read failure.
     */
    static Double openFdCount() {
        if (available()) {
            return countEntries(Paths.get(procRoot, "self/fd"));
        }
        if (darwin) {
            return countEntries(Paths.get(devFd));
        }
        return null;
    }

    /** Number of entries in {@code /proc/self/task} = the OS threads of the process. */
    static Double taskCount() {
        if (!available()) {
            return null;
        }
        return countEntries(Paths.get(procRoot, "self/task"));
    }

    private static Double countEntries(Path dir) {
        try (Stream<Path> entries = Files.list(dir)) {
            return (double) entries.count();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Memory page size: {@code sun.misc.Unsafe.pageSize()} (the JDK's own value) and, without it,
     * {@code KernelPageSize} of the first mapping in {@code /proc/self/smaps}. Resolved once.
     */
    static long pageSize() {
        if (pageSize != 0) {
            return pageSize;
        }
        long resolved = resolvePageSize();
        if (resolved > 0) {
            pageSize = resolved;
        }
        return resolved;
    }

    private static long resolvePageSize() {
        try {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            java.lang.reflect.Field field = unsafe.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            int size = (Integer) unsafe.getMethod("pageSize").invoke(field.get(null));
            if (size > 0) {
                return size;
            }
        } catch (Throwable ignored) {
            // fall through to smaps
        }
        if (!available()) {
            return 0;
        }
        try (BufferedReader reader = Files.newBufferedReader(Paths.get(procRoot, "self/smaps"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("KernelPageSize:")) {
                    String[] parts = line.trim().split("\\s+");
                    long kb = Long.parseLong(parts[1]);
                    return kb * 1024;
                }
            }
        } catch (Throwable ignored) {
            // unknown
        }
        return 0;
    }
}
