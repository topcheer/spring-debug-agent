package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.lang.management.*;
import java.util.*;
import javax.management.ObjectName;

/**
 * JVM-level diagnostic tools.
 * Uses java.lang.management MXBeans to access JVM internals directly.
 */
@Component
public class JvmInspector {

    // ==================== Thread Tools ====================

    @DebugTool(description = "Get a summary of all thread states. Returns counts of RUNNABLE, BLOCKED, WAITING, TIMED_WAITING, etc. Use this first to get an overview of thread health.")
    public Map<String, Object> getThreadSummary() {
        ThreadMXBean tb = ManagementFactory.getThreadMXBean();
        Map<String, Object> result = new LinkedHashMap<>();

        int totalThreads = tb.getThreadCount();
        result.put("totalThreadCount", totalThreads);
        result.put("daemonThreadCount", tb.getDaemonThreadCount());
        result.put("peakThreadCount", tb.getPeakThreadCount());

        // Count by state
        Map<Thread.State, Integer> stateCounts = new LinkedHashMap<>();
        long[] allIds = tb.getAllThreadIds();
        for (long id : allIds) {
            ThreadInfo info = tb.getThreadInfo(id);
            if (info != null) {
                stateCounts.merge(info.getThreadState(), 1, Integer::sum);
            }
        }
        result.put("threadStates", stateCounts);

        // Deadlock check
        long[] deadlocks = tb.findDeadlockedThreads();
        result.put("deadlockedThreads", deadlocks != null ? deadlocks.length : 0);

        // Contract get_thread_summary (docs/design/m8-rules.md): the common keys next to the camelCase ones.
        // threads is null: the JVM gives states and counts, not names, unless asked (get_thread_dump).
        result.put("total_threads", totalThreads);
        result.put("threads", null);
        result.put("threads_truncated", null);
        result.put("thread_states", new LinkedHashMap<>(stateCounts));
        result.put("daemon_threads", tb.getDaemonThreadCount());
        result.put("peak_threads", tb.getPeakThreadCount());

        return result;
    }

    @DebugTool(description = "Get detailed thread dump with stack traces. Use this to investigate blocked threads, deadlocks, or high CPU usage.")
    public List<Map<String, Object>> getThreadDump(
            @ToolParam(description = "Whether to include full stack traces (default true)") Boolean includeStack,
            @ToolParam(description = "Filter to only show threads in this state (e.g. BLOCKED, WAITING). Leave empty for all.") String stateFilter
    ) {
        ThreadMXBean tb = ManagementFactory.getThreadMXBean();
        boolean withStack = includeStack == null || includeStack;
        int maxDepth = withStack ? 100 : 0;

        ThreadInfo[] threads = tb.dumpAllThreads(true, true, maxDepth);
        List<Map<String, Object>> result = new ArrayList<>();

        for (ThreadInfo info : threads) {
            if (stateFilter != null && !stateFilter.isBlank()
                    && !info.getThreadState().name().equalsIgnoreCase(stateFilter)) {
                continue;
            }

            Map<String, Object> thread = new LinkedHashMap<>();
            thread.put("name", info.getThreadName());
            thread.put("threadId", info.getThreadId());
            thread.put("state", info.getThreadState().name());
            thread.put("blockedCount", info.getBlockedCount());
            thread.put("waitedCount", info.getWaitedCount());
            thread.put("blockedTime", info.getBlockedTime());
            thread.put("waitedTime", info.getWaitedTime());

            if (info.getLockName() != null) {
                thread.put("waitingOnLock", info.getLockName());
                thread.put("lockOwner", info.getLockOwnerName());
            }

            if (withStack) {
                StackTraceElement[] stack = info.getStackTrace();
                List<String> stackLines = new ArrayList<>();
                int limit = Math.min(stack.length, 30);
                for (int i = 0; i < limit; i++) {
                    stackLines.add(stack[i].toString());
                }
                if (stack.length > limit) {
                    stackLines.add("... " + (stack.length - limit) + " more frames");
                }
                thread.put("stackTrace", stackLines);
            }

            result.add(thread);
        }

        return result;
    }

