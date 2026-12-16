package com.debugagent.inspector;

import com.debugagent.tool.SecretRedactor;
import com.debugagent.tool.ToolTimeouts;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.lang.reflect.Method;
import java.util.*;

/**
 * Redis diagnostic tools.
 * Inspects Redis server info, slowlog, and key details.
 * Conditional on Spring Data Redis being on classpath.
 */
public class RedisInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @SuppressWarnings("unchecked")
    private Object getConnection() throws Exception {
        Class<?> factoryClass = Class.forName("org.springframework.data.redis.connection.RedisConnectionFactory", false, ctx.getClassLoader());
        Object factory = ctx.getBean(factoryClass);
        Method connect = factoryClass.getMethod("getConnection");
        return connect.invoke(factory);
    }

    private record ConnectionHandle(Object connection) implements AutoCloseable {
        @Override
        public void close() {
            if (connection == null) {
                return;
            }
            if (connection instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception ignored) {}
                return;
            }
            try {
                connection.getClass().getMethod("close").invoke(connection);
            } catch (Exception ignored) {}
        }
    }

    private ConnectionHandle openConnection() throws Exception {
        Object conn = ToolTimeouts.callWithTimeoutSeconds(
                ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "Redis connection", this::getConnection);
        return new ConnectionHandle(conn);
    }

    @DebugTool(description = "Redis round-trip time per client: PING N times, minimum, average and maximum.")
    public Map<String, Object> getRedisLatency(
            @ToolParam(description = "Only this client (bean name); omitted: every registered client.") String clientName,
            @ToolParam(description = "PINGs per client (1-50, default 10).") Integer samples
    ) {
        int count = samples == null ? 10 : Math.min(Math.max(samples, 1), 50);
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> clients = new ArrayList<>();
        long budgetEnd = System.nanoTime() + 10_000_000_000L;
        for (Map.Entry<String, Object> entry : redisConnectionFactories().entrySet()) {
            if (clientName != null && !clientName.isBlank() && !clientName.equals(entry.getKey())) {
                continue;
            }
            Map<String, Object> client = new LinkedHashMap<>();
            client.put("name", entry.getKey());
            client.put("samples", count);
            int ok = 0;
            int failed = 0;
            long min = Long.MAX_VALUE;
            long max = 0;
            double sum = 0;
            String error = null;
            boolean budgetExceeded = false;
            try (ConnectionHandle handle = openConnection(entry.getValue())) {
                Object connection = handle.connection();
                for (int i = 0; i < count; i++) {
                    if (System.nanoTime() > budgetEnd) {
                        budgetExceeded = true;
                        break;
                    }
                    long start = System.nanoTime();
                    try {
                        Object pong = ToolTimeouts.callWithTimeoutSeconds(2, "Redis PING", () -> ReflectionHelper.invokeMethod(connection, "ping"));
                        long micros = (System.nanoTime() - start) / 1_000;
                        if (pong == null) {
                            throw new IllegalStateException("PING returned nothing");
                        }
                        ok++;
                        min = Math.min(min, micros);
                        max = Math.max(max, micros);
                        sum += micros;
                    } catch (Exception e) {
                        failed++;
                        error = ReflectionHelper.describe(e);
                    }
                }
            } catch (Exception e) {
                error = ReflectionHelper.describe(e);
                failed = count;
            }
            client.put("successful_pings", ok);
            client.put("failed_pings", failed);
            client.put("min_ms", ok == 0 ? null : Math.round(min / 10.0) / 100.0);
            client.put("avg_ms", ok == 0 ? null : Math.round(sum / ok / 10.0) / 100.0);
            client.put("max_ms", ok == 0 ? null : Math.round(max / 10.0) / 100.0);
            client.put("error", error);
            client.put("budget_exceeded", budgetExceeded);
            clients.add(client);
        }
        out.put("client_count", clients.size());
        out.put("clients", clients);
        out.put("message", clients.isEmpty() ? noClientMessage(clientName) :
                (System.nanoTime() > budgetEnd ? "The 10 s budget ran out; fewer PINGs than asked were made (budget_exceeded)." : null));
        out.put("client_library", clients.isEmpty() ? null : libraryOf(redisConnectionFactories().values().iterator().next()));
        out.put("database", clients.isEmpty() ? null : ReflectionHelper.invokeMethod(redisConnectionFactories().values().iterator().next(), "getDatabase"));
        return out;
    }

    @DebugTool(description = "Connection pool of each Redis client: active, idle, waiting, hits, misses, timeouts.")
    public Map<String, Object> getRedisPoolStats(
            @ToolParam(description = "Only this client (bean name); omitted: every registered client.") String clientName
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> clients = new ArrayList<>();
        Map<String, Object> factories = redisConnectionFactories();
        for (Map.Entry<String, Object> entry : factories.entrySet()) {
            if (clientName != null && !clientName.isBlank() && !clientName.equals(entry.getKey())) {
                continue;
            }
            Object factory = entry.getValue();
            Map<String, Object> client = new LinkedHashMap<>();
            client.put("name", entry.getKey());
            String library = libraryOf(factory);
            client.put("pool_type", library);
            Object jedisPool = ReflectionHelper.invokeMethod(factory, "getPool");
            if (jedisPool != null) {
                client.put("active", ReflectionHelper.invokeMethod(jedisPool, "getNumActive"));
                client.put("idle", ReflectionHelper.invokeMethod(jedisPool, "getNumIdle"));
                client.put("waiting", ReflectionHelper.invokeMethod(jedisPool, "getNumWaiters"));
                client.put("max", ReflectionHelper.invokeMethod(jedisPool, "getMaxTotal"));
            } else {
                // Lettuce shares one connection (or a commons-pool2 pool whose counters it does not expose)
                client.put("pool_type", "none");
                client.put("active", null);
                client.put("idle", null);
                client.put("waiting", null);
                client.put("max", null);
            }
            client.put("hits", null);
            client.put("misses", null);
            client.put("timeouts", null);
            client.put("error", null);
            clients.add(client);
        }
        out.put("client_count", clients.size());
        out.put("clients", clients);
        out.put("message", clients.isEmpty() ? noClientMessage(clientName)
                : "hits, misses and timeouts are not exposed by the Redis clients' pools here (null).");
        out.put("client_library", clients.isEmpty() ? null : libraryOf(factories.values().iterator().next()));
        out.put("database", clients.isEmpty() ? null : ReflectionHelper.invokeMethod(factories.values().iterator().next(), "getDatabase"));
        return out;
    }

    /** Why no client: none in the context, or the asked name is not one of the ones there are. */
    private String noClientMessage(String clientName) {
        Map<String, Object> factories = redisConnectionFactories();
        if (factories.isEmpty()) {
            return "No RedisConnectionFactory bean in this context; configure spring.data.redis.* (or spring.redis.*) to register one.";
        }
        return "No Redis client named '" + clientName + "'; the clients are: " + factories.keySet() + ".";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redisConnectionFactories() {
        try {
            Class<?> factoryClass = Class.forName("org.springframework.data.redis.connection.RedisConnectionFactory", false, ctx.getClassLoader());
            return new LinkedHashMap<>(ctx.getBeansOfType((Class<Object>) factoryClass));
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private ConnectionHandle openConnection(Object factory) throws Exception {
        Object conn = ToolTimeouts.callWithTimeoutSeconds(
                ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "Redis connection", () -> factory.getClass().getMethod("getConnection").invoke(factory));
        return new ConnectionHandle(conn);
    }

    private static String libraryOf(Object factory) {
        String name = factory.getClass().getSimpleName();
        if (name.toLowerCase().contains("jedis")) {
            return "jedis";
        }
        if (name.toLowerCase().contains("lettuce")) {
            return "lettuce";
        }
        return "other";
    }

    @DebugTool(description = "Redis server info: version, memory usage, connected clients, keyspace stats, replication status.")
    public Map<String, Object> getRedisInfo() {
        Map<String, Object> result = new LinkedHashMap<>();

        try (ConnectionHandle handle = openConnection()) {
            Object conn = handle.connection();

            // Get server info
            Method info = conn.getClass().getMethod("info");
            Object infoProps = ToolTimeouts.callWithTimeoutSeconds(
                    ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "Redis info", () -> info.invoke(conn));
            Map<String, String> serverInfo = new LinkedHashMap<>();

            if (infoProps instanceof java.util.Properties props) {
                // Group by section
                Map<String, Object> grouped = new LinkedHashMap<>();
                Map<String, String> server = new LinkedHashMap<>();
                Map<String, String> memory = new LinkedHashMap<>();
                Map<String, String> clients = new LinkedHashMap<>();
                Map<String, String> stats = new LinkedHashMap<>();
                Map<String, String> keyspace = new LinkedHashMap<>();

                for (String key : props.stringPropertyNames()) {
                    String val = props.getProperty(key);
                    if (key.startsWith("redis_") || key.startsWith("os") || key.startsWith("process")
                            || key.startsWith("run") || key.startsWith("config") || key.startsWith("tcp")
                            || key.startsWith("uptime")) {
                        server.put(key, val);
                    } else if (key.startsWith("used_") || key.startsWith("mem_") || key.startsWith("maxmemory")
                            || key.startsWith("fragmentation")) {
                        memory.put(key, val);
                    } else if (key.startsWith("connected_") || key.startsWith("blocked_") || key.startsWith("client")) {
                        clients.put(key, val);
                    } else if (key.startsWith("total_") || key.startsWith("expired_") || key.startsWith("evicted_")
                            || key.startsWith("keyspace_") || key.startsWith("rejected")) {
                        stats.put(key, val);
                    } else if (key.startsWith("db")) {
                        keyspace.put(key, val);
                    } else {
                        server.put(key, val);
                    }
                }

                grouped.put("server", server);
                grouped.put("memory", memory);
                grouped.put("clients", clients);
                grouped.put("stats", stats);
                grouped.put("keyspace", keyspace);
                result.putAll(grouped);

                // Key metrics
                result.put("redisVersion", server.get("redis_version"));
                result.put("uptimeDays", server.get("uptime_in_days"));
                result.put("usedMemoryHuman", memory.get("used_memory_human"));
                result.put("maxMemoryHuman", memory.get("maxmemory_human"));
                result.put("connectedClients", clients.get("connected_clients"));
                result.put("totalCommandsProcessed", stats.get("total_commands_processed"));
            }

            // DB size
            try {
                Method dbSize = conn.getClass().getMethod("dbSize");
                Long size = (Long) dbSize.invoke(conn);
                result.put("dbSize", size);
            } catch (Exception ignored) {}

        } catch (Exception e) {
            result.put("error", ReflectionHelper.describe(e));
            result.put("hint", "Ensure Redis is running and spring-data-redis is on classpath.");
        }

        return result;
    }

    @DebugTool(description = "Redis slowlog: queries that took longer than the configured threshold.")
    public List<Map<String, Object>> getRedisSlowlog(
            @ToolParam(description = "Number of entries to retrieve (default 10).") Integer count
    ) {
        List<Map<String, Object>> slowlog = new ArrayList<>();
        int n = count != null ? Math.min(Math.max(count, 1), 50) : 10;

        try (ConnectionHandle handle = openConnection()) {
            Object conn = handle.connection();
            // slowLogGet
            Method slowLogGet;
            try {
                slowLogGet = conn.getClass().getMethod("slowLogGet", long.class);
            } catch (NoSuchMethodException e) {
                slowLogGet = conn.getClass().getMethod("slowLogGet");
            }

            Object entries;
            try {
                entries = slowLogGet.invoke(conn, (long) n);
            } catch (Exception e) {
                entries = slowLogGet.invoke(conn);
            }

            if (entries instanceof List<?> list) {
                for (Object entry : list) {
                    Map<String, Object> slowEntry = new LinkedHashMap<>();
                    // SlowLog entry structure: id, timeStamp (epoch seconds), executionTime (micros), args, clientHost, clientName
                    if (entry instanceof List<?> parts && parts.size() >= 4) {
                        slowEntry.put("id", parts.get(0));
                        slowEntry.put("timestamp", java.time.Instant.ofEpochSecond(
                                ((Number) parts.get(1)).longValue()).toString());
                        slowEntry.put("durationMicros", parts.get(2));
                        slowEntry.put("durationMs", ((Number) parts.get(2)).longValue() / 1000.0);
                        Object args = parts.get(3);
                        if (args instanceof List<?> argList) {
                            List<String> argStrings = new ArrayList<>();
                            for (Object a : argList) argStrings.add(a.toString());
                            slowEntry.put("command", SecretRedactor.redactRedisCommand(String.join(" ", argStrings)));
                        }
                        if (parts.size() > 4) slowEntry.put("clientHost", parts.get(4));
                    } else {
                        slowEntry.put("raw", entry.toString());
                    }
                    slowlog.add(slowEntry);
                }
            }

        } catch (Exception e) {
            slowlog.add(Map.of("error", ReflectionHelper.describe(e)));
        }

        return slowlog;
    }

    @DebugTool(description = "A specific Redis key: type, TTL, size in bytes, and a preview of its value.")
    public Map<String, Object> getRedisKeyInfo(
            @ToolParam(description = "Redis key name.", required = true) String key
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        try (ConnectionHandle handle = openConnection()) {
            Object conn = handle.connection();
            result.put("key", key);

            // Type
            Method typeMethod = conn.getClass().getMethod("type", byte[].class);
            Object dataType = typeMethod.invoke(conn, key.getBytes());
            result.put("type", dataType != null ? dataType.toString() : "none");

            // TTL
            try {
                Method ttlMethod = conn.getClass().getMethod("ttl", byte[].class);
                Object ttl = ttlMethod.invoke(conn, key.getBytes());
                if (ttl instanceof Long t) {
                    result.put("ttlSeconds", t);
                    result.put("ttlHuman", t < 0 ? "no expiry" : (t + "s"));
                }
            } catch (Exception ignored) {}

            // Get value preview based on type
            String type = result.get("type").toString();
            boolean sensitiveKey = SecretRedactor.isSensitiveKey(key);
            try {
                if (type.contains("STRING")) {
                    Method getMethod = conn.getClass().getMethod("get", byte[].class);
                    Object value = getMethod.invoke(conn, key.getBytes());
                    if (value instanceof byte[] bytes) {
                        String str = new String(bytes);
                        result.put("valueLength", str.length());
                        if (sensitiveKey) {
                            result.put("valuePreview", SecretRedactor.REDACTED);
                        } else {
                            String safe = SecretRedactor.redactConfigText(str);
                            result.put("valuePreview", safe.length() > 500
                                    ? safe.substring(0, 500) + "... (truncated)" : safe);
                        }
                    }
                } else if (type.contains("LIST")) {
                    Method lLen = conn.getClass().getMethod("lLen", byte[].class);
                    Object size = lLen.invoke(conn, key.getBytes());
                    result.put("listLength", size);

                    Method lRange = conn.getClass().getMethod("lRange", byte[].class, long.class, long.class);
                    Object range = lRange.invoke(conn, key.getBytes(), 0L, 9L);
                    if (range instanceof List<?> list) {
                        List<String> items = new ArrayList<>();
                        for (Object item : list) {
                            if (sensitiveKey) {
                                items.add(SecretRedactor.REDACTED);
                            } else {
                                String rawItem = item instanceof byte[] b ? new String(b) : String.valueOf(item);
                                items.add(SecretRedactor.redactString(rawItem));
                            }
                        }
                        result.put("first10Items", items);
                    }
                } else if (type.contains("HASH")) {
                    Method hGetAll = conn.getClass().getMethod("hGetAll", byte[].class);
                    Object hash = ToolTimeouts.callWithTimeoutSeconds(
                            ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "Redis hGetAll",
                            () -> hGetAll.invoke(conn, key.getBytes()));
                    if (hash instanceof Map<?, ?> map) {
                        Map<String, String> simplified = new LinkedHashMap<>();
                        int i = 0;
                        for (Map.Entry<?, ?> entry : map.entrySet()) {
                            if (i++ >= 20) break;
                            String k = entry.getKey() instanceof byte[] b ? new String(b) : String.valueOf(entry.getKey());
                            String v = entry.getValue() instanceof byte[] b ? new String(b) : String.valueOf(entry.getValue());
                            if (sensitiveKey || SecretRedactor.isSensitiveKey(k)) {
                                simplified.put(k, SecretRedactor.REDACTED);
                            } else {
                                simplified.put(k, SecretRedactor.redactString(v));
                            }
                        }
                        result.put("hashFieldCount", map.size());
                        result.put("first20Fields", simplified);
                    }
                } else if (type.contains("SET")) {
                    Method sCard = conn.getClass().getMethod("sCard", byte[].class);
                    result.put("setSize", sCard.invoke(conn, key.getBytes()));
                }
            } catch (Exception ignored) {}

        } catch (Exception e) {
            result.put("error", ReflectionHelper.describe(e));
        }

        return result;
    }
}
