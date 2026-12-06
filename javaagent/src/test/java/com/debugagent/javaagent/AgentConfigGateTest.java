package com.debugagent.javaagent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent args / system properties mapping of the read-only-by-default gate (javaagent mode), in
 * the documented priority agent args > -D > env (env itself cannot be set from a unit test).
 */
class AgentConfigGateTest {

    @AfterEach
    void clearSystemProperties() {
        for (String key : new String[]{"debug-agent.allow-mutating-tools", "debug-agent.endpoint-allowed-hosts"}) {
            System.clearProperty(key);
        }
    }

    @Test
    void gateIsOffAndTheAllowlistEmptyByDefault() {
        AgentConfig config = AgentConfig.parse("");
        assertFalse(config.isAllowMutatingTools(), "mutating tools must be off unless opted in");
        assertEquals("", config.getEndpointAllowedHosts());
    }

    @Test
    void agentArgsMapTheFlagAndTheAllowlist() {
        // Agent args are comma-tokenised (key=value,key=value), so a host list uses ';' there.
        AgentConfig config = AgentConfig.parse(
                "allow-mutating-tools=true,endpoint-allowed-hosts=staging.example.com; 10.0.0.5,port=9900");
        assertTrue(config.isAllowMutatingTools());
        assertEquals("staging.example.com; 10.0.0.5", config.getEndpointAllowedHosts());
        assertEquals(9900, config.getPort(), "the following pair must still be parsed");
    }

    @Test
    void systemPropertiesMapTheFlagAndTheAllowlist() {
        System.setProperty("debug-agent.allow-mutating-tools", "true");
        System.setProperty("debug-agent.endpoint-allowed-hosts", "canary.example.com,10.0.0.5");
        AgentConfig config = AgentConfig.parse("");
        assertTrue(config.isAllowMutatingTools());
        assertEquals("canary.example.com,10.0.0.5", config.getEndpointAllowedHosts());
    }

    @Test
    void agentArgsWinOverSystemProperties() {
        System.setProperty("debug-agent.allow-mutating-tools", "true");
        System.setProperty("debug-agent.endpoint-allowed-hosts", "from-property.example.com");
        AgentConfig off = AgentConfig.parse("allow-mutating-tools=false,endpoint-allowed-hosts=from-arg.example.com");
        assertFalse(off.isAllowMutatingTools(), "an explicit agent arg must beat the system property");
        assertEquals("from-arg.example.com", off.getEndpointAllowedHosts());

        System.setProperty("debug-agent.allow-mutating-tools", "false");
        assertTrue(AgentConfig.parse("allow-mutating-tools=true").isAllowMutatingTools());

        // An explicitly empty agent arg closes the allowlist even if -D names hosts.
        assertEquals("", AgentConfig.parse("endpoint-allowed-hosts=").getEndpointAllowedHosts());
    }

    @Test
    void systemPropertiesFillWhatTheArgsLeftUnset() {
        System.setProperty("debug-agent.allow-mutating-tools", "true");
        assertTrue(AgentConfig.parse("port=9901").isAllowMutatingTools());
    }

    @Test
    void unparsableValuesKeepTheSafeDefault() {
        assertFalse(AgentConfig.parse("allow-mutating-tools=maybe").isAllowMutatingTools());
        System.setProperty("debug-agent.allow-mutating-tools", "maybe");
        assertFalse(AgentConfig.parse("").isAllowMutatingTools());
        assertEquals("", AgentConfig.parse("endpoint-allowed-hosts=,,").getEndpointAllowedHosts());
    }
}
