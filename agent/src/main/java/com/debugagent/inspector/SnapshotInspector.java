package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;

import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Snapshots the operator takes by hand and compares later (M10): memory snapshots (heap, pools, class
 * loading, GC counts) and class histograms. They live in this agent's memory only - the last 20 memory
 * snapshots and the last 10 histograms, the oldest is dropped when full - nothing is written to disk.
 */
public class SnapshotInspector {

    static final int MAX_MEMORY_SNAPSHOTS = 20;
    static final int MAX_HEAP_SNAPSHOTS = 10;
    static final int HISTOGRAM_TYPES = 300;
    static final Deque<MemorySnapshot> MEMORY = new ArrayDeque<>();
    static final Deque<HeapSnapshot> HEAP = new ArrayDeque<>();
    static final AtomicLong IDS = new AtomicLong();

    record MemorySnapshot(String id, Instant at, String label, Map<String, Long> metrics) {}

    record HeapSnapshot(String id, Instant at, long totalObjects, long totalBytes, int typesSeen,
                        Map<String, long[]> types, boolean truncated) {}

    @DebugTool(description = "Take a memory snapshot (heap, pools, class loading, GC counts) to compare later.")
    public Map<String, Object> takeSnapshot(
            @ToolParam(description = "Label to find the snapshot again (optional).") String label
    ) {
        MemorySnapshot snapshot = new MemorySnapshot("mem-" + IDS.incrementAndGet(), Instant.now(),
                label == null || label.isBlank() ? null : label, collectMetrics());
        synchronized (MEMORY) {
            MEMORY.addLast(snapshot);
            while (MEMORY.size() > MAX_MEMORY_SNAPSHOTS) {
                MEMORY.removeFirst();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot_id", snapshot.id());
        out.put("timestamp", snapshot.at().toString());
        out.put("summary", summary(snapshot.metrics()));
        out.put("total_snapshots", MEMORY.size());
        out.put("message", null);
        out.put("memory_pools", poolsSummary(snapshot.metrics()));
        out.put("class_loading", Map.of("loaded", snapshot.metrics().get("classes.loaded"),
                "unloaded", snapshot.metrics().get("classes.unloaded")));
        return out;
    }

    @DebugTool(description = "The memory snapshots taken so far: id, time, label and the metrics each holds.")
    public Map<String, Object> listSnapshots() {
        List<Map<String, Object>> snapshots = new ArrayList<>();
        for (MemorySnapshot s : MEMORY) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("snapshot_id", s.id());
            item.put("timestamp", s.at().toString());
            item.put("label", s.label());
            item.put("metric_keys", new ArrayList<>(s.metrics().keySet()));
            snapshots.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total_snapshots", snapshots.size());
        out.put("snapshots", snapshots);
        out.put("message", snapshots.isEmpty() ? "No memory snapshot yet; take_snapshot records one (the last "
                + MAX_MEMORY_SNAPSHOTS + " are kept in this agent's memory)." : null);
        return out;
    }

    @DebugTool(description = "Compare two memory snapshots: which metrics changed, by how much.")
    public Map<String, Object> compareSnapshots(
            @ToolParam(description = "Snapshot id (take_snapshot); omitted: the latest two.") String snapshotA,
            @ToolParam(description = "Second snapshot id; omitted with snapshot_a: the latest two.") String snapshotB
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<MemorySnapshot> all;
        synchronized (MEMORY) {
            all = new ArrayList<>(MEMORY);
        }
        MemorySnapshot a;
        MemorySnapshot b;
        if ((snapshotA == null || snapshotA.isBlank()) && (snapshotB == null || snapshotB.isBlank())) {
            a = all.size() >= 2 ? all.get(all.size() - 2) : null;   // the latest two: the older one first
            b = all.isEmpty() ? null : all.get(all.size() - 1);
        } else {
            a = find(all, snapshotA);
            b = find(all, snapshotB);
        }
        if (a == null || b == null) {
            if (snapshotA == null && snapshotB == null && all.size() < 2) {
                out.put("message", "Two snapshots are needed to compare; " + (all.isEmpty() ? "none has been taken"
                        : "only " + all.get(0).id() + " exists") + ". take_snapshot records one.");
            } else {
                out.put("message", "Unknown snapshot id; list_snapshots names the " + all.size() + " that exist.");
            }
            out.put("snapshot_a", snapshotA);
            out.put("snapshot_b", snapshotB);
            out.put("changes", List.of());
            return out;
        }
        if (all.indexOf(a) > all.indexOf(b)) {
            MemorySnapshot older = b;
            b = a;
            a = older;
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        int unchanged = 0;
        for (Map.Entry<String, Long> entry : a.metrics().entrySet()) {
            Long before = entry.getValue();
            Long after = b.metrics().get(entry.getKey());
            if (after == null) {
                continue;
            }
            if (after.longValue() == before.longValue()) {
                unchanged++;
                continue;
            }
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("metric", entry.getKey());
            change.put("before", before);
            change.put("after", after);
            change.put("delta", after - before);
            change.put("percentage", before == 0 ? null : Math.round((after - before) * 10000.0 / before) / 100.0);
            changes.add(change);
        }
        changes.sort(Comparator.comparing((Map<String, Object> c) -> Math.abs(((Number) c.get("delta")).longValue())).reversed());
        out.put("snapshot_a", a.id());
        out.put("snapshot_b", b.id());
        out.put("time_between_seconds", Math.round(Duration.between(a.at(), b.at()).toMillis() / 100.0) / 10.0);
        out.put("total_metrics", a.metrics().size());
        out.put("changed_count", changes.size());
        out.put("unchanged_count", unchanged);
        out.put("changes", changes);
        out.put("message", null);
        return out;
    }

    @DebugTool(timeoutSeconds = 30, description = "Take a class histogram (instances and bytes per type) to compare later.")
    public Map<String, Object> takeHeapSnapshot() {
        long cpuStart = ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> lines;
        try {
            // HotSpot's GC.class_histogram through the DiagnosticCommand MBean; -all skips the full GC
            // (unreachable objects are counted too, so gc_forced is false)
            Object histogram = ManagementFactory.getPlatformMBeanServer().invoke(
                    new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"),
                    "gcClassHistogram", new Object[]{new String[]{"-all"}}, new String[]{String[].class.getName()});
            if (histogram == null) {
                throw new IllegalStateException("gcClassHistogram returned nothing");
            }
            lines = String.valueOf(histogram).lines().toList();
        } catch (Exception e) {
            out.put("available", false);
            out.put("reason", "The class histogram needs HotSpot's HotSpotDiagnosticMXBean (executeDiagnosticCommand): "
                    + ReflectionHelper.describe(e));
            return out;
        }
        Map<String, long[]> types = new LinkedHashMap<>();
        long totalObjects = 0;
        long totalBytes = 0;
        for (String line : lines) {
            // "     1:        123456       7890123  java.lang.String"
            // "     1:        123456       7890123  java.lang.String (java.base@17.0.21.1)"
            String[] parts = line.trim().split("\\s+", 4);
            if (parts.length < 4 || !parts[0].endsWith(":")) {
                continue;
            }
            String name = parts[3];
            int module = name.indexOf(" (");
            if (module > 0) {
                name = name.substring(0, module);   // "java.lang.String (java.base@17.0.21.1)" -> "java.lang.String"
            }
            long instances = Long.parseLong(parts[1]);
            long bytes = Long.parseLong(parts[2]);
            totalObjects += instances;
            totalBytes += bytes;
            if (types.size() < HISTOGRAM_TYPES) {
                types.put(name, new long[]{instances, bytes});
            }
        }
        boolean truncated = lines.stream().filter(l -> l.trim().split("\\s+").length >= 4).count() > HISTOGRAM_TYPES;
        // -all counts unreachable objects as well: nothing was forced, and the answer says so
        HeapSnapshot snapshot = new HeapSnapshot("heap-" + IDS.incrementAndGet(), Instant.now(), totalObjects,
                totalBytes, types.size(), types, truncated);
        synchronized (HEAP) {
            HEAP.addLast(snapshot);
            while (HEAP.size() > MAX_HEAP_SNAPSHOTS) {
                HEAP.removeFirst();
            }
        }
        out.put("available", true);
        out.put("snapshot_id", snapshot.id());
        out.put("timestamp", snapshot.at().toString());
        out.put("total_classes", snapshot.typesSeen());
        out.put("summary", totalObjects + " objects, " + (totalBytes / 1024 / 1024) + " MB in " + snapshot.typesSeen()
                + " types" + (truncated ? " (the " + HISTOGRAM_TYPES + " largest kept)" : ""));
        out.put("total_snapshots", HEAP.size());
        out.put("message", null);
        out.put("histogram_source", "hotspot-diagnostic");
        out.put("gc_forced", false);
        out.put("tool_cpu_ms", (ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() - cpuStart) / 1_000_000);
        return out;
    }

    @DebugTool(description = "Compare two class histograms: which types grew or shrank, by how much.")
    public Map<String, Object> compareHeapSnapshots(
            @ToolParam(description = "Histogram id (take_heap_snapshot); omitted: the latest two.") String snapshotA,
            @ToolParam(description = "Second histogram id; omitted with snapshot_a: the latest two.") String snapshotB
    ) {
        List<HeapSnapshot> all;
        synchronized (HEAP) {
            all = new ArrayList<>(HEAP);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        HeapSnapshot a;
        HeapSnapshot b;
        if ((snapshotA == null || snapshotA.isBlank()) && (snapshotB == null || snapshotB.isBlank())) {
            a = all.size() >= 2 ? all.get(all.size() - 2) : null;
            b = all.isEmpty() ? null : all.get(all.size() - 1);
        } else {
            a = findHeap(all, snapshotA);
            b = findHeap(all, snapshotB);
        }
        if (a == null || b == null) {
            out.put("message", all.size() < 2 ? "Two histograms are needed to compare; take_heap_snapshot records one (the last "
                    + MAX_HEAP_SNAPSHOTS + " are kept in this agent's memory)." : "Unknown histogram id; get_leak_candidates lists the existing ones.");
            out.put("type_changes", List.of());
            return out;
        }
        if (all.indexOf(a) > all.indexOf(b)) {
            HeapSnapshot older = b;
            b = a;
            a = older;
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        java.util.Set<String> names = new java.util.LinkedHashSet<>(a.types().keySet());
        names.addAll(b.types().keySet());
        for (String type : names) {
            long[] before = a.types().getOrDefault(type, new long[]{0, 0});
            long[] after = b.types().getOrDefault(type, new long[]{0, 0});
            if (after[0] == before[0]) {
                continue;
            }
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("type", type);
            change.put("count_before", before[0]);
            change.put("count_after", after[0]);
            change.put("count_delta", after[0] - before[0]);
            change.put("growth_percentage", before[0] == 0 ? null : Math.round((after[0] - before[0]) * 10000.0 / before[0]) / 100.0);
            changes.add(change);
        }
        changes.sort(Comparator.comparing((Map<String, Object> c) -> Math.abs(((Number) c.get("count_delta")).longValue())).reversed());
        out.put("snapshot_a", a.id());
        out.put("snapshot_b", b.id());
        out.put("type_changes", changes);
        out.put("total_objects_before", a.totalObjects());
        out.put("total_objects_after", b.totalObjects());
        out.put("net_delta", b.totalObjects() - a.totalObjects());
        out.put("message", null);
        return out;
    }

    @DebugTool(description = "Types whose instance count grew in every period between the histograms: leak candidates.")
    public Map<String, Object> getLeakCandidates(
            @ToolParam(description = "Minimum growth over all snapshots in percent (default 10).") Integer thresholdPct
    ) {
        double threshold = thresholdPct == null ? 10 : Math.max(thresholdPct, 0);
        List<HeapSnapshot> all;
        synchronized (HEAP) {
            all = new ArrayList<>(HEAP);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot_count", all.size());
        List<Map<String, Object>> candidates = new ArrayList<>();
        if (all.size() >= 2) {
            java.util.Set<String> names = new java.util.LinkedHashSet<>();
            for (HeapSnapshot s : all) {
                names.addAll(s.types().keySet());
            }
            for (String type : names) {
                List<Long> counts = new ArrayList<>();
                boolean complete = true;
                for (HeapSnapshot s : all) {
                    long[] c = s.types().get(type);
                    if (c == null) {
                        complete = false;
                        break;
                    }
                    counts.add(c[0]);
                }
                if (!complete || counts.size() < 2) {
                    continue;
                }
                boolean growing = true;
                List<Long> deltas = new ArrayList<>();
                for (int i = 1; i < counts.size(); i++) {
                    long d = counts.get(i) - counts.get(i - 1);
                    deltas.add(d);
                    if (d <= 0) {
                        growing = false;
                    }
                }
                double growthPct = counts.get(0) == 0 ? 0 : (counts.get(counts.size() - 1) - counts.get(0)) * 100.0 / counts.get(0);
                if (!growing || growthPct < threshold) {
                    continue;
                }
                Map<String, Object> candidate = new LinkedHashMap<>();
                candidate.put("type", type);
                candidate.put("total_growth", counts.get(counts.size() - 1) - counts.get(0));
                candidate.put("snapshots_growing", deltas.size());
                candidate.put("consistency", deltas.size());
                candidate.put("per_period_deltas", deltas);
                candidates.add(candidate);
            }
            candidates.sort(Comparator.comparing((Map<String, Object> c) -> ((Number) c.get("total_growth")).longValue()).reversed());
        }
        out.put("total_candidates", candidates.size());
        out.put("leak_candidates", candidates);
        out.put("message", all.size() < 2 ? "Two histograms are needed; take_heap_snapshot records one." : null);
        return out;
    }

    /** Forgets every snapshot (tests); the tools themselves never drop a snapshot on demand. */
    public static void reset() {
        synchronized (MEMORY) {
            MEMORY.clear();
        }
        synchronized (HEAP) {
            HEAP.clear();
        }
    }

    // ---------------------------------------------------------------- helpers

    static Map<String, Long> collectMetrics() {
        Map<String, Long> metrics = new LinkedHashMap<>();
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        put(metrics, "memory.heap_used_bytes", memory.getHeapMemoryUsage().getUsed());
        put(metrics, "memory.heap_committed_bytes", memory.getHeapMemoryUsage().getCommitted());
        put(metrics, "memory.heap_max_bytes", memory.getHeapMemoryUsage().getMax());
        put(metrics, "memory.nonheap_used_bytes", memory.getNonHeapMemoryUsage().getUsed());
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryUsage usage = pool.getUsage();
            String key = "pool." + pool.getName().replace(' ', '_');
            put(metrics, key + ".used_bytes", usage.getUsed());
            if (usage.getMax() >= 0) {
                put(metrics, key + ".max_bytes", usage.getMax());
            }
        }
        ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
        put(metrics, "classes.loaded", classes.getLoadedClassCount());
        put(metrics, "classes.unloaded", classes.getUnloadedClassCount());
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            put(metrics, "gc." + gc.getName().replace(' ', '_') + ".count", gc.getCollectionCount());
            put(metrics, "gc." + gc.getName().replace(' ', '_') + ".time_ms", gc.getCollectionTime());
        }
        put(metrics, "threads.live", ManagementFactory.getThreadMXBean().getThreadCount());
        return metrics;
    }

    private static void put(Map<String, Long> metrics, String key, long value) {
        if (value >= 0) {
            metrics.put(key, value);
        }
    }

    static String summary(Map<String, Long> metrics) {
        long used = metrics.getOrDefault("memory.heap_used_bytes", 0L);
        long max = metrics.getOrDefault("memory.heap_max_bytes", 0L);
        return "heap " + used / 1024 / 1024 + " MB of " + (max > 0 ? max / 1024 / 1024 + " MB" : "unbounded")
                + " used, " + metrics.keySet().stream().filter(k -> k.startsWith("pool.") && k.endsWith(".used_bytes")).count()
                + " pools, " + metrics.getOrDefault("classes.loaded", 0L) + " classes loaded";
    }

    private static Map<String, Object> poolsSummary(Map<String, Long> metrics) {
        long used = 0;
        long max = 0;
        int pools = 0;
        for (Map.Entry<String, Long> e : metrics.entrySet()) {
            if (e.getKey().startsWith("pool.") && e.getKey().endsWith(".used_bytes")) {
                pools++;
                used += e.getValue();
                Long m = metrics.get(e.getKey().replace(".used_bytes", ".max_bytes"));
                if (m != null) {
                    max += m;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", pools);
        out.put("used_bytes", used);
        out.put("max_bytes", max > 0 ? max : null);
        return out;
    }

    private static MemorySnapshot find(List<MemorySnapshot> all, String id) {
        if (id == null || id.isBlank()) {
            return all.isEmpty() ? null : all.get(all.size() - 1);
        }
        for (MemorySnapshot s : all) {
            if (s.id().equals(id) || s.id().equals("mem-" + id)) {
                return s;
            }
        }
        return null;
    }

    private static HeapSnapshot findHeap(List<HeapSnapshot> all, String id) {
        if (id == null || id.isBlank()) {
            return all.isEmpty() ? null : all.get(all.size() - 1);
        }
        for (HeapSnapshot s : all) {
            if (s.id().equals(id) || s.id().equals("heap-" + id)) {
                return s;
            }
        }
        return null;
    }
}
