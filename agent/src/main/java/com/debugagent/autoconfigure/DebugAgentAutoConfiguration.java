package com.debugagent.autoconfigure;

import com.debugagent.RuntimeSwitch;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.engine.StartupWarnings;
import com.debugagent.inspector.*;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.debugagent.web.AgentController;
import com.debugagent.web.UncaughtExceptionFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.ArrayList;
import java.util.List;

/**
 * Auto-configuration for the Spring Debug Agent.
 *
 * All new inspectors are conditionally created based on what the host app has on its
 * classpath. If a library is missing, the inspector (and its tools) simply won't be
 * registered — the host app is never affected.
 *
 * <p>Loads when {@code debug-agent.enabled} is true or {@code debug-agent.runtime-toggle} is
 * opted into (see {@link EnabledOrRuntimeToggleCondition}); everything it creates is gated by
 * the {@link RuntimeSwitch}.
 */
@Configuration
@EnableConfigurationProperties(DebugAgentProperties.class)
@Conditional(EnabledOrRuntimeToggleCondition.class)
public class DebugAgentAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DebugAgentAutoConfiguration.class);

    /**
     * The process-wide on/off gate, configured once per application context from the bound properties
     * (the first configuration in the process wins, like the flight recorder). Registered as a bean so
     * applications can inject {@link RuntimeSwitch}; the API is static because the gate is per process.
     */
    @Bean
    public RuntimeSwitch runtimeSwitch(DebugAgentProperties props) {
        RuntimeSwitch.useLogger(log::info);
        RuntimeSwitch.configure(props.isEnabled(), props.isRuntimeToggle(), props.getEnabledFile());
        return new RuntimeSwitch();
    }

    // ================================================================
    //  Inspectors — always available (only need Spring core)
    // ================================================================

    @Bean
    public JvmInspector jvmInspector() {
        return new JvmInspector();
    }

    @Bean
    public SpringInspector springInspector() {
        return new SpringInspector();
    }

    @Bean
    public WatchPointManager watchPointManager() {
        return new WatchPointManager();
    }

    @Bean
    @ConditionalOnClass(name = "ch.qos.logback.classic.Logger")
    public LogInspector logInspector() {
        return new LogInspector();
    }

    @Bean
    public EnvironmentInspector environmentInspector() {
        return new EnvironmentInspector();
    }

    @Bean
    public ClassloadingInspector classloadingInspector() {
        return new ClassloadingInspector();
    }

    @Bean
    public SystemControlInspector systemControlInspector() {
        return new SystemControlInspector();
    }

    @Bean
    public MBeanInspector mbeanInspector() {
        return new MBeanInspector();
    }

    @Bean
    public CompilationInspector compilationInspector() {
        return new CompilationInspector();
    }

    @Bean
    public EventInspector eventInspector() {
        return new EventInspector();
    }

    @Bean
    public BeanGraphInspector beanGraphInspector() {
        return new BeanGraphInspector();
    }

    // Incident triage: cgroup CPU/memory/pids limits, TCP socket states (no classpath requirements)
    @Bean
    public ResourceLimitsInspector resourceLimitsInspector() {
        return new ResourceLimitsInspector();
    }

    // Network: default outbound HTTP client timeouts/pool/proxy/TLS + DNS resolver info (no classpath requirements)
    @Bean
    public NetworkConfigInspector networkConfigInspector() {
        return new NetworkConfigInspector();
    }

    // Flight recorder: get_metric_trends / get_metric_history over the samples MetricSamplerLifecycle takes (no classpath requirements)
    @Bean
    public MetricHistoryInspector metricHistoryInspector() {
        return new MetricHistoryInspector();
    }

    // M10: snapshots, deployment facts, the background CPU profile, the uncaught-exception buffer (pure JDK)
    @Bean
    public SnapshotInspector snapshotInspector() {
        return new SnapshotInspector();
    }

    @Bean
    public DeploymentInspector deploymentInspector() {
        return new DeploymentInspector();
    }

    @Bean
    public CpuProfileInspector cpuProfileInspector() {
        return new CpuProfileInspector();
    }

    @Bean
    public RecentErrorsInspector recentErrorsInspector() {
        return new RecentErrorsInspector();
    }

    /** Embedded mode's @Scheduled run history (M10, get_job_history): every TaskScheduler bean gets a recording decorator. */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnClass(name = "org.springframework.aop.framework.ProxyFactory")
    public static RecordingTaskSchedulerPostProcessor recordingTaskSchedulerPostProcessor() {
        return new RecordingTaskSchedulerPostProcessor();
    }

    /** Embedded mode's second source for get_recent_errors: what the host's filter chain throws (lowest precedence). */
    @Bean
    public FilterRegistrationBean<UncaughtExceptionFilter> uncaughtExceptionFilter() {
        UncaughtExceptionBuffer.servletFilterInstalled();
        FilterRegistrationBean<UncaughtExceptionFilter> registration = new FilterRegistrationBean<>(new UncaughtExceptionFilter());
        registration.setName("debugAgentUncaughtExceptionCapture");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.LOWEST_PRECEDENCE);
        registration.setAsyncSupported(true);
        return registration;
    }

    /**
     * Starts the flight recorder with the application and stops it on context close (first sample immediately,
     * then every {@code debug-agent.metrics-interval-seconds}; {@code 0} disables).
     */
    @Bean
    public MetricSamplerLifecycle metricSamplerLifecycle(DebugAgentProperties props) {
        return new MetricSamplerLifecycle(props.getMetricsIntervalSeconds());
    }

    // ================================================================
    //  Inspectors — conditional on Spring Web MVC
    // ================================================================

    @Bean
    @ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
    public WebInspector webInspector() {
        return new WebInspector();
    }

    @Bean
    @ConditionalOnClass(name = "jakarta.servlet.http.HttpServletRequest")
    public RequestInspector requestInspector() {
        return new RequestInspector();
    }

    // ================================================================
    //  Inspectors — conditional on specific libraries
    // ================================================================

    @Bean
    @ConditionalOnClass(name = "javax.sql.DataSource")
    public DataSourceInspector dataSourceInspector() {
        return new DataSourceInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.boot.actuate.health.HealthEndpoint")
    public HealthInspector healthInspector() {
        return new HealthInspector();
    }

    /** Where the process allocates memory over a window (M8 contract get_alloc_profile). */
    @Bean
    public AllocProfileInspector allocProfileInspector() {
        return new AllocProfileInspector();
    }

    /** Thread changes since the previous call (M8 step 3, platform-specific diff_threads). */
    @Bean
    public ThreadDiffInspector threadDiffInspector() {
        return new ThreadDiffInspector();
    }

    /** Virtual threads that pinned their carrier over a window (M8 step 3, platform-specific get_pinned_threads). */
    @Bean
    public PinnedThreadsInspector pinnedThreadsInspector() {
        return new PinnedThreadsInspector();
    }

    /** The CORS policy of the host and of the agent's own endpoints (M8 contract get_cors_config). */
    @Bean
    public CorsInspector corsInspector(DebugAgentProperties props) {
        CorsInspector inspector = new CorsInspector();
        if (props.isCorsOriginConfigured()) {
            inspector.setAgentCorsOrigin(props.getCorsOrigin());
        }
        inspector.setAgentApiKeySet(!props.getApiKey().isBlank());
        return inspector;
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor")
    public TaskInspector taskInspector() {
        return new TaskInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.cache.CacheManager")
    public CacheInspector cacheInspector() {
        return new CacheInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.hibernate.SessionFactory")
    public JpaInspector jpaInspector() {
        return new JpaInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager")
    public HttpClientInspector httpClientInspector() {
        return new HttpClientInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport")
    public FeatureFlagInspector featureFlagInspector() {
        return new FeatureFlagInspector();
    }

    @Bean
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    public MetricsInspector metricsInspector() {
        return new MetricsInspector();
    }

    // ================================================================
    //  Inspectors — new in v0.4.0
    // ================================================================

    @Bean
    @ConditionalOnClass(name = "org.springframework.transaction.PlatformTransactionManager")
    public TransactionInspector transactionInspector() {
        return new TransactionInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.web.client.RestTemplate")
    public RestClientInspector restClientInspector() {
        return new RestClientInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
    public EndpointTestInspector endpointTestInspector() {
        return new EndpointTestInspector();
    }

    // ================================================================
    //  Inspectors — new in v0.5.0
    // ================================================================

    @Bean
    @ConditionalOnClass(name = "org.springframework.security.config.annotation.web.configuration.EnableWebSecurity")
    public SecurityInspector securityInspector() {
        return new SecurityInspector();
    }

    @Bean
    @ConditionalOnClass(name = "javax.sql.DataSource")
    public SqlInspector sqlInspector() {
        return new SqlInspector();
    }

    @Bean
    @ConditionalOnClass(name = "jakarta.servlet.http.HttpSession")
    public HttpSessionInspector httpSessionInspector() {
        return new HttpSessionInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.data.redis.connection.RedisConnectionFactory")
    public RedisInspector redisInspector() {
        return new RedisInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.kafka.config.KafkaListenerEndpointRegistry")
    public MessagingInspector messagingInspector() {
        return new MessagingInspector();
    }

    @Bean
    @ConditionalOnClass(name = "io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry")
    public ResilienceInspector resilienceInspector() {
        return new ResilienceInspector();
    }

    @Bean
    public ProfilingInspector profilingInspector() {
        return new ProfilingInspector();
    }

    @Bean
    @ConditionalOnClass(name = "reactor.core.publisher.Flux")
    public ReactiveInspector reactiveInspector() {
        return new ReactiveInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.flywaydb.core.Flyway")
    public MigrationInspector migrationInspectorFlyway() {
        return new MigrationInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.cloud.client.discovery.DiscoveryClient")
    public CloudInspector cloudInspector() {
        return new CloudInspector();
    }

    // ================================================================
    //  Inspectors — new in v0.6.0 (Tier S)
    // ================================================================

    @Bean
    @ConditionalOnClass(name = "io.micrometer.tracing.Tracer")
    public TracingInspector tracingInspector() {
        return new TracingInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.data.mongodb.core.MongoTemplate")
    public MongoDbInspector mongoDbInspector() {
        return new MongoDbInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.data.elasticsearch.core.ElasticsearchOperations")
    public ElasticsearchInspector elasticsearchInspector() {
        return new ElasticsearchInspector();
    }

    @Bean
    @ConditionalOnClass(name = "io.grpc.ManagedChannel")
    public GrpcInspector grpcInspector() {
        return new GrpcInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.web.socket.WebSocketHandler")
    public WebSocketInspector webSocketInspector() {
        return new WebSocketInspector();
    }

    // ================================================================
    //  Inspectors — new in v0.6.0 (Tier A)
    // ================================================================

    @Bean
    @ConditionalOnClass(name = "org.springframework.batch.core.repository.JobRepository")
    public BatchInspector batchInspector() {
        return new BatchInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings")
    public OAuth2Inspector oAuth2Inspector() {
        return new OAuth2Inspector();
    }

    @Bean
    public ThreadPoolInspector threadPoolInspector() {
        return new ThreadPoolInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.modulith.core.ApplicationModules")
    public ModulithInspector modulithInspector() {
        return new ModulithInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.quartz.Scheduler")
    public QuartzInspector quartzInspector() {
        return new QuartzInspector();
    }

    // ================================================================
    //  Inspectors — new in v0.6.0 (Tier B)
    // ================================================================

    @Bean
    @ConditionalOnClass(name = "io.minio.MinioClient")
    public ObjectStorageInspector objectStorageInspector() {
        return new ObjectStorageInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.vault.core.VaultTemplate")
    public VaultInspector vaultInspector() {
        return new VaultInspector();
    }

    @Bean
    @ConditionalOnClass(name = "com.hazelcast.core.HazelcastInstance")
    public DistributedCacheInspector distributedCacheInspector() {
        return new DistributedCacheInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.statemachine.StateMachine")
    public StateMachineInspector stateMachineInspector() {
        return new StateMachineInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.graphql.execution.GraphQlSource")
    public GraphQLInspector graphQLInspector() {
        return new GraphQLInspector();
    }

    // ================================================================
    //  Enterprise Security inspectors (v0.6.2)
    // ================================================================

    @Bean
    public TlsInspector tlsInspector() {
        return new TlsInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.ldap.core.ContextSource")
    public LdapInspector ldapInspector() {
        return new LdapInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.security.kerberos.authentication.KerberosServiceAuthenticationProvider")
    public KerberosInspector kerberosInspector() {
        return new KerberosInspector();
    }

    // v0.8.0 Enterprise Integration Frameworks - Tier 1
    @Bean
    @ConditionalOnClass(name = "org.mybatis.spring.SqlSessionFactoryBean")
    public MyBatisInspector myBatisInspector() {
        return new MyBatisInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.apache.camel.CamelContext")
    public CamelInspector camelInspector() {
        return new CamelInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.amqp.rabbit.core.RabbitAdmin")
    public AmqpInspector amqpInspector() {
        return new AmqpInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.apache.dubbo.config.spring.ServiceBean")
    public DubboInspector dubboInspector() {
        return new DubboInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.apache.rocketmq.spring.core.RocketMQTemplate")
    public RocketMqInspector rocketMqInspector() {
        return new RocketMqInspector();
    }

    @Bean
    @ConditionalOnClass(name = "com.alibaba.nacos.api.naming.NamingService")
    public NacosInspector nacosInspector() {
        return new NacosInspector();
    }

    // v0.8.0 Enterprise Integration Frameworks - Tier 2
    @Bean
    @ConditionalOnClass(name = "com.alibaba.csp.sentinel.Sph")
    public SentinelInspector sentinelInspector() {
        return new SentinelInspector();
    }

    @Bean
    @ConditionalOnClass(name = "io.seata.spring.annotation.GlobalTransactionScanner")
    public SeataInspector seataInspector() {
        return new SeataInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.cloud.gateway.route.RouteDefinitionLocator")
    public GatewayInspector gatewayInspector() {
        return new GatewayInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.flowable.engine.ProcessEngine")
    public FlowableInspector flowableInspector() {
        return new FlowableInspector();
    }

    @Bean
    @ConditionalOnClass(name = "com.datastax.oss.driver.api.core.CqlSession")
    public CassandraInspector cassandraInspector() {
        return new CassandraInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.apache.curator.framework.CuratorFramework")
    public ZookeeperInspector zookeeperInspector() {
        return new ZookeeperInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.aspectj.lang.annotation.Aspect")
    public AopInspector aopInspector() {
        return new AopInspector();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.cloud.openfeign.FeignClient")
    public OpenFeignInspector openFeignInspector() {
        return new OpenFeignInspector();
    }

    @Bean
    public OpenApiInspector openApiInspector() {
        return new OpenApiInspector();
    }

    // ================================================================
    //  Core engine wiring
    // ================================================================

    @Bean
    public OpenAiClient openAiClient(DebugAgentProperties props) {
        return new OpenAiClient(
                props.getLlm().getBaseUrl(),
                props.getLlm().getApiKey(),
                props.getLlm().getTimeoutSeconds(),
                props.getLlm().getMaxRetries(),
                props.getLlm().getRetryBaseDelayMs(),
                props.getLlm().getRetryMaxDelayMs());
    }

    @Bean
    public ToolRegistry toolRegistry(ApplicationContext ctx,
                                     DebugAgentProperties props,
                                     JvmInspector jvmInspector,
                                     SpringInspector springInspector,
                                     WatchPointManager watchPointManager,
                                     EnvironmentInspector environmentInspector,
                                     ClassloadingInspector classloadingInspector,
                                     SystemControlInspector systemControlInspector,
                                     MBeanInspector mbeanInspector,
                                     CompilationInspector compilationInspector,
                                     EventInspector eventInspector,
                                     BeanGraphInspector beanGraphInspector) {

        // Read-only by default: applied before any engine builds its prompt/tool list from the registry.
        ToolRegistry.setAllowMutatingTools(props.isAllowMutatingTools());
        ToolRegistry.setEndpointAllowedHosts(props.getEndpointAllowedHosts());
        ToolRegistry.setMaxToolsPerRequest(props.getLlm().getMaxToolsPerRequest());

        List<Object> inspectors = new ArrayList<>();
        inspectors.add(jvmInspector);
        inspectors.add(springInspector);
        inspectors.add(watchPointManager);
        inspectors.add(environmentInspector);
        inspectors.add(classloadingInspector);
        inspectors.add(systemControlInspector);
        inspectors.add(mbeanInspector);
        inspectors.add(compilationInspector);
        inspectors.add(eventInspector);
        inspectors.add(beanGraphInspector);
        addIfExists(ctx, ResourceLimitsInspector.class, inspectors);
        addIfExists(ctx, NetworkConfigInspector.class, inspectors);
        addIfExists(ctx, MetricHistoryInspector.class, inspectors);
        // M10: snapshots, deployment facts, background CPU profile, uncaught exceptions (pure JDK)
        addIfExists(ctx, SnapshotInspector.class, inspectors);
        addIfExists(ctx, DeploymentInspector.class, inspectors);
        addIfExists(ctx, CpuProfileInspector.class, inspectors);
        addIfExists(ctx, RecentErrorsInspector.class, inspectors);
        // LogInspector only exists when Logback is on the classpath (see logInspector()).
        addIfExists(ctx, LogInspector.class, inspectors);

        // Conditionally add optional inspectors (only if beans exist)
        addIfExists(ctx, DataSourceInspector.class, inspectors);
        addIfExists(ctx, WebInspector.class, inspectors);
        addIfExists(ctx, RequestInspector.class, inspectors);
        addIfExists(ctx, HealthInspector.class, inspectors);
        addIfExists(ctx, CorsInspector.class, inspectors);
        addIfExists(ctx, AllocProfileInspector.class, inspectors);
        addIfExists(ctx, ThreadDiffInspector.class, inspectors);
        addIfExists(ctx, PinnedThreadsInspector.class, inspectors);
        addIfExists(ctx, TaskInspector.class, inspectors);
        addIfExists(ctx, CacheInspector.class, inspectors);
        addIfExists(ctx, JpaInspector.class, inspectors);
        addIfExists(ctx, HttpClientInspector.class, inspectors);
        addIfExists(ctx, FeatureFlagInspector.class, inspectors);
        addIfExists(ctx, MetricsInspector.class, inspectors);
        addIfExists(ctx, TransactionInspector.class, inspectors);
        addIfExists(ctx, RestClientInspector.class, inspectors);
        addIfExists(ctx, EndpointTestInspector.class, inspectors);
        // v0.5.0 inspectors
        addIfExists(ctx, SecurityInspector.class, inspectors);
        addIfExists(ctx, SqlInspector.class, inspectors);
        addIfExists(ctx, HttpSessionInspector.class, inspectors);
        addIfExists(ctx, RedisInspector.class, inspectors);
        addIfExists(ctx, MessagingInspector.class, inspectors);
        addIfExists(ctx, ResilienceInspector.class, inspectors);
        addIfExists(ctx, ProfilingInspector.class, inspectors);
        addIfExists(ctx, ReactiveInspector.class, inspectors);
        addIfExists(ctx, MigrationInspector.class, inspectors);
        addIfExists(ctx, CloudInspector.class, inspectors);
        // v0.6.0 Tier S
        addIfExists(ctx, TracingInspector.class, inspectors);
        addIfExists(ctx, MongoDbInspector.class, inspectors);
        addIfExists(ctx, ElasticsearchInspector.class, inspectors);
        addIfExists(ctx, GrpcInspector.class, inspectors);
        addIfExists(ctx, WebSocketInspector.class, inspectors);
        // v0.6.0 Tier A
        addIfExists(ctx, BatchInspector.class, inspectors);
        addIfExists(ctx, OAuth2Inspector.class, inspectors);
        addIfExists(ctx, ThreadPoolInspector.class, inspectors);
        addIfExists(ctx, ModulithInspector.class, inspectors);
        addIfExists(ctx, QuartzInspector.class, inspectors);
        // v0.6.0 Tier B
        addIfExists(ctx, ObjectStorageInspector.class, inspectors);
        addIfExists(ctx, VaultInspector.class, inspectors);
        addIfExists(ctx, DistributedCacheInspector.class, inspectors);
        addIfExists(ctx, StateMachineInspector.class, inspectors);
        addIfExists(ctx, GraphQLInspector.class, inspectors);
        addIfExists(ctx, OpenApiInspector.class, inspectors);
        // v0.6.2 Enterprise Security
        addIfExists(ctx, TlsInspector.class, inspectors);
        addIfExists(ctx, LdapInspector.class, inspectors);
        addIfExists(ctx, KerberosInspector.class, inspectors);
        // v0.8.0 Tier 1
        addIfExists(ctx, MyBatisInspector.class, inspectors);
        addIfExists(ctx, CamelInspector.class, inspectors);
        addIfExists(ctx, AmqpInspector.class, inspectors);
        addIfExists(ctx, DubboInspector.class, inspectors);
        addIfExists(ctx, RocketMqInspector.class, inspectors);
        addIfExists(ctx, NacosInspector.class, inspectors);
        // v0.8.0 Tier 2
        addIfExists(ctx, SentinelInspector.class, inspectors);
        addIfExists(ctx, SeataInspector.class, inspectors);
        addIfExists(ctx, GatewayInspector.class, inspectors);
        addIfExists(ctx, FlowableInspector.class, inspectors);
        addIfExists(ctx, CassandraInspector.class, inspectors);
        addIfExists(ctx, ZookeeperInspector.class, inspectors);
        // v0.8.1 Enhanced
        addIfExists(ctx, AopInspector.class, inspectors);
        addIfExists(ctx, OpenFeignInspector.class, inspectors);

        ToolRegistry registry = new ToolRegistry();
        for (Object inspector : inspectors) {
            try {
                registry.register(inspector);
                log.debug("Registered inspector: {}", inspector.getClass().getSimpleName());
            } catch (Exception e) {
                log.warn("Failed to register inspector {}: {}", inspector.getClass().getSimpleName(), e.getMessage());
            }
        }
        // M10: slices of one data source become one tool with a view; the slice tools stay dispatch targets.
        registry.applyMerges(com.debugagent.tool.MergedTools.ALL);

        log.info("Spring Debug Agent: {} inspectors registered, {} tools available ({} offered to the LLM, mutating tools {})",
                inspectors.size(), registry.toolCount(), registry.visibleToolCount(),
                ToolRegistry.isAllowMutatingTools() ? "enabled" : "disabled");

        return registry;
    }

    private void addIfExists(ApplicationContext ctx, Class<?> inspectorClass, List<Object> inspectors) {
        try {
            Object bean = ctx.getBean(inspectorClass);
            inspectors.add(bean);
        } catch (Exception e) {
            // Bean not present — skip silently
        }
    }

    @Bean
    public ToolExecutor toolExecutor(ToolRegistry registry, DebugAgentProperties props) {
        return new ToolExecutor(registry, props.getToolTimeoutSeconds(), props.getToolResultMaxChars());
    }

    @Bean
    public DebugAgentEngine debugAgentEngine(OpenAiClient client,
                                              ToolRegistry registry,
                                              ToolExecutor executor,
                                              DebugAgentProperties props) {
        // One line per JVM when the agent UI/API is unauthenticated; changes nothing else.
        StartupWarnings.warnIfUnauthenticated(props.getApiKey());
        return new DebugAgentEngine(client, registry, executor, props);
    }

    @Bean
    public AgentController agentController() {
        return new AgentController();
    }

    // ================================================================
    //  Production hardening: auth + CORS + body limit + rate limit
    // ================================================================

    /**
     * Guards the chat UI page and everything beneath it ({@code base-path/api/*}) with the
     * javaagent's HTTP server (see {@link AgentRequestGuard}). Runs first so its 401/204
     * answers are deterministic even when the host app registers filters of its own.
     */
    @Bean
    public FilterRegistrationBean<AgentRequestFilter> agentRequestFilter(DebugAgentProperties props) {
        AgentRequestGuard.setTrustedProxies(props.getTrustedProxies());
        AgentRequestFilter filter = new AgentRequestFilter(AgentRequestGuard.from(props), props.getBasePath(),
                props.isEnabled());
        FilterRegistrationBean<AgentRequestFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setName("debugAgentRequestGuard");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        registration.setAsyncSupported(true);
        return registration;
    }

    /**
     * Feeds the span tools of {@link TracingInspector} from Micrometer observations (M8, old defect 4:
     * nothing ever recorded a span). Spring Boot registers every {@code ObservationHandler} bean with its
     * {@code ObservationRegistry}, so this collector sees every observation that stops (HTTP server
     * requests, RestTemplate / RestClient calls, scheduled tasks, user observations) together with the
     * trace ids of the active tracer. Loaded only when Micrometer Observation is on the class path, which
     * is also what gates {@link TracingInspector}; the javaagent registers the collector itself on the
     * host's registries because it builds its inspectors without Spring.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.tracing.Tracer")
    static class TracingObservationConfiguration {

        @Bean
        public TracingObservationCollector tracingObservationCollector(TracingInspector tracingInspector, ApplicationContext ctx) {
            return new TracingObservationCollector(tracingInspector, ctx.getEnvironment().getProperty("spring.application.name"));
        }
    }
}
