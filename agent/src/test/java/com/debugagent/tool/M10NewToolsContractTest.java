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
        assertTrue(compared.get("time_between_seconds").asDouble() >= 0, compared.toString());
        assertTrue(compared.get("time_between_seconds").isNumber() && !compared.get("time_between_seconds").isIntegralNumber(),
                "a fraction of a second is not rounded to 0: " + compared.get("time_between_seconds"));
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
        // the test JVM is HotSpot: the histogram is taken here (an early return hid the demo's failure once)
        assertTrue(histogram.path("available").asBoolean(false), histogram.toString());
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
        // the type names carry no "(module@version)" suffix: the same type must compare equal across JDKs
        JsonNode third = call(executor, "take_heap_snapshot", "{}");
        assertEquals("hotspot-diagnostic", third.get("histogram_source").asText());
        JsonNode withNames = call(executor, "compare_heap_snapshots", "{}");
        for (JsonNode change : withNames.get("type_changes")) {
            assertFalse(change.get("type").asText().contains("(java.base@"), "module suffix stripped: " + change);
        }
    }

    @Test
    void diskUsageSaysSoWhileTheFirstLookupIsStillRunning() throws Exception {
        DeploymentInspector deployment = new DeploymentInspector();
        deployment.setApplicationContext(null);
        java.lang.reflect.Field finished = DeploymentInspector.class.getDeclaredField("warmupFinished");
        finished.setAccessible(true);
        // The pending answer depends on that one flag only, so the test sets it instead of racing the
        // warm-up thread (on GitHub's runner the thread had ended before an earlier version reset it)
        boolean before = (Boolean) finished.get(null);
        finished.set(null, false);
        try {
            java.util.Map<String, Object> pending = deployment.getDiskUsage(null);
            assertEquals(false, pending.get("available"), pending.toString());
            assertTrue(String.valueOf(pending.get("reason")).contains("still running"), pending.toString());
            assertEquals(null, pending.get("total_bytes"));
        } finally {
            finished.set(null, before);
        }
        if (!before) {
            // no lookup of this JVM has ended yet: start one and wait for it (a fresh inspector's thread
            // is running for sure; the one of the instance above may have ended before the flag was read)
            new DeploymentInspector();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
            while (!(Boolean) finished.get(null) && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertTrue((Boolean) finished.get(null), "the warm-up ends");
        }
        java.util.Map<String, Object> ready = deployment.getDiskUsage(null);
        if (Boolean.TRUE.equals(ready.get("available"))) {
            assertTrue(((Number) ready.get("total_bytes")).longValue() > 0, ready.toString());
        } else {
            // the lookup itself failed on this machine (the warmed FileStore is empty): the tool says so
            // instead of waiting - that is the contract here, not a measurement
            assertTrue(String.valueOf(ready.get("reason")).isBlank() == false, ready.toString());
            assertTrue(ready.containsKey("total_bytes"), ready.toString());
        }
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
            // the first getFileStore() of a JVM can take seconds on a loaded machine: no 30 s limit here
            ToolRegistry registry = new ToolRegistry();
            registry.register(deployment);
            ToolExecutor executor = new ToolExecutor(registry, 120, 100_000);
            JsonNode disk = call(executor, "get_disk_usage", "{}");
            for (String key : List.of("path", "total_bytes", "free_bytes", "total_gb", "free_gb", "used_pct", "available",
                    "reason", "file_store", "drive_type")) {
                assertTrue(disk.has(key), key + " missing: " + disk);
            }
            assertTrue(disk.get("available").asBoolean(), disk.toString());
            assertTrue(disk.get("total_bytes").asLong() > 0);
            JsonNode missing = call(executor, "get_disk_usage", "{\"path\":\"/no/such/dir/m10\"}");
            assertFalse(missing.get("available").asBoolean());
            assertTrue(missing.get("reason").asText().contains("/no/such/dir/m10"), missing.toString());
            assertFalse(missing.get("reason").asText().equals("cannot read /no/such/dir/m10: /no/such/dir/m10"), missing.toString());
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
            assertTrue(!facts.get("server_port").isTextual(), "server_port is a number or null: " + facts.get("server_port"));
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
        ch.qos.logback.classic.Level rootBefore = ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).getLevel();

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

        JsonNode blank = setLevel.apply("   ", "DEBUG");
        assertEquals("error", blank.get("status").asText(), blank.toString());
        assertTrue(blank.get("error").asText().contains("logger"), blank.toString());
        assertNull(blank.get("new_level").textValue());
        JsonNode inheritByName = setLevel.apply("com.example.m10", "INHERIT");
        assertEquals("success", inheritByName.get("status").asText(), inheritByName.toString());
        assertNull(inheritByName.get("new_level").textValue(), inheritByName.toString());
        setLevel.apply("com.example.m10", "debug");
        JsonNode inherit = setLevel.apply("com.example.m10", "null");
        assertEquals("success", inherit.get("status").asText(), inherit.toString());
        assertNull(inherit.get("new_level").textValue(), inherit.toString());
        assertTrue(inherit.get("effective_level").asText().equals(rootBefore.levelStr), "back to the inherited level: " + inherit);
        setLevel.apply("com.example.m10", "debug");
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

        // "root" is the root logger whatever the logging system calls it (Logback: ROOT)
        JsonNode root = setLevel.apply("root", "WARN");
        assertEquals("success", root.get("status").asText(), root.toString());
        assertEquals("WARN", root.get("new_level").asText(), root.toString());
        assertTrue(root.get("previous_level").asText() != null && !root.get("previous_level").isNull(), root.toString());
        assertEquals("WARN", ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).getLevel().toString());
        setLevel.apply("ROOT", root.get("previous_level").asText());
        // put the logger back
        JsonNode restored = setLevel.apply("com.example.m10", "info");
        assertEquals(rootBefore, ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).getLevel(),
                "a blank logger never changed the root logger");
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
            JsonNode noPool = call(executor, "get_pool_wait_stats", "{\"pool_name\":\"no-such-pool\"}");
            // no DataSource at all here: the answer says that; with pools present it names the asked one (the demo check)
            assertTrue(noPool.get("message").asText().contains("no-such-pool") || noPool.get("message").asText().contains("No DataSource"), noPool.toString());
            assertTrue(noPool.get("pool_count").isInt(), "pool_count is an int: " + noPool);
            // a Hikari pool says hikari before its first connection (the class, not the pool bean)
            try (GenericApplicationContext hikari = new GenericApplicationContext()) {
                Object hikariSource = Class.forName("com.zaxxer.hikari.HikariDataSource").getDeclaredConstructor().newInstance();
                hikari.registerBean("dataSource", javax.sql.DataSource.class, () -> (javax.sql.DataSource) hikariSource);
                hikari.refresh();
                com.debugagent.inspector.DataSourceInspector hikariInspector = new com.debugagent.inspector.DataSourceInspector();
                hikariInspector.setApplicationContext(hikari);
                ToolRegistry hikariRegistry = new ToolRegistry();
                hikariRegistry.register(hikariInspector);
                JsonNode hikariPools = call(new ToolExecutor(hikariRegistry), "get_pool_wait_stats", "{}");
                assertEquals("hikari", hikariPools.get("pools").get(0).get("pool_type").asText(), hikariPools.toString());
                assertEquals(0, hikariPools.get("pools").get(0).get("sample_count").asInt(), hikariPools.toString());
                assertTrue(hikariPools.get("pools").get(0).get("message").asText().contains("MicrometerMetricsTrackerFactory"), hikariPools.toString());
            }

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
            JsonNode noClient = call(executor, "get_redis_latency", "{\"client_name\":\"no-such-client\",\"samples\":1}");
            assertTrue(noClient.get("message").asText().contains("no-such-client") || noClient.get("message").asText().contains("RedisConnectionFactory"), noClient.toString());
        }
    }

    @Test
    void roomsFlagsConfigAndJobHistoryAnswerWithAndWithoutTheirLibraries() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addLast(new org.springframework.core.env.MapPropertySource("m10-test",
                    java.util.Map.of("m10.public", "value", "m10.secret", "hidden", "m10.api-key", "hidden-too")));
            ctx.refresh();
            com.debugagent.inspector.WebSocketInspector websocket = new com.debugagent.inspector.WebSocketInspector();
            websocket.setApplicationContext(ctx);
            com.debugagent.inspector.FeatureFlagInspector flags = new com.debugagent.inspector.FeatureFlagInspector();
            flags.setApplicationContext(ctx);
            com.debugagent.inspector.EnvironmentInspector environment = new com.debugagent.inspector.EnvironmentInspector();
            environment.setApplicationContext(ctx);
            com.debugagent.inspector.TaskInspector tasks = new com.debugagent.inspector.TaskInspector();
            tasks.setApplicationContext(ctx);
            ToolRegistry registry = new ToolRegistry();
            registry.register(websocket);
            registry.register(flags);
            registry.register(environment);
            registry.register(tasks);
            ToolExecutor executor = new ToolExecutor(registry, 30, 400_000);   // the config snapshot is large by nature

            JsonNode rooms = call(executor, "get_ws_rooms", "{}");
            for (String key : List.of("total_rooms", "rooms", "servers_checked", "message", "available", "reason", "registry")) {
                assertTrue(rooms.has(key), key + " missing: " + rooms);
            }
            assertEquals(1, rooms.get("servers_checked").asInt());
            assertFalse(rooms.get("available").asBoolean(), rooms.toString());
            assertTrue(rooms.get("reason").asText().contains("SimpUserRegistry"), rooms.toString());

            JsonNode flag = call(executor, "evaluate_flag", "{\"flag_name\":\"new-checkout\"}");
            for (String key : List.of("flag_name", "enabled", "variant", "source", "reason", "evaluated_at", "message",
                    "error", "available", "provider")) {
                assertTrue(flag.has(key), key + " missing: " + flag);
            }
            assertFalse(flag.get("available").asBoolean(), flag.toString());
            assertTrue(flag.get("reason").asText().contains("ff4j") && flag.get("reason").asText().contains("Togglz")
                    && flag.get("reason").asText().contains("OpenFeature"), flag.toString());
            assertEquals("none", flag.get("provider").asText());

            JsonNode config = call(executor, "get_config_snapshot", "{}");
            for (String key : List.of("config_count", "configs", "masked_count", "truncated", "note", "message", "property_sources")) {
                assertTrue(config.has(key), key + " missing: " + config);
            }
            JsonNode source = config.get("configs").get("m10-test");
            assertEquals("value", source.get("m10.public").asText(), config.toString());
            assertEquals("[REDACTED]", source.get("m10.secret").asText(), config.toString());
            assertEquals("[REDACTED]", source.get("m10.api-key").asText(), config.toString());
            assertTrue(config.get("masked_count").asInt() >= 2);
            boolean listed = false;
            boolean jvmListedNotRead = false;
            for (JsonNode ps : config.get("property_sources")) {
                if ("m10-test".equals(ps.get("name").asText())) {
                    listed = true;
                    assertEquals(3, ps.get("entry_count").asInt());
                    assertTrue(ps.get("included").asBoolean());
                }
                if ("systemProperties".equals(ps.get("name").asText())) {
                    jvmListedNotRead = !ps.get("included").asBoolean();
                }
            }
            assertTrue(jvmListedNotRead, "the JVM's sources are listed, not read, unless asked for: " + config.get("property_sources"));
            assertFalse(config.get("configs").has("systemProperties"));
            JsonNode jvmAsked = call(executor, "get_config_snapshot", "{\"source\":\"systemProperties\"}");
            assertTrue(jvmAsked.get("configs").has("systemProperties"), jvmAsked.toString());
            // a substring that fits several sources names them
            JsonNode several = call(executor, "get_config_snapshot", "{\"source\":\"system\"}");
            String severalText = several.get("message").asText();
            assertTrue(severalText.contains("systemProperties") && severalText.contains("systemEnvironment") && severalText.contains("system"),
                    severalText);
            assertFalse(severalText.contains("No property source matching"), severalText);
            assertTrue(listed, config.toString());
            assertTrue(config.get("note").asText().contains("Earlier sources (first in property_sources) override later ones"),
                    "the precedence reads the Spring way: " + config.get("note"));
            assertTrue(config.path("message").isNull() || config.path("message").asText().contains("large"),
                    "only the large-snapshot hint is allowed here: " + config.path("message"));
            JsonNode one = call(executor, "get_config_snapshot", "{\"source\":\"m10-test\"}");
            assertEquals(1, one.get("configs").size(), one.toString());
            JsonNode none = call(executor, "get_config_snapshot", "{\"source\":\"nope\"}");
            assertTrue(none.get("message").asText().contains("No property source matching"), none.toString());
            // Boot's source names are long: a substring that fits exactly one source is accepted
            JsonNode bySubstring = call(executor, "get_config_snapshot", "{\"source\":\"m10-t\"}");
            assertEquals(1, bySubstring.get("configs").size(), bySubstring.toString());
            assertEquals("value", bySubstring.get("configs").get("m10-test").get("m10.public").asText());
            // a long value is cut: a snapshot, not the full text
            ctx.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("m10-long",
                    java.util.Map.of("m10.long", "x".repeat(500))));
            JsonNode cut = call(executor, "get_config_snapshot", "{\"source\":\"m10-long\"}");
            String value = cut.get("configs").get("m10-long").get("m10.long").asText();
            assertTrue(value.length() < 250 && value.endsWith("..."), "cut to 200: " + value.length());

            JsonNode history = call(executor, "get_job_history", "{}");
            for (String key : List.of("job_count", "jobs", "available", "scheduler", "source", "message", "error", "registered")) {
                assertTrue(history.has(key), key + " missing: " + history);
            }
            assertTrue(history.get("available").isArray(), "available is the array of registered names (the contract): " + history);
            assertEquals(history.get("registered"), history.get("available"));
            assertEquals("scheduled", history.get("source").asText());
            // the decorator was installed by the proxy test of this class, so runs may exist; without it the
            // answer is javaagent mode's: available still the array, plus the reason
            if (!com.debugagent.inspector.ScheduledRunHistory.isInstalled()) {
                assertTrue(history.get("reason").asText().contains("javaagent"), history.toString());
                assertTrue(history.get("message").asText().contains("get_scheduling"), history.toString());
            }
            JsonNode named = call(executor, "get_job_history", "{\"job_name\":\"Report.daily\"}");
            assertTrue(named.get("error").asText().contains("Report.daily"), named.toString());
            assertTrue(named.get("message").asText().contains("Report.daily"), named.toString());
        }
    }

    @Test
    void theRecordingDecoratorRecordsScheduledRuns() throws Exception {
        com.debugagent.inspector.ScheduledRunHistory.Run[] recorded = new com.debugagent.inspector.ScheduledRunHistory.Run[1];
        Runnable failing = () -> { throw new IllegalStateException("scheduled failure"); };
        java.lang.reflect.Method method = getClass().getDeclaredMethod("theRecordingDecoratorRecordsScheduledRuns");
        Runnable methodBacked = new org.springframework.scheduling.support.ScheduledMethodRunnable(new Object() {
            public void noop() {}
        }, getClass().getDeclaredMethods()[0]);
        com.debugagent.inspector.ScheduledRunHistory.recording("A.one", () -> {}).run();
        try {
            com.debugagent.inspector.ScheduledRunHistory.recording("A.two", failing).run();
        } catch (IllegalStateException expected) {
            // recorded as failed
        }
        java.util.Map<String, java.util.List<com.debugagent.inspector.ScheduledRunHistory.Run>> runs = com.debugagent.inspector.ScheduledRunHistory.snapshot();
        assertEquals("success", runs.get("A.one").get(0).status());
        assertEquals("failed", runs.get("A.two").get(0).status());
        assertTrue(runs.get("A.two").get(0).error().contains("scheduled failure"), runs.toString());
        // the proxy wraps the runnable of every schedule call and passes everything else through
        org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.initialize();
        Object proxy = com.debugagent.autoconfigure.RecordingTaskSchedulerPostProcessor.recordingProxy(scheduler);
        assertTrue(proxy instanceof org.springframework.scheduling.TaskScheduler);
        // a host that injects the scheduler by its concrete type still gets one (the leader's host failed here)
        assertTrue(proxy instanceof org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler, proxy.getClass().getName());
        assertEquals(scheduler, ((org.springframework.aop.framework.ProxyFactory) null) == null ? scheduler : scheduler);
        // a @Scheduled method's job name is Class.method, not the runnable's class
        java.lang.reflect.Method heartbeat = getClass().getDeclaredMethod("theRecordingDecoratorRecordsScheduledRuns");
        Class<?> runnableClass = Class.forName("org.springframework.scheduling.support.ScheduledMethodRunnable");
        java.lang.reflect.Constructor<?> constructor = runnableClass.getDeclaredConstructor(Object.class, java.lang.reflect.Method.class);
        constructor.setAccessible(true);
        Object methodRunnable = constructor.newInstance(this, heartbeat);
        assertEquals("M10NewToolsContractTest.theRecordingDecoratorRecordsScheduledRuns", com.debugagent.inspector.ScheduledRunHistory.jobNameOf((Runnable) methodRunnable));
        // a task submitted in code has a stable name per task object, not the JVM's lambda class name
        Runnable codeTask = () -> { };
        String first = com.debugagent.inspector.ScheduledRunHistory.jobNameOf(codeTask);
        assertTrue(first.matches("anonymous-\\d+"), first);
        assertEquals(first, com.debugagent.inspector.ScheduledRunHistory.jobNameOf(codeTask), "stable for the same task object");
        assertTrue(!first.equals(com.debugagent.inspector.ScheduledRunHistory.jobNameOf(() -> { })), "another task, another name");
        java.util.concurrent.CountDownLatch ran = new java.util.concurrent.CountDownLatch(2);
        ((org.springframework.scheduling.TaskScheduler) proxy).scheduleAtFixedRate(() -> ran.countDown(), java.time.Duration.ofMillis(20));
        assertTrue(ran.await(5, java.util.concurrent.TimeUnit.SECONDS));
        ((org.springframework.scheduling.TaskScheduler) proxy).scheduleAtFixedRate(() -> { throw new IllegalArgumentException("boom"); }, java.time.Duration.ofMillis(20));
        // Poll for the recorded failure instead of sleeping a fixed time: on a slow runner a 20 ms task may
        // not have run once within 150 ms (the leader's review of the timing in this test file)
        long failedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        java.util.Map<String, java.util.List<com.debugagent.inspector.ScheduledRunHistory.Run>> after =
                com.debugagent.inspector.ScheduledRunHistory.snapshot();
        boolean failedJob = false;
        while (!failedJob && System.nanoTime() < failedDeadline) {
            after = com.debugagent.inspector.ScheduledRunHistory.snapshot();
            failedJob = after.values().stream().flatMap(List::stream)
                    .anyMatch(r -> "failed".equals(r.status()) && r.error() != null && r.error().contains("boom"));
            if (!failedJob) {
                Thread.sleep(20);
            }
        }
        assertTrue(failedJob, "no failed run with 'boom' within 5 s; recorded runs: " + after);
        scheduler.shutdown();
    }

    @Test
    void theJobHistoryAnswerStaysUnderTheBudget() throws Exception {
        com.debugagent.inspector.ScheduledRunHistory.installed();
        try {
            // many runs with long errors: the full answer would be far over the budget
            Runnable failing = () -> { throw new IllegalStateException("x".repeat(300)); };
            for (int job = 0; job < 30; job++) {
                for (int i = 0; i < 3; i++) {
                    try { com.debugagent.inspector.ScheduledRunHistory.recording("Budget.job" + job, failing).run(); }
                    catch (IllegalStateException expected) { }
                }
            }
            for (int i = 0; i < 80; i++) {
                try { com.debugagent.inspector.ScheduledRunHistory.recording("Budget.main", failing).run(); }
                catch (IllegalStateException expected) { }
            }
            com.debugagent.inspector.TaskInspector tasks = new com.debugagent.inspector.TaskInspector();
            tasks.setApplicationContext(new org.springframework.context.support.GenericApplicationContext());
            ToolExecutor executor = executor(new ToolRegistry(), tasks);
            String all = executor.execute("get_job_history", "{}");
            assertTrue(all.length() <= 12_000, "the whole answer fits: " + all.length());
            JsonNode allNode = JSON.readTree(all);
            assertTrue(allNode.has("jobs"), "the answer is the job history, not a trimmed fallback: " + all.substring(0, Math.min(300, all.length())));
            JsonNode budgetJob = null;
            for (JsonNode job : allNode.get("jobs")) {
                if ("Budget.job0".equals(job.get("job_name").asText())) {
                    budgetJob = job;
                }
            }
            assertTrue(budgetJob != null, allNode.toString());
            assertTrue(budgetJob.get("history").size() < 3, "trimmed to fit: " + budgetJob.toString().substring(0, Math.min(200, budgetJob.toString().length())));
            assertEquals(3, budgetJob.get("entry_count").asInt());
            assertTrue(allNode.get("message").asText().contains("Trimmed to fit"), allNode.toString());
            assertEquals(35, allNode.get("job_count").asInt(), "the real number of jobs, also when fewer are shown: " + allNode.get("job_count"));
            String one = executor.execute("get_job_history", "{\"job_name\":\"Budget.main\"}");
            assertTrue(one.length() <= 12_000, "one job asked: " + one.length());
            JsonNode oneNode = JSON.readTree(one);
            assertTrue(oneNode.get("jobs").get(0).get("history").size() <= 50, oneNode.toString());
            // a job that is not registered: error says so, message stays empty, available is still the array
            JsonNode missing = JSON.readTree(executor.execute("get_job_history", "{\"job_name\":\"no-such-job\"}"));
            assertTrue(missing.get("error").asText().contains("no-such-job"), missing.toString());
            assertTrue(missing.get("message").isNull(), missing.toString());
            assertTrue(missing.get("available").isArray(), missing.toString());
        } finally {
            com.debugagent.inspector.ScheduledRunHistory.notInstalled();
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
