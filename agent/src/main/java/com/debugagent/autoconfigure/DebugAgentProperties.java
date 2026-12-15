package com.debugagent.autoconfigure;

import com.debugagent.tool.ToolResultFormatter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.function.Function;

/**
 * Debug Agent configuration properties.
 *
 * Example application.yml:
 *   debug-agent:
 *     enabled: true
 *     runtime-toggle: false                # opt in to switching the agent on and off while it runs
 *     enabled-file: ""                     # with the toggle on: a file polled once a second (true/false)
 *     llm:
 *       base-url: https://api.openai.com/v1
 *       api-key: sk-xxx
 *       model: gpt-4o
 *       temperature: 0.3
 *     api-key: ${DEBUG_AGENT_API_KEY:}     # protect the UI and /api/* (empty = no auth)
 *     cors-origin: "*"                     # with api-key set, "*" means same-origin only
 *     max-sessions: 200
 *     session-ttl-seconds: 3600
 *     max-history-messages: 100
 *     max-body-bytes: 1048576
 *     rate-limit-per-minute: 60
 *     allow-mutating-tools: false         # opt in to watch points, GC, cache eviction, ... (read-only by default)
 *     endpoint-allowed-hosts: ""           # extra hosts compare_endpoints may call besides loopback
 *     metrics-interval-seconds: 10         # flight recorder cadence (720 samples kept = 2 h); 0 disables metric history
 *
 * <p>Production-hardening properties resolve their value in a fixed order:
 * the bound property if set, otherwise the documented environment variable,
 * otherwise the default. The hardening fields are therefore boxed and left
 * {@code null} until bound - a non-null value means "explicitly configured".
 */
@ConfigurationProperties(prefix = "debug-agent")
public class DebugAgentProperties {

    /** Environment variable names for the hardening properties (documented in README). */
    public static final String ENV_ENABLED = "DEBUG_AGENT_ENABLED";
    public static final String ENV_RUNTIME_TOGGLE = "DEBUG_AGENT_RUNTIME_TOGGLE";
    public static final String ENV_ENABLED_FILE = "DEBUG_AGENT_ENABLED_FILE";
    public static final String ENV_API_KEY = "DEBUG_AGENT_API_KEY";
    public static final String ENV_CORS_ORIGIN = "DEBUG_AGENT_CORS_ORIGIN";
    public static final String ENV_MAX_SESSIONS = "DEBUG_AGENT_MAX_SESSIONS";
    public static final String ENV_SESSION_TTL_SECONDS = "DEBUG_AGENT_SESSION_TTL_SECONDS";
    public static final String ENV_MAX_HISTORY = "DEBUG_AGENT_MAX_HISTORY";
    public static final String ENV_MAX_BODY_BYTES = "DEBUG_AGENT_MAX_BODY_BYTES";
    public static final String ENV_RATE_LIMIT = "DEBUG_AGENT_RATE_LIMIT";
    public static final String ENV_ALLOW_MUTATING_TOOLS = "DEBUG_AGENT_ALLOW_MUTATING_TOOLS";
    public static final String ENV_ENDPOINT_ALLOWED_HOSTS = "DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS";
    public static final String ENV_TRUSTED_PROXIES = "DEBUG_AGENT_TRUSTED_PROXIES";
    public static final String ENV_TOOL_TIMEOUT_SECONDS = "DEBUG_AGENT_TOOL_TIMEOUT_SECONDS";
    public static final String ENV_TOOL_RESULT_MAX_CHARS = "DEBUG_AGENT_TOOL_RESULT_MAX_CHARS";
    public static final String ENV_METRICS_INTERVAL_SECONDS = "DEBUG_AGENT_METRICS_INTERVAL_SECONDS";
    // LLM settings follow the same order as every other setting: the property if
    // set, otherwise the LLM_* environment variable (shared by all six ports),
    // otherwise the default.
    public static final String ENV_LLM_API_KEY = "LLM_API_KEY";
    public static final String ENV_LLM_BASE_URL = "LLM_BASE_URL";
    public static final String ENV_LLM_MODEL = "LLM_MODEL";
    public static final String ENV_LLM_TIMEOUT_SECONDS = "LLM_TIMEOUT_SECONDS";
    public static final String DEFAULT_LLM_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_LLM_MODEL = "gpt-4o";
    public static final int DEFAULT_LLM_TIMEOUT_SECONDS = 120;

