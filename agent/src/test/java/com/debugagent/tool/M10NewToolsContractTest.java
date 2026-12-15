package com.debugagent.tool;

import com.debugagent.inspector.CpuProfileInspector;
import com.debugagent.inspector.DeploymentInspector;
import com.debugagent.inspector.RecentErrorsInspector;
import com.debugagent.inspector.SnapshotInspector;
import com.debugagent.inspector.UncaughtExceptionBuffer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10 step 5 (a): the pure-JDK tools - keys per the design, and the "when there is nothing" answers.
 */
class M10NewToolsContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> KEYS = List.of("snapshot_id", "timestamp", "summary", "total_snapshots", "message",
            "memory_pools", "class_loading");

    private static ToolExecutor executor(ToolRegistry registry, Object... inspectors) {
        for (Object inspector : inspectors) {
            registry.register(inspector);
        }
        return new ToolExecutor(registry);
    }

    private static JsonNode call(ToolExecutor executor, String tool, String args) throws Exception {
        return JSON.readTree(executor.execute(tool, args));
    }

    @Test
    void memorySnapshotsTakeListCompare() throws Exception {
        SnapshotInspector.reset();
        ToolExecutor executor = executor(new ToolRegistry(), new SnapshotInspector());
        JsonNode empty = call(executor, "list_snapshots", "{}");
        assertEquals(0, empty.get("total_snapshots").asInt());
        assertTrue(empty.get("message").asText().contains("take_snapshot"), empty.toString());

        JsonNode first = call(executor, "take_snapshot", "{}");
        for (String key : KEYS) {
            assertTrue(first.has(key), key + " missing: " + first);
        }
        assertNull(first.get("message").textValue());
        assertTrue(first.get("snapshot_id").asText().startsWith("mem-"));
        assertTrue(first.get("memory_pools").get("count").asInt() > 0);
        assertTrue(first.get("class_loading").get("loaded").asLong() > 0);
        assertTrue(first.get("summary").asText().contains("heap"));

        JsonNode alone = call(executor, "compare_snapshots", "{}");
        assertTrue(alone.get("message").asText().contains("Two snapshots"), alone.toString());

        JsonNode second = call(executor, "take_snapshot", "{\"label\":\"after\"}");
        JsonNode listed = call(executor, "list_snapshots", "{}");
        assertEquals("after", listed.get("snapshots").get(1).get("label").asText());
        JsonNode list = call(executor, "list_snapshots", "{}");
        assertEquals(2, list.get("total_snapshots").asInt());
        assertEquals(2, list.get("snapshots").size());

        JsonNode compared = call(executor, "compare_snapshots", "{}");
        assertNull(compared.get("message").textValue());
        assertEquals(first.get("snapshot_id").asText(), compared.get("snapshot_a").asText());
        assertEquals(second.get("snapshot_id").asText(), compared.get("snapshot_b").asText());
        assertTrue(compared.get("time_between_seconds").asLong() >= 0);
        assertTrue(compared.get("total_metrics").asInt() > 5);
        assertTrue(compared.get("changes").isArray());

        JsonNode unknown = call(executor, "compare_snapshots", "{\"snapshot_a\":\"nope\"}");
        assertTrue(unknown.get("message").asText().contains("Unknown snapshot"), unknown.toString());
    }

    @Test
    void heapHistogramsCompareAndLeakCandidates() throws Exception {
        SnapshotInspector.reset();
        ToolExecutor executor = executor(new ToolRegistry(), new SnapshotInspector());
        JsonNode histogram = call(executor, "take_heap_snapshot", "{}");
        if (!histogram.path("available").asBoolean(true)) {
            assertTrue(histogram.has("reason"), histogram.toString());
            return;
        }
        for (String key : List.of("snapshot_id", "timestamp", "total_classes", "summary", "total_snapshots", "message",
                "histogram_source", "gc_forced", "tool_cpu_ms", "available")) {
            assertTrue(histogram.has(key), key + " missing: " + histogram);
        }
        assertEquals("hotspot-diagnostic", histogram.get("histogram_source").asText());
        assertFalse(histogram.get("gc_forced").asBoolean());
        assertTrue(histogram.get("total_classes").asInt() > 0);
        assertTrue(histogram.get("tool_cpu_ms").asLong() >= 0);

        JsonNode leak = call(executor, "get_leak_candidates", "{}");
        assertEquals(1, leak.get("snapshot_count").asInt());
        assertTrue(leak.get("message").asText().contains("Two histograms"), leak.toString());
        assertEquals(0, leak.get("total_candidates").asInt());

        JsonNode second = call(executor, "take_heap_snapshot", "{}");
        JsonNode compared = call(executor, "compare_heap_snapshots", "{}");
        assertNull(compared.get("message").textValue());
        assertEquals(histogram.get("snapshot_id").asText(), compared.get("snapshot_a").asText());
        assertEquals(second.get("snapshot_id").asText(), compared.get("snapshot_b").asText());
        assertTrue(compared.get("type_changes").isArray());
        assertTrue(compared.get("total_objects_before").asLong() > 0);
        assertTrue(compared.has("net_delta"));
        call(executor, "get_leak_candidates", "{}");
    }

    @Test
    void cpuProfileStartsOnceStopsAndReports() throws Exception {
        ToolExecutor executor = executor(new ToolRegistry(), new CpuProfileInspector());
        JsonNode started = call(executor, "start_cpu_profile", "{\"duration_seconds\":2}");
        for (String key : List.of("status", "active", "duration_seconds", "started_at", "message", "error", "backend",
                "sampling_interval_ms")) {
            assertTrue(started.has(key), key + " missing: " + started);
        }
        assertEquals("started", started.get("status").asText());
        assertTrue(started.get("active").asBoolean());
        assertEquals(2, started.get("duration_seconds").asInt());

        JsonNode again = call(executor, "start_cpu_profile", "{}");
        assertEquals("already_running", again.get("status").asText());
        assertTrue(again.get("message").asText().contains("still running"));

        // let it take a few samples, then stop
        long busy = 0;
        long end = System.currentTimeMillis() + 700;
        while (System.currentTimeMillis() < end) {
            busy += Math.sqrt(busy + 1);
        }
        JsonNode stopped = call(executor, "stop_cpu_profile", "{}");
        for (String key : List.of("status", "elapsed_seconds", "total_samples", "top_functions", "backend")) {
            assertTrue(stopped.has(key), key + " missing: " + stopped);
        }
        assertEquals("stopped", stopped.get("status").asText());
        assertTrue(stopped.get("elapsed_seconds").asDouble() >= 0);
        assertTrue(stopped.get("total_samples").asLong() >= 0);
        if (stopped.get("top_functions").size() > 0) {
            JsonNode top = stopped.get("top_functions").get(0);
            for (String key : List.of("function", "file", "line", "self_ms", "total_ms", "samples", "calls")) {
                assertTrue(top.has(key), key + " missing: " + top);
            }
            assertNull(top.get("calls").textValue());
            assertTrue(top.get("total_ms").asDouble() >= top.get("self_ms").asDouble());
        }
        JsonNode finished = call(executor, "stop_cpu_profile", "{}");
        assertEquals("completed", finished.get("status").asText());
    }

    @Test
    void diskBuildAndDeployment() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            DeploymentInspector deployment = new DeploymentInspector();
            deployment.setApplicationContext(ctx);
            ToolExecutor executor = executor(new ToolRegistry(), deployment);
            JsonNode disk = call(executor, "get_disk_usage", "{}");
            for (String key : List.of("path", "total_bytes", "free_bytes", "total_gb", "free_gb", "used_pct", "available",
                    "reason", "file_store", "drive_type")) {
                assertTrue(disk.has(key), key + " missing: " + disk);
            }
            assertTrue(disk.get("available").asBoolean(), disk.toString());
            assertTrue(disk.get("total_bytes").asLong() > 0);
            JsonNode missing = call(executor, "get_disk_usage", "{\"path\":\"/no/such/dir/m10\"}");
            assertFalse(missing.get("available").asBoolean());
            assertTrue(missing.get("reason").asText().contains("/no/such/dir/m10"));
            assertNull(missing.get("total_bytes").textValue());

            JsonNode build = call(executor, "get_build_info", "{}");
            for (String key : List.of("runtime_name", "runtime_version", "agent_version", "agent_build_time", "vcs_revision",
                    "platform", "arch", "java_vendor", "jvm_name", "spring_boot_version", "spring_application_name", "build_time",
                    "git_commit")) {
                assertTrue(build.has(key), key + " missing: " + build);
            }
            assertTrue(build.get("runtime_version").asText().startsWith("17") || !build.get("runtime_version").asText().isEmpty());
            assertNull(build.get("agent_build_time").textValue());

            JsonNode facts = call(executor, "get_deployment_info", "{}");
            for (String key : List.of("hostname", "pid", "ppid", "uptime_seconds", "container_detected", "container_type",
                    "environment", "user", "working_directory", "active_profiles", "server_port", "application_name")) {
                assertTrue(facts.has(key), key + " missing: " + facts);
            }
            assertTrue(facts.get("pid").asLong() > 0);
            assertTrue(facts.get("uptime_seconds").asLong() >= 0);
            assertEquals(ProcessHandle.current().pid(), facts.get("pid").asLong());
        }
    }

    @Test
    void logLevelsChangeAndComeBackAndErrorPatternsAggregate() throws Exception {
        com.debugagent.inspector.LogInspector logs = new com.debugagent.inspector.LogInspector();
        ToolExecutor executor = executor(new ToolRegistry(), logs);
        UncaughtExceptionBuffer.clear();
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.example.m10");

        // the tool mutates: the gate is off in tests, so the inspector is asked directly (the executor's path
        // is the same once the gate allows it)
        java.util.function.BiFunction<String, String, JsonNode> setLevel = (loggerName, levelName) -> {
            try {
                return JSON.readTree(JSON.writeValueAsString(logs.setLogLevel(loggerName, levelName)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        JsonNode changed = setLevel.apply("com.example.m10", "debug");
        for (String key : List.of("logger", "previous_level", "new_level", "status", "supported_levels", "message", "error",
                "logging_system", "effective_level")) {
            assertTrue(changed.has(key), key + " missing: " + changed);
        }
        assertEquals("success", changed.get("status").asText(), changed.toString());
        assertEquals("DEBUG", changed.get("new_level").asText());
        assertEquals("DEBUG", changed.get("effective_level").asText());
        assertEquals("logback", changed.get("logging_system").asText());
        assertTrue(changed.get("supported_levels").toString().contains("WARN"));

        JsonNode invalid = setLevel.apply("com.example.m10", "LOUD");
        assertEquals("error", invalid.get("status").asText());
        assertTrue(invalid.get("error").asText().contains("LOUD"));
        assertEquals("DEBUG", invalid.get("previous_level").asText());

        // errors with the same shape aggregate into one pattern, from the log capture and the exception buffer
        org.slf4j.Logger probe = org.slf4j.LoggerFactory.getLogger("com.example.m10.probe");
        probe.error("Order 12345 failed: timeout after 30 ms");
        probe.error("Order 67890 failed: timeout after 45 ms", new java.io.IOException("socket closed"));
        probe.error("Something else entirely happened");
        probe.info("not an error");
        UncaughtExceptionBuffer.record(new IllegalStateException("Order 99999 failed: timeout after 10 ms"), "servlet");
        JsonNode patterns = call(executor, "get_error_patterns", "{}");
        for (String key : List.of("total_errors", "pattern_count", "patterns", "message", "source", "sample_stacktrace")) {
            assertTrue(patterns.has(key), key + " missing: " + patterns);
        }
        assertEquals(4, patterns.get("total_errors").asInt(), patterns.toString());
        JsonNode top = patterns.get("patterns").get(0);
        assertEquals(3, top.get("count").asInt(), "the timeout shape from logs and from the buffer: " + patterns);
        assertTrue(top.get("pattern").asText().startsWith("Order <n> failed: timeout after <n> ms"), top.toString());
        assertEquals("log", top.get("type").asText());
        for (String key : List.of("pattern", "count", "first_seen", "last_seen", "example", "type")) {
            assertTrue(top.has(key), key + " missing: " + top);
        }
        assertTrue(patterns.get("source").toString().contains("log-capture"));
        assertTrue(patterns.get("source").toString().contains("uncaught-exceptions"));
        JsonNode limited = call(executor, "get_error_patterns", "{\"limit\":1}");
        assertEquals(1, limited.get("patterns").size());
        assertTrue(limited.get("message").asText().contains("more patterns"), limited.toString());

        // put the logger back
        JsonNode restored = setLevel.apply("com.example.m10", "info");
        assertEquals("success", restored.get("status").asText());
        logger.setLevel(null);
    }

    @Test
    void poolWaitCacheKeysAndRedisAnswerHonestlyWithoutTheirLibraries() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            java.util.Map<String, org.springframework.cache.concurrent.ConcurrentMapCache> caches = new java.util.LinkedHashMap<>();
            caches.put("orders", new org.springframework.cache.concurrent.ConcurrentMapCache("orders"));
            caches.put("sessions", new org.springframework.cache.concurrent.ConcurrentMapCache("sessions"));
            ctx.registerBean("cacheManager", org.springframework.cache.CacheManager.class, () -> new org.springframework.cache.CacheManager() {
                @Override public org.springframework.cache.Cache getCache(String name) { return caches.get(name); }
                @Override public java.util.Collection<String> getCacheNames() { return caches.keySet(); }
            });
            ctx.refresh();
            org.springframework.cache.concurrent.ConcurrentMapCache orders = caches.get("orders");
            orders.put("order:1", "a"); orders.put("order:2", "b"); orders.put("customer:9", "c");

            com.debugagent.inspector.DataSourceInspector dataSource = new com.debugagent.inspector.DataSourceInspector();
            dataSource.setApplicationContext(ctx);
            com.debugagent.inspector.CacheInspector cache = new com.debugagent.inspector.CacheInspector();
            cache.setApplicationContext(ctx);
            com.debugagent.inspector.RedisInspector redis = new com.debugagent.inspector.RedisInspector();
            redis.setApplicationContext(ctx);
            ToolExecutor executor = executor(new ToolRegistry(), dataSource, cache, redis);

            JsonNode pools = call(executor, "get_pool_wait_stats", "{}");
            for (String key : List.of("pool_count", "pools", "message", "pool_type", "metric_source")) {
                assertTrue(pools.has(key), key + " missing: " + pools);
            }
            assertEquals(0, pools.get("pool_count").asInt());
            assertTrue(pools.get("message").asText().contains("No DataSource"), pools.toString());

            JsonNode keys = call(executor, "get_cache_keys", "{\"cache\":\"orders\",\"prefix\":\"order:\"}");
            for (String key : List.of("cache", "prefix", "count", "keys", "truncated", "message", "cache_type", "available",
                    "reason", "error")) {
                assertTrue(keys.has(key), key + " missing: " + keys);
            }
            assertEquals("concurrentMap", keys.get("cache_type").asText(), keys.toString());
            assertEquals(2, keys.get("count").asInt());
            assertEquals(2, keys.get("keys").size());
            assertFalse(keys.get("truncated").asBoolean());
            JsonNode truncated = call(executor, "get_cache_keys", "{\"cache\":\"orders\",\"limit\":1}");
            assertTrue(truncated.get("truncated").asBoolean(), truncated.toString());
            JsonNode unknown = call(executor, "get_cache_keys", "{\"cache\":\"nope\"}");
            assertTrue(unknown.get("error").asText().contains("orders"), unknown.toString());
            JsonNode emptyPrefix = call(executor, "get_cache_keys", "{\"cache\":\"sessions\"}");
            assertTrue(emptyPrefix.get("message").asText().contains("No key"), emptyPrefix.toString());

            JsonNode latency = call(executor, "get_redis_latency", "{}");
            for (String key : List.of("client_count", "clients", "message", "client_library", "database")) {
                assertTrue(latency.has(key), key + " missing: " + latency);
            }
            assertEquals(0, latency.get("client_count").asInt());
            assertTrue(latency.get("message").asText().contains("RedisConnectionFactory"), latency.toString());
            JsonNode pool = call(executor, "get_redis_pool_stats", "{}");
            assertEquals(0, pool.get("client_count").asInt());
            assertTrue(pool.get("message").asText().contains("RedisConnectionFactory"), pool.toString());
        }
    }

    @Test
    void recentErrorsComeFromTheBufferWithTheirSource() throws Exception {
        RecentErrorsInspector inspector = new RecentErrorsInspector();
        ToolExecutor executor = executor(new ToolRegistry(), inspector);
        UncaughtExceptionBuffer.clear();
        JsonNode empty = call(executor, "get_recent_errors", "{}");
        for (String key : List.of("total_captured", "max_buffer", "returned", "filter", "errors", "message", "sources")) {
            assertTrue(empty.has(key), key + " missing: " + empty);
        }
        assertEquals(0, empty.get("total_captured").asInt());
        assertEquals(500, empty.get("max_buffer").asInt());
        assertTrue(empty.get("message").asText().contains("No uncaught exception"), empty.toString());

        UncaughtExceptionBuffer.record(new IllegalStateException("boom one",
                new java.io.IOException("root cause one")), "servlet");
        UncaughtExceptionBuffer.record(new NullPointerException("boom two"), "uncaught_exception", "worker-1");
        JsonNode all = call(executor, "get_recent_errors", "{}");
        assertEquals(2, all.get("total_captured").asInt());
        assertEquals(2, all.get("errors").size());
        JsonNode newest = all.get("errors").get(0);
        assertEquals("uncaught_exception", newest.get("source").asText());
        assertEquals("worker-1", newest.get("thread").asText());
        assertTrue(newest.get("message").asText().contains("boom two"), newest.toString());
        assertEquals("java.lang.NullPointerException", newest.get("name").asText());
        assertTrue(newest.get("stack").isArray());

        JsonNode servletOnly = call(executor, "get_recent_errors", "{\"source\":\"servlet\"}");
        assertEquals(1, servletOnly.get("returned").asInt());
        assertEquals("servlet", servletOnly.get("errors").get(0).get("source").asText());
        assertEquals("java.io.IOException", servletOnly.get("errors").get(0).get("name").asText(), "the root cause is named");
        assertTrue(servletOnly.get("errors").get(0).get("message").asText().contains("root cause one"));
        assertEquals("servlet", servletOnly.get("filter").asText());

        JsonNode none = call(executor, "get_recent_errors", "{\"source\":\"nope\"}");
        assertEquals(0, none.get("returned").asInt());
        assertTrue(none.get("message").asText().contains("No captured exception from source"), none.toString());
        assertFalse(all.get("sources").toString().contains("servlet") && !UncaughtExceptionBuffer.servletFilterInstalled,
                "servlet is listed only when the embedded filter is installed: " + all.get("sources"));
    }
}
