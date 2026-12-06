package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Resource limits inspector: answers "is this process starved?" without shell access.
 * Reads the cgroup (v2 and v1) CPU / memory / pids limits and counters, pressure stall
 * information, the open-files rlimit, and the host's TCP socket states. Mirrors the Go
 * reference ({@code inspector_resources.go}); everything here is read-only.
 * <p>
 * Filesystem and command locations are package-private so tests can point them at fixtures.
 * No tool parameter ever reaches a command line: the netstat command is fixed per platform.
 */
@Component
public class ResourceLimitsInspector {

    /** cgroup v1 reports "no limit" as a huge sentinel. */
    static final long UNLIMITED_BYTES = 1L << 60;

    /** Platform in the Go {@code runtime.GOOS} vocabulary: {@code linux}, {@code darwin}, {@code windows}. */
    String platform = detectPlatform();
    String cgroupRoot = "/sys/fs/cgroup";
    String procSelfCgroup = "/proc/self/cgroup";
    String procSelfLimits = "/proc/self/limits";
    List<String> procNetTcpPaths = List.of("/proc/net/tcp", "/proc/net/tcp6");
    /** Fixed netstat command for the platform; {@code null} where procfs is used instead. */
    String[] netstatCommand = netstatCommandFor(platform);
    long netstatTimeoutSeconds = 2;

    // ==================== Tools ====================

    @DebugTool(description = "CPU/memory/pids limits of this process's cgroup (container quota), CPU throttling, OOM kills, pressure stall info and the open-files rlimit, with headroom warnings. The first thing to check for latency in Kubernetes.")
    public Map<String, Object> getResourceLimits() {
        return collectResourceLimits();
    }

    @DebugTool(description = "TCP sockets of the host by state (ESTABLISHED, CLOSE_WAIT, TIME_WAIT, ...) and the busiest remote endpoints; CLOSE_WAIT growth signals a connection leak.")
    public Map<String, Object> getTcpConnectionStates(
            @ToolParam(description = "Max remote endpoints to return (default 10)") Integer limit) {
        int max = limit != null && limit > 0 ? limit : 10;
        return collectTcpStates(max);
    }

    // ==================== Platform ====================