    public static final int DEFAULT_MAX_SESSIONS = 200;
    public static final int DEFAULT_SESSION_TTL_SECONDS = 3600;
    public static final int DEFAULT_MAX_HISTORY_MESSAGES = 100;
    public static final int DEFAULT_MAX_BODY_BYTES = 1 << 20; // 1 MiB
    public static final int DEFAULT_RATE_LIMIT_PER_MINUTE = 60;
    public static final String DEFAULT_CORS_ORIGIN = "*";
    /** Seconds between flight-recorder samples; 0 disables, anything else outside 1..3600 falls back to this. */
    public static final int DEFAULT_METRICS_INTERVAL_SECONDS = 10;
    /** Default per-tool timeout backstop in seconds. */
    public static final int DEFAULT_TOOL_TIMEOUT_SECONDS = 30;
    /** Default budget in characters for one serialized tool result (M6). */
    public static final int DEFAULT_TOOL_RESULT_MAX_CHARS = ToolResultFormatter.DEFAULT_MAX_CHARS;

    /**
     * Reads the process environment. Package-visible so tests can substitute a
     * deterministic map; production code must never need to touch it.
     */
    static Function<String, String> envReader = System::getenv;

    private Boolean enabled;

    /**
     * Opt in to the runtime switch (the class {@code com.debugagent.RuntimeSwitch}): without it the
     * switch is inert and {@code enabled} keeps its start-up-only meaning.
     */
    private Boolean runtimeToggle;

    /**
     * Switch file polled once a second while the runtime switch is opted into; empty = no file polling.
     */
    private String enabledFile;

    /**
     * Path for the embedded chat UI.
     */
    private String basePath = "/agent";

    // ---- Production hardening (null = not configured; resolved by the getters) ----

    /**
     * When non-empty, the chat UI and all {@code /api/*} endpoints require this key
     * ({@code Authorization: Bearer}, {@code X-API-Key}, or {@code ?api_key=}). Empty = no auth.
     * Never included in {@link #toString()} or log output.
     */
    private String apiKey;

    /**
     * Value for {@code Access-Control-Allow-Origin} (default {@code *}).
     * With {@code api-key} set, {@code *} means CORS headers are omitted (same-origin only).
     */
    private String corsOrigin;

    /**
     * Cap on the in-memory session table; the least-recently-active session is evicted
     * when exceeded. 0 = unlimited.
     */
    private Integer maxSessions;

    /**
     * A session idle longer than this many seconds starts with fresh history on next use. 0 = never.
     */
    private Integer sessionTtlSeconds;

    /**
     * Stored messages per session; oldest whole rounds are dropped at a user-message
     * boundary. 0 = unlimited.
     */
    private Integer maxHistoryMessages;

    /**
     * Request body limit in bytes for POST endpoints (413 beyond). 0 = unlimited.
     */
    private Integer maxBodyBytes;

    /**
     * {@code POST /api/chat} requests allowed per client IP per minute (429 beyond). 0 = unlimited.
     */
    private Integer rateLimitPerMinute;

    /**
     * Enables tools with side effects ({@code @DebugTool(mutating = true)}: watch points, GC,
     * cache eviction, bean/MBean invocation, non-safe HTTP to the host app). Off by default:
     * those tools are hidden from the LLM and refused with a {@code disabled} error.
     */
    private Boolean allowMutatingTools;

    /**
     * Comma-separated extra hostnames {@code compare_endpoints} may call besides loopback
     * (exact, case-insensitive match). Empty = loopback only.
     */
    private String endpointAllowedHosts;

    /**
     * Comma-separated extra proxy IPs or CIDRs trusted to supply {@code X-Forwarded-For}
     * (in addition to loopback and private ranges). Empty = loopback and private ranges only.
     */
    private String trustedProxies;

    /**
     * Seconds between flight-recorder samples ({@code get_metric_history} / {@code get_metric_trends}); 720 samples
     * are kept regardless. {@code 0} disables metric history, any other value outside {@code 1..3600} falls back to
     * the default (normalised by {@code MetricRecorder} when it starts).
     */
    private Integer metricsIntervalSeconds;

