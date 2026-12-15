package com.debugagent.javaagent;

/**
 * Configuration for the standalone javaagent.
 *
 * Resolved from multiple sources (priority order):
 * 1. Agent args: -javaagent:agent.jar=port=9900,api-key=sk-xxx
 * 2. System properties: -Ddebug-agent.llm.api-key=sk-xxx
 * 3. Environment variables: LLM_API_KEY=sk-xxx
 *
 * Production hardening (agent auth key, CORS origin, session/body/rate limits) follows
 * the same chain, e.g. agent arg {@code agent-api-key=...}, -Ddebug-agent.api-key=... or
 * DEBUG_AGENT_API_KEY=... . Note the distinction: {@code api-key} is the LLM provider key,
 * {@code agent-api-key} / {@code debug-agent.api-key} protects the agent's own HTTP endpoints.
 * The read-only-by-default gate follows it too: {@code allow-mutating-tools=true} (agent arg),
 * -Ddebug-agent.allow-mutating-tools=true or DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true, and
 * {@code endpoint-allowed-hosts=a;b} / -Ddebug-agent.endpoint-allowed-hosts=a,b / DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS=a,b.
 * The HTTP port follows the same chain: {@code port=9900} (agent arg), -Ddebug-agent.port=9900 or
 * DEBUG_AGENT_PORT=9900. The flight-recorder cadence follows it too: {@code metrics-interval-seconds=5}
 * (agent arg), -Ddebug-agent.metrics-interval-seconds=5 or DEBUG_AGENT_METRICS_INTERVAL_SECONDS=5
 * (0 disables; the recorder normalises anything else outside 1..3600 to the default 10).
 * The runtime switch follows it too: {@code runtime-toggle=true} / {@code enabled-file=/path}
 * (agent args), -Ddebug-agent.runtime-toggle=true / -Ddebug-agent.enabled-file=/path or
 * DEBUG_AGENT_RUNTIME_TOGGLE=true / DEBUG_AGENT_ENABLED_FILE=/path.
 *
 * This class has NO Spring references — safe to load in System ClassLoader.
 */
public class AgentConfig {

    // Defaults mirrored from DebugAgentProperties (agent module) - no compile dependency on purpose.
    static final int DEFAULT_MAX_SESSIONS = 200;
    static final int DEFAULT_SESSION_TTL_SECONDS = 3600;
    static final int DEFAULT_MAX_HISTORY = 100;
    static final int DEFAULT_MAX_BODY_BYTES = 1 << 20;
    static final int DEFAULT_RATE_LIMIT_PER_MINUTE = 60;
    static final int DEFAULT_METRICS_INTERVAL_SECONDS = 10;
    static final int DEFAULT_TOOL_TIMEOUT_SECONDS = 30;
    static final int DEFAULT_TOOL_RESULT_MAX_CHARS = 12000;
    static final int MIN_TOOL_RESULT_MAX_CHARS = 1000;
    static final int MAX_TOOL_RESULT_MAX_CHARS = 100000;

    private boolean enabled = true;
    private int port = 9900;
    /** Interface to bind the agent's HTTP server to; null = all interfaces (the default).
     * Set to 127.0.0.1 to keep the UI and API off the network. */
    private String host;
    private String baseUrl = "https://api.openai.com/v1";
    private String apiKey = "";
    private String model = "gpt-4o";
    private double temperature = 0.3;
    private int maxTokens = 4096;
    /** M10: how many tool definitions at most are offered to the model per request; 0 means no limit. */
    private int maxToolsPerRequest = 0;
    private int maxToolRounds = 25;
    private int timeoutSeconds = 120;
    private int contextWindowTokens = 100000;

    // ---- Production hardening (mirrors the embedded mode's debug-agent.* properties) ----
    private String agentApiKey = "";
    private String corsOrigin = "*";
    private int maxSessions = DEFAULT_MAX_SESSIONS;
    private int sessionTtlSeconds = DEFAULT_SESSION_TTL_SECONDS;
    private int maxHistory = DEFAULT_MAX_HISTORY;
    private int maxBodyBytes = DEFAULT_MAX_BODY_BYTES;
    private int rateLimitPerMinute = DEFAULT_RATE_LIMIT_PER_MINUTE;

    // ---- Flight recorder (mirrors debug-agent.metrics-interval-seconds / DEBUG_AGENT_METRICS_INTERVAL_SECONDS) ----
    private int metricsIntervalSeconds = DEFAULT_METRICS_INTERVAL_SECONDS;
    /** null = not set by agent args or -D; env var consulted last. */
    private Integer toolTimeoutSeconds;
    /** null = not set by agent args or -D; env var consulted last (M6 result budget in characters). */
    private Integer toolResultMaxChars;