    /** Maps {@code os.name} to the Go OS names so the output matches the other ports. */
    static String detectPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux")) return "linux";
        if (os.contains("mac") || os.contains("darwin")) return "darwin";
        if (os.contains("win")) return "windows";
        return os.replace(' ', '_');
    }

    /** The fixed netstat command of a platform (macOS / Windows); {@code null} elsewhere. */
    static String[] netstatCommandFor(String platform) {
        switch (platform) {
            case "darwin":
                return new String[]{"/usr/sbin/netstat", "-an", "-p", "tcp"};
            case "windows":
                return new String[]{"netstat", "-an", "-p", "TCP"};
            default:
                return null;
        }
    }

    private boolean isLinux() {
        return "linux".equals(platform);
    }

    // ==================== cgroup detection ====================

    /**
     * Directories holding the controller files of the current process. Empty fields mean
     * "not available".
     */
    static final class CgroupPaths {
        String version = ""; // "v2", "v1" or ""
        String cpuDir = "";
        String memDir = "";
        String pidsDir = "";
    }

    /** Locates this process's cgroup directories from {@code /proc/self/cgroup}. */
    CgroupPaths detectCgroup() {
        String data = readTrim(procSelfCgroup);
        if (data == null) {
            // Without procfs only a v2 root with controllers is usable.
            if (Files.isRegularFile(Paths.get(cgroupRoot, "cgroup.controllers"))) {
                CgroupPaths root = new CgroupPaths();
                root.version = "v2";
                root.cpuDir = root.memDir = root.pidsDir = cgroupRoot;
                return root;
            }
            return new CgroupPaths();
        }
        CgroupPaths p = new CgroupPaths();
        String cpuMount = "", cpuRel = "", memRel = "", pidsRel = "";
        for (String line : data.split("\n")) {
            String[] parts = line.split(":", 3);
            if (parts.length != 3) {
                continue;
            }
            if ("0".equals(parts[0])) { // unified hierarchy
                String dir = cgroupDir(parts[2]);
                if (!dir.isEmpty()) {
                    p.version = "v2";
                    p.cpuDir = dir;
                    p.memDir = dir;
                    p.pidsDir = dir;
                    return p;
                }
                continue;
            }
            for (String ctrl : parts[1].split(",")) {
                switch (ctrl) {
                    case "cpu", "cpuacct":
                        if (cpuMount.isEmpty()) {
                            cpuMount = parts[1];
                            cpuRel = parts[2];
                        }
                        break;
                    case "memory":
                        memRel = parts[2];
                        break;
                    case "pids":
                        pidsRel = parts[2];
                        break;
                    default:
                        break;
                }
            }
        }
        if (!cpuMount.isEmpty()) {
            p.cpuDir = cgroupV1Dir(cpuMount.split(","), cpuRel);
        }
        p.memDir = cgroupV1Dir(new String[]{"memory"}, memRel);
        p.pidsDir = cgroupV1Dir(new String[]{"pids"}, pidsRel);
        if (!p.cpuDir.isEmpty() || !p.memDir.isEmpty()) {
            p.version = "v1";
        }
        return p;
    }

    /** Maps a unified-hierarchy path to a directory under {@link #cgroupRoot}. */
    private String cgroupDir(String rel) {
        if (rel.isEmpty()) {
            return "";
        }
        String dir = joinPath(cgroupRoot, rel);
        return Files.isDirectory(Paths.get(dir)) ? dir : "";
    }

    /**
     * Finds the mount directory for a controller, trying the combined mount name first
     * (e.g. {@code cpu,cpuacct}) and then the first controller alone.
     */
    private String cgroupV1Dir(String[] controllers, String rel) {
        if (controllers.length == 0 || rel.isEmpty()) {
            return "";
        }
        for (String name : new String[]{String.join(",", controllers), controllers[0]}) {
            String dir = joinPath(joinPath(cgroupRoot, name), rel);
            if (Files.isDirectory(Paths.get(dir))) {
                return dir;
            }
        }
        return "";
    }

    /** Joins a base directory and an absolute-or-relative cgroup path without URI semantics. */
    static String joinPath(String base, String rel) {
        String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        String r = rel.startsWith("/") ? rel.substring(1) : rel;
        return b + "/" + r;
    }

    // ==================== file helpers ====================

    /** Trimmed file content, or {@code null} when it cannot be read. Never throws. */
    static String readTrim(String path) {
        try {
            return Files.readString(Paths.get(path)).trim();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The integer in a cgroup file. {@code max} and parse failures are reported as
     * {@code null} so callers can render them as unlimited / missing.
     */
    static Long readIntFile(String path) {
        return parseLong(readTrim(path));
    }

    static Long parseLong(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Parses flat cgroup files such as {@code cpu.stat} ("nr_periods 100") into long
     * values; lines that do not parse are skipped. {@code null} when unreadable.
     */
    static Map<String, Long> readKVFile(String path) {
        String s = readTrim(path);
        if (s == null) {
            return null;
        }
        Map<String, Long> out = new HashMap<>();
        for (String line : s.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length != 2) {
                continue;
            }
            Long n = parseLong(f[1]);
            if (n != null) {
                out.put(f[0], n);
            }
        }
        return out;
    }

    /**
     * The {@code avg10} value of the {@code some} line of a pressure file
     * ("some avg10=1.25 avg60=... total=..."), or {@code null} when absent.
     */
    static Double readPSIAvg10(String path) {
        String s = readTrim(path);
        if (s == null) {
            return null;
        }
        for (String line : s.split("\n")) {
            if (!line.startsWith("some ")) {
                continue;
            }
            for (String tok : line.substring(5).trim().split("\\s+")) {
                if (tok.startsWith("avg10=")) {
                    try {
                        return Double.parseDouble(tok.substring("avg10=".length()));
                    } catch (NumberFormatException e) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    static double round2(double v) {
        return (long) (v * 100 + 0.5) / 100.0;
    }

    // ==================== get_resource_limits ====================

    Map<String, Object> collectResourceLimits() {
        CgroupPaths paths = detectCgroup();
        List<String> warnings = new ArrayList<>();

        Map<String, Object> cpu = new LinkedHashMap<>();
        cpu.put("quota_cores", null);
        cpu.put("quota_us", null);
        cpu.put("period_us", null);
        cpu.put("shares", null);
        cpu.put("nr_periods", null);
        cpu.put("nr_throttled", null);
        cpu.put("throttled_ms", null);
        cpu.put("throttle_ratio", null);
        Map<String, Object> mem = new LinkedHashMap<>();
        mem.put("limit_bytes", null);
        mem.put("usage_bytes", null);
        mem.put("max_usage_bytes", null);
        mem.put("usage_percent", null);
        mem.put("oom_kills", null);
        Map<String, Object> pids = new LinkedHashMap<>();
        pids.put("current", null);
        pids.put("limit", null);
        Map<String, Object> pressure = new LinkedHashMap<>();
        pressure.put("cpu_some_avg10", null);
        pressure.put("memory_some_avg10", null);
        pressure.put("io_some_avg10", null);
        Map<String, Object> rlimits = new LinkedHashMap<>();
        rlimits.put("open_files_soft", null);
        rlimits.put("open_files_hard", null);
        putOpenFilesLimit(rlimits);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("platform", platform);
        result.put("available", !paths.version.isEmpty());
        result.put("cgroup_version", null);
        result.put("cgroup_path", null);
        result.put("cpu", cpu);
        result.put("memory", mem);
        result.put("pids", pids);
        result.put("pressure", pressure);
        result.put("rlimits", rlimits);
        result.put("warnings", warnings);
        if (paths.version.isEmpty()) {
            result.put("reason", "no cgroup found: container limits are only visible inside Linux cgroups (v1 or v2)");
            return result;
        }
        result.put("cgroup_version", paths.version);
        result.put("cgroup_path", paths.cpuDir);
        boolean v2 = "v2".equals(paths.version);

        // ---- CPU ----
        if (!paths.cpuDir.isEmpty()) {
            if (v2) {
                String max = readTrim(joinPath(paths.cpuDir, "cpu.max"));
                if (max != null) {
                    String[] f = max.split("\\s+");
                    if (f.length == 2) {
                        if (!"max".equals(f[0])) {
                            Long q = parseLong(f[0]);
                            if (q != null) {
                                cpu.put("quota_us", q);
                            }
                        }
                        Long per = parseLong(f[1]);
                        if (per != null && per > 0) {
                            cpu.put("period_us", per);
                        }
                    }
                }
                Map<String, Long> kv = readKVFile(joinPath(paths.cpuDir, "cpu.stat"));
                if (kv != null) {
                    cpu.put("nr_periods", kv.get("nr_periods"));
                    cpu.put("nr_throttled", kv.get("nr_throttled"));
                    Long t = kv.get("throttled_usec");
                    if (t != null) {
                        cpu.put("throttled_ms", round2(t / 1000.0));
                    }
                }
            } else {
                Long q = readIntFile(joinPath(paths.cpuDir, "cpu.cfs_quota_us"));
                if (q != null && q > 0) {
                    cpu.put("quota_us", q);
                }
                Long per = readIntFile(joinPath(paths.cpuDir, "cpu.cfs_period_us"));
                if (per != null && per > 0) {
                    cpu.put("period_us", per);
                }
                Long shares = readIntFile(joinPath(paths.cpuDir, "cpu.shares"));
                if (shares != null) {
                    cpu.put("shares", shares);
                }
                Map<String, Long> kv = readKVFile(joinPath(paths.cpuDir, "cpu.stat"));
                if (kv != null) {
                    cpu.put("nr_periods", kv.get("nr_periods"));
                    cpu.put("nr_throttled", kv.get("nr_throttled"));
                    Long t = kv.get("throttled_time");
                    if (t != null) {
                        cpu.put("throttled_ms", round2(t / 1e6));
                    }
                }
            }
            Long quota = (Long) cpu.get("quota_us");
            Long period = (Long) cpu.get("period_us");
            if (quota != null && period != null && period > 0) {
                cpu.put("quota_cores", round2((double) quota / period));
            }
            Long nrPeriods = (Long) cpu.get("nr_periods");
            Long nrThrottled = (Long) cpu.get("nr_throttled");
            if (nrPeriods != null && nrPeriods > 0 && nrThrottled != null) {
                double ratio = round2((double) nrThrottled / nrPeriods);
                cpu.put("throttle_ratio", ratio);
                if (ratio >= 0.01) {
                    Double stalled = (Double) cpu.get("throttled_ms");
                    warnings.add(String.format(Locale.ROOT,
                            "CPU throttled in %.0f%% of periods (%s ms stalled so far): the CPU quota is saturated, expect latency spikes",
                            ratio * 100, formatNumber(stalled == null ? 0.0 : stalled)));
                }
            }
        }

        // ---- Memory ----
        if (!paths.memDir.isEmpty()) {
            Long limit = null;
            long usage = 0;
            Long peak = null;
            if (v2) {
                String max = readTrim(joinPath(paths.memDir, "memory.max"));
                if (max != null && !"max".equals(max)) {
                    Long v = parseLong(max);
                    if (v != null && v < UNLIMITED_BYTES) {
                        limit = v;
                    }
                }
                Long u = readIntFile(joinPath(paths.memDir, "memory.current"));
                if (u != null) {
                    usage = u;
                }
                peak = readIntFile(joinPath(paths.memDir, "memory.peak")); // absent on older kernels
                Map<String, Long> kv = readKVFile(joinPath(paths.memDir, "memory.events"));
                if (kv != null) {
                    mem.put("oom_kills", kv.get("oom_kill"));
                }
            } else {
                Long v = readIntFile(joinPath(paths.memDir, "memory.limit_in_bytes"));
                if (v != null && v < UNLIMITED_BYTES) {
                    limit = v;
                }
                Long u = readIntFile(joinPath(paths.memDir, "memory.usage_in_bytes"));
                if (u != null) {
                    usage = u;
                }
                peak = readIntFile(joinPath(paths.memDir, "memory.max_usage_in_bytes"));
                Map<String, Long> kv = readKVFile(joinPath(paths.memDir, "memory.oom_control"));
                if (kv != null) {
                    mem.put("oom_kills", kv.get("oom_kill"));
                }
            }
            if (limit != null) {
                mem.put("limit_bytes", limit);
                if (limit > 0) {
                    double pct = round2((double) usage / limit * 100);
                    mem.put("usage_percent", pct);
                    if (pct >= 90) {
                        warnings.add(String.format(Locale.ROOT,
                                "Memory at %.0f%% of the cgroup limit (%d of %d bytes)", pct, usage, limit));
                    }
                }
            }
            mem.put("usage_bytes", usage);
            if (peak != null) {
                mem.put("max_usage_bytes", peak);
            }
            Long oomKills = (Long) mem.get("oom_kills");
            if (oomKills != null && oomKills > 0) {
                warnings.add(oomKills + " OOM kill(s) recorded for this cgroup");
            }
        }

        // ---- PIDs ----
        if (!paths.pidsDir.isEmpty()) {
            Long cur = readIntFile(joinPath(paths.pidsDir, "pids.current"));
            Long lim = readIntFile(joinPath(paths.pidsDir, "pids.max"));
            if (cur != null) {
                pids.put("current", cur);
            }
            if (lim != null) {
                pids.put("limit", lim);
            }
            if (cur != null && lim != null && lim > 0 && (double) cur / lim >= 0.9) {
                warnings.add(cur + " of " + lim + " allowed processes/threads in use");
            }
        }

        // ---- Pressure stall information (v2 only) ----
        if (v2) {
            Double v = readPSIAvg10(joinPath(paths.cpuDir, "cpu.pressure"));
            if (v != null) {
                pressure.put("cpu_some_avg10", v);
            }
            v = readPSIAvg10(joinPath(paths.memDir, "memory.pressure"));
            if (v != null) {
                pressure.put("memory_some_avg10", v);
            }
            v = readPSIAvg10(joinPath(paths.memDir, "io.pressure"));
            if (v != null) {
                pressure.put("io_some_avg10", v);
            }
        }
        return result;
    }

    /** Prints a double the way Go's {@code %v} does for whole numbers: {@code 50}, not {@code 50.0}. */
    private static String formatNumber(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    // ==================== rlimits ====================

    /** On Linux the open-files limit comes from {@code /proc/self/limits}; elsewhere there is no API. */
    private void putOpenFilesLimit(Map<String, Object> rlimits) {
        if (!isLinux()) {
            return;
        }
        long[] softHard = parseOpenFilesLimit(readTrim(procSelfLimits));
        if (softHard != null) {
            rlimits.put("open_files_soft", softHard[0]);
            rlimits.put("open_files_hard", softHard[1]);
        }
    }

    /**
     * Parses the {@code "Max open files   soft   hard   files"} line of {@code /proc/self/limits}
     * into {@code {soft, hard}}; {@code unlimited} is -1 (RLIM_INFINITY as a signed 64-bit value,
     * the same figure the Go port reports). {@code null} when the line is missing.
     */
    static long[] parseOpenFilesLimit(String limitsText) {
        if (limitsText == null) {
            return null;
        }
        for (String line : limitsText.split("\n")) {
            if (!line.startsWith("Max open files")) {
                continue;
            }
            String[] f = line.trim().split("\\s+");
            if (f.length < 5) {
                return null;
            }
            return new long[]{limitValue(f[3]), limitValue(f[4])};
        }
        return null;
    }

    private static long limitValue(String s) {
        return "unlimited".equalsIgnoreCase(s) ? -1L : parseLong(s) != null ? parseLong(s) : -1L;
    }

    // ==================== get_tcp_connection_states ====================

    /** One TCP socket as parsed from procfs or netstat. */
    record TcpConn(String local, String remote, String state) {
    }

    /** Sockets plus where they came from; {@code reason} is non-empty when no source could be read. */
    record TcpSnapshot(List<TcpConn> conns, String source, String reason) {
    }

    static final Map<String, String> TCP_STATE_NAMES = Map.ofEntries(
            Map.entry("01", "ESTABLISHED"), Map.entry("02", "SYN_SENT"), Map.entry("03", "SYN_RECV"),
            Map.entry("04", "FIN_WAIT1"), Map.entry("05", "FIN_WAIT2"), Map.entry("06", "TIME_WAIT"),
            Map.entry("07", "CLOSE"), Map.entry("08", "CLOSE_WAIT"), Map.entry("09", "LAST_ACK"),
            Map.entry("0A", "LISTEN"), Map.entry("0B", "CLOSING"));

    Map<String, Object> collectTcpStates(int limit) {
        TcpSnapshot snapshot = readTcpConnections();
        boolean available = snapshot.reason().isEmpty();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("platform", platform);
        result.put("available", available);
        result.put("source", snapshot.source());
        result.put("reason", available ? null : snapshot.reason());
        result.put("total", available ? snapshot.conns().size() : 0);
        result.put("by_state", new TreeMap<String, Integer>());
        result.put("top_remote_endpoints", new ArrayList<Map<String, Object>>());
        result.put("warnings", new ArrayList<String>());
        if (!available) {
            return result;
        }
        result.putAll(summarizeTcp(snapshot.conns(), limit));
        return result;
    }

    /**
     * Aggregates sockets by state and by remote endpoint (listening sockets excluded) and
     * derives leak / churn warnings. Pure: list in, data out.
     */
    static Map<String, Object> summarizeTcp(List<TcpConn> conns, int limit) {
        Map<String, Integer> byState = new TreeMap<>();
        Map<String, Integer> remotes = new HashMap<>();
        for (TcpConn c : conns) {
            byState.merge(c.state(), 1, Integer::sum);
            if (!"LISTEN".equals(c.state()) && !c.remote().isEmpty()) {
                remotes.merge(c.remote(), 1, Integer::sum);
            }
        }
        List<String> keys = new ArrayList<>(remotes.keySet());
        keys.sort((a, b) -> {
            int byCount = Integer.compare(remotes.get(b), remotes.get(a));
            return byCount != 0 ? byCount : a.compareTo(b);
        });
        List<Map<String, Object>> top = new ArrayList<>();
        for (int i = 0; i < keys.size() && i < limit; i++) {
            String k = keys.get(i);
            Map<String, Object> endpoint = new LinkedHashMap<>();
            endpoint.put("remote_address", k);
            endpoint.put("count", remotes.get(k));
            top.add(endpoint);
        }
        List<String> warnings = new ArrayList<>();
        int closeWait = byState.getOrDefault("CLOSE_WAIT", 0);
        if (closeWait >= 50) {
            warnings.add(closeWait + " sockets in CLOSE_WAIT: the application is not closing connections (possible leak)");
        }
        int timeWait = byState.getOrDefault("TIME_WAIT", 0);
        if (timeWait >= 1000) {
            warnings.add(timeWait + " sockets in TIME_WAIT: high churn of short-lived connections may exhaust ephemeral ports");
        }
        for (Map<String, Object> t : top) {
            int count = (Integer) t.get("count");
            if (count >= 200) {
                warnings.add(count + " connections to " + t.get("remote_address"));
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", conns.size());
        out.put("by_state", byState);
        out.put("top_remote_endpoints", top);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * Lists the host's TCP sockets: procfs on Linux, netstat on macOS and Windows.
     * {@code reason} is non-empty when no source could be read.
     */
    TcpSnapshot readTcpConnections() {
        if (isLinux()) {
            List<TcpConn> conns = new ArrayList<>();
            for (String path : procNetTcpPaths) {
                String text = readTrim(path);
                if (text != null) {
                    conns.addAll(parseProcNetTcp(text));
                }
            }
            if (!conns.isEmpty()) {
                return new TcpSnapshot(conns, "procfs", "");
            }
            return new TcpSnapshot(null, "procfs", "no TCP sockets found in procfs");
        }
        if (netstatCommand == null || netstatCommand.length == 0) {
            return new TcpSnapshot(null, "", "TCP connection states are only available on Linux, macOS and Windows");
        }
        String[] run = runNetstat();
        if (run[0] != null) {
            return new TcpSnapshot(null, "netstat", "netstat failed: " + run[0]);
        }
        List<TcpConn> conns = parseNetstat(run[1]);
        if (conns.isEmpty()) {
            // Honest "unknown" rather than a misleading "no connections": sandboxes
            // and some macOS setups hide the TCP table from netstat.
            return new TcpSnapshot(null, "netstat",
                    "netstat returned no TCP sockets (the TCP table may be hidden by a sandbox or OS policy)");
        }
        return new TcpSnapshot(conns, "netstat", "");
    }

    /**
     * Runs the fixed netstat command with a hard timeout. Returns {@code {null, stdout}} or
     * {@code {failure, null}}; a process that does not finish in time is destroyed.
     */
    String[] runNetstat() {
        Process process;
        try {
            process = new ProcessBuilder(netstatCommand).start();
        } catch (IOException e) {
            return new String[]{e.getMessage() == null ? e.toString() : e.getMessage(), null};
        }
        long timeoutMs = TimeUnit.SECONDS.toMillis(netstatTimeoutSeconds);
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(timeoutMs);
            } catch (InterruptedException e) {
                return;
            }
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }, "debug-agent-netstat-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            // Read to EOF first: the watchdog closes the pipe by killing a hung process.
            StringBuilder out = new StringBuilder();
            try (Reader reader = process.inputReader()) {
                char[] buf = new char[8192];
                int n;
                while ((n = reader.read(buf)) != -1) {
                    out.append(buf, 0, n);
                }
            }
            if (!process.waitFor(timeoutMs + 1000, TimeUnit.MILLISECONDS)) {
                return new String[]{"timed out after " + netstatTimeoutSeconds + " s", null};
            }
            if (process.exitValue() != 0) {
                return new String[]{"exit code " + process.exitValue(), null};
            }
            return new String[]{null, out.toString()};
        } catch (IOException e) {
            return new String[]{e.getMessage() == null ? e.toString() : e.getMessage(), null};
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new String[]{"interrupted", null};
        } finally {
            watchdog.interrupt();
            process.destroyForcibly();
        }
    }

    /**
     * Parses {@code /proc/net/tcp} (and {@code tcp6}): hex little-endian addresses and
     * two-digit hex state codes. The header line is skipped. Pure: text in, list out.
     */
    static List<TcpConn> parseProcNetTcp(String text) {
        List<TcpConn> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        String[] lines = text.split("\n");
        for (int i = 1; i < lines.length; i++) { // skip header
            String[] f = lines[i].trim().split("\\s+");
            if (f.length < 4) {
                continue;
            }
            String[] local = parseProcAddr(f[1]);
            String[] remote = parseProcAddr(f[2]);
            if (local == null || remote == null) {
                continue;
            }
            out.add(new TcpConn(joinHostPort(local[0], local[1]), joinHostPort(remote[0], remote[1]),
                    TCP_STATE_NAMES.getOrDefault(f[3], "")));
        }
        return out;
    }

    /**
     * Decodes {@code "0100007F:0BB8"} (IPv4) or 32 hex chars (IPv6) into {@code {ip, port}};
     * procfs stores each 32-bit word in little-endian order. {@code null} when invalid.
     */
    static String[] parseProcAddr(String s) {
        int i = s.lastIndexOf(':');
        if (i < 0) {
            return null;
        }
        byte[] raw = decodeHex(s.substring(0, i));
        if (raw == null || (raw.length != 4 && raw.length != 16)) {
            return null;
        }
        byte[] b = new byte[raw.length];
        for (int w = 0; w < raw.length; w += 4) {
            for (int k = 0; k < 4; k++) {
                b[w + k] = raw[w + 3 - k];
            }
        }
        String portHex = s.substring(i + 1);
        if (portHex.isEmpty() || portHex.length() > 8) {
            return null;
        }
        long port = 0;
        for (char c : portHex.toCharArray()) {
            int d = Character.digit(c, 16);
            if (d < 0) {
                return null;
            }
            port = port * 16 + d;
        }
        return new String[]{formatIp(b), Long.toString(port)};
    }

    private static byte[] decodeHex(String s) {
        if (s.isEmpty() || s.length() % 2 != 0) {
            return null;
        }
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16);
            int lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** Dotted IPv4, or IPv6 in compressed form ({@code ::1}, as {@code net.IP.String()} prints it). */
    static String formatIp(byte[] b) {
        if (b.length == 4) {
            return dotted(b, 0);
        }
        boolean mapped = true;
        for (int i = 0; i < 10; i++) {
            mapped &= b[i] == 0;
        }
        mapped &= (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
        if (mapped) {
            return dotted(b, 12);
        }
        return formatIpv6(b);
    }

    private static String dotted(byte[] b, int off) {
        return (b[off] & 0xff) + "." + (b[off + 1] & 0xff) + "." + (b[off + 2] & 0xff) + "." + (b[off + 3] & 0xff);
    }

    /** RFC 5952-style compression of the longest run of zero groups (length >= 2). */
    static String formatIpv6(byte[] b) {
        int[] g = new int[8];
        for (int i = 0; i < 8; i++) {
            g[i] = ((b[2 * i] & 0xff) << 8) | (b[2 * i + 1] & 0xff);
        }
        int bestStart = -1;
        int bestLen = 0;
        for (int i = 0; i < 8; ) {
            if (g[i] != 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < 8 && g[j] == 0) {
                j++;
            }
            if (j - i > bestLen) {
                bestLen = j - i;
                bestStart = i;
            }
            i = j;
        }
        if (bestLen < 2) {
            bestStart = -1;
            bestLen = 0;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; ) {
            if (i == bestStart) {
                sb.append("::");
                i += bestLen;
                continue;
            }
            if (i > 0 && (sb.length() == 0 || sb.charAt(sb.length() - 1) != ':')) {
                sb.append(':');
            }
            sb.append(Integer.toHexString(g[i]));
            i++;
        }
        return sb.toString();
    }

    static String joinHostPort(String ip, String port) {
        return ip.indexOf(':') >= 0 ? "[" + ip + "]:" + port : ip + ":" + port;
    }

    /**
     * Parses {@code netstat -an -p tcp} output. macOS layout is
     * {@code tcp4 recv-q send-q local remote state}; Windows is {@code TCP local remote state [pid]}.
     * Pure: text in, list out.
     */
    static List<TcpConn> parseNetstat(String out) {
        List<TcpConn> conns = new ArrayList<>();
        if (out == null) {
            return conns;
        }
        for (String line : out.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 4 || f[0].isEmpty()) {
                continue;
            }
            boolean tcp = "tcp".equalsIgnoreCase(f[0])
                    || (f.length >= 6 && "tcp".equalsIgnoreCase(stripTrailing(f[0], "46")));
            if (!tcp) {
                continue;
            }
            int li = 1, ri = 2, si = 3; // Windows layout
            if (f.length >= 6) {
                li = 3;
                ri = 4;
                si = 5; // macOS layout (tcp4/tcp6, recv-q, send-q)
            }
            conns.add(new TcpConn(normalizeNetstatAddr(f[li]), normalizeNetstatAddr(f[ri]),
                    f[si].toUpperCase(Locale.ROOT)));
        }
        return conns;
    }

    private static String stripTrailing(String s, String chars) {
        int end = s.length();
        while (end > 0 && chars.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(0, end);
    }

    /**
     * Turns {@code "127.0.0.1.5432"} / {@code "::1.5432"} into {@code "ip:port"} and wildcard
     * endpoints ({@code "*.*"}, {@code "*.3000"}) into an empty string.
     */
    static String normalizeNetstatAddr(String s) {
        if (s.isEmpty() || s.startsWith("*")) {
            return "";
        }
        int i = s.lastIndexOf(':');
        if (i > 0) {
            if (s.substring(0, i).endsWith("]")) { // Windows "[::1]:port"
                return s;
            }
            if (!s.substring(0, i).contains(":") && isDigits(s.substring(i + 1))) { // Windows "127.0.0.1:port"
                return s;
            }
        }
        int dot = s.lastIndexOf('.');
        if (dot > 0) {
            return s.substring(0, dot) + ":" + s.substring(dot + 1);
        }
        return s;
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (char c : s.toCharArray()) {
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}
