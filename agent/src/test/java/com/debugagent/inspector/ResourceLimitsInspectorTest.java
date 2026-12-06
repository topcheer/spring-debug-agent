package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Resource limits and TCP connection states against fixtures (mirrors the Go
 * {@code inspector_resources_test.go}): a fake cgroup tree, procfs / netstat text and the
 * aggregation as pure functions, so nothing depends on the OS the suite runs on.
 */
class ResourceLimitsInspectorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path root;

    /** Points the inspector at a fake filesystem for one test. */
    private ResourceLimitsInspector withCgroup(Map<String, String> files, String selfCgroup) throws IOException {
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path full = root.resolve(e.getKey());
            Files.createDirectories(full.getParent());
            Files.writeString(full, e.getValue());
        }
        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.platform = "linux";
        inspector.cgroupRoot = root.toString();
        inspector.procSelfCgroup = root.resolve("self/cgroup").toString();
        inspector.procSelfLimits = root.resolve("self/limits").toString();
        if (selfCgroup != null && !selfCgroup.isEmpty()) {
            Files.createDirectories(root.resolve("self"));
            Files.writeString(root.resolve("self/cgroup"), selfCgroup);
        }
        return inspector;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sub(Map<String, Object> m, String key) {
        return (Map<String, Object>) m.get(key);
    }

    @SuppressWarnings("unchecked")
    private static void assertWarnings(Map<String, Object> m, String... substrings) {
        String joined = String.join("\n", (List<String>) m.get("warnings")) + "\n";
        for (String s : substrings) {
            assertTrue(joined.contains(s), "warnings missing \"" + s + "\" in:\n" + joined);
        }
    }

    // ==================== get_resource_limits ====================

    @Test
    void cgroupV2QuotaThrottlingMemoryAndPressureAreReportedWithWarnings() throws IOException {
        ResourceLimitsInspector inspector = withCgroup(Map.ofEntries(
                Map.entry("app/cpu.max", "150000 100000"),
                Map.entry("app/cpu.stat", "usage_usec 1000\nuser_usec 600\nnr_periods 100\nnr_throttled 10\nthrottled_usec 50000\n"),
                Map.entry("app/cpu.pressure", "some avg10=1.25 avg60=0.50 avg300=0.10 total=1000000\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"),
                Map.entry("app/memory.max", "200000000"),
                Map.entry("app/memory.current", "190000000"),
                Map.entry("app/memory.peak", "195000000"),
                Map.entry("app/memory.events", "low 0\nhigh 0\nmax 1\noom 1\noom_kill 2\n"),
                Map.entry("app/memory.pressure", "some avg10=0.40 avg60=0.10 avg300=0.02 total=5000\n"),
                Map.entry("app/io.pressure", "some avg10=0.10 avg60=0.02 avg300=0.00 total=200\n"),
                Map.entry("app/pids.current", "50"),
                Map.entry("app/pids.max", "100")
        ), "12:cpu,cpuacct:/x\n0::/app\n");

        Map<String, Object> res = inspector.getResourceLimits();
        assertEquals(Set.of("platform", "available", "cgroup_version", "cgroup_path", "cpu", "memory",
                "pids", "pressure", "rlimits", "warnings"), res.keySet(), "exactly the contract keys");
        assertEquals(true, res.get("available"));
        assertEquals("v2", res.get("cgroup_version"));
        assertEquals(root.resolve("app").toString(), res.get("cgroup_path"));

        Map<String, Object> cpu = sub(res, "cpu");
        assertEquals(1.5, cpu.get("quota_cores"));
        assertEquals(150000L, cpu.get("quota_us"));
        assertEquals(100000L, cpu.get("period_us"));
        assertNull(cpu.get("shares"), "shares is v1 only");
        assertEquals(100L, cpu.get("nr_periods"));
        assertEquals(10L, cpu.get("nr_throttled"));
        assertEquals(50.0, cpu.get("throttled_ms"));
        assertEquals(0.1, cpu.get("throttle_ratio"));

        Map<String, Object> mem = sub(res, "memory");
        assertEquals(200000000L, mem.get("limit_bytes"));
        assertEquals(190000000L, mem.get("usage_bytes"));
        assertEquals(195000000L, mem.get("max_usage_bytes"));
        assertEquals(95.0, mem.get("usage_percent"));
        assertEquals(2L, mem.get("oom_kills"));

        Map<String, Object> pids = sub(res, "pids");
        assertEquals(50L, pids.get("current"));
        assertEquals(100L, pids.get("limit"));

        Map<String, Object> pressure = sub(res, "pressure");
        assertEquals(1.25, pressure.get("cpu_some_avg10"));
        assertEquals(0.40, pressure.get("memory_some_avg10"));
        assertEquals(0.10, pressure.get("io_some_avg10"));

        assertWarnings(res, "CPU throttled in 10% of periods (50 ms stalled so far)",
                "Memory at 95% of the cgroup limit (190000000 of 200000000 bytes)", "2 OOM kill(s)");
        assertEquals(3, ((List<?>) res.get("warnings")).size(), res.get("warnings").toString());
    }

    @Test
    void cgroupV1UnlimitedLimitsAreNull() throws IOException {
        ResourceLimitsInspector inspector = withCgroup(Map.ofEntries(
                Map.entry("cpu,cpuacct/app/cpu.cfs_quota_us", "-1"),
                Map.entry("cpu,cpuacct/app/cpu.cfs_period_us", "100000"),
                Map.entry("cpu,cpuacct/app/cpu.shares", "512"),
                Map.entry("cpu,cpuacct/app/cpu.stat", "nr_periods 50\nnr_throttled 0\nthrottled_time 0\n"),
                Map.entry("memory/app/memory.limit_in_bytes", "9223372036854771712"),
                Map.entry("memory/app/memory.usage_in_bytes", "123456"),
                Map.entry("memory/app/memory.oom_control", "oom_kill_disable 0\nunder_oom 0\noom_kill 3\n"),
                Map.entry("pids/app/pids.current", "10"),
                Map.entry("pids/app/pids.max", "max")
        ), "3:cpu,cpuacct:/app\n4:blkio:/app\n5:memory:/app\n6:pids:/app\n");

        Map<String, Object> res = inspector.getResourceLimits();
        assertEquals("v1", res.get("cgroup_version"));
        assertEquals(root.resolve("cpu,cpuacct/app").toString(), res.get("cgroup_path"));

        Map<String, Object> cpu = sub(res, "cpu");
        assertNull(cpu.get("quota_us"));
        assertNull(cpu.get("quota_cores"));
        assertEquals(100000L, cpu.get("period_us"));
        assertEquals(512L, cpu.get("shares"));
        assertEquals(0.0, cpu.get("throttle_ratio"));

        Map<String, Object> mem = sub(res, "memory");
        assertNull(mem.get("limit_bytes"), "sentinel = unlimited");
        assertNull(mem.get("usage_percent"));
        assertEquals(123456L, mem.get("usage_bytes"));
        assertEquals(3L, mem.get("oom_kills"));
        assertNull(sub(res, "pressure").get("cpu_some_avg10"), "pressure is v2 only");

        Map<String, Object> pids = sub(res, "pids");
        assertEquals(10L, pids.get("current"));
        assertNull(pids.get("limit"), "pids.max = max is unlimited");

        assertWarnings(res, "3 OOM kill(s) recorded for this cgroup");
        assertEquals(1, ((List<?>) res.get("warnings")).size(),
                "unlimited limits raise no headroom warning: " + res.get("warnings"));
    }

    @Test
    void pidsHeadroomWarningFiresAtNinetyPercent() throws IOException {
        ResourceLimitsInspector inspector = withCgroup(Map.of(
                "app/pids.current", "90",
                "app/pids.max", "100"), "0::/app");
        Map<String, Object> res = inspector.getResourceLimits();
        assertEquals(90L, sub(res, "pids").get("current"));
        assertWarnings(res, "90 of 100 allowed processes/threads in use");
        assertEquals(1, ((List<?>) res.get("warnings")).size());

        inspector = withCgroup(Map.of(
                "app/pids.current", "89",
                "app/pids.max", "100"), "0::/app");
        assertEquals(0, ((List<?>) inspector.getResourceLimits().get("warnings")).size());
    }

    @Test
    void cgroupV1FallsBackToThePlainCpuMountName() throws IOException {
        ResourceLimitsInspector inspector = withCgroup(Map.of(
                "cpu/app/cpu.cfs_quota_us", "300000",
                "cpu/app/cpu.cfs_period_us", "100000"
        ), "3:cpu,cpuacct:/app\n5:memory:/app\n");

        Map<String, Object> res = inspector.getResourceLimits();
        assertEquals("v1", res.get("cgroup_version"));
        assertEquals(3.0, sub(res, "cpu").get("quota_cores"));
    }

    @Test
    void withoutAnyCgroupEverythingIsNullWithTheReason() throws IOException {
        ResourceLimitsInspector inspector = withCgroup(Map.of(), "");

        Map<String, Object> res = inspector.getResourceLimits();
        assertEquals(false, res.get("available"));
        assertEquals("no cgroup found: container limits are only visible inside Linux cgroups (v1 or v2)",
                res.get("reason"));
        assertNull(res.get("cgroup_version"));
        for (String k : List.of("cpu", "memory", "pids", "pressure")) {
            for (Map.Entry<String, Object> f : sub(res, k).entrySet()) {
                assertNull(f.getValue(), k + "." + f.getKey() + " should be null when unavailable");
            }
        }
    }

    @Test
    void aCgroupDirectoryWithoutFilesIsToleratedWithoutWarnings() throws IOException {
        ResourceLimitsInspector inspector = withCgroup(Map.of("app/note", "nothing useful"), "0::/app");

        Map<String, Object> res = inspector.getResourceLimits();
        assertEquals(true, res.get("available"));
        assertEquals("v2", res.get("cgroup_version"));
        assertEquals(0, ((List<?>) res.get("warnings")).size());
        assertEquals(0L, sub(res, "memory").get("usage_bytes"), "usage is reported as 0 when the file is missing");
        assertNull(sub(res, "cpu").get("quota_us"));
    }

    @Test
    void openFilesLimitIsParsedFromProcSelfLimitsOnlyOnLinux() throws IOException {
        Files.createDirectories(root.resolve("self"));
        Files.writeString(root.resolve("self/limits"),
                "Limit                     Soft Limit           Hard Limit           Units     \n"
                        + "Max cpu time              unlimited            unlimited            seconds   \n"
                        + "Max open files            1048576              1048576              files     \n");

        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.procSelfLimits = root.resolve("self/limits").toString();

        inspector.platform = "linux";
        Map<String, Object> rlimits = sub(inspector.getResourceLimits(), "rlimits");
        assertEquals(1048576L, rlimits.get("open_files_soft"));
        assertEquals(1048576L, rlimits.get("open_files_hard"));

        inspector.platform = "darwin";
        rlimits = sub(inspector.getResourceLimits(), "rlimits");
        assertNull(rlimits.get("open_files_soft"), "no API off Linux");
        assertNull(rlimits.get("open_files_hard"));

        long[] unlimited = ResourceLimitsInspector.parseOpenFilesLimit(
                "Max open files            unlimited            1048576              files     \n");
        assertEquals(-1L, unlimited[0]);
        assertEquals(1048576L, unlimited[1]);
        assertNull(ResourceLimitsInspector.parseOpenFilesLimit("Max cpu time 1 1 seconds"));
    }

    // ==================== parsers ====================

    @Test
    void procfsAddressesAreDecodedFromLittleEndianHex() {
        Map<String, String[]> cases = Map.of(
                "0100007F:0BB8", new String[]{"127.0.0.1", "3000"},
                "00000000:0000", new String[]{"0.0.0.0", "0"},
                "00000000000000000000000001000000:1F90", new String[]{"::1", "8080"},
                "0000000000000000FFFF00000100007F:0035", new String[]{"127.0.0.1", "53"});
        for (Map.Entry<String, String[]> e : cases.entrySet()) {
            String[] got = ResourceLimitsInspector.parseProcAddr(e.getKey());
            assertNotNull(got, e.getKey());
            assertEquals(e.getValue()[0], got[0], e.getKey());
            assertEquals(e.getValue()[1], got[1], e.getKey());
        }
        assertNull(ResourceLimitsInspector.parseProcAddr("zz:1"), "invalid hex accepted");
        assertNull(ResourceLimitsInspector.parseProcAddr("0100007F"), "port missing");
        assertEquals("2001:db8::1", ResourceLimitsInspector.formatIpv6(new byte[]{
                0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}));
        assertEquals("::", ResourceLimitsInspector.formatIpv6(new byte[16]));
    }

    @Test
    void procNetTcpTextIsParsedSkippingTheHeaderAndGarbage() {
        String body = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
                + "   0: 0100007F:0BB8 0A0A0A0A:1538 01 00000000:00000000 00:00000000 00000000 1000        0 12345 1\n"
                + "   1: 0100007F:0BB8 0A0A0A0A:1538 08 00000000:00000000 00:00000000 00000000 1000        0 12346 1\n"
                + "   2: 0100007F:C350 0A0A0A0A:1538 06 00000000:00000000 00:00000000 00000000 1000        0 12347 1\n"
                + "   3: 00000000:0BB8 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000        0 12348 1\n"
                + "garbage line\n";

        List<ResourceLimitsInspector.TcpConn> conns = ResourceLimitsInspector.parseProcNetTcp(body);
        List<ResourceLimitsInspector.TcpConn> want = List.of(
                new ResourceLimitsInspector.TcpConn("127.0.0.1:3000", "10.10.10.10:5432", "ESTABLISHED"),
                new ResourceLimitsInspector.TcpConn("127.0.0.1:3000", "10.10.10.10:5432", "CLOSE_WAIT"),
                new ResourceLimitsInspector.TcpConn("127.0.0.1:50000", "10.10.10.10:5432", "TIME_WAIT"),
                new ResourceLimitsInspector.TcpConn("0.0.0.0:3000", "0.0.0.0:0", "LISTEN"));
        assertEquals(want, conns);
    }

    @Test
    void netstatOutputIsParsedForMacAndWindowsLayouts() {
        String mac = "Active Internet connections\nProto Recv-Q Send-Q  Local Address          Foreign Address        (state)\n"
                + "tcp4       0      0  127.0.0.1.5432         10.0.0.5.52341         ESTABLISHED\n"
                + "tcp6       0      0  ::1.5432              ::1.52341              CLOSE_WAIT\n"
                + "tcp4      0      0  *.3000                *.*                   LISTEN\n"
                + "udp4       0      0  *.*                   *.*\n";
        String win = "\nActive Connections\n\n  Proto  Local Address          Foreign Address        State\n"
                + "  TCP    127.0.0.1:5432         10.0.0.5:52341          ESTABLISHED\n"
                + "  TCP    [::1]:3000             [::1]:52341              ESTABLISHED\n"
                + "  TCP    0.0.0.0:8080           0.0.0.0:0                LISTENING       4242\n";
        List<ResourceLimitsInspector.TcpConn> want = List.of(
                new ResourceLimitsInspector.TcpConn("127.0.0.1:5432", "10.0.0.5:52341", "ESTABLISHED"),
                new ResourceLimitsInspector.TcpConn("::1:5432", "::1:52341", "CLOSE_WAIT"),
                new ResourceLimitsInspector.TcpConn("", "", "LISTEN"));
        assertEquals(want, ResourceLimitsInspector.parseNetstat(mac));

        List<ResourceLimitsInspector.TcpConn> got = ResourceLimitsInspector.parseNetstat(win);
        assertEquals(3, got.size());
        assertEquals("10.0.0.5:52341", got.get(0).remote());
        assertEquals("[::1]:3000", got.get(1).local());
        assertEquals("[::1]:52341", got.get(1).remote());
        assertEquals("LISTENING", got.get(2).state());
        assertEquals("0.0.0.0:0", got.get(2).remote());
    }

    // ==================== aggregation ====================

    @Test
    void summarizeCountsByStateAndRanksRemoteEndpoints() {
        List<ResourceLimitsInspector.TcpConn> conns = new java.util.ArrayList<>();
        for (int i = 0; i < 60; i++) {
            conns.add(new ResourceLimitsInspector.TcpConn("10.0.0.2:40000", "10.0.0.9:5432", "CLOSE_WAIT"));
        }
        for (int i = 0; i < 3; i++) {
            conns.add(new ResourceLimitsInspector.TcpConn("10.0.0.2:40001", "10.0.0.9:6379", "ESTABLISHED"));
        }
        conns.add(new ResourceLimitsInspector.TcpConn("0.0.0.0:3000", "0.0.0.0:0", "LISTEN"));

        Map<String, Object> res = ResourceLimitsInspector.summarizeTcp(conns, 1);
        @SuppressWarnings("unchecked")
        Map<String, Integer> byState = (Map<String, Integer>) res.get("by_state");
        assertEquals(60, byState.get("CLOSE_WAIT"));
        assertEquals(3, byState.get("ESTABLISHED"));
        assertEquals(1, byState.get("LISTEN"));
        assertEquals(64, res.get("total"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> top = (List<Map<String, Object>>) res.get("top_remote_endpoints");
        assertEquals(1, top.size(), "limit honoured");
        assertEquals("10.0.0.9:5432", top.get(0).get("remote_address"));
        assertEquals(60, top.get(0).get("count"));
        assertWarnings(res, "60 sockets in CLOSE_WAIT: the application is not closing connections (possible leak)");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> full = (List<Map<String, Object>>)
                ResourceLimitsInspector.summarizeTcp(conns, 10).get("top_remote_endpoints");
        assertEquals(2, full.size(), "LISTEN sockets must not appear as remote endpoints");
        assertEquals("10.0.0.9:5432", full.get(0).get("remote_address"));
        assertEquals("10.0.0.9:6379", full.get(1).get("remote_address"));

        Map<String, Object> none = ResourceLimitsInspector.summarizeTcp(List.of(), 10);
        assertEquals(0, none.get("total"));
        assertEquals(0, ((List<?>) none.get("warnings")).size());
    }

    @Test
    void summarizeWarnsAboutTimeWaitChurnAndASingleBusyRemote() {
        List<ResourceLimitsInspector.TcpConn> conns = new java.util.ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            conns.add(new ResourceLimitsInspector.TcpConn("10.0.0.2:40000", "10.0.0.9:5432", "TIME_WAIT"));
        }
        conns.add(new ResourceLimitsInspector.TcpConn("10.0.0.2:40001", "10.0.0.9:6379", "ESTABLISHED"));
        Map<String, Object> res = ResourceLimitsInspector.summarizeTcp(conns, 1);
        assertWarnings(res, "1000 sockets in TIME_WAIT: high churn of short-lived connections may exhaust ephemeral ports",
                "1000 connections to 10.0.0.9:5432");
    }

    @Test
    void tiesBetweenEndpointsAreBrokenByAddress() {
        List<ResourceLimitsInspector.TcpConn> conns = List.of(
                new ResourceLimitsInspector.TcpConn("a:1", "10.0.0.2:80", "ESTABLISHED"),
                new ResourceLimitsInspector.TcpConn("a:2", "10.0.0.1:80", "ESTABLISHED"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> top = (List<Map<String, Object>>)
                ResourceLimitsInspector.summarizeTcp(conns, 10).get("top_remote_endpoints");
        assertEquals("10.0.0.1:80", top.get(0).get("remote_address"));
        assertEquals("10.0.0.2:80", top.get(1).get("remote_address"));
        assertEquals(1, top.get(0).get("count"));
    }

    // ==================== get_tcp_connection_states ====================

    @Test
    void linuxReadsProcfsAndAggregates() throws IOException {
        Path tcp = root.resolve("proc/net/tcp");
        Path tcp6 = root.resolve("proc/net/tcp6");
        Files.createDirectories(tcp.getParent());
        Files.writeString(tcp, "  sl  local_address rem_address   st\n"
                + "   0: 0100007F:0BB8 0A0A0A0A:1538 01 0\n"
                + "   1: 0100007F:0BB8 0A0A0A0A:1538 08 0\n"
                + "   2: 00000000:0BB8 00000000:0000 0A 0\n");
        Files.writeString(tcp6, "  sl  local_address rem_address   st\n"
                + "   0: 00000000000000000000000001000000:1F90 00000000000000000000000001000000:1F91 01 0\n");

        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.platform = "linux";
        inspector.procNetTcpPaths = List.of(tcp.toString(), tcp6.toString());

        Map<String, Object> res = inspector.getTcpConnectionStates(10);
        assertEquals(Set.of("platform", "available", "source", "reason", "total", "by_state",
                "top_remote_endpoints", "warnings"), res.keySet(), "exactly the contract keys");
        assertEquals("linux", res.get("platform"));
        assertEquals(true, res.get("available"));
        assertEquals("procfs", res.get("source"));
        assertNull(res.get("reason"));
        assertEquals(4, res.get("total"));
        assertEquals(Map.of("ESTABLISHED", 2, "CLOSE_WAIT", 1, "LISTEN", 1), res.get("by_state"));
        assertEquals(List.of(Map.of("remote_address", "10.10.10.10:5432", "count", 2),
                Map.of("remote_address", "[::1]:8081", "count", 1)), res.get("top_remote_endpoints"));
        assertEquals(List.of(), res.get("warnings"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> limited = (List<Map<String, Object>>)
                inspector.getTcpConnectionStates(1).get("top_remote_endpoints");
        assertEquals(1, limited.size());
    }

    @Test
    void linuxWithoutProcfsSocketsReportsUnavailable() {
        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.platform = "linux";
        inspector.procNetTcpPaths = List.of(root.resolve("missing/tcp").toString());

        Map<String, Object> res = inspector.getTcpConnectionStates(null);
        assertEquals(false, res.get("available"));
        assertEquals("procfs", res.get("source"));
        assertEquals("no TCP sockets found in procfs", res.get("reason"));
        assertEquals(0, res.get("total"));
        assertEquals(Map.of(), res.get("by_state"));
        assertEquals(List.of(), res.get("top_remote_endpoints"));
    }

    @Test
    void netstatOutputBecomesTheNetstatSource() throws IOException {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "needs a POSIX shell to stand in for netstat");
        Path fixture = root.resolve("netstat.txt");
        Files.writeString(fixture, "tcp4       0      0  127.0.0.1.5432         10.0.0.5.52341         ESTABLISHED\n"
                + "tcp4       0      0  127.0.0.1.5432         10.0.0.5.52342         ESTABLISHED\n");

        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.platform = "darwin";
        inspector.netstatCommand = new String[]{"/bin/sh", "-c", "cat \"" + fixture + "\""};
        inspector.netstatTimeoutSeconds = 10;

        Map<String, Object> res = inspector.getTcpConnectionStates(5);
        assertEquals(true, res.get("available"), res.toString());
        assertEquals("netstat", res.get("source"));
        assertEquals(2, res.get("total"));
        assertEquals(Map.of("ESTABLISHED", 2), res.get("by_state"));
    }

    @Test
    void netstatWithNoSocketsIsUnknownNotZero() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/true")), "needs /usr/bin/true");
        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.platform = "windows";
        inspector.netstatCommand = new String[]{"/usr/bin/true"};

        Map<String, Object> res = inspector.getTcpConnectionStates(5);
        assertEquals(false, res.get("available"));
        assertEquals("netstat", res.get("source"));
        assertEquals("netstat returned no TCP sockets (the TCP table may be hidden by a sandbox or OS policy)",
                res.get("reason"));
        assertEquals(0, res.get("total"));
    }

    @Test
    void netstatFailureAndMissingCommandAreReportedAsReasons() {
        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.platform = "darwin";
        inspector.netstatCommand = new String[]{root.resolve("no-such-netstat").toString()};
        Map<String, Object> failed = inspector.getTcpConnectionStates(5);
        assertEquals(false, failed.get("available"));
        assertEquals("netstat", failed.get("source"));
        assertTrue(((String) failed.get("reason")).startsWith("netstat failed: "), failed.toString());

        inspector.platform = "freebsd";
        inspector.netstatCommand = null;
        Map<String, Object> unsupported = inspector.getTcpConnectionStates(5);
        assertEquals(false, unsupported.get("available"));
        assertEquals("", unsupported.get("source"));
        assertEquals("TCP connection states are only available on Linux, macOS and Windows",
                unsupported.get("reason"));
    }

    @Test
    void netstatThatHangsIsKilledAfterTheTimeout() {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "needs a POSIX shell");
        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        inspector.platform = "darwin";
        inspector.netstatCommand = new String[]{"/bin/sh", "-c", "exec sleep 30"};
        inspector.netstatTimeoutSeconds = 1;

        long start = System.nanoTime();
        Map<String, Object> res = inspector.getTcpConnectionStates(5);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 10_000, "netstat was not timed out: " + elapsedMs + " ms");
        assertEquals(false, res.get("available"));
        assertTrue(((String) res.get("reason")).startsWith("netstat failed: "), res.toString());
    }

    @Test
    void theToolRunsOnThisPlatform() {
        ResourceLimitsInspector inspector = new ResourceLimitsInspector();
        Map<String, Object> res = inspector.getTcpConnectionStates(3);
        assertEquals(ResourceLimitsInspector.detectPlatform(), res.get("platform"));
        assertNotNull(res.get("available"));
        if (Boolean.TRUE.equals(res.get("available"))) {
            assertEquals(res.get("total"), ((Map<?, ?>) res.get("by_state")).values().stream()
                    .mapToInt(Integer.class::cast).sum());
            assertTrue(((List<?>) res.get("top_remote_endpoints")).size() <= 3);
        } else {
            assertNotNull(res.get("reason"), "unavailable without reason: " + res);
        }
    }

    // ==================== registry ====================

    @Test
    void namesAreDerivedAndTheToolsAreReadOnlyAndCallableThroughTheRegistry() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ResourceLimitsInspector());
        registry.register(new RequestInspector());

        assertTrue(registry.hasTool("get_resource_limits"));
        assertTrue(registry.hasTool("get_tcp_connection_states"));
        assertTrue(registry.hasTool("get_active_requests"));
        for (String name : List.of("get_resource_limits", "get_tcp_connection_states", "get_active_requests")) {
            assertFalse(registry.getTool(name).isMutating(), name + " must be read-only");
        }
        assertEquals(registry.toolCount(), registry.visibleToolCount(), "all three are offered to the LLM by default");

        // Parameter names survive compilation, so the LLM's {"limit": 3, "min_duration_ms": 10} binds.
        JsonNode schema = JSON.valueToTree(registry.getTool("get_tcp_connection_states").getToolDefinition());
        assertTrue(schema.toString().contains("\"limit\""), schema.toString());
        schema = JSON.valueToTree(registry.getTool("get_active_requests").getToolDefinition());
        assertTrue(schema.toString().contains("\"min_duration_ms\""), schema.toString());

        ToolExecutor executor = new ToolExecutor(registry);
        JsonNode limits = JSON.readTree(executor.execute("get_resource_limits", "{}"));
        assertTrue(limits.has("platform") && limits.has("available") && limits.has("warnings"), limits.toString());
        JsonNode tcp = JSON.readTree(executor.execute("get_tcp_connection_states", "{\"limit\": 2}"));
        assertTrue(tcp.has("by_state") && tcp.has("top_remote_endpoints"), tcp.toString());
        JsonNode active = JSON.readTree(executor.execute("get_active_requests", "{}"));
        assertEquals(0, active.get("total").asInt());
        assertTrue(active.get("tracking_hint").asText().contains("RequestCaptureFilter.beginRequest"));
    }
}