    // ---- Runtime switch (mirrors debug-agent.runtime-toggle / debug-agent.enabled-file) ----
    /** null = not set by agent args or -D; the env var is consulted last. */
    private Boolean runtimeToggle;
    /** null = not set by agent args or -D; the env var is consulted last. "" = no file polling. */
    private String enabledFile;

    // ---- Read-only-by-default gate (mirrors debug-agent.allow-mutating-tools / endpoint-allowed-hosts) ----
    /** null = not set by agent args or -D; the env var is consulted last. */
    private Boolean allowMutatingTools;
    /** null = not set by agent args or -D; the env var is consulted last. */
    private String endpointAllowedHosts;
    /** null = not set by agent args or -D; the env var is consulted last. */
    private String trustedProxies;

    /**
     * Parse agent args string (key=value pairs separated by commas).
     * Also falls back to -D system properties and env vars.
     */
    public static AgentConfig parse(String agentArgs) {
        AgentConfig config = new AgentConfig();

        // 1. Parse agent args: key=value,key=value
        if (agentArgs != null && !agentArgs.isBlank()) {
            for (String pair : agentArgs.split(",")) {
                String[] kv = pair.split("=", 2);
                if (kv.length == 2) {
                    String key = kv[0].trim().toLowerCase();
                    String value = kv[1].trim();
                    config.applyArg(key, value);
                }
            }
        }

        // 2. System properties override / supplement (only if not already set by agent args)
        config.loadFromSystemProperties();

        // 3. Environment variables as final fallback
        config.loadFromEnv();

        return config;
    }

    private void applyArg(String key, String value) {
        switch (key) {
            case "enabled" -> enabled = parseBool(value, enabled);
            case "port" -> port = parseInt(value, port);
            case "host", "bind", "bind-address" -> host = value;
            case "base-url", "baseurl", "base_url" -> baseUrl = value;
            case "api-key", "apikey", "api_key" -> apiKey = value;
            case "model" -> model = value;
            case "temperature" -> temperature = parseDouble(value, temperature);
            case "max-tokens", "maxtokens" -> maxTokens = parseInt(value, maxTokens);
            case "max-tools-per-request", "maxtoolsperrequest", "maxtools" -> maxToolsPerRequest = Math.max(0, parseInt(value, maxToolsPerRequest));
            case "max-tool-rounds", "maxtoolrounds" -> maxToolRounds = parseInt(value, maxToolRounds);
            case "timeout-seconds", "timeout" -> timeoutSeconds = parseInt(value, timeoutSeconds);
            case "context-window-tokens", "contextwindow" -> contextWindowTokens = parseInt(value, contextWindowTokens);
            // Hardening: "api-key" above stays the LLM key; the agent's own endpoints use "agent-api-key".
            case "agent-api-key", "agentkey", "debug-api-key", "auth-key" -> agentApiKey = value;
            case "cors-origin", "corsorigin" -> corsOrigin = value;
            case "max-sessions", "maxsessions" -> maxSessions = parseInt(value, maxSessions);
            case "session-ttl-seconds", "sessionttl" -> sessionTtlSeconds = parseInt(value, sessionTtlSeconds);
            case "max-history", "maxhistory" -> maxHistory = parseInt(value, maxHistory);
            case "max-body-bytes", "maxbodybytes" -> maxBodyBytes = parseInt(value, maxBodyBytes);
            case "rate-limit", "ratelimit", "rate-limit-per-minute" -> rateLimitPerMinute = parseInt(value, rateLimitPerMinute);
            case "metrics-interval-seconds", "metricsinterval", "metricsintervalseconds" -> metricsIntervalSeconds = parseInt(value, metricsIntervalSeconds);
            case "tool-timeout-seconds", "tooltimeoutseconds", "tool-timeout" -> {
                int parsed = parseInt(value, -1);
                if (parsed > 0) toolTimeoutSeconds = parsed;
            }
            case "tool-result-max-chars", "toolresultmaxchars" -> toolResultMaxChars = parseMaxChars(value);
            case "allow-mutating-tools", "allowmutatingtools" -> allowMutatingTools = parseBool(value, false);
            case "endpoint-allowed-hosts", "endpointallowedhosts" -> endpointAllowedHosts = value;
            case "trusted-proxies", "trustedproxies" -> trustedProxies = value;
            case "runtime-toggle", "runtimetoggle" -> runtimeToggle = parseBool(value, false);
            case "enabled-file", "enabledfile" -> enabledFile = value;
        }
    }