    /**
     * Registry-wide per-tool execution timeout backstop in seconds (default 30).
     * Individual tools (such as {@code dump_heap}) may declare a higher bound.
     */
    private Integer toolTimeoutSeconds;

    /**
     * Budget in characters for one serialized tool result (default 12000, M6). Set from
     * {@code debug-agent.tool-result-max-chars}; otherwise {@link #ENV_TOOL_RESULT_MAX_CHARS} applies.
     */
    private Integer toolResultMaxChars;

    private Llm llm = new Llm();

    public boolean isEnabled() {
        if (enabled != null) {
            return enabled;
        }
        return resolveBoolEnv(ENV_ENABLED, true);
    }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    /** Whether the runtime switch was opted into (default {@code false}: the switch is inert). */
    public boolean isRuntimeToggle() { return resolveBool(runtimeToggle, ENV_RUNTIME_TOGGLE, false); }
    public void setRuntimeToggle(boolean runtimeToggle) { this.runtimeToggle = runtimeToggle; }

    /** Switch file whose content is the agent's on/off state; "" = none (the agent then starts open). */
    public String getEnabledFile() { return resolveString(enabledFile, ENV_ENABLED_FILE, ""); }
    public void setEnabledFile(String enabledFile) { this.enabledFile = enabledFile; }

    public String getBasePath() { return basePath; }
    public void setBasePath(String basePath) { this.basePath = basePath; }

