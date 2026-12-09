package com.debugagent.javaagent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent args / system properties mapping of the runtime switch (javaagent mode), in the documented
 * priority agent args > -D > env (env itself cannot be set from a unit test).
 */
class AgentConfigRuntimeToggleTest {

    @AfterEach
    void clearSystemProperties() {
        for (String key : new String[]{"debug-agent.runtime-toggle", "debug-agent.enabled-file"}) {
            System.clearProperty(key);
        }
    }

    @Test
    void theSwitchIsInertAndNoFileIsPolledByDefault() {
        AgentConfig config = AgentConfig.parse("port=9900");
        assertFalse(config.isRuntimeToggle(), "the runtime switch must be off unless opted in");
        assertEquals("", config.getEnabledFile());
    }

    @Test
    void agentArgsMapTheToggleAndTheFile() {
        AgentConfig config = AgentConfig.parse("runtime-toggle=true,enabled-file=/etc/myapp/debug-agent.enabled,port=9900");
        assertTrue(config.isRuntimeToggle());
        assertEquals("/etc/myapp/debug-agent.enabled", config.getEnabledFile());
        assertEquals(9900, config.getPort(), "the following pair must still be parsed");
    }

    @Test
    void systemPropertiesMapTheToggleAndTheFile() {
        System.setProperty("debug-agent.runtime-toggle", "true");
        System.setProperty("debug-agent.enabled-file", "/from/property");
        AgentConfig config = AgentConfig.parse("");
        assertTrue(config.isRuntimeToggle());
        assertEquals("/from/property", config.getEnabledFile());
    }

    @Test
    void agentArgsWinOverSystemProperties() {
        System.setProperty("debug-agent.runtime-toggle", "true");
        System.setProperty("debug-agent.enabled-file", "/from/property");
        AgentConfig off = AgentConfig.parse("runtime-toggle=false,enabled-file=");
        assertFalse(off.isRuntimeToggle(), "an explicit agent arg must beat the system property");
        assertEquals("", off.getEnabledFile(), "an explicitly empty agent arg means: no file polling");

        System.setProperty("debug-agent.runtime-toggle", "false");
        assertTrue(AgentConfig.parse("runtime-toggle=true").isRuntimeToggle());
    }

    @Test
    void systemPropertiesFillWhatTheArgsLeftUnset() {
        System.setProperty("debug-agent.runtime-toggle", "true");
        assertTrue(AgentConfig.parse("port=9901").isRuntimeToggle());
    }

    @Test
    void unparsableValuesKeepTheSwitchOff() {
        assertFalse(AgentConfig.parse("runtime-toggle=maybe").isRuntimeToggle());
        System.setProperty("debug-agent.runtime-toggle", "maybe");
        assertFalse(AgentConfig.parse("").isRuntimeToggle());
        assertEquals("", AgentConfig.parse("enabled-file=,,").getEnabledFile());
    }

    @Test
    void premainKeepsTheHardOffWithoutTheToggleAndStartsGatedWithIt() {
        assertTrue(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("enabled=false")));
        assertFalse(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("")));
        assertTrue(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("enabled=0")));
        assertFalse(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("enabled=false,runtime-toggle=true")));
        assertFalse(JavaAgentBootstrap.isDisabledByConfiguration(
                AgentConfig.parse("enabled=false,runtime-toggle=true,enabled-file=/etc/myapp/on")));
    }
}
