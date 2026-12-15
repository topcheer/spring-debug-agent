package com.debugagent.autoconfigure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DebugAgentPropertiesTest {

    private Function<String, String> savedEnv;

    @BeforeEach
    void saveEnvReader() {
        savedEnv = DebugAgentProperties.envReader;
    }

    @AfterEach
    void restoreEnvReader() {
        DebugAgentProperties.envReader = savedEnv;
    }

    private static void env(Map<String, String> values) {
        DebugAgentProperties.envReader = values::get;
    }

    /** Binds flat property keys (e.g. debug-agent.max-sessions) the way Spring Boot would. */
    private static DebugAgentProperties bind(Map<String, String> properties) {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("test", new HashMap<String, Object>(properties)));
        return new Binder(ConfigurationPropertySources.from(sources))
                .bind("debug-agent", DebugAgentProperties.class)
                .get();
    }

    @Test
    void defaultsWhenNothingConfigured() {
        env(Map.of());
        DebugAgentProperties props = new DebugAgentProperties();
        assertTrue(props.isEnabled());
        assertEquals("", props.getApiKey());
        assertEquals("*", props.getCorsOrigin());
        assertEquals(200, props.getMaxSessions());
        assertEquals(3600, props.getSessionTtlSeconds());
        assertEquals(100, props.getMaxHistoryMessages());
        assertEquals(1048576, props.getMaxBodyBytes());
        assertEquals(60, props.getRateLimitPerMinute());
        assertEquals(10, props.getMetricsIntervalSeconds());
    }

    @Test
    void environmentVariablesFillUnsetProperties() {
        Map<String, String> envVars = new HashMap<>();
        envVars.put("DEBUG_AGENT_API_KEY", "env-key");
        envVars.put("DEBUG_AGENT_CORS_ORIGIN", "https://env.example.com");
        envVars.put("DEBUG_AGENT_MAX_SESSIONS", "150");
        envVars.put("DEBUG_AGENT_SESSION_TTL_SECONDS", "30");
        envVars.put("DEBUG_AGENT_MAX_HISTORY", "12");
        envVars.put("DEBUG_AGENT_MAX_BODY_BYTES", "2048");
        envVars.put("DEBUG_AGENT_RATE_LIMIT", "5");
        envVars.put("DEBUG_AGENT_ENABLED", "false");
        env(envVars);

        DebugAgentProperties props = new DebugAgentProperties();
        assertFalse(props.isEnabled());
        assertEquals("env-key", props.getApiKey());
        assertEquals("https://env.example.com", props.getCorsOrigin());
        assertEquals(150, props.getMaxSessions());
        assertEquals(30, props.getSessionTtlSeconds());
        assertEquals(12, props.getMaxHistoryMessages());
        assertEquals(2048, props.getMaxBodyBytes());
        assertEquals(5, props.getRateLimitPerMinute());
    }

    @Test
    void explicitPropertiesBeatEnvironment() {
        env(Map.of(
                "DEBUG_AGENT_API_KEY", "env-key",
                "DEBUG_AGENT_MAX_SESSIONS", "150",
                "DEBUG_AGENT_RATE_LIMIT", "5"));

        DebugAgentProperties props = bind(Map.of(
                "debug-agent.api-key", "prop-key",
                "debug-agent.max-sessions", "7",
                "debug-agent.rate-limit-per-minute", "0"));

        assertEquals("prop-key", props.getApiKey());
        assertEquals(7, props.getMaxSessions());
        assertEquals(0, props.getRateLimitPerMinute());
    }

    @Test
    void invalidOrNegativeEnvironmentValuesFallBackToDefaults() {
        env(Map.of(
                "DEBUG_AGENT_MAX_SESSIONS", "not-a-number",
                "DEBUG_AGENT_RATE_LIMIT", "-3",
                "DEBUG_AGENT_CORS_ORIGIN", "   "));
        DebugAgentProperties props = new DebugAgentProperties();
        assertEquals(200, props.getMaxSessions());
        assertEquals(60, props.getRateLimitPerMinute());
        assertEquals("*", props.getCorsOrigin());
    }

    @Test
    void emptyApiKeyPropertyMeansNoAuthEvenIfEnvIsSet() {
        env(Map.of("DEBUG_AGENT_API_KEY", "env-key"));
        DebugAgentProperties props = bind(Map.of("debug-agent.api-key", ""));
        assertEquals("", props.getApiKey());
    }

    /** The auto-configuration loads when debug-agent.enabled is true (or the runtime toggle is on); prove the env fallback resolves. */
    @Test
    void enabledIsReadableFromEnvironmentVariableBySpring() {
        SystemEnvironmentPropertySource source = new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of("DEBUG_AGENT_ENABLED", "false"));
        assertEquals("false", source.getProperty("debug-agent.enabled"));

        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(source);
        DebugAgentProperties props = new Binder(ConfigurationPropertySources.from(sources))
                .bind("debug-agent", DebugAgentProperties.class).get();
        assertFalse(props.isEnabled());
    }

    @Test
    void zeroIsAnExplicitValueNotADefault() {
        env(Map.of("DEBUG_AGENT_MAX_SESSIONS", "150"));
        DebugAgentProperties props = bind(Map.of(
                "debug-agent.max-sessions", "0",
                "debug-agent.session-ttl-seconds", "0",
                "debug-agent.max-history-messages", "0",
                "debug-agent.max-body-bytes", "0",
                "debug-agent.rate-limit-per-minute", "0"));
        assertEquals(0, props.getMaxSessions());
        assertEquals(0, props.getSessionTtlSeconds());
        assertEquals(0, props.getMaxHistoryMessages());
        assertEquals(0, props.getMaxBodyBytes());
        assertEquals(0, props.getRateLimitPerMinute());
    }

    // ==================== Flight recorder: property -> DEBUG_AGENT_METRICS_INTERVAL_SECONDS -> default ====================

    @Test
    void metricsIntervalResolvesPropertyThenEnvironmentThenDefault() {
        env(Map.of());
        assertEquals(10, new DebugAgentProperties().getMetricsIntervalSeconds(), "default cadence is 10 s");

        env(Map.of("DEBUG_AGENT_METRICS_INTERVAL_SECONDS", "5"));
        assertEquals(5, new DebugAgentProperties().getMetricsIntervalSeconds());

        env(Map.of("DEBUG_AGENT_METRICS_INTERVAL_SECONDS", "0"));
        assertEquals(0, new DebugAgentProperties().getMetricsIntervalSeconds(), "0 is an explicit disable, not a default");

        env(Map.of("DEBUG_AGENT_METRICS_INTERVAL_SECONDS", "soon"));
        assertEquals(10, new DebugAgentProperties().getMetricsIntervalSeconds(), "an unparsable value falls back");

        env(Map.of("DEBUG_AGENT_METRICS_INTERVAL_SECONDS", "5"));
        assertEquals(30, bind(Map.of("debug-agent.metrics-interval-seconds", "30")).getMetricsIntervalSeconds(),
                "the property wins over the env var");
        assertEquals(0, bind(Map.of("debug-agent.metrics-interval-seconds", "0")).getMetricsIntervalSeconds());
    }

    @Test
    void toStringNeverLeaksSecrets() {
        DebugAgentProperties props = new DebugAgentProperties();
        props.setApiKey("agent-secret");
        props.getLlm().setApiKey("llm-secret");
        String text = props.toString();
        assertFalse(text.contains("agent-secret"));
        assertFalse(text.contains("llm-secret"));
    }

    @Test
    void guardBuiltFromPropertiesUsesResolvedValues() throws Exception {
        env(Map.of("DEBUG_AGENT_API_KEY", "env-key", "DEBUG_AGENT_RATE_LIMIT", "3", "DEBUG_AGENT_MAX_BODY_BYTES", "99"));
        AgentRequestGuard guard = AgentRequestGuard.from(new DebugAgentProperties());

        assertTrue(guard.authEnabled());
        assertEquals(0, guard.corsHeaders().size()); // auth + wildcard origin -> same-origin only

        assertTrue(guard.tryAcquire("1.2.3.4"));
        assertTrue(guard.tryAcquire("1.2.3.4"));
        assertTrue(guard.tryAcquire("1.2.3.4"));
        assertFalse(guard.tryAcquire("1.2.3.4")); // 4th request in the window

        assertEquals("{}", guard.readBody(new java.io.ByteArrayInputStream("{}".getBytes()), 2));
        assertThrows(AgentRequestGuard.BodyTooLargeException.class,
                () -> guard.readBody(new java.io.ByteArrayInputStream(new byte[0]), 100));
    }

    // ==================== LLM settings: property -> LLM_* env -> default ====================
    // The README documents LLM_API_KEY / LLM_BASE_URL / LLM_MODEL for embedded mode;
    // they used to be ignored (only the YAML was read).

    @Test
    void llmDefaultsAreUnchangedWithoutPropertyAndEnvironment() {
        env(Map.of());
        DebugAgentProperties.Llm llm = new DebugAgentProperties.Llm();
        assertEquals("https://api.openai.com/v1", llm.getBaseUrl());
        assertEquals("", llm.getApiKey());
        assertEquals("gpt-4o", llm.getModel());
    }

    @Test
    void llmSettingsFallBackToTheDocumentedEnvironmentVariables() {
        env(Map.of("LLM_BASE_URL", "http://127.0.0.1:18080/v1", "LLM_API_KEY", "env-key", "LLM_MODEL", "env-model"));
        DebugAgentProperties.Llm llm = new DebugAgentProperties.Llm();
        assertEquals("http://127.0.0.1:18080/v1", llm.getBaseUrl());
        assertEquals("env-key", llm.getApiKey());
        assertEquals("env-model", llm.getModel());
    }

    @Test
    void llmPropertyWinsOverTheEnvironment() {
        env(Map.of("LLM_BASE_URL", "http://127.0.0.1:18080/v1", "LLM_MODEL", "env-model", "LLM_API_KEY", "env-key"));
        DebugAgentProperties props = bind(Map.of(
                "debug-agent.llm.base-url", "https://prop.example/v1",
                "debug-agent.llm.model", "prop-model",
                "debug-agent.llm.api-key", "prop-key"));
        assertEquals("https://prop.example/v1", props.getLlm().getBaseUrl());
        assertEquals("prop-model", props.getLlm().getModel());
        assertEquals("prop-key", props.getLlm().getApiKey());
    }

    @Test
    void unexpandedApiKeyPlaceholderIsTreatedAsUnset() {
        // application.yml ships `api-key: ${LLM_API_KEY}`. When the variable is not
        // defined Spring leaves the literal placeholder, which used to be sent as the key.
        env(Map.of());
        DebugAgentProperties.Llm llm = new DebugAgentProperties.Llm();
        llm.setApiKey("${LLM_API_KEY}");
        assertEquals("", llm.getApiKey());

        env(Map.of("LLM_API_KEY", "env-key"));
        assertEquals("env-key", llm.getApiKey());
    }

    @Test
    void llmTimeoutResolvesPropertyThenEnvironmentThenDefault() {
        env(Map.of());
        assertEquals(120, new DebugAgentProperties().getLlm().getTimeoutSeconds());

        env(Map.of("LLM_TIMEOUT_SECONDS", "45"));
        assertEquals(45, new DebugAgentProperties().getLlm().getTimeoutSeconds());

        env(Map.of("LLM_TIMEOUT_SECONDS", "0"));
        assertEquals(120, new DebugAgentProperties().getLlm().getTimeoutSeconds(), "non-positive env falls back to default");

        env(Map.of("LLM_TIMEOUT_SECONDS", "45"));
        assertEquals(15, bind(Map.of("debug-agent.llm.timeout-seconds", "15")).getLlm().getTimeoutSeconds(),
                "explicit property beats LLM_TIMEOUT_SECONDS");
    }

    @Test
    void toolTimeoutResolvesPropertyThenEnvironmentThenDefault() {
        env(Map.of());
        assertEquals(30, new DebugAgentProperties().getToolTimeoutSeconds());

        env(Map.of("DEBUG_AGENT_TOOL_TIMEOUT_SECONDS", "45"));
        assertEquals(45, new DebugAgentProperties().getToolTimeoutSeconds());

        env(Map.of("DEBUG_AGENT_TOOL_TIMEOUT_SECONDS", "0"));
        assertEquals(30, new DebugAgentProperties().getToolTimeoutSeconds(),
                "non-positive env falls back to default 30s");

        env(Map.of("DEBUG_AGENT_TOOL_TIMEOUT_SECONDS", "45"));
        assertEquals(12, bind(Map.of("debug-agent.tool-timeout-seconds", "12")).getToolTimeoutSeconds(),
                "explicit property beats DEBUG_AGENT_TOOL_TIMEOUT_SECONDS");
    }

    @Test
    void toolResultMaxCharsResolvesPropertyThenEnvironmentWithM6Parsing() {
        env(Map.of());
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "unset -> 12000");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", ""));
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "empty -> 12000");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "abc"));
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "not an integer -> 12000");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "1500.7"));
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "a float is not an integer -> 12000");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "1500"));
        assertEquals(1500, new DebugAgentProperties().getToolResultMaxChars());

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", " 500 "));
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "the environment value is not trimmed");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "1_000"));
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "digit separators are not integers");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "1e3"));
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "exponent notation is not an integer");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "１２３"));
        assertEquals(12000, new DebugAgentProperties().getToolResultMaxChars(), "non-ASCII digits are not integers");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "+500"));
        assertEquals(1000, new DebugAgentProperties().getToolResultMaxChars(), "a leading plus is the integer 500 (clamped)");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "0500"));
        assertEquals(1000, new DebugAgentProperties().getToolResultMaxChars(), "leading zeros are the integer 500 (clamped)");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "100"));
        assertEquals(1000, new DebugAgentProperties().getToolResultMaxChars(), "below 1000 clamps up");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "0"));
        assertEquals(1000, new DebugAgentProperties().getToolResultMaxChars(), "0 clamps up to 1000 (unlike the timeout)");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "-5"));
        assertEquals(1000, new DebugAgentProperties().getToolResultMaxChars(), "negative clamps up to 1000");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "999999"));
        assertEquals(100000, new DebugAgentProperties().getToolResultMaxChars(), "above 100000 clamps down");

        env(Map.of("DEBUG_AGENT_TOOL_RESULT_MAX_CHARS", "45"));
        assertEquals(2000, bind(Map.of("debug-agent.tool-result-max-chars", "2000")).getToolResultMaxChars(),
                "explicit property beats DEBUG_AGENT_TOOL_RESULT_MAX_CHARS");
        assertEquals(1000, bind(Map.of("debug-agent.tool-result-max-chars", "10")).getToolResultMaxChars(),
                "an explicit property is clamped too");
    }

    @Test
    void maxToolsPerRequestDefaultsToUnlimitedAndClampsNegativeValues() {
        DebugAgentProperties props = new DebugAgentProperties();
        assertEquals(0, props.getLlm().getMaxToolsPerRequest(), "0: every visible tool is offered");
        props.getLlm().setMaxToolsPerRequest(120);
        assertEquals(120, props.getLlm().getMaxToolsPerRequest());
        props.getLlm().setMaxToolsPerRequest(-1);
        assertEquals(0, props.getLlm().getMaxToolsPerRequest(), "a negative value means no limit");
    }
}
