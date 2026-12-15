package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.*;

/**
 * Deep SQL diagnostics tools.
 * Inspects active SQL queries, slow queries, and connection leak detection.
 * Conditional on javax.sql.DataSource being available.
 */
public class SqlInspector implements ApplicationContextAware {

    private ApplicationContext ctx;
    private final List<Map<String, Object>> slowQueryHistory = Collections.synchronizedList(new ArrayList<>());
    private static final int MAX_HISTORY = 200;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "Active SQL queries and database connection details.")
    public Map<String, Object> getActiveSqlQueries() {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            DataSource ds = ctx.getBean(DataSource.class);

            try (Connection conn = ds.getConnection()) {
                DatabaseMetaData meta = conn.getMetaData();
                Map<String, Object> dbInfo = new LinkedHashMap<>();
                dbInfo.put("databaseProductName", meta.getDatabaseProductName());
                dbInfo.put("databaseProductVersion", meta.getDatabaseProductVersion());
                dbInfo.put("driverName", meta.getDriverName());
                dbInfo.put("driverVersion", meta.getDriverVersion());
                dbInfo.put("url", SensitiveDataMasker.redactString(meta.getURL()));
                dbInfo.put("userName", meta.getUserName());
                dbInfo.put("transactionIsolation", isolationName(conn.getTransactionIsolation()));
                dbInfo.put("autoCommit", conn.getAutoCommit());
                dbInfo.put("readOnly", conn.isReadOnly());
                dbInfo.put("catalog", conn.getCatalog());
                result.put("databaseInfo", dbInfo);

                // Schema/table info
                List<Map<String, String>> tables = new ArrayList<>();
                try (var rs = meta.getTables(null, null, "%", new String[]{"TABLE"})) {
                    while (rs.next() && tables.size() < 50) {
                        Map<String, String> t = new LinkedHashMap<>();
                        t.put("schema", rs.getString("TABLE_SCHEM"));
                        t.put("name", rs.getString("TABLE_NAME"));
                        t.put("type", rs.getString("TABLE_TYPE"));
                        tables.add(t);
                    }
                }
                result.put("tables", tables);
                result.put("tableCount", tables.size());

                // Connection pool stats via Hikari
                try {
                    Object hikariDs = conn.unwrap(Class.forName("com.zaxxer.hikari.HikariDataSource", false, ctx.getClassLoader()));
                    if (hikariDs != null) {
                        Object pool = ReflectionHelper.invokeMethod(hikariDs, "getHikariPoolMXBean");
                        if (pool != null) {
                            Map<String, Object> poolStats = new LinkedHashMap<>();
                            poolStats.put("activeConnections", ReflectionHelper.invokeMethod(pool, "getActiveConnections"));
                            poolStats.put("idleConnections", ReflectionHelper.invokeMethod(pool, "getIdleConnections"));
                            poolStats.put("totalConnections", ReflectionHelper.invokeMethod(pool, "getTotalConnections"));
                            poolStats.put("threadsAwaitingConnection", ReflectionHelper.invokeMethod(pool, "getThreadsAwaitingConnection"));
                            result.put("connectionPool", poolStats);
                        }
                    }
                } catch (Exception ignored) {}
            }

            // JDBC URL patterns for type detection
            String url = (String) ((Map<?, ?>) result.get("databaseInfo")).get("url");
            if (url != null) {
                result.put("databaseType", detectDbType(url));
            }

        } catch (Exception e) {
            result.put("error", ReflectionHelper.describe(e));
        }

        return result;
    }

    @DebugTool(description = "Slow SQL queries captured by Hibernate statistics.")
    public Map<String, Object> getSlowSql(
            @ToolParam(description = "Min avg ms (default 10). Needs Hibernate statistics on.") Integer minAvgMs
    ) {
        List<Map<String, Object>> slowQueries = new ArrayList<>();
        long threshold = minAvgMs != null ? minAvgMs : 10;
        // The answer is an object, not a bare list, so that it can say why there is nothing to report:
        // an empty list alone would not tell the model that Hibernate's statistics are off (M10).
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("min_avg_ms", threshold);
        Boolean statisticsEnabled = null;
        int sessionFactories = 0;
        String queryStatisticsMessage = null;
        boolean jpaOnClasspath = false;

        try {
            // Try to get Hibernate Statistics
            String[] emfNames = new String[0];
            ClassLoader loader = ctx.getClassLoader();
            Class<?> springEmf = classOrNull("org.springframework.orm.jpa.EntityManagerFactory", loader);
            Class<?> jakartaEmf = springEmf == null ? classOrNull("jakarta.persistence.EntityManagerFactory", loader) : springEmf;
            if (jakartaEmf != null) {
                jpaOnClasspath = true;
                emfNames = ctx.getBeanNamesForType(jakartaEmf);
            }

            for (String name : emfNames) {
                Object emf = ctx.getBean(name);
                Object sessionFactory;
                try {
                    Method unwrap = emf.getClass().getMethod("unwrap", Class.class);
                    sessionFactory = unwrap.invoke(emf, Class.forName("org.hibernate.engine.spi.SessionFactoryImplementor", false, ctx.getClassLoader()));
                } catch (Exception ex) { continue; }

                if (sessionFactory == null) continue;

                Object statistics = ReflectionHelper.invokeMethod(sessionFactory, "getStatistics");
                if (statistics == null) continue;
                sessionFactories++;

                Object enabled = ReflectionHelper.invokeMethod(statistics, "isStatisticsEnabled");
                if (Boolean.TRUE.equals(enabled)) {
                    statisticsEnabled = true;
                } else if (statisticsEnabled == null) {
                    statisticsEnabled = false;
                }

                // Query statistics: Hibernate 6 (getQueries() + getQueryStatistics(String)), else
                // Hibernate 5 (getQueryStatistics() without arguments); neither: said in message, not error.
                String versionMessage = readQueryStatistics(statistics, threshold, slowQueries);
                if (versionMessage != null && queryStatisticsMessage == null) {
                    queryStatisticsMessage = versionMessage;
                }
            }

            // Sort by avgTime descending
            slowQueries.sort((a, b) -> Long.compare(
                    (Long) b.getOrDefault("avgTimeMs", 0L),
                    (Long) a.getOrDefault("avgTimeMs", 0L)));

        } catch (Exception e) {
            out.put("error", ReflectionHelper.describe(e));
        }
        out.remove("error", null);

        if (!jpaOnClasspath) {
            out.put("message", "JPA is not on the classpath, so Hibernate query statistics are not available;"
                    + " the slow SQL list is empty.");
        } else if (sessionFactories == 0) {
            out.put("message", "No JPA EntityManagerFactory in this context, so Hibernate query statistics are"
                    + " not available; the slow SQL list is empty.");
        } else if (!Boolean.TRUE.equals(statisticsEnabled)) {
            out.put("message", "Hibernate statistics are off (hibernate.generate_statistics=true, or"
                    + " spring.jpa.properties.hibernate.generate_statistics=true), so no query statistics are"
                    + " collected; the slow SQL list is empty.");
        } else if (queryStatisticsMessage != null) {
            out.put("message", queryStatisticsMessage);
        } else if (slowQueries.isEmpty()) {
            out.put("message", "Hibernate statistics are on and no query so far averaged " + threshold
                    + " ms or more (min_avg_ms); lower it or run the queries first.");
        }
        if (statisticsEnabled != null) {
            out.put("hibernate_statistics_enabled", statisticsEnabled);
        }
        out.put("slow_queries", slowQueries.size() > 50 ? slowQueries.subList(0, 50) : slowQueries);
        if (slowQueries.size() > 50) {
            out.put("truncated", true);
        }
        return out;
    }

    /**
     * The query statistics of one Hibernate Statistics object, as slow_queries entries over the threshold.
     * Returns null, or a message when this Hibernate version lists no query statistics at all (the
     * caller puts it in message; nothing goes into error).
     */
    static String readQueryStatistics(Object statistics, long threshold, List<Map<String, Object>> out) {
        try {
            Method getQueries = statistics.getClass().getMethod("getQueries");
            Method perQuery = statistics.getClass().getMethod("getQueryStatistics", String.class);
            Object queries = getQueries.invoke(statistics);
            if (queries instanceof Object[] array) {
                for (Object query : array) {
                    if (query == null) {
                        continue;
                    }
                    Object stats = perQuery.invoke(statistics, query);
                    if (stats != null) {
                        addSlowQuery(out, String.valueOf(query), stats, threshold);
                    }
                }
            }
            return null;
        } catch (NoSuchMethodException notSix) {
            // Hibernate 5: one map for every query
            try {
                Method legacy = statistics.getClass().getMethod("getQueryStatistics");
                Object stats = legacy.invoke(statistics);
                if (stats instanceof Map<?, ?> map) {
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        if (entry.getValue() != null) {
                            addSlowQuery(out, String.valueOf(entry.getKey()), entry.getValue(), threshold);
                        }
                    }
                }
                return null;
            } catch (NoSuchMethodException notFive) {
                return "This Hibernate version (" + statistics.getClass().getName() + ") exposes neither"
                        + " getQueries() nor getQueryStatistics(), so its query statistics cannot be listed;";
            } catch (Exception e) {
                throw new IllegalStateException("reading Hibernate 5 query statistics failed", e);
            }
        } catch (Exception e) {
            throw new IllegalStateException("reading Hibernate query statistics failed", e);
        }
    }

    static void addSlowQueryForTest(List<Map<String, Object>> out, String query, Object qs, long threshold) {
        addSlowQuery(out, query, qs, threshold);
    }

    private static void addSlowQuery(List<Map<String, Object>> out, String query, Object qs, long threshold) {
        long avgTime = ((Number) ReflectionHelper.invokeMethod(qs, "getExecutionAvgTime")).longValue();
        if (avgTime < threshold) {
            return;
        }
        Map<String, Object> qInfo = new LinkedHashMap<>();
        qInfo.put("query", query);
        qInfo.put("executionCount", ReflectionHelper.invokeMethod(qs, "getExecutionCount"));
        qInfo.put("avgTimeMs", avgTime);
        qInfo.put("maxTimeMs", ReflectionHelper.invokeMethod(qs, "getExecutionMaxTime"));
        // Hibernate answers Long.MAX_VALUE for the minimum of a query that has not executed yet
        Object min = ReflectionHelper.invokeMethod(qs, "getExecutionMinTime");
        qInfo.put("minTimeMs", min instanceof Number n && n.longValue() == Long.MAX_VALUE ? null : min);
        qInfo.put("totalRows", ReflectionHelper.invokeMethod(qs, "getExecutionRowCount"));
        qInfo.put("cacheHitCount", ReflectionHelper.invokeMethod(qs, "getCacheHitCount"));
        qInfo.put("cacheMissCount", ReflectionHelper.invokeMethod(qs, "getCacheMissCount"));
        out.add(qInfo);
    }

    private static Class<?> classOrNull(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    @DebugTool(description = "Connection leaks found: checked out but not returned, held too long, or pool exhaustion.")
    public Map<String, Object> detectConnectionLeak() {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            DataSource ds = ctx.getBean(DataSource.class);

            // Try HikariCP leak detection
            try {
                Object hikariDs = ds.unwrap(Class.forName("com.zaxxer.hikari.HikariDataSource", false, ctx.getClassLoader()));
                if (hikariDs != null) {
                    Map<String, Object> hikariInfo = new LinkedHashMap<>();

                    // Pool config
                    Object config = ReflectionHelper.invokeMethod(hikariDs, "getMaximumPoolSize");
                    hikariInfo.put("maxPoolSize", config);

                    Object leakDetectionTime = ReflectionHelper.invokeMethod(hikariDs, "getLeakDetectionThreshold");
                    hikariInfo.put("leakDetectionThresholdMs", leakDetectionTime);

                    // Pool stats
                    Object pool = ReflectionHelper.invokeMethod(hikariDs, "getHikariPoolMXBean");
                    if (pool != null) {
                        int active = (Integer) ReflectionHelper.invokeMethod(pool, "getActiveConnections");
                        int idle = (Integer) ReflectionHelper.invokeMethod(pool, "getIdleConnections");
                        int total = (Integer) ReflectionHelper.invokeMethod(pool, "getTotalConnections");
                        int waiting = (Integer) ReflectionHelper.invokeMethod(pool, "getThreadsAwaitingConnection");

                        hikariInfo.put("activeConnections", active);
                        hikariInfo.put("idleConnections", idle);
                        hikariInfo.put("totalConnections", total);
                        hikariInfo.put("threadsAwaitingConnection", waiting);

                        // Leak indicators
                        List<String> warnings = new ArrayList<>();
                        int maxPool = (Integer) config;
                        if (active == maxPool) {
                            warnings.add("CRITICAL: All " + maxPool + " connections are in use (pool exhausted)");
                        }
                        if (active > maxPool * 0.8) {
                            warnings.add("WARNING: " + active + "/" + maxPool + " connections in use (>80%)");
                        }
                        if (waiting > 0) {
                            warnings.add("WARNING: " + waiting + " threads waiting for connections (potential leak)");
                        }
                        int leakThreshold = (Integer) leakDetectionTime;
                        if (leakThreshold == 0) {
                            warnings.add("INFO: Leak detection is disabled (leakDetectionThreshold=0). " +
                                    "Set to 60000 (60s) to enable.");
                        }
                        hikariInfo.put("warnings", warnings);
                        hikariInfo.put("poolUtilization", String.format("%.1f%%", active * 100.0 / maxPool));
                    }

                    result.put("hikari", hikariInfo);
                }
            } catch (Exception ignored) {}

            // Generic DataSource info
            if (result.isEmpty()) {
                result.put("note", "HikariCP not detected. Generic connection pool monitoring unavailable.");
                try (Connection conn = ds.getConnection()) {
                    result.put("canGetConnection", true);
                } catch (Exception e) {
                    result.put("canGetConnection", false);
                    result.put("error", "Cannot get connection: " + e.getMessage());
                    result.put("leakSuspected", true);
                }
            }

        } catch (Exception e) {
            result.put("error", ReflectionHelper.describe(e));
        }

        return result;
    }

    private String isolationName(int level) {
        return switch (level) {
            case Connection.TRANSACTION_NONE -> "NONE";
            case Connection.TRANSACTION_READ_UNCOMMITTED -> "READ_UNCOMMITTED";
            case Connection.TRANSACTION_READ_COMMITTED -> "READ_COMMITTED";
            case Connection.TRANSACTION_REPEATABLE_READ -> "REPEATABLE_READ";
            case Connection.TRANSACTION_SERIALIZABLE -> "SERIALIZABLE";
            default -> "UNKNOWN(" + level + ")";
        };
    }

    private String detectDbType(String url) {
        if (url == null) return "unknown";
        if (url.contains(":h2:")) return "H2";
        if (url.contains(":mysql:")) return "MySQL";
        if (url.contains(":postgresql:")) return "PostgreSQL";
        if (url.contains(":oracle:")) return "Oracle";
        if (url.contains(":sqlserver:")) return "SQL Server";
        if (url.contains(":mariadb:")) return "MariaDB";
        return "other";
    }
}