    private void loadFromSystemProperties() {
        port = getIntProp("debug-agent.port", port);
        host = getStrProp("debug-agent.host", host);
        baseUrl = getStrProp("debug-agent.llm.base-url",
                getStrProp("debug-agent.llm.baseurl", baseUrl));
        apiKey = getStrProp("debug-agent.llm.api-key",
                getStrProp("debug-agent.llm.apikey", apiKey));
        model = getStrProp("debug-agent.llm.model", model);
        temperature = getDoubleProp("debug-agent.llm.temperature", temperature);
        maxTokens = getIntProp("debug-agent.llm.max-tokens", maxTokens);
        maxToolsPerRequest = Math.max(0, getIntProp("debug-agent.llm.max-tools-per-request", maxToolsPerRequest));
        maxToolRounds = getIntProp("debug-agent.llm.max-tool-rounds", maxToolRounds);
        timeoutSeconds = getIntProp("debug-agent.llm.timeout-seconds", timeoutSeconds);
        contextWindowTokens = getIntProp("debug-agent.llm.context-window-tokens", contextWindowTokens);
        enabled = getBoolProp("debug-agent.enabled", enabled);
        agentApiKey = getStrProp("debug-agent.api-key", agentApiKey);
        corsOrigin = getStrProp("debug-agent.cors-origin", corsOrigin);
        maxSessions = getIntProp("debug-agent.max-sessions", maxSessions);
        sessionTtlSeconds = getIntProp("debug-agent.session-ttl-seconds", sessionTtlSeconds);
        maxHistory = getIntProp("debug-agent.max-history", maxHistory);
        maxBodyBytes = getIntProp("debug-agent.max-body-bytes", maxBodyBytes);
        rateLimitPerMinute = getIntProp("debug-agent.rate-limit-per-minute", rateLimitPerMinute);
        metricsIntervalSeconds = getIntProp("debug-agent.metrics-interval-seconds", metricsIntervalSeconds);
        if (toolTimeoutSeconds == null) {
            int propToolTimeout = getIntProp("debug-agent.tool-timeout-seconds", -1);
            if (propToolTimeout > 0) toolTimeoutSeconds = propToolTimeout;
        }
        if (toolResultMaxChars == null) {
            toolResultMaxChars = parseMaxChars(System.getProperty("debug-agent.tool-result-max-chars"));
        }
        // Agent args win: -D only fills what the args did not set. An unparsable value keeps the
        // safe default (off).
        if (allowMutatingTools == null) {
            String flag = System.getProperty("debug-agent.allow-mutating-tools");
            allowMutatingTools = flag != null && !flag.isBlank() ? parseBool(flag, false) : null;
        }
        if (endpointAllowedHosts == null) {
            endpointAllowedHosts = getStrProp("debug-agent.endpoint-allowed-hosts", null);
        }
        if (trustedProxies == null) {
            trustedProxies = getStrProp("debug-agent.trusted-proxies", null);
        }
        if (runtimeToggle == null) {
            String flag = System.getProperty("debug-agent.runtime-toggle");
            runtimeToggle = flag != null && !flag.isBlank() ? parseBool(flag, false) : null;
        }
        if (enabledFile == null) {
            enabledFile = getStrProp("debug-agent.enabled-file", null);
        }
    }