    @DebugTool(description = "Find deadlocked threads with the JVM's own lock graph, and the threads blocked on a lock right now with the lock and its owner.")
    public Map<String, Object> detectDeadlocks() {
        ThreadMXBean tb = ManagementFactory.getThreadMXBean();
        long[] deadlockedIds = tb.findDeadlockedThreads();
        boolean detected = deadlockedIds != null && deadlockedIds.length > 0;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deadlockDetected", detected);

        // The threads in the deadlock: the camelCase list as before M8, and the contract's list.
        Map<Long, ThreadInfo> deadlockedInfos = new LinkedHashMap<>();
        if (detected) {
            for (long id : deadlockedIds) {
                ThreadInfo info = tb.getThreadInfo(id);
                if (info != null) {
                    deadlockedInfos.put(id, info);
                }
            }
        }
        List<Map<String, Object>> deadlockedThreads = new ArrayList<>();
        List<Map<String, Object>> deadlocked = new ArrayList<>();
        for (ThreadInfo info : deadlockedInfos.values()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", info.getThreadName());
            t.put("state", info.getThreadState());
            t.put("waitingOnLock", info.getLockName());
            t.put("lockOwner", info.getLockOwnerName());
            List<String> stack = new ArrayList<>();
            for (StackTraceElement el : info.getStackTrace()) {
                stack.add(el.toString());
            }
            t.put("stackTrace", stack);
            deadlockedThreads.add(t);

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", info.getThreadName());
            entry.put("state", info.getThreadState().name());
            entry.put("waiting_on_lock", info.getLockName());
            entry.put("lock_owner", info.getLockOwnerName());
            List<String> frames = new ArrayList<>();
            for (int i = 0; i < Math.min(20, stack.size()); i++) {
                frames.add(stack.get(i));
            }
            entry.put("stack_trace", frames);
            deadlocked.add(entry);
        }
        result.put("deadlockedThreads", deadlockedThreads);

        // Every thread blocked on a monitor right now, with the lock and its owner.
        List<Map<String, Object>> waiting = new ArrayList<>();
        for (ThreadInfo info : tb.dumpAllThreads(false, false, 0)) {
            if (info.getThreadState() != Thread.State.BLOCKED) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("thread_id", info.getThreadId());
            entry.put("thread_name", info.getThreadName());
            entry.put("waiting_on_lock", info.getLockName());
            entry.put("lock_owner", info.getLockOwnerName());
            // The JVM measures a lock wait only with contention monitoring on; -1 means "not measured".
            Long waited = tb.isThreadContentionMonitoringEnabled() && info.getBlockedTime() >= 0
                    ? info.getBlockedTime() : null;
            entry.put("wait_ms", waited);
            waiting.add(entry);
        }

        int cycles = cycleCount(deadlockedInfos);
        String risk = detected ? "high" : waiting.isEmpty() ? "none" : "elevated";

        // Contract detect_deadlock (docs/design/m8-rules.md).
        result.put("deadlock_detected", detected);
        result.put("detection", "runtime");
        result.put("blocked_thread_count", waiting.size());
        result.put("deadlocked_threads", deadlocked);
        result.put("waiting_threads", waiting);
        result.put("cycle_count", cycles);
        result.put("risk_level", risk);
        result.put("recommendation", recommendation(detected, cycles, waiting));
        if (!detected) {
            result.put("message", "No deadlocks detected.");
        }
        return result;
    }

    /** Cycles among the deadlocked threads: connected components of the graph thread -> owner of the lock it waits for. */
    private static int cycleCount(Map<Long, ThreadInfo> deadlocked) {
        Map<Long, Long> parent = new HashMap<>();
        for (Long id : deadlocked.keySet()) {
            parent.put(id, id);
        }
        for (ThreadInfo info : deadlocked.values()) {
            Long owner = info.getLockOwnerId();
            if (owner != null && parent.containsKey(owner)) {
                parent.put(root(parent, info.getThreadId()), root(parent, owner));
            }
        }
        Set<Long> roots = new HashSet<>();
        for (Long id : parent.keySet()) {
            roots.add(root(parent, id));
        }
        return roots.size();
    }

