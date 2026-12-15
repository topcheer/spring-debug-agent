package com.debugagent.javaagent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentConfigTest {

    @AfterEach
    void clearSystemProperties() {
        for (String key : new String[]{
                "debug-agent.enabled", "debug-agent.api-key", "debug-agent.cors-origin",
                "debug-agent.max-sessions", "debug-agent.session-ttl-seconds", "debug-agent.max-history",
                "debug-agent.max-body-bytes", "debug-agent.rate-limit-per-minute", "debug-agent.host"}) {
            System.clearProperty(key);
        }
    }

    @Test
    void maxToolsPerRequestComesFromTheAgentArgsThePropertyOrStaysUnlimited() {
        assertEquals(0, AgentConfig.parse("").getMaxToolsPerRequest(), "default: no limit");
        assertEquals(120, AgentConfig.parse("max-tools-per-request=120").getMaxToolsPerRequest());
        assertEquals(7, AgentConfig.parse("maxtools=7").getMaxToolsPerRequest(), "the short alias");
        assertEquals(0, AgentConfig.parse("max-tools-per-request=-3").getMaxToolsPerRequest(), "negative means no limit");
        System.setProperty("debug-agent.llm.max-tools-per-request", "12");
        try {
            assertEquals(12, AgentConfig.parse("").getMaxToolsPerRequest(), "the system property");
            assertEquals(12, AgentConfig.parse("max-tools-per-request=5").getMaxToolsPerRequest(),
                    "the system property wins over the agent arg, as for every other setting (max-tokens, ...)");
        } finally {
            System.clearProperty("debug-agent.llm.max-tools-per-request");
        }
        // LLM_MAX_TOOLS_PER_REQUEST is read the same way as LLM_TIMEOUT_SECONDS; System.getenv cannot be set
        // from inside the JVM, so that path is covered by the real run in the M10 report, not here.
    }

    @Test
    void hardeningDefaultsMatchTheEmbeddedMode() {
        AgentConfig config = AgentConfig.parse("");
        assertTrue(config.isEnabled());
        assertEquals("", config.getAgentApiKey());
        assertEquals("*", config.getCorsOrigin());
        assertEquals(200, config.getMaxSessions());
        assertEquals(3600, config.getSessionTtlSeconds());
        assertEquals(100, config.getMaxHistory());
        assertEquals(1048576, config.getMaxBodyBytes());
        assertEquals(60, config.getRateLimitPerMinute());
    }

    @Test
    void agentArgsConfigureHardeningWithoutConfusingTheLlmKey() {
        AgentConfig config = AgentConfig.parse(
                "api-key=llm-key,agent-api-key=auth-key,cors-origin=https://ops.example.com,"
                        + "max-sessions=5,session-ttl-seconds=30,max-history=12,max-body-bytes=2048,rate-limit=3");
        assertEquals("llm-key", config.getApiKey());            // LLM provider key
        assertEquals("auth-key", config.getAgentApiKey());      // protects the agent's own endpoints
        assertEquals("https://ops.example.com", config.getCorsOrigin());
        assertEquals(5, config.getMaxSessions());
        assertEquals(30, config.getSessionTtlSeconds());
        assertEquals(12, config.getMaxHistory());
        assertEquals(2048, config.getMaxBodyBytes());
        assertEquals(3, config.getRateLimitPerMinute());
    }

    @Test
    void systemPropertiesConfigureHardening() {
        System.setProperty("debug-agent.api-key", "prop-key");
        System.setProperty("debug-agent.cors-origin", "https://props.example.com");
        System.setProperty("debug-agent.max-sessions", "9");
        System.setProperty("debug-agent.session-ttl-seconds", "0");
        System.setProperty("debug-agent.max-history", "0");
        System.setProperty("debug-agent.max-body-bytes", "4096");
        System.setProperty("debug-agent.rate-limit-per-minute", "2");
        System.setProperty("debug-agent.enabled", "false");

        AgentConfig config = AgentConfig.parse("");
        assertFalse(config.isEnabled());
        assertEquals("prop-key", config.getAgentApiKey());
        assertEquals("https://props.example.com", config.getCorsOrigin());
        assertEquals(9, config.getMaxSessions());
        assertEquals(0, config.getSessionTtlSeconds());
        assertEquals(0, config.getMaxHistory());
        assertEquals(4096, config.getMaxBodyBytes());
        assertEquals(2, config.getRateLimitPerMinute());
    }

    @Test
    void unparsableAgentArgsKeepDefaults() {
        AgentConfig config = AgentConfig.parse("max-sessions=lots,rate-limit=-4,enabled=maybe");
        assertEquals(200, config.getMaxSessions());
        // A negative limit disables rate limiting (same as 0); an unparsable bool keeps the default.
        assertEquals(-4, config.getRateLimitPerMinute());
        assertTrue(config.isEnabled());
    }


    @Test
    void bindHostIsOptIn() {
        // No host = all interfaces: the existing behaviour that container port
        // mappings rely on. loopback is an explicit choice.
        assertNull(AgentConfig.parse("").getHost());
        assertEquals("127.0.0.1", AgentConfig.parse("host=127.0.0.1").getHost());
        assertEquals("0.0.0.0", AgentConfig.parse("bind=0.0.0.0").getHost());

        System.setProperty("debug-agent.host", "127.0.0.1");
        try {
            assertEquals("127.0.0.1", AgentConfig.parse("").getHost());
        } finally {
            System.clearProperty("debug-agent.host");
        }
    }

    @Test
    void trustedProxiesSupportsAgentArgsAndSystemProperty() {
        assertEquals("", AgentConfig.parse("").getTrustedProxies());
        assertEquals("203.0.113.10;198.51.100.0/24",
                AgentConfig.parse("trusted-proxies=203.0.113.10;198.51.100.0/24").getTrustedProxies());

        System.setProperty("debug-agent.trusted-proxies", "203.0.113.20, 2001:db8::/32");
        try {
            assertEquals("203.0.113.20, 2001:db8::/32", AgentConfig.parse("").getTrustedProxies());
            // Agent args beat -D system properties
            assertEquals("203.0.113.10", AgentConfig.parse("trusted-proxies=203.0.113.10").getTrustedProxies());
        } finally {
            System.clearProperty("debug-agent.trusted-proxies");
        }
    }

    @Test
    void toolTimeoutSecondsSupportsAgentArgsAndSystemProperty() {
        assertEquals(30, AgentConfig.parse("").getToolTimeoutSeconds());
        assertEquals(45, AgentConfig.parse("tool-timeout-seconds=45").getToolTimeoutSeconds());
        assertEquals(30, AgentConfig.parse("tool-timeout-seconds=0").getToolTimeoutSeconds());

        System.setProperty("debug-agent.tool-timeout-seconds", "15");
        try {
            assertEquals(15, AgentConfig.parse("").getToolTimeoutSeconds());
            assertEquals(25, AgentConfig.parse("tool-timeout-seconds=25").getToolTimeoutSeconds());
        } finally {
            System.clearProperty("debug-agent.tool-timeout-seconds");
        }
    }

    @Test
    void toolResultMaxCharsSupportsAgentArgsAndSystemPropertyWithM6Parsing() {
        assertEquals(12000, AgentConfig.parse("").getToolResultMaxChars(), "unset -> 12000");
        assertEquals(2500, AgentConfig.parse("tool-result-max-chars=2500").getToolResultMaxChars());
        assertEquals(1000, AgentConfig.parse("tool-result-max-chars=100").getToolResultMaxChars(), "below 1000 clamps up");
        assertEquals(1000, AgentConfig.parse("tool-result-max-chars=0").getToolResultMaxChars(), "0 clamps up to 1000");
        assertEquals(1000, AgentConfig.parse("tool-result-max-chars=-5").getToolResultMaxChars(), "negative clamps up");
        assertEquals(100000, AgentConfig.parse("tool-result-max-chars=999999").getToolResultMaxChars(), "above 100000 clamps down");
        assertEquals(12000, AgentConfig.parse("tool-result-max-chars=abc").getToolResultMaxChars(), "not an integer -> 12000");
        assertEquals(12000, AgentConfig.parse("tool-result-max-chars=1500.7").getToolResultMaxChars(), "a float is not an integer -> 12000");
        assertEquals(12000, AgentConfig.parse("tool-result-max-chars=1_000").getToolResultMaxChars(), "digit separators are not integers -> 12000");
        assertEquals(12000, AgentConfig.parse("tool-result-max-chars=1e3").getToolResultMaxChars(), "exponent notation is not an integer -> 12000");
        assertEquals(12000, AgentConfig.parse("tool-result-max-chars=１２３").getToolResultMaxChars(), "non-ASCII digits are not integers -> 12000");
        assertEquals(1000, AgentConfig.parse("tool-result-max-chars=+500").getToolResultMaxChars(), "a leading plus is the integer 500 (clamped)");
        assertEquals(1000, AgentConfig.parse("tool-result-max-chars=0500").getToolResultMaxChars(), "leading zeros are the integer 500 (clamped)");

        System.setProperty("debug-agent.tool-result-max-chars", "3000");
        try {
            assertEquals(3000, AgentConfig.parse("").getToolResultMaxChars());
            // Agent args beat -D system properties
            assertEquals(2500, AgentConfig.parse("tool-result-max-chars=2500").getToolResultMaxChars());
            // An invalid agent arg does not hide a valid -D value
            assertEquals(3000, AgentConfig.parse("tool-result-max-chars=abc").getToolResultMaxChars());
        } finally {
            System.clearProperty("debug-agent.tool-result-max-chars");
        }

        assertEquals(100000, AgentConfig.parse("tool-result-max-chars=99999999999").getToolResultMaxChars(),
                "an oversized integer clamps rather than failing");
    }
}