    private void loadFromEnv() {
        if (apiKey.isEmpty()) {
            apiKey = getEnv("LLM_API_KEY", getEnv("OPENAI_API_KEY", ""));
        }
        if (baseUrl.equals("https://api.openai.com/v1")) {
            String envBaseUrl = getEnv("LLM_BASE_URL", "");
            if (!envBaseUrl.isEmpty()) baseUrl = envBaseUrl;
        }
        if (model.equals("gpt-4o")) {
            String envModel = getEnv("LLM_MODEL", "");
            if (!envModel.isEmpty()) model = envModel;
        }
        int envTimeout = getEnvInt("LLM_TIMEOUT_SECONDS", timeoutSeconds, 120);
        if (envTimeout > 0) timeoutSeconds = envTimeout;
        maxToolsPerRequest = getEnvInt("LLM_MAX_TOOLS_PER_REQUEST", maxToolsPerRequest, 0);

        // Production hardening: env vars fill in whatever is still at its default.
        enabled = getEnvBool("DEBUG_AGENT_ENABLED", enabled, true);
        if (agentApiKey.isEmpty()) {
            agentApiKey = getEnv("DEBUG_AGENT_API_KEY", "");
        }
        if (corsOrigin.equals("*")) {
            corsOrigin = getEnv("DEBUG_AGENT_CORS_ORIGIN", "*");
        }
        maxSessions = getEnvInt("DEBUG_AGENT_MAX_SESSIONS", maxSessions, DEFAULT_MAX_SESSIONS);
        sessionTtlSeconds = getEnvInt("DEBUG_AGENT_SESSION_TTL_SECONDS", sessionTtlSeconds, DEFAULT_SESSION_TTL_SECONDS);
        maxHistory = getEnvInt("DEBUG_AGENT_MAX_HISTORY", maxHistory, DEFAULT_MAX_HISTORY);
        maxBodyBytes = getEnvInt("DEBUG_AGENT_MAX_BODY_BYTES", maxBodyBytes, DEFAULT_MAX_BODY_BYTES);
        rateLimitPerMinute = getEnvInt("DEBUG_AGENT_RATE_LIMIT", rateLimitPerMinute, DEFAULT_RATE_LIMIT_PER_MINUTE);
        metricsIntervalSeconds = getEnvInt("DEBUG_AGENT_METRICS_INTERVAL_SECONDS", metricsIntervalSeconds, DEFAULT_METRICS_INTERVAL_SECONDS);
        if (toolTimeoutSeconds == null) {
            int envToolTimeout = getEnvInt("DEBUG_AGENT_TOOL_TIMEOUT_SECONDS", DEFAULT_TOOL_TIMEOUT_SECONDS, DEFAULT_TOOL_TIMEOUT_SECONDS);
            if (envToolTimeout > 0) toolTimeoutSeconds = envToolTimeout;
        }
        if (toolResultMaxChars == null) {
            toolResultMaxChars = parseMaxChars(getEnv("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", null));
        }
        port = getEnvInt("DEBUG_AGENT_PORT", port, port);
        if (host == null || host.isBlank()) {
            host = getEnv("DEBUG_AGENT_HOST", null);
        }
        // Env vars are the last resort; an unparsable value keeps the safe default (off).
        if (allowMutatingTools == null) {
            allowMutatingTools = getEnvBool("DEBUG_AGENT_ALLOW_MUTATING_TOOLS", false, false);
        }
        if (endpointAllowedHosts == null) {
            endpointAllowedHosts = getEnv("DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS", "");
        }
        if (trustedProxies == null) {
            trustedProxies = getEnv("DEBUG_AGENT_TRUSTED_PROXIES", "");
        }
        if (runtimeToggle == null) {
            runtimeToggle = getEnvBool("DEBUG_AGENT_RUNTIME_TOGGLE", false, false);
        }
        if (enabledFile == null) {
            enabledFile = getEnv("DEBUG_AGENT_ENABLED_FILE", "");
        }
    }

    // ==================== Getters ====================