    private static Long root(Map<Long, Long> parent, Long id) {
        Long current = id;
        while (!parent.get(current).equals(current)) {
            current = parent.get(current);
        }
        return current;
    }

    private static String recommendation(boolean detected, int cycles, List<Map<String, Object>> waiting) {
        if (detected) {
            return cycles + " deadlock cycle(s) hold " + "the listed thread(s) for good: take a thread dump (get_thread_dump),"
                    + " fix the lock order and restart.";
        }
        if (!waiting.isEmpty()) {
            return waiting.size() + " thread(s) are blocked on a lock; look at the owners with get_thread_dump."
                    + " Blocking alone is not a deadlock.";
        }
        return "No thread waits for a lock: nothing to do.";
    }

    @DebugTool(description = "Get CPU time consumed by each thread. Useful for finding CPU-intensive threads.")
    public List<Map<String, Object>> getCpuConsumingThreads(
            @ToolParam(description = "Maximum number of threads to return (default 10)") Integer limit
    ) {
        ThreadMXBean tb = ManagementFactory.getThreadMXBean();
        if (!tb.isThreadCpuTimeSupported()) {
            return List.of(Map.of("error", "Thread CPU time is not supported by this JVM"));
        }
        tb.setThreadCpuTimeEnabled(true);

        int max = limit != null ? limit : 10;
        long[] ids = tb.getAllThreadIds();

        List<Map<String, Object>> threads = new ArrayList<>();
        for (long id : ids) {
            long cpuTime = tb.getThreadCpuTime(id);
            long userTime = tb.getThreadUserTime(id);
            ThreadInfo info = tb.getThreadInfo(id);
            if (info != null && cpuTime >= 0) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("name", info.getThreadName());
                t.put("state", info.getThreadState().name());
                t.put("cpuTimeMs", cpuTime / 1_000_000);
                t.put("userTimeMs", userTime / 1_000_000);
                threads.add(t);
            }
        }

        threads.sort((a, b) -> Long.compare(
                (Long) b.get("cpuTimeMs"), (Long) a.get("cpuTimeMs")));

