package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The difference between two looks at the threads (platform-specific tool {@code diff_threads}, no contract):
 * which threads appeared, which ended, and how long each blocked thread has been blocked since the previous
 * call. Read-only, and it takes no stack traces: the states and the blocked / waited times come from
 * {@code ThreadMXBean}, which needs contention monitoring - the tool switches it on once (it stays on, the
 * JVM's default is off) and says so in {@code contention_monitoring_enabled}. The first call has nothing to
 * compare with and says so; it keeps the snapshot for the next call. Platform threads only: the JVM does not
 * list virtual threads here.
 */
public class ThreadDiffInspector {

    private static final int MAX_LISTED = 50;

    /** What one call saw. */
    private record Snapshot(long atMs, Map<Long, ThreadInfo> threads) {
    }

    private static final class Entry {
        final String name;
        final String state;
        final long blockedMs;
        final long waitedMs;
        final String lockName;

        Entry(ThreadInfo info) {
            this.name = info.getThreadName();
            this.state = info.getThreadState().name();
            this.blockedMs = Math.max(0, info.getBlockedTime());
            this.waitedMs = Math.max(0, info.getWaitedTime());
            this.lockName = info.getLockName();
        }
    }

    private volatile Snapshot previous;

    @DebugTool(description = "Threads that appeared or ended since the previous call, and how long each blocked thread was blocked in between; no stack traces. The first call takes the snapshot.")
    public Map<String, Object> diffThreads() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("error", null);
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        boolean contention;
        boolean switchedOnNow = false;
        if (bean.isThreadContentionMonitoringSupported()) {
            if (!bean.isThreadContentionMonitoringEnabled()) {
                bean.setThreadContentionMonitoringEnabled(true);
                switchedOnNow = true;
            }
            contention = true;
        } else {
            contention = false;
        }

        long[] ids = bean.getAllThreadIds();
        ThreadInfo[] infos = bean.getThreadInfo(ids, 0);   // maxDepth 0: no stack
        Map<Long, ThreadInfo> now = new LinkedHashMap<>();
        for (ThreadInfo info : infos) {
            if (info != null) {
                now.put(info.getThreadId(), info);
            }
        }
        Snapshot current = new Snapshot(System.currentTimeMillis(), now);
        Snapshot before = previous;
        previous = current;

        result.put("thread_count_now", now.size());
        result.put("thread_states_now", states(now));
        result.put("contention_monitoring_enabled", contention);
        result.put("blocked_times_available", contention);
        // K15-like honesty about what the call changed: the JVM's default is off, and only a later call can
        // tell how long the blocked threads were blocked in between.
        result.put("contention_monitoring_switched_on_now", switchedOnNow);
        String switched = switchedOnNow
                ? " This call switched thread contention monitoring on (the JVM's default is off) and it stays on;"
                  + " the next call can tell how long the blocked threads were blocked in between, this one cannot."
                : "";
        if (before == null) {
            result.put("previous", null);
            result.put("interval_ms", null);
            result.put("new_threads", null);
            result.put("ended_threads", null);
            result.put("blocked", null);
            result.put("message", "No previous snapshot: this call took the first one, call diff_threads again to"
                    + " see which threads appeared or ended and how long the blocked ones were blocked in between."
                    + switched);
            return result;
        }

        result.put("previous", java.time.Instant.ofEpochMilli(before.atMs()).toString());
        result.put("interval_ms", current.atMs() - before.atMs());
        List<Map<String, Object>> appeared = new ArrayList<>();
        List<Map<String, Object>> ended = new ArrayList<>();
        List<Map<String, Object>> blocked = new ArrayList<>();
        for (Map.Entry<Long, ThreadInfo> e : now.entrySet()) {
            ThreadInfo info = e.getValue();
            ThreadInfo old = before.threads().get(e.getKey());
            Entry entry = new Entry(info);
            // Blocked time is reported for every current thread, a new one included (its whole blocked time then).
            long blockedDelta = entry.blockedMs - (old == null ? 0 : Math.max(0, old.getBlockedTime()));
            long waitedDelta = entry.waitedMs - (old == null ? 0 : Math.max(0, old.getWaitedTime()));
            boolean blockedBefore = old != null && old.getThreadState() == Thread.State.BLOCKED;
            if (blockedDelta > 0 || "BLOCKED".equals(entry.state) || blockedBefore) {
                Map<String, Object> b = thread(e.getKey(), entry);
                b.put("blocked_ms", contention ? blockedDelta : null);
                b.put("waited_ms", contention ? waitedDelta : null);
                b.put("lock", entry.lockName);
                b.put("blocked_before", blockedBefore);
                b.put("blocked_now", "BLOCKED".equals(entry.state));
                blocked.add(b);
            }
            if (old == null) {
                appeared.add(thread(e.getKey(), entry));
            }
        }
        for (Map.Entry<Long, ThreadInfo> e : before.threads().entrySet()) {
            if (!now.containsKey(e.getKey())) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("thread_id", e.getKey());
                t.put("thread_name", e.getValue().getThreadName());
                t.put("last_state", e.getValue().getThreadState().name());
                ended.add(t);
            }
        }
        blocked.sort((a, b) -> Long.compare((Long) b.get("blocked_ms"), (Long) a.get("blocked_ms")));
        result.put("new_threads", cut(appeared, result, "new_threads_truncated"));
        result.put("ended_threads", cut(ended, result, "ended_threads_truncated"));
        result.put("blocked", cut(blocked, result, "blocked_truncated"));
        String message = appeared.isEmpty() && ended.isEmpty() && blocked.isEmpty()
                ? "No thread appeared or ended since the previous call and none was blocked in between."
                : null;
        result.put("message", switchedOnNow ? (message == null ? "No thread change." : message) + switched : message);
        return result;
    }

    private static Map<String, Object> states(Map<Long, ThreadInfo> threads) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ThreadInfo info : threads.values()) {
            counts.merge(info.getThreadState().name(), 1, Integer::sum);
        }
        return new LinkedHashMap<>(counts);
    }

    private static Map<String, Object> thread(long id, Entry entry) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("thread_id", id);
        t.put("thread_name", entry.name);
        t.put("state", entry.state);
        return t;
    }

    private static List<Map<String, Object>> cut(List<Map<String, Object>> list, Map<String, Object> result, String flag) {
        result.put(flag, list.size() > MAX_LISTED);
        return new ArrayList<>(list.subList(0, Math.min(MAX_LISTED, list.size())));
    }
}