    /**
     * Configured API key, or "" when unset. Empty means authentication is disabled.
     */
    public String getApiKey() { return resolveString(apiKey, ENV_API_KEY, ""); }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }

    /** Normalised CORS origin; never blank (blank resolves to {@code *}). */
    public String getCorsOrigin() {
        String origin = resolveString(corsOrigin, ENV_CORS_ORIGIN, DEFAULT_CORS_ORIGIN);
        return origin.isBlank() ? DEFAULT_CORS_ORIGIN : origin;
    }
    public void setCorsOrigin(String corsOrigin) { this.corsOrigin = corsOrigin; }

    /** Whether {@code debug-agent.cors-origin} (or its environment variable) was set at all, as opposed to the default {@code *}. */
    public boolean isCorsOriginConfigured() {
        return resolveString(corsOrigin, ENV_CORS_ORIGIN, null) != null;
    }

    public int getMaxSessions() { return resolveInt(maxSessions, ENV_MAX_SESSIONS, DEFAULT_MAX_SESSIONS); }
    public void setMaxSessions(int maxSessions) { this.maxSessions = maxSessions; }

    public int getSessionTtlSeconds() { return resolveInt(sessionTtlSeconds, ENV_SESSION_TTL_SECONDS, DEFAULT_SESSION_TTL_SECONDS); }
    public void setSessionTtlSeconds(int sessionTtlSeconds) { this.sessionTtlSeconds = sessionTtlSeconds; }

    public int getMaxHistoryMessages() { return resolveInt(maxHistoryMessages, ENV_MAX_HISTORY, DEFAULT_MAX_HISTORY_MESSAGES); }
    public void setMaxHistoryMessages(int maxHistoryMessages) { this.maxHistoryMessages = maxHistoryMessages; }

    public int getMaxBodyBytes() { return resolveInt(maxBodyBytes, ENV_MAX_BODY_BYTES, DEFAULT_MAX_BODY_BYTES); }
    public void setMaxBodyBytes(int maxBodyBytes) { this.maxBodyBytes = maxBodyBytes; }

    public int getRateLimitPerMinute() { return resolveInt(rateLimitPerMinute, ENV_RATE_LIMIT, DEFAULT_RATE_LIMIT_PER_MINUTE); }
    public void setRateLimitPerMinute(int rateLimitPerMinute) { this.rateLimitPerMinute = rateLimitPerMinute; }

    public boolean isAllowMutatingTools() {
        if (allowMutatingTools != null) {
            return allowMutatingTools;
        }
        return resolveBoolEnv(ENV_ALLOW_MUTATING_TOOLS, false);
    }
    public void setAllowMutatingTools(boolean allowMutatingTools) { this.allowMutatingTools = allowMutatingTools; }

    /** Raw comma-separated allowlist; "" when unset (loopback only). */
    public String getEndpointAllowedHosts() {
        return resolveString(endpointAllowedHosts, ENV_ENDPOINT_ALLOWED_HOSTS, "");
    }
    public void setEndpointAllowedHosts(String endpointAllowedHosts) { this.endpointAllowedHosts = endpointAllowedHosts; }

    /** Raw comma-separated trusted proxy IP/CIDR list; "" when unset (loopback and private ranges only). */
    public String getTrustedProxies() {
        return resolveString(trustedProxies, ENV_TRUSTED_PROXIES, "");
    }
    public void setTrustedProxies(String trustedProxies) { this.trustedProxies = trustedProxies; }

    /** Resolved interval (property -> env -> default), not yet normalised; {@code 0} is an explicit disable. */
    public int getMetricsIntervalSeconds() {
        return resolveInt(metricsIntervalSeconds, ENV_METRICS_INTERVAL_SECONDS, DEFAULT_METRICS_INTERVAL_SECONDS);
    }
    public void setMetricsIntervalSeconds(int metricsIntervalSeconds) { this.metricsIntervalSeconds = metricsIntervalSeconds; }

    /** Resolved per-tool timeout backstop (property -> DEBUG_AGENT_TOOL_TIMEOUT_SECONDS -> 30; non-positive falls back to 30). */
    public int getToolTimeoutSeconds() {
        int val = resolveInt(toolTimeoutSeconds, ENV_TOOL_TIMEOUT_SECONDS, DEFAULT_TOOL_TIMEOUT_SECONDS);
        return val > 0 ? val : DEFAULT_TOOL_TIMEOUT_SECONDS;
    }
    public void setToolTimeoutSeconds(int toolTimeoutSeconds) { this.toolTimeoutSeconds = toolTimeoutSeconds; }

    /**
     * Resolved budget in characters for one serialized tool result (property -&gt;
     * DEBUG_AGENT_TOOL_RESULT_MAX_CHARS -&gt; 12000). Unlike the timeout, a smaller budget is still
     * usable: an integer is clamped to 1000..100000 (0 and negatives become 1000); unset, empty or
     * non-integer text (floats included) gives 12000.
     */
    public int getToolResultMaxChars() {
        if (toolResultMaxChars != null) {
            return ToolResultFormatter.clampBudget(toolResultMaxChars);
        }
        return ToolResultFormatter.parseBudget(envReader.apply(ENV_TOOL_RESULT_MAX_CHARS));
    }
    public void setToolResultMaxChars(int toolResultMaxChars) { this.toolResultMaxChars = toolResultMaxChars; }

    public Llm getLlm() { return llm; }
    public void setLlm(Llm llm) { this.llm = llm; }

    /**
     * Never log or print this object: the LLM API key and the agent API key are secrets.
     * {@link #toString()} deliberately omits them.
     */
    @Override
    public String toString() {
        return "DebugAgentProperties{basePath=" + basePath + ", allowMutatingTools=" + isAllowMutatingTools()
                + ", runtimeToggle=" + isRuntimeToggle() + ", llm=[REDACTED]}";
    }

    // ==================== Resolution helpers ====================

    private static String resolveString(String property, String env, String defaultValue) {
        if (property != null) {
            return property;
        }
        String fromEnv = envReader.apply(env);
        if (fromEnv != null && !fromEnv.isEmpty()) {
            return fromEnv;
        }
        return defaultValue;
    }

    /** Mirrors the reference implementation: an unparsable or negative env value falls back to the default. */
    private static int resolveInt(Integer property, String env, int defaultValue) {
        if (property != null) {
            return property;
        }
        return parseIntOrDefault(envReader.apply(env), defaultValue);
    }

    /** The resolution rule of every hardening property: the bound property, else the env var, else the default. */
    static boolean resolveBool(Boolean property, String env, boolean defaultValue) {
        return property != null ? property : resolveBoolEnv(env, defaultValue);
    }

    /** Reads a boolean from the process environment; package-visible for the auto-configuration condition. */
    static boolean resolveBoolEnv(String env, boolean defaultValue) {
        String value = envReader.apply(env);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String v = value.trim();
        if (v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("t")) {
            return true;
        }
        if (v.equalsIgnoreCase("false") || v.equals("0") || v.equalsIgnoreCase("f")) {
            return false;
        }
        return defaultValue;
    }

    static int parseIntOrDefault(String value, int defaultValue) {
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed < 0 ? defaultValue : parsed;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public static class Llm {

        /**
         * Any OpenAI-compatible base URL.
         * Examples:
         *   https://api.openai.com/v1
         *   http://localhost:11434/v1   (Ollama)
         *   http://localhost:8000/v1     (vLLM)
         */
        // null = not configured: the getters resolve property -> LLM_* env -> default.
        private String baseUrl;

        private String apiKey;

        private String model;

        private double temperature = 0.3;

        /**
         * Max tokens for the final response.
         */
        private int maxTokens = 4096;

        /**
         * Maximum number of tool-calling rounds before giving up.
         */
        private int maxToolRounds = 25;

        /**
         * How many tool definitions at most are offered to the model per request, the first ones in the
         * alphabetical order of the tool names; 0 (the default) means every visible tool. A context budget,
         * not a permission: a tool outside the limit still runs when called by name (M10).
         */
        private int maxToolsPerRequest = 0;

        /**
         * Request timeout in seconds. Resolves property -> LLM_TIMEOUT_SECONDS -> 120.
         */
        private Integer timeoutSeconds;

        /**
         * Maximum retry attempts for transient errors (429/5xx/network). Default 3.
         */
        private int maxRetries = 3;

        /**
         * Base delay in ms for exponential backoff. Default 1000ms.
         */
        private long retryBaseDelayMs = 1000;

        /**
         * Maximum delay cap in ms for retries. Default 30000ms.
         */
        private long retryMaxDelayMs = 30000;

        /**
         * Context window token limit for auto-compression.
         * When the conversation exceeds this many tokens, older messages
         * are automatically summarized/truncated. Default 100000 (100K).
         * Set to 0 to disable auto-compression.
         */
        private int contextWindowTokens = 100000;

        public String getBaseUrl() { return resolveString(baseUrl, ENV_LLM_BASE_URL, DEFAULT_LLM_BASE_URL); }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        /** Empty when neither the property nor LLM_API_KEY is set; an unexpanded
         * {@code ${LLM_API_KEY}} placeholder (variable not defined) counts as unset. */
        public String getApiKey() {
            String key = resolveString(isUnresolved(apiKey) ? null : apiKey, ENV_LLM_API_KEY, "");
            return isUnresolved(key) ? "" : key;
        }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }

        public String getModel() { return resolveString(model, ENV_LLM_MODEL, DEFAULT_LLM_MODEL); }
        public void setModel(String model) { this.model = model; }

        private static boolean isUnresolved(String value) {
            return value == null || value.isBlank() || (value.startsWith("${") && value.endsWith("}"));
        }

        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }

        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }

        public int getMaxToolRounds() { return maxToolRounds; }
        public int getMaxToolsPerRequest() { return maxToolsPerRequest; }
        public void setMaxToolsPerRequest(int maxToolsPerRequest) { this.maxToolsPerRequest = Math.max(0, maxToolsPerRequest); }
        public void setMaxToolRounds(int maxToolRounds) { this.maxToolRounds = maxToolRounds; }

        public int getTimeoutSeconds() {
            if (timeoutSeconds != null) {
                return timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_LLM_TIMEOUT_SECONDS;
            }
            int fromEnv = parseIntOrDefault(envReader.apply(ENV_LLM_TIMEOUT_SECONDS), DEFAULT_LLM_TIMEOUT_SECONDS);
            return fromEnv > 0 ? fromEnv : DEFAULT_LLM_TIMEOUT_SECONDS;
        }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }

        public int getMaxRetries() { return maxRetries; }
        public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }

        public long getRetryBaseDelayMs() { return retryBaseDelayMs; }
        public void setRetryBaseDelayMs(long retryBaseDelayMs) { this.retryBaseDelayMs = retryBaseDelayMs; }

        public long getRetryMaxDelayMs() { return retryMaxDelayMs; }
        public void setRetryMaxDelayMs(long retryMaxDelayMs) { this.retryMaxDelayMs = retryMaxDelayMs; }

        public int getContextWindowTokens() { return contextWindowTokens; }
        public void setContextWindowTokens(int contextWindowTokens) { this.contextWindowTokens = contextWindowTokens; }
    }
}