        return threads.subList(0, Math.min(max, threads.size()));
    }

    // ==================== Memory Tools ====================

    @DebugTool(description = "Get JVM heap and non-heap memory usage summary, including eden, survivor, old gen breakdown.")
    public Map<String, Object> getMemorySummary() {
        MemoryMXBean mb = ManagementFactory.getMemoryMXBean();
        Map<String, Object> result = new LinkedHashMap<>();

        // Heap
        MemoryUsage heap = mb.getHeapMemoryUsage();
        result.put("heap", formatMemoryUsage(heap));

        // Non-heap
        MemoryUsage nonHeap = mb.getNonHeapMemoryUsage();
        result.put("nonHeap", formatMemoryUsage(nonHeap));

        // Object pending finalization
        result.put("objectsPendingFinalization", mb.getObjectPendingFinalizationCount());

        // Detailed memory pools (Eden, Survivor, Old, Metaspace, etc.)
        Map<String, Object> pools = new LinkedHashMap<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryUsage usage = pool.getUsage();
            if (usage != null) {
                Map<String, Object> poolInfo = formatMemoryUsage(usage);
                poolInfo.put("type", pool.getType().name());
                pools.put(pool.getName(), poolInfo);
            }
        }
        result.put("memoryPools", pools);

        return result;
    }

    @DebugTool(description = "Get GC (garbage collection) statistics: collections and stop time summed and per collector, and the live heap size.")
    public Map<String, Object> getGcStats() {
        // Contract get_gc_stats (docs/design/m8-rules.md): the per-collector list the tool returned before M8
        // moves unchanged to spring.collectors; the common keys sum it. The JVM reports the collector's elapsed
        // time, an upper bound of the stop time, which spring.pause_time_is_upper_bound says.
        List<Map<String, Object>> collectors = new ArrayList<>();
        Map<String, Object> generationCounts = new LinkedHashMap<>();
        long collectionCount = 0;
        long pauseTotalMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("name", gc.getName());
            info.put("collectionCount", gc.getCollectionCount());
            info.put("collectionTimeMs", gc.getCollectionTime());
            info.put("memoryPools", Arrays.asList(gc.getMemoryPoolNames()));
            collectors.add(info);
            generationCounts.put(gc.getName(), gc.getCollectionCount());
            collectionCount += Math.max(0, gc.getCollectionCount());
            pauseTotalMs += Math.max(0, gc.getCollectionTime());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("collection_count", collectionCount);
        result.put("generation_counts", generationCounts);
        result.put("pause_total_ms", pauseTotalMs);
        result.put("heap_size_bytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        result.put("last_gc", null);
        result.put("error", null);

        Map<String, Object> spring = new LinkedHashMap<>();
        spring.put("collectors", collectors);
        spring.put("pause_time_is_upper_bound", true);
        result.put("spring", spring);
        return result;
    }

    // ==================== Runtime Info ====================

    @DebugTool(description = "Get JVM runtime info: Java version, JVM name, uptime, loaded classes, available processors, etc.")
    public Map<String, Object> getRuntimeInfo() {
        RuntimeMXBean rt = ManagementFactory.getRuntimeMXBean();
        Runtime runtime = Runtime.getRuntime();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("javaVersion", rt.getVmVersion());
        result.put("javaVendor", rt.getVmVendor());
        result.put("jvmName", rt.getVmName());
        result.put("uptimeMs", rt.getUptime());
        result.put("uptimeHuman", formatDuration(rt.getUptime()));

        result.put("availableProcessors", runtime.availableProcessors());

        // Class loading
        ClassLoadingMXBean cl = ManagementFactory.getClassLoadingMXBean();
        result.put("loadedClassCount", cl.getLoadedClassCount());
        result.put("totalLoadedClassCount", cl.getTotalLoadedClassCount());
        result.put("unloadedClassCount", cl.getUnloadedClassCount());

        // JVM arguments
        result.put("jvmArguments", rt.getInputArguments());

        return result;
    }

    // ==================== Helpers ====================

    private Map<String, Object> formatMemoryUsage(MemoryUsage usage) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("used", formatBytes(usage.getUsed()));
        m.put("usedBytes", usage.getUsed());
        m.put("committed", formatBytes(usage.getCommitted()));
        m.put("committedBytes", usage.getCommitted());
        m.put("max", formatBytes(usage.getMax()));
        m.put("maxBytes", usage.getMax());
        if (usage.getMax() > 0) {
            double usedPct = (double) usage.getUsed() / usage.getMax() * 100;
            m.put("usedPercent", String.format("%.1f%%", usedPct));
        }
        return m;
    }

    private String formatBytes(long bytes) {
        if (bytes < 0) return "undefined";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    // ==================== Heap Histogram & Buffer Tools ====================

    private static final int MAX_HISTOGRAM_CLASSES = 200;
    private static final long HISTOGRAM_COOLDOWN_MS = 5_000L;
    private volatile long lastHistogramAtMs;
    private volatile List<Map<String, Object>> cachedHistogram;

    @DebugTool(description = "Get heap histogram: object count and estimated size per class. Useful for finding memory leaks by identifying classes with unusually high instance counts. Uses com.sun.management的热点 API or falls back to instrumentation estimate.")
    public List<Map<String, Object>> getHeapHistogram(
            @ToolParam(description = "Maximum number of classes to return (default 30, max 200, sorted by size)") Integer limit
    ) {
        List<Map<String, Object>> result = new ArrayList<>();
        try {
            int max = limit != null && limit > 0 ? Math.min(limit, MAX_HISTOGRAM_CLASSES) : 30;
            long now = System.currentTimeMillis();
            List<Map<String, Object>> cached = this.cachedHistogram;
            if (cached != null && now - lastHistogramAtMs < HISTOGRAM_COOLDOWN_MS) {
                return cached.size() > max ? new ArrayList<>(cached.subList(0, max)) : new ArrayList<>(cached);
            }

            // Try com.sun.management.ThreadMXBean (HotSpot-specific) for per-thread allocation
            // For heap classes, we use the diagnostic command via reflection
            // Fallback: use BufferPoolMXBean for direct buffer stats

            // Try using the internal hotspot diagnostic MBean for class histogram
            try {
                java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
                // Use reflection to call diagnosticCommands on com.sun.management:type=DiagnosticCommand
                javax.management.MBeanServer server = ManagementFactory.getPlatformMBeanServer();
                ObjectName diagName = new ObjectName("com.sun.management:type=DiagnosticCommand");
                String output = (String) server.invoke(diagName, "gcClassHistogram",
                        new Object[]{null}, new String[]{"[Ljava.lang.String;"});

                // Parse output: lines like " num:  instances  bytes  class name"
                String[] lines = output.split("\n");
                for (String line : lines) {
                    line = line.trim();
                    if (line.matches("\\d+:\\s+\\d+\\s+\\d+\\s+.*")) {
                        String[] parts = line.split("\\s+", 4);
                        if (parts.length >= 4) {
                            Map<String, Object> entry = new LinkedHashMap<>();
                            entry.put("rank", Integer.parseInt(parts[0].replace(":", "")));
                            entry.put("instanceCount", Long.parseLong(parts[1]));
                            entry.put("sizeBytes", Long.parseLong(parts[2]));
                            entry.put("sizeFormatted", formatBytes(Long.parseLong(parts[2])));
                            entry.put("className", parts[3]);
                            result.add(entry);
                        }
                    }
                }
                this.cachedHistogram = List.copyOf(result);
                this.lastHistogramAtMs = System.currentTimeMillis();
                // Truncate to limit
                if (result.size() > max) {
                    result = new ArrayList<>(result.subList(0, max));
                }
                return result;
            } catch (Exception diagEx) {
                // Diagnostic command not available — fall through to estimate
            }

            // Fallback: return a message about what's needed
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("note", "Heap histogram requires HotSpot DiagnosticCommand MBean (not available in this JVM).");
            fallback.put("alternative", "Use get_memory_usage for memory pool details, or use trigger_gc + before/after comparison.");
            result.add(fallback);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("error", e.getMessage());
            result.add(error);
        }
        return result;
    }

    @DebugTool(description = "Get DirectByteBuffer and MappedByteBuffer pool statistics. Tracks direct memory usage which is not visible in normal heap stats and is a common source of memory leaks.")
    public Map<String, Object> getBufferPoolStats() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            List<java.lang.management.BufferPoolMXBean> pools =
                    ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class);

            List<Map<String, Object>> poolStats = new ArrayList<>();
            for (java.lang.management.BufferPoolMXBean pool : pools) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("name", pool.getName());
                p.put("count", pool.getCount());
                p.put("memoryUsed", formatBytes(pool.getMemoryUsed()));
                p.put("memoryUsedBytes", pool.getMemoryUsed());
                p.put("totalCapacity", formatBytes(pool.getTotalCapacity()));
                p.put("totalCapacityBytes", pool.getTotalCapacity());
                poolStats.add(p);
            }

            result.put("bufferPools", poolStats);
            result.put("poolCount", poolStats.size());

            // Add netty direct memory estimate if Netty is present
            try {
                Class<?> cleanerClass = Class.forName("io.netty.util.internal.CleanerJava9", false, Thread.currentThread().getContextClassLoader());
                result.put("nettyDetected", true);
            } catch (ClassNotFoundException notNetty) {
                // Not using Netty — that's fine
            }
        } catch (Exception e) {
            result.put("error", e.getMessage());
        }
        return result;
    }

    private String formatDuration(long ms) {
        long seconds = ms / 1000;
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long secs = seconds % 60;
        if (hours > 0) return String.format("%dh %dm %ds", hours, minutes, secs);
        if (minutes > 0) return String.format("%dm %ds", minutes, secs);
        return String.format("%ds", secs);
    }

    // ==================== System Properties ====================

    @DebugTool(description = "Get JVM system properties (java.version, os.name, file.encoding, etc.). Useful for diagnosing configuration issues or environment mismatches.")
    public Map<String, Object> getSystemProperties(
            @ToolParam(description = "Filter by property name prefix (e.g., 'java.', 'spring.'). Leave empty for all.") String prefix
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        java.util.Properties props = System.getProperties();
        Map<String, String> filtered = new TreeMap<>();

        for (String key : props.stringPropertyNames()) {
            if (prefix != null && !prefix.isBlank() && !key.startsWith(prefix)) continue;
            String val = props.getProperty(key);
            filtered.put(key, SensitiveDataMasker.isSensitiveKey(key)
                    ? SensitiveDataMasker.REDACTED
                    : SensitiveDataMasker.redactString(val));
        }

        result.put("count", filtered.size());
        result.put("properties", filtered);
        return result;
    }

    @DebugTool(description = "Get process-level info: PID, CPU usage, memory limits, container environment detection. Useful for diagnosing resource constraints in Docker/Kubernetes.")
    public Map<String, Object> getProcessInfo() {
        Map<String, Object> result = new LinkedHashMap<>();

        // PID
        try {
            result.put("pid", ProcessHandle.current().pid());
        } catch (Exception e) {
            result.put("pid", "unknown");
        }

        // Host name (the leader's ruling of 2026-12-14 on the narrower equivalents): null when it cannot be read.
        try {
            result.put("hostname", java.net.InetAddress.getLocalHost().getHostName());
        } catch (Exception e) {
            result.put("hostname", null);
        }

        // CPU
        try {
            OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
            result.put("availableProcessors", osBean.getAvailableProcessors());
            result.put("systemLoadAverage", osBean.getSystemLoadAverage());
            result.put("arch", osBean.getArch());
            result.put("osName", osBean.getName());
            result.put("osVersion", osBean.getVersion());

            // Try com.sun.management for process CPU
            if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
                result.put("processCpuLoad", String.format("%.1f%%", sunOs.getProcessCpuLoad() * 100));
                result.put("systemCpuLoad", String.format("%.1f%%", sunOs.getSystemCpuLoad() * 100));
                result.put("totalPhysicalMemory", formatBytes(sunOs.getTotalMemorySize()));
                result.put("freePhysicalMemory", formatBytes(sunOs.getFreeMemorySize()));
                result.put("committedVirtualMemory", formatBytes(sunOs.getCommittedVirtualMemorySize()));
                result.put("totalSwapSpace", formatBytes(sunOs.getTotalSwapSpaceSize()));
                result.put("freeSwapSpace", formatBytes(sunOs.getFreeSwapSpaceSize()));
            }
        } catch (Exception e) {
            result.put("cpuError", e.getMessage());
        }

        // Container detection
        result.put("containerDetected", isRunningInContainer());

        // Memory limits (cgroup)
        try {
            // Check if running in cgroup-limited environment
            Runtime runtime = Runtime.getRuntime();
            result.put("jvmMaxMemory", formatBytes(runtime.maxMemory()));
        } catch (Exception ignored) {
        }

        return result;
    }

    private boolean isRunningInContainer() {
        try {
            // Check for common container indicators
            if (java.nio.file.Files.exists(java.nio.file.Paths.get("/.dockerenv"))) return true;
            if (System.getenv("KUBERNETES_SERVICE_HOST") != null) return true;
            if (java.nio.file.Files.exists(java.nio.file.Paths.get("/proc/1/cgroup"))) {
                String cgroup = java.nio.file.Files.readString(java.nio.file.Paths.get("/proc/1/cgroup"));
                if (cgroup.contains("docker") || cgroup.contains("kubepods")) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    // ==================== Thread Contention ====================

    @DebugTool(description = "Get thread lock contention analysis: which threads are blocked, what locks they're waiting for, and who holds those locks. Essential for diagnosing performance bottlenecks from lock contention.")
    public Map<String, Object> getThreadContention() {
        Map<String, Object> result = new LinkedHashMap<>();

        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        long[] deadlocked = tmx.findMonitorDeadlockedThreads();
        long[] monitorDeadlocked = tmx.findDeadlockedThreads();

        result.put("monitorDeadlockDetected", deadlocked != null && deadlocked.length > 0);
        result.put("anyDeadlockDetected", monitorDeadlocked != null && monitorDeadlocked.length > 0);

        // Get all threads
        java.lang.management.ThreadInfo[] infos = tmx.dumpAllThreads(false, false);
        List<Map<String, Object>> blockedThreads = new ArrayList<>();
        List<Map<String, Object>> waitingThreads = new ArrayList<>();

        for (java.lang.management.ThreadInfo info : infos) {
            Thread.State state = info.getThreadState();

            if (state == Thread.State.BLOCKED) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("threadId", info.getThreadId());
                t.put("name", info.getThreadName());
                t.put("state", state.toString());
                String lockName = info.getLockName();
                String lockOwner = info.getLockOwnerName();
                t.put("waitingForLock", lockName);
                t.put("lockOwner", lockOwner != null ? lockOwner : "unknown");
                t.put("blockedTime", info.getBlockedTime() >= 0 ? info.getBlockedTime() + "ms" : "n/a");
                t.put("waitedCount", info.getWaitedCount());
                t.put("blockedCount", info.getBlockedCount());
                // Top frame
                StackTraceElement[] stack = info.getStackTrace();
                if (stack.length > 0) {
                    t.put("topFrame", stack[0].toString());
                }
                blockedThreads.add(t);
            } else if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                if (blockedThreads.size() + waitingThreads.size() < 50) {
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("threadId", info.getThreadId());
                    t.put("name", info.getThreadName());
                    t.put("state", state.toString());
                    t.put("waitingForLock", info.getLockName());
                    t.put("waitedCount", info.getWaitedCount());
                    t.put("waitedTime", info.getWaitedTime() >= 0 ? info.getWaitedTime() + "ms" : "n/a");
                    waitingThreads.add(t);
                }
            }
        }

        result.put("blockedThreads", blockedThreads);
        result.put("blockedCount", blockedThreads.size());
        result.put("waitingThreads", waitingThreads);
        result.put("waitingCount", waitingThreads.size());

        // Contention monitoring status
        result.put("threadContentionMonitoringEnabled", tmx.isThreadContentionMonitoringEnabled());
        if (!tmx.isThreadContentionMonitoringEnabled()) {
            result.put("hint", "Thread contention monitoring is disabled. " +
                    "Call with -XX:+PrintConcurrentLocks or enable via JMX for blocked time data.");
        }

        return result;
    }

    @DebugTool(description = "Build a lock ownership map: which threads hold which locks, and which threads are waiting on those locks. Returns a graph of lock dependencies. Useful for understanding complex contention patterns.")
    public List<Map<String, Object>> getLockOwners() {
        List<Map<String, Object>> owners = new ArrayList<>();

        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        java.lang.management.ThreadInfo[] infos = tmx.dumpAllThreads(true, false);

        // Map: lockName -> owner thread
        Map<String, String> lockToOwner = new HashMap<>();
        Map<String, List<String>> lockToWaiters = new HashMap<>();

        for (java.lang.management.ThreadInfo info : infos) {
            String name = info.getThreadName();
            String lockName = info.getLockName();
            String lockOwner = info.getLockOwnerName();

            if (lockName != null && lockOwner != null) {
                lockToOwner.put(lockName, lockOwner);
            }

            if (lockName != null && (info.getThreadState() == Thread.State.BLOCKED
                    || info.getThreadState() == Thread.State.WAITING)) {
                lockToWaiters.computeIfAbsent(lockName, k -> new ArrayList<>()).add(name);
            }
        }

        // Build ownership list
        for (Map.Entry<String, List<String>> entry : lockToWaiters.entrySet()) {
            String lock = entry.getKey();
            String owner = lockToOwner.get(lock);
            if (owner == null) owner = "unknown";

            Map<String, Object> info = new LinkedHashMap<>();
            info.put("lock", lock);
            info.put("owner", owner);
            info.put("waitingThreads", entry.getValue());
            info.put("waiterCount", entry.getValue().size());
            owners.add(info);
        }

        // Sort by waiter count descending
        owners.sort((a, b) -> Integer.compare(
                ((List<?>) b.get("waitingThreads")).size(),
                ((List<?>) a.get("waitingThreads")).size()));

        return owners;
    }

    @DebugTool(description = "Build a deadlock dependency graph. If deadlocks are detected, shows the exact cycle of threads blocking each other. Critical for diagnosing deadlocks in production.")
    public Map<String, Object> getDeadlockGraph() {
        Map<String, Object> result = new LinkedHashMap<>();

        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        long[] deadlocked = tmx.findMonitorDeadlockedThreads();
        long[] allDeadlocked = tmx.findDeadlockedThreads();

        if (allDeadlocked == null || allDeadlocked.length == 0) {
            result.put("deadlockDetected", false);
            result.put("message", "No deadlocks detected.");
            return result;
        }

        result.put("deadlockDetected", true);
        result.put("deadlockedThreadCount", allDeadlocked.length);

        // Get details of deadlocked threads
        java.lang.management.ThreadInfo[] infos = tmx.getThreadInfo(allDeadlocked, true, true);
        List<Map<String, Object>> cycle = new ArrayList<>();

        for (java.lang.management.ThreadInfo info : infos) {
            if (info == null) continue;
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("threadId", info.getThreadId());
            t.put("threadName", info.getThreadName());
            t.put("state", info.getThreadState().toString());
            t.put("lockWaitingFor", info.getLockName());
            t.put("lockOwnerId", info.getLockOwnerId());
            t.put("lockOwnerName", info.getLockOwnerName());

            // Full stack trace
            StackTraceElement[] stack = info.getStackTrace();
            List<String> frames = new ArrayList<>();
            for (StackTraceElement frame : stack) {
                frames.add(frame.toString());
            }
            t.put("stackTrace", frames);

            // Locked monitors and synchronizers
            java.lang.management.MonitorInfo[] monitors = info.getLockedMonitors();
            List<String> lockedMonitors = new ArrayList<>();
            for (java.lang.management.MonitorInfo m : monitors) {
                lockedMonitors.add(m.getIdentityHashCode() + " @ " + m.getLockedStackFrame());
            }
            t.put("lockedMonitors", lockedMonitors);

            java.lang.management.LockInfo[] synchronizers = info.getLockedSynchronizers();
            List<String> lockedSyncs = new ArrayList<>();
            for (java.lang.management.LockInfo l : synchronizers) {
                lockedSyncs.add(l.toString());
            }
            t.put("lockedSynchronizers", lockedSyncs);

            cycle.add(t);
        }

        result.put("deadlockCycle", cycle);

        // Build graph description
        List<String> graphEdges = new ArrayList<>();
        for (java.lang.management.ThreadInfo info : infos) {
            if (info != null && info.getLockOwnerName() != null) {
                graphEdges.add(info.getThreadName() + " --waiting on lock held by--> " + info.getLockOwnerName());
            }
        }
        result.put("dependencyGraph", graphEdges);

        return result;
    }
}