    public int getPort() { return port; }
    /** Bind address of the agent's HTTP server, or null for all interfaces. */
    public String getHost() { return host; }
    public String getBaseUrl() { return baseUrl; }
    public String getApiKey() { return apiKey; }
    public String getModel() { return model; }
    public double getTemperature() { return temperature; }
    public int getMaxTokens() { return maxTokens; }
    public int getMaxToolsPerRequest() { return maxToolsPerRequest; }
    public int getMaxToolRounds() { return maxToolRounds; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public int getContextWindowTokens() { return contextWindowTokens; }

    // ---- Production hardening ----

    public boolean isEnabled() { return enabled; }

    /** Key required on the agent's own HTTP endpoints; empty = no auth. Never log it. */
    public String getAgentApiKey() { return agentApiKey; }
    public String getCorsOrigin() { return corsOrigin; }
    public int getMaxSessions() { return maxSessions; }
    public int getSessionTtlSeconds() { return sessionTtlSeconds; }
    public int getMaxHistory() { return maxHistory; }
    public int getMaxBodyBytes() { return maxBodyBytes; }
    public int getRateLimitPerMinute() { return rateLimitPerMinute; }

    /** Seconds between flight-recorder samples (raw configured value; 0 disables, the recorder normalises the rest). */
    public int getMetricsIntervalSeconds() { return metricsIntervalSeconds; }

    /** Per-tool execution timeout backstop in seconds (default 30). */
    public int getToolTimeoutSeconds() { return toolTimeoutSeconds != null ? toolTimeoutSeconds : DEFAULT_TOOL_TIMEOUT_SECONDS; }

    /**
     * Budget in characters for one serialized tool result (M6). An integer is clamped to
     * 1000..100000; anything else (unset, empty, non-integer) leaves this unset so the next source
     * applies, and the default is 12000.
     */
    public int getToolResultMaxChars() { return toolResultMaxChars != null ? toolResultMaxChars : DEFAULT_TOOL_RESULT_MAX_CHARS; }

    /**
     * Parses a budget the way the M6 rule defines it: an integer is exactly an optional sign and
     * ASCII digits, taken as written (not trimmed); anything else returns null so the next source
     * applies, and the default is 12000.
     */
    static Integer parseMaxChars(String raw) {
        if (raw == null || !raw.matches("[+-]?[0-9]+")) {
            return null;
        }
        java.math.BigInteger value = new java.math.BigInteger(raw);
        if (value.compareTo(java.math.BigInteger.valueOf(MIN_TOOL_RESULT_MAX_CHARS)) < 0) {
            return MIN_TOOL_RESULT_MAX_CHARS;
        }
        if (value.compareTo(java.math.BigInteger.valueOf(MAX_TOOL_RESULT_MAX_CHARS)) > 0) {
            return MAX_TOOL_RESULT_MAX_CHARS;
        }
        return value.intValue();
    }

    // ---- Read-only-by-default gate ----

    /** Off by default: mutating tools are hidden from the LLM and refused with a {@code disabled} error. */
    public boolean isAllowMutatingTools() { return Boolean.TRUE.equals(allowMutatingTools); }

    /**
     * Extra hostnames {@code compare_endpoints} may call besides loopback, separated by commas
     * (or semicolons) as configured; "" = loopback only. Agent args are comma-tokenised, so use
     * {@code endpoint-allowed-hosts=a;b} there (or the -D / env form for a comma list).
     */
    public String getEndpointAllowedHosts() { return endpointAllowedHosts == null ? "" : endpointAllowedHosts; }

    /**
     * Extra trusted proxy IPs or CIDRs for {@code X-Forwarded-For}, comma- or semicolon-separated;
     * "" = loopback and private ranges only.
     */
    public String getTrustedProxies() { return trustedProxies == null ? "" : trustedProxies; }

    // ---- Runtime switch ----

    /** Opt in to switching the agent on and off while it runs (off by default: the switch is inert). */
    public boolean isRuntimeToggle() { return Boolean.TRUE.equals(runtimeToggle); }

    /**
     * Switch file polled once a second while the runtime switch is opted into; its content (true/false)
     * is the agent's on/off state. "" = none. As a javaagent agent arg: {@code enabled-file=/etc/myapp/on}.
     */
    public String getEnabledFile() { return enabledFile == null ? "" : enabledFile; }

    public boolean isLlmConfigured() {
        return apiKey != null && !apiKey.isBlank() && !apiKey.equals("your-api-key-here");
    }

    // ==================== Helpers ====================

    private static String getStrProp(String key, String def) {
        String val = System.getProperty(key);
        return val != null && !val.isBlank() ? val : def;
    }

    private static int getIntProp(String key, int def) {
        String val = System.getProperty(key);
        return val != null && !val.isBlank() ? parseInt(val, def) : def;
    }

    private static double getDoubleProp(String key, double def) {
        String val = System.getProperty(key);
        return val != null && !val.isBlank() ? parseDouble(val, def) : def;
    }

    private static boolean getBoolProp(String key, boolean def) {
        String val = System.getProperty(key);
        return val != null && !val.isBlank() ? parseBool(val, def) : def;
    }

    private static String getEnv(String key, String def) {
        String val = System.getenv(key);
        return val != null && !val.isBlank() ? val : def;
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static double parseDouble(String s, double def) {
        try { return Double.parseDouble(s); } catch (Exception e) { return def; }
    }

    /** Mirrors the reference config: an unparsable or negative value keeps the default. */
    private static int getEnvInt(String key, int current, int def) {
        String val = System.getenv(key);
        if (val == null || val.isBlank() || current != def) {
            return current;
        }
        try {
            int parsed = Integer.parseInt(val.trim());
            return parsed < 0 ? def : parsed;
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean getEnvBool(String key, boolean current, boolean def) {
        String val = System.getenv(key);
        if (val == null || val.isBlank() || current != def) {
            return current;
        }
        return parseBool(val, def);
    }

    private static boolean parseBool(String s, boolean def) {
        String v = s.trim();
        if (v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("t")) return true;
        if (v.equalsIgnoreCase("false") || v.equals("0") || v.equalsIgnoreCase("f")) return false;
        return def;
    }
}
