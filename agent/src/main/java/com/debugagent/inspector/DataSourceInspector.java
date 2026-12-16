package com.debugagent.inspector;

import com.debugagent.tool.ToolTimeouts;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.util.*;

/**
 * Database connection pool inspection tool.
 * Uses reflection to read pool stats from HikariCP, Tomcat DBCP2, or generic DataSource.
 */
public class DataSourceInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "How long requests waited for a connection per pool: waits, average, max, timeouts, waiting now.")
    public Map<String, Object> getPoolWaitStats(
            @ToolParam(description = "Only this pool (bean name); omitted: every registered pool.") String poolName
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> pools = new ArrayList<>();
        Map<String, DataSource> dataSources;
        try {
            dataSources = ctx.getBeansOfType(DataSource.class);
        } catch (Exception e) {
            dataSources = Map.of();
        }
        Object registry = meterRegistry();
        for (Map.Entry<String, DataSource> entry : dataSources.entrySet()) {
            if (poolName != null && !poolName.isBlank() && !poolName.equals(entry.getKey())) {
                continue;
            }
            DataSource ds = entry.getValue();
            Object unwrapped = unwrapDataSource(ds);
            Map<String, Object> pool = new LinkedHashMap<>();
            pool.put("name", entry.getKey());
            Object mxBean = ReflectionHelper.invokeMethod(unwrapped, "getHikariPoolMXBean");
            // Hikari's pool exists only after the first connection: the class says hikari before that too
            String unwrappedName = unwrapped.getClass().getName();
            String type;
            if (mxBean != null || unwrappedName.startsWith("com.zaxxer.hikari")) {
                type = "hikari";
            } else if (ReflectionHelper.invokeMethod(unwrapped, "getNumActive") != null
                    || unwrappedName.startsWith("org.apache.commons.dbcp2") || unwrappedName.contains("BasicDataSource")) {
                type = "dbcp2";
            } else {
                type = "other";
            }
            pool.put("pool_type", type);
            // HikariCP times every acquisition in micrometer's hikaricp.connections.acquire timer (when a
            // MeterRegistry is bound); the driver itself keeps no per-acquisition wait time.
            Map<String, Object> timing = acquireTiming(registry, entry.getKey(), ds);
            pool.put("sample_count", timing.get("count"));
            pool.put("wait_count", timing.get("count"));
            pool.put("avg_wait_ms", timing.get("mean_ms"));
            pool.put("min_wait_ms", null);
            pool.put("max_wait_ms", timing.get("max_ms"));
            pool.put("p95_wait_ms", null);
            pool.put("timeout_count", timeoutCount(registry, entry.getKey(), ds));
            Object waiting = mxBean != null ? ReflectionHelper.invokeMethod(mxBean, "getThreadsAwaitingConnection")
                    : ReflectionHelper.invokeMethod(unwrapped, "getNumWaiters");
            pool.put("threads_waiting", waiting);
            pool.put("estimated", false);
            pool.put("message", ((Number) timing.get("count")).longValue() == 0
                    ? "No acquisition was timed: this pool has no micrometer tracker. Give the DataSource a"
                        + " com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory (a bean taking the MeterRegistry,"
                        + " or setMetricsTrackerFactory in code); Boot 3.3 does not register one by default."
                    : null);
            pool.put("metric_source", timing.get("source"));
            pools.add(pool);
        }
        out.put("pool_count", pools.size());
        out.put("pools", pools);
        out.put("message", pools.isEmpty() ? noPoolMessage(poolName)
                : (!pools.isEmpty() && java.util.Objects.equals(pools.get(0).get("metric_source"), null)
                    ? "No pool here has a micrometer tracker, so no acquisition was timed (see each pool's message)." : null));
        out.put("pool_type", pools.isEmpty() ? null : pools.get(0).get("pool_type"));
        out.put("metric_source", pools.isEmpty() ? null : pools.get(0).get("metric_source"));
        return out;
    }

    private String noPoolMessage(String poolName) {
        try {
            Map<String, DataSource> sources = ctx.getBeansOfType(DataSource.class);
            if (sources.isEmpty()) {
                return "No DataSource bean in this context; configure spring.datasource.* to register one.";
            }
            return "No pool named '" + poolName + "'; the pools are: " + sources.keySet() + ".";
        } catch (Exception e) {
            return "No DataSource bean in this context; configure spring.datasource.* to register one.";
        }
    }

    private Object meterRegistry() {
        try {
            Class<?> registryClass = Class.forName("io.micrometer.core.instrument.MeterRegistry", false, ctx.getClassLoader());
            return ctx.getBeanProvider(registryClass).getIfAvailable();
        } catch (Exception e) {
            return null;
        }
    }

    /** micrometer's hikaricp.connections.acquire timer for one pool: count, mean and max in ms. */
    private Map<String, Object> acquireTiming(Object registry, String beanName, DataSource ds) {
        Map<String, Object> timing = new LinkedHashMap<>();
        timing.put("count", 0L);   // an int: 0 when nothing was measured (the contract)
        timing.put("mean_ms", null);
        timing.put("max_ms", null);
        timing.put("source", null);
        if (registry == null) {
            return timing;
        }
        try {
            Object search = registry.getClass().getMethod("find", String.class).invoke(registry, "hikaricp.connections.acquire");
            Object byPool = search.getClass().getMethod("tag", String.class, String.class).invoke(search, "pool", hikariPoolName(ds, beanName));
            Object timer = byPool.getClass().getMethod("timer").invoke(byPool);
            if (timer == null) {
                return timing;
            }
            long count = ((Number) timer.getClass().getMethod("count").invoke(timer)).longValue();
            timing.put("count", count);
            if (count > 0) {
                timing.put("mean_ms", round(timer.getClass().getMethod("mean", java.util.concurrent.TimeUnit.class).invoke(timer, java.util.concurrent.TimeUnit.MILLISECONDS)));
                timing.put("max_ms", round(timer.getClass().getMethod("max", java.util.concurrent.TimeUnit.class).invoke(timer, java.util.concurrent.TimeUnit.MILLISECONDS)));
            }
            timing.put("source", "micrometer:hikaricp.connections.acquire");
        } catch (Exception e) {
            timing.put("source", null);
        }
        return timing;
    }

    private static Double round(Object value) {
        return value instanceof Number n ? Math.round(n.doubleValue() * 100.0) / 100.0 : null;
    }

    private Object timeoutCount(Object registry, String beanName, DataSource ds) {
        if (registry == null) {
            return null;
        }
        try {
            Object search = registry.getClass().getMethod("find", String.class).invoke(registry, "hikaricp.connections.timeout");
            Object byPool = search.getClass().getMethod("tag", String.class, String.class).invoke(search, "pool", hikariPoolName(ds, beanName));
            Object counter = byPool.getClass().getMethod("counter").invoke(byPool);
            return counter == null ? null : ((Number) counter.getClass().getMethod("count").invoke(counter)).longValue();
        } catch (Exception e) {
            return null;
        }
    }

    private static String hikariPoolName(DataSource ds, String beanName) {
        Object name = ReflectionHelper.invokeMethod(ds, "getPoolName");
        return name == null ? beanName : name.toString();
    }

    @DebugTool(description = "Database connection pool statistics (active, idle, total connections, max pool size).")
    public List<Map<String, Object>> getDataSourceInfo() {
        List<Map<String, Object>> results = new ArrayList<>();

        try {
            Map<String, DataSource> dsMap = ctx.getBeansOfType(DataSource.class);
            for (Map.Entry<String, DataSource> entry : dsMap.entrySet()) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("beanName", entry.getKey());
                info.put("type", entry.getValue().getClass().getName());

                Map<String, Object> pool = inspectPool(entry.getValue());
                if (pool.isEmpty()) {
                    info.put("status", "No pool statistics available (unsupported DataSource type)");
                } else {
                    info.put("pool", pool);
                }
                results.add(info);
            }

            if (results.isEmpty()) {
                results.add(Map.of("error", "No DataSource beans found in context"));
            }
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to inspect DataSource: " + e.getMessage()));
        }

        return results;
    }

    private Map<String, Object> inspectPool(DataSource ds) {
        Map<String, Object> pool = new LinkedHashMap<>();
        Object unwrapped = unwrapDataSource(ds);

        // Try HikariCP
        if (tryHikari(unwrapped, pool)) return pool;
        // Try Tomcat JDBC Pool
        if (tryTomcatDbcp(unwrapped, pool)) return pool;

        return pool;
    }

    private Object unwrapDataSource(DataSource ds) {
        // Try to unwrap to get the underlying pool
        try {
            return ds.unwrap(DataSource.class);
        } catch (Exception e) {
            return ds;
        }
    }

    private boolean tryHikari(Object ds, Map<String, Object> pool) {
        try {
            // HikariDataSource.getHikariPoolMXBean()
            Object poolBean = ReflectionHelper.invokeMethod(ds, "getHikariPoolMXBean");
            if (poolBean == null) {
                // Maybe HikariPoolDataSource — try getting through hikariPool field
                Object hikariPool = ReflectionHelper.getFieldValue(ds, "pool");
                if (hikariPool != null) {
                    poolBean = ReflectionHelper.invokeMethod(hikariPool, "getHikariPoolMXBean");
                }
            }
            if (poolBean == null) return false;

            pool.put("poolType", "HikariCP");
            pool.put("activeConnections", ReflectionHelper.invokeMethod(poolBean, "getActiveConnections"));
            pool.put("idleConnections", ReflectionHelper.invokeMethod(poolBean, "getIdleConnections"));
            pool.put("totalConnections", ReflectionHelper.invokeMethod(poolBean, "getTotalConnections"));
            pool.put("threadsAwaitingConnection", ReflectionHelper.invokeMethod(poolBean, "getThreadsAwaitingConnection"));

            // Pool config
            Object config = ReflectionHelper.getFieldValue(ds, "poolConfig");
            if (config == null) config = ReflectionHelper.invokeMethod(ds, "getMaximumPoolSize");
            if (config != null) {
                Object maxSize = ReflectionHelper.invokeMethod(ds, "getMaximumPoolSize");
                if (maxSize instanceof Integer) pool.put("maxPoolSize", maxSize);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean tryTomcatDbcp(Object ds, Map<String, Object> pool) {
        try {
            Method getActive = ReflectionHelper.findMethod(ds.getClass(), "getNumActive");
            Method getIdle = ReflectionHelper.findMethod(ds.getClass(), "getNumIdle");
            Method getMaxActive = ReflectionHelper.findMethod(ds.getClass(), "getMaxTotal");
            if (getActive == null) return false;

            pool.put("poolType", "Tomcat/DBCP2");
            getActive.setAccessible(true);
            getIdle.setAccessible(true);
            pool.put("activeConnections", getActive.invoke(ds));
            pool.put("idleConnections", getIdle.invoke(ds));
            if (getMaxActive != null) {
                getMaxActive.setAccessible(true);
                pool.put("maxPoolSize", getMaxActive.invoke(ds));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @DebugTool(description = "Result of a SELECT 1 on each DataSource bean: latency and status.")
    public List<Map<String, Object>> testDataSourceConnection() {
        List<Map<String, Object>> results = new ArrayList<>();
        try {
            Map<String, DataSource> dsMap = ctx.getBeansOfType(DataSource.class);
            for (Map.Entry<String, DataSource> entry : dsMap.entrySet()) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("beanName", entry.getKey());
                long start = System.currentTimeMillis();
                try {
                    ToolTimeouts.callWithTimeoutSeconds(
                            ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "DataSource connection test", () -> {
                                try (var conn = entry.getValue().getConnection()) {
                                    long latency = System.currentTimeMillis() - start;
                                    info.put("status", "OK");
                                    info.put("latencyMs", latency);
                                    info.put("url", SensitiveDataMasker.redactString(conn.getMetaData().getURL()));
                                    info.put("driver", conn.getMetaData().getDriverName());
                                    info.put("databaseProductName", conn.getMetaData().getDatabaseProductName());
                                    info.put("databaseVersion", conn.getMetaData().getDatabaseProductVersion());
                                    try (var stmt = conn.createStatement()) {
                                        try { stmt.setQueryTimeout(ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS); } catch (Exception ignored) {}
                                        try (var rs = stmt.executeQuery("SELECT 1")) {
                                            if (rs.next()) {
                                                info.put("testQueryResult", rs.getInt(1));
                                            }
                                        }
                                    }
                                }
                                return null;
                            });
                } catch (Exception e) {
                    info.put("status", "FAILED");
                    info.put("latencyMs", System.currentTimeMillis() - start);
                    info.put("error", ReflectionHelper.describe(e));
                }
                results.add(info);
            }
            if (results.isEmpty()) {
                results.add(Map.of("error", "No DataSource beans found"));
            }
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to test connection: " + e.getMessage()));
        }
        return results;
    }

    @DebugTool(description = "Database tables, views via JDBC DatabaseMetaData.")
    public List<Map<String, Object>> listDatabaseTables(
            @ToolParam(description = "Table name pattern filter (e.g. 'ORD%', null for all).", required = false) String tablePattern,
            @ToolParam(description = "Table types filter (e.g. TABLE or VIEW, null for all).", required = false) String[] types
    ) {
        List<Map<String, Object>> results = new ArrayList<>();
        try {
            var candidates = ctx.getBeansOfType(DataSource.class);
            if (candidates.isEmpty()) {
                results.add(Map.of("error", "No DataSource beans found in context"));
                return results;
            }
            DataSource ds = candidates.values().iterator().next();
            try (var conn = ds.getConnection()) {
                var metaData = conn.getMetaData();
                try (var rs = metaData.getTables(null, null, tablePattern, types)) {
                    while (rs.next()) {
                        Map<String, Object> table = new LinkedHashMap<>();
                        table.put("catalog", rs.getString("TABLE_CAT"));
                        table.put("schema", rs.getString("TABLE_SCHEM"));
                        table.put("name", rs.getString("TABLE_NAME"));
                        table.put("type", rs.getString("TABLE_TYPE"));
                        table.put("remarks", rs.getString("REMARKS"));
                        results.add(table);
                    }
                }
            }
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to list tables: " + e.getMessage()));
        }
        return results;
    }
}
