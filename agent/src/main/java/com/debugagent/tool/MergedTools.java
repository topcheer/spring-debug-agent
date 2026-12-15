package com.debugagent.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M10-S2b: the standard merges. Tools that are slices of one data source become one tool with a {@code view}
 * parameter; the slice tools stay registered as dispatch targets (their code, parameters and keys do not
 * change) but are no longer offered to the model, and calling one by its old name answers with where it went
 * for one release. See {@link ToolRegistry#applyMerges(List)}.
 *
 * <p>Boundary: only slices of one data source; contracted tools, tools that act, and the tools the other
 * ports name the same way are never merged. A view that is not registered on a host (its inspector needs a
 * class the host lacks) is left out of that host's {@code view} enum.
 */
public final class MergedTools {

    /**
     * One merged tool: {@code views} is ordered: the first entry is the default view (the overview slice).
     * {@code paramDescriptions} gives the merged description of a parameter its slices describe differently
     * (a {@code limit} with another default per view): the registry refuses a group whose slices disagree
     * without one, because taking the first slice's text would state the wrong default for the other views.
     */
    public record Group(String name, String description, LinkedHashMap<String, String> views,
                        Map<String, String> paramDescriptions) {
        public Group(String name, String description, LinkedHashMap<String, String> views) {
            this(name, description, views, Map.of());
        }
    }

    /** Group A: the core data sources. */
    public static final List<Group> CORE = List.of(
            group(Map.of("bean_name", "Bean name or type name."),
                    "get_beans", "Beans of the context and their wiring; view selects the slice.",
                    "all", "all", "get_all_beans", "details", "get_bean_details", "dependencies", "get_bean_dependencies",
                    "annotations", "get_bean_annotations", "methods", "get_bean_methods", "creation_order", "get_bean_creation_order",
                    "lazy", "get_lazy_beans", "circular", "get_circular_references", "proxies", "get_proxy_beans"),
            group(Map.of("limit", "Max requests to return; default recent 30, slow 20, errors 50, active 20.",
                            "path_filter", "Filter by path prefix, e.g., '/api/'."),
                    "get_requests", "HTTP requests served by this process; view selects the slice.",
                    "recent", "recent", "get_recent_requests", "slow", "get_slow_requests", "errors", "get_error_requests",
                    "active", "get_active_requests", "stats", "get_request_stats"),
            group(Map.of("limit", "Entries; default recent 20 (max 100), slow 10, errors 50. RestTemplate only."),
                    "get_outbound_requests",
                    "HTTP requests this process sent; view selects the slice. Captured from RestTemplate"
                            + " beans only; RestClient and WebClient calls are not captured.",
                    "recent", "recent", "get_outbound_requests", "slow", "get_slow_outbound_requests",
                    "errors", "get_outbound_errors", "stats", "get_outbound_request_stats"),
            group(Map.of("limit", "Entries; default recent 20 (max 100), slow 10, rollbacks 50."),
                    "get_transactions",
                    "Spring transactions of this process; view selects the slice. The history records only"
                            + " transactions that were active while a tool call ran.",
                    "recent", "recent", "get_recent_transactions", "slow", "get_slow_transactions",
                    "stats", "get_transaction_stats", "rollbacks", "get_rollback_history", "info", "get_transaction_info"),
            group("get_traces", "Spans of the configured tracer; view selects the slice.",
                    "recent", "recent", "get_recent_spans", "slow", "get_slow_spans", "info", "get_trace_info",
                    "dependencies", "get_trace_dependencies"),
            group("get_data_source", "JDBC data sources, their SQL and their pools; view selects the slice.",
                    "info", "info", "get_data_source_info", "tables", "list_database_tables", "active_sql", "get_active_sql_queries",
                    "slow_sql", "get_slow_sql", "leaks", "detect_connection_leak"),
            group("get_config", "Configuration properties of the environment; view selects the slice.",
                    "properties", "properties", "get_environment_properties", "property", "get_property", "search", "search_properties",
                    "report", "get_configuration_properties_report", "diff", "get_environment_diff"),
            group("get_aop", "AOP aspects, advice and pointcuts; view selects the slice.",
                    "aspects", "aspects", "get_aop_aspects", "advice", "get_aop_advice_info", "pointcuts", "get_pointcut_expressions"),
            group("get_memory", "Memory of the JVM by pool and buffer pool; view selects the slice.",
                    "summary", "summary", "get_memory_summary", "pools", "get_memory_pool_details", "buffers", "get_buffer_pool_stats",
                    "managers", "get_memory_manager_stats"),
            group("get_threads", "Threads of the JVM; view selects the slice.",
                    "dump", "dump", "get_thread_dump", "contention", "get_thread_contention", "cpu", "get_cpu_consuming_threads"),
            group("get_thread_pools", "Executor thread pools; view selects the slice.",
                    "list", "list", "get_thread_pools", "stats", "get_thread_pool_stats", "rejected", "get_rejected_tasks"),
            group("get_deadlock_graph", "Threads in deadlocks and the locks they hold or wait for; view selects the slice.",
                    "graph", "graph", "get_deadlock_graph", "lock_owners", "get_lock_owners"),
            group(Map.of("last_minutes", "Window ending now, in minutes (default 10, capped at the retention)."),
                    "get_metrics", "Micrometer meters, values, history and trends; view selects the slice.",
                    "list", "list", "get_metrics_list", "registries", "get_meter_registries", "value", "get_metric_value",
                    "trends", "get_metric_trends", "history", "get_metric_history"),
            group("get_migrations", "Database migrations; view selects the slice.",
                    "all", "all", "get_db_migrations", "pending", "get_pending_migrations"),
            group("get_http_sessions", "HTTP sessions and their attributes; view selects the slice.",
                    "list", "list", "get_http_sessions", "attributes", "get_session_attributes"),
            group(Map.of("object_name", "MBean ObjectName, e.g., 'com.zaxxer.hikari:type=Pool (HikariPool-1)'."),
                    "get_mbeans", "MBeans and their attributes; view selects the slice.",
                    "list", "list", "list_mbeans", "attributes", "get_mbean_attributes", "value", "get_mbean_attribute"),
            group("get_messaging", "Queues, consumers and dead-letter queues; view selects the slice.",
                    "kafka_consumers", "kafka_consumers", "get_kafka_consumers", "queues", "get_queue_info",
                    "dead_letter_queues", "get_dead_letter_queues"),
            group("get_cache", "Caches and their statistics; view selects the slice.",
                    "config", "config", "get_cache_config", "stats", "get_cache_stats"),
            group("get_logs", "Log events of this process; view selects the slice.",
                    "search", "search", "search_logs", "stats", "get_log_stats"),
            group("get_scheduling", "Scheduled and asynchronous tasks; view selects the slice.",
                    "tasks", "tasks", "get_scheduled_tasks", "async", "get_async_task_info"),
            group("get_classloading", "Class loading of the JVM; view selects the slice.",
                    "info", "info", "get_classloading_info", "location", "find_class_location"),
            group("get_network_config", "DNS, the JDK HTTP client and its pools; view selects the slice.",
                    "dns", "dns", "get_dns_info", "http_client", "get_http_client_config",
                    "http_client_pools", "get_http_client_pool_stats",
                    "http_connections", "get_http_connection_detail"),
            group("get_watch_points", "Watch points and the calls they recorded; view selects the slice.",
                    "list", "list", "list_watch_points", "results", "get_watch_results"),
            group("get_system", "The process and its system properties; view selects the slice.",
                    "process", "process", "get_process_info", "properties", "get_system_properties")
    );

    private MergedTools() {
    }

    /** {@code defaultView, view1, tool1, view2, tool2, ...}: the views in order, the default one first. */
    static Group group(String name, String description, String defaultView, String... pairs) {
        return group(Map.of(), name, description, defaultView, pairs);
    }

    /** The same, with merged descriptions for the parameters the slices describe differently. */
    static Group group(Map<String, String> paramDescriptions, String name, String description,
                       String defaultView, String... pairs) {
        LinkedHashMap<String, String> views = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            views.put(pairs[i], pairs[i + 1]);
        }
        List<String> order = new ArrayList<>();
        order.add(defaultView);
        order.addAll(views.keySet());
        LinkedHashMap<String, String> ordered = new LinkedHashMap<>();
        for (String view : order) {
            if (views.containsKey(view) && !ordered.containsKey(view)) {
                ordered.put(view, views.get(view));
            }
        }
        return new Group(name, description, ordered, Map.copyOf(paramDescriptions));
    }
}
