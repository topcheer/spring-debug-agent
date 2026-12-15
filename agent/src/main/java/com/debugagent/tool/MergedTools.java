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

    /** Group B: one tool per middleware or subsystem; the views are its old tools. */
    /** Group B: one tool per middleware or subsystem; the views are its old tools. */
    public static final List<Group> MIDDLEWARE = List.of(
            group("get_ldap", "LDAP: context source, search config, connection pool and a directory search.",
                    "context_source", "context_source", "get_ldap_context_source_info", "search_config", "get_ldap_search_config", "pool", "get_ldap_connection_pool_stats", "search", "search_ldap_directory"),
            group("get_kerberos", "Kerberos: environment (krb5.conf, system properties), security config, JAAS.",
                    "environment", "environment", "get_kerberos_environment", "security_config", "get_kerberos_security_config", "jaas", "get_jaas_configuration"),
            group(Map.of("password", "Keystore password; omitted: the configured one (server.ssl.key-store-password)."),
                    "get_tls", "TLS: certificates, SSL context, keystores, protocols and ciphers.",
                    "certificates", "certificates", "check_certificate_expiry", "ssl_context", "get_ssl_context_info", "keystores", "get_tls_keystore_info", "protocols", "get_tls_protocols_and_ciphers"),
            group("get_my_batis", "MyBatis: configuration, mappers, interceptors, cache, session factories.",
                    "configuration", "configuration", "get_my_batis_configuration", "mappers", "get_my_batis_mappers", "interceptors", "get_my_batis_interceptors", "cache", "get_my_batis_cache_config", "sql_session", "get_my_batis_sql_session_info"),
            group("get_nacos", "Nacos: config and its listeners, health, namespaces, services.",
                    "config", "config", "get_nacos_config", "listeners", "get_nacos_config_listeners", "health", "get_nacos_health", "namespaces", "get_nacos_namespaces", "services", "get_nacos_services"),
            group("get_rocket_mq", "RocketMQ: consumers, producer, server, subscriptions, transactions.",
                    "consumers", "consumers", "get_rocket_mq_consumers", "producer", "get_rocket_mq_producer_info", "server", "get_rocket_mq_server_info", "subscriptions", "get_rocket_mq_subscriptions", "transactions", "get_rocket_mq_transaction_info"),
            group("get_amqp", "RabbitMQ: connection, consumers, exchanges, queues, template.",
                    "connection", "connection", "get_amqp_connection_info", "consumers", "get_amqp_consumers", "exchanges", "get_amqp_exchanges", "queues", "get_amqp_queues", "template", "get_amqp_template_info"),
            group("get_dubbo", "Dubbo: application config, references, registry, services, thread pools.",
                    "application", "application", "get_dubbo_application_config", "references", "get_dubbo_references", "registry", "get_dubbo_registry_status", "services", "get_dubbo_services", "thread_pools", "get_dubbo_thread_pool"),
            group("get_camel", "Camel: context, routes, route statistics, consumers, endpoints.",
                    "context", "context", "get_camel_context_info", "routes", "get_camel_routes", "route_stats", "get_camel_route_stats", "consumers", "get_camel_consumers", "endpoints", "get_camel_endpoints"),
            group("get_seata", "Seata: global, RM, TC and TM configuration and status.",
                    "global", "global", "get_seata_global_config", "rm", "get_seata_rm_config", "tc", "get_seata_tc_status", "tm", "get_seata_tm_config"),
            group("get_sentinel", "Sentinel: datasources, flow rules, degrade rules, metrics.",
                    "datasources", "datasources", "get_sentinel_datasources", "flow_rules", "get_sentinel_flow_rules", "degrade_rules", "get_sentinel_degrade_rules", "metrics", "get_sentinel_metrics"),
            group(Map.of("path", "ZNode path, e.g. '/services/my-app'; children defaults to '/'."),
                    "get_zookeeper", "ZooKeeper: children, cluster status, a node, watchers.",
                    "children", "children", "get_zk_children", "cluster", "get_zk_cluster_status", "node", "get_zk_node", "watchers", "get_zk_watchers"),
            group("get_gateway", "Spring Cloud Gateway: routes, global filters, discovery config, actuator info.",
                    "routes", "routes", "get_gateway_routes", "global_filters", "get_gateway_global_filters", "discovery", "get_gateway_discovery_config", "actuator", "get_gateway_actuator_info"),
            group("get_flowable", "Flowable: process definitions, active instances, tasks, engine config.",
                    "process_definitions", "process_definitions", "get_flowable_process_definitions", "active_instances", "get_flowable_active_instances", "tasks", "get_flowable_tasks", "engine", "get_flowable_engine_config"),
            group("get_mongodb", "MongoDB: server info, collections, indexes, slow queries.",
                    "info", "info", "get_mongo_info", "collections", "get_mongo_collections", "indexes", "get_mongo_indexes", "slow_queries", "get_mongo_slow_queries"),
            group("get_batch", "Spring Batch: jobs, executions, step statistics, failures.",
                    "jobs", "jobs", "get_batch_jobs", "executions", "get_batch_job_executions", "step_stats", "get_batch_step_stats", "failures", "get_batch_failures"),
            group("get_security", "Spring Security: authentication, config, events, HTTP sessions.",
                    "authentication", "authentication", "get_authentication_info", "config", "get_security_config", "events", "get_security_events", "sessions", "get_session_info"),
            group("get_feign", "OpenFeign: clients, client config, interceptors, targets.",
                    "clients", "clients", "get_feign_clients", "config", "get_feign_client_config", "interceptors", "get_feign_interceptors", "targets", "get_feign_target_info"),
            group("get_resilience", "Resilience4j: circuit breakers, rate limiters and their statistics, retries.",
                    "circuit_breakers", "circuit_breakers", "get_circuit_breakers", "rate_limiters", "get_rate_limiters", "rate_limit_stats", "get_rate_limit_stats", "retry_stats", "get_retry_stats"),
            group("get_cassandra", "Cassandra: cluster, keyspaces, CQL session.",
                    "cluster", "cluster", "get_cassandra_cluster_info", "keyspaces", "get_cassandra_keyspaces", "session", "get_cassandra_session_stats"),
            group("get_state_machine", "Spring State Machine: machines, current states, transitions.",
                    "machines", "machines", "get_state_machines", "current_states", "get_current_states", "transitions", "get_state_transitions"),
            group("get_grpc", "gRPC: channels, services, call statistics.",
                    "channels", "channels", "get_grpc_channels", "services", "get_grpc_services", "call_stats", "get_grpc_call_stats"),
            group("get_graphql", "GraphQL: schema, recent queries, errors.",
                    "schema", "schema", "get_graphql_schema", "queries", "get_graphql_queries", "errors", "get_graphql_errors"),
            group("get_elasticsearch", "Elasticsearch: cluster health, indices, slow queries.",
                    "cluster_health", "cluster_health", "get_es_cluster_health", "indices", "get_es_indices", "slow_queries", "get_es_slow_queries"),
            group("get_cloud", "Spring Cloud: config server status, service discovery, circuit breakers.",
                    "config_server", "config_server", "get_config_server_status", "discovery", "get_service_discovery", "circuit_breakers", "get_cloud_circuit_breakers"),
            group("get_openapi", "OpenAPI: the spec and the drift against the live endpoints.",
                    "spec", "spec", "get_openapi_spec", "changelog", "get_api_changelog"),
            group("get_jpa", "JPA: entities, repositories, query statistics.",
                    "entities", "entities", "get_jpa_entities", "repositories", "get_jpa_repositories", "query_stats", "get_jpa_query_stats"),
            group("get_modulith", "Spring Modulith: modules and their dependency graph.",
                    "modules", "modules", "get_modules", "dependencies", "get_module_dependencies"),
            group("get_redis", "Redis: server info, one key, slow log.",
                    "info", "info", "get_redis_info", "key", "get_redis_key_info", "slowlog", "get_redis_slowlog"),
            group("get_websocket", "WebSocket: sessions, messages, statistics.",
                    "sessions", "sessions", "get_websocket_sessions", "messages", "get_websocket_messages", "stats", "get_websocket_stats"),
            group("get_quartz", "Quartz: jobs, triggers, job history.",
                    "jobs", "jobs", "get_quartz_jobs", "triggers", "get_quartz_triggers", "history", "get_quartz_job_history"),
            group("get_reactive", "Reactor: event loops and reactive streams.",
                    "event_loops", "event_loops", "get_event_loop_status", "streams", "get_reactive_streams"),
            group(Map.of("type_filter", "Event type or package prefix; omitted: every event type."),
                    "get_events", "Spring application events: recent events, listeners.",
                    "recent", "recent", "get_recent_events", "listeners", "get_event_listeners"),
            group("get_resource_limits", "Resource limits of this process: cgroup limits, TCP connection states.",
                    "limits", "limits", "get_resource_limits", "tcp_states", "get_tcp_connection_states"),
            group("get_oauth2", "OAuth2 authorization server: clients, consents, tokens.",
                    "clients", "clients", "get_oauth2clients", "consents", "get_oauth2consents", "tokens", "get_oauth2tokens"),
            group("get_distributed_cache", "Distributed cache: members, statistics.",
                    "members", "members", "get_distributed_cache_members", "stats", "get_distributed_cache_stats"),
            group("get_secrets", "Vault: secret engines, secret metadata.",
                    "engines", "engines", "get_secret_engines", "metadata", "get_secret_metadata"),
            group("get_s3", "Object storage: buckets, object metadata.",
                    "buckets", "buckets", "get_s3buckets", "objects", "get_s3object_info"),
            group("get_web", "Spring MVC: filter chains, HTTP endpoints.",
                    "filters", "filters", "get_filter_chains", "endpoints", "get_http_endpoints")
    );

    /** Every standard merge, in order: the core data sources, then the middleware. */
    public static final List<Group> ALL;

    static {
        List<Group> all = new ArrayList<>(CORE);
        all.addAll(MIDDLEWARE);
        ALL = List.copyOf(all);
    }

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
