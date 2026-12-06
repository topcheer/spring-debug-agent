package com.debugagent.autoconfigure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Property / env mapping of the read-only-by-default gate (embedded mode). */
class DebugAgentPropertiesGateTest {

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

    private static DebugAgentProperties bind(Map<String, String> properties) {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("test", new HashMap<String, Object>(properties)));
        return new Binder(ConfigurationPropertySources.from(sources))
                .bind("debug-agent", DebugAgentProperties.class)
                .get();
    }

    @Test
    void mutatingToolsAreOffByDefault() {
        env(Map.of());
        DebugAgentProperties props = new DebugAgentProperties();
        assertFalse(props.isAllowMutatingTools());
        assertEquals("", props.getEndpointAllowedHosts());
    }

    @Test
    void environmentVariablesFillUnsetProperties() {
        env(Map.of(
                "DEBUG_AGENT_ALLOW_MUTATING_TOOLS", "true",
                "DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS", "staging.example.com, 10.0.0.5"));
        DebugAgentProperties props = new DebugAgentProperties();
        assertTrue(props.isAllowMutatingTools());
        assertEquals("staging.example.com, 10.0.0.5", props.getEndpointAllowedHosts());
    }

    @Test
    void explicitPropertiesBeatEnvironment() {
        env(Map.of(
                "DEBUG_AGENT_ALLOW_MUTATING_TOOLS", "true",
                "DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS", "from-env.example.com"));
        DebugAgentProperties props = bind(Map.of(
                "debug-agent.allow-mutating-tools", "false",
                "debug-agent.endpoint-allowed-hosts", "from-property.example.com"));
        assertFalse(props.isAllowMutatingTools());
        assertEquals("from-property.example.com", props.getEndpointAllowedHosts());

        props = bind(Map.of("debug-agent.allow-mutating-tools", "true"));
        assertTrue(props.isAllowMutatingTools());
    }

    @Test
    void unparsableEnvironmentValueKeepsTheSafeDefault() {
        env(Map.of("DEBUG_AGENT_ALLOW_MUTATING_TOOLS", "maybe"));
        assertFalse(new DebugAgentProperties().isAllowMutatingTools());
    }

    @Test
    void springBindsTheCamelCaseAndDashedForms() {
        DebugAgentProperties props = bind(Map.of(
                "debug-agent.allowMutatingTools", "true",
                "debug-agent.endpointAllowedHosts", "a.example.com"));
        assertTrue(props.isAllowMutatingTools());
        assertEquals("a.example.com", props.getEndpointAllowedHosts());
    }

    @Test
    void toStringStaysSecretFreeWithTheNewFields() {
        DebugAgentProperties props = new DebugAgentProperties();
        props.setApiKey("agent-secret");
        props.setAllowMutatingTools(true);
        assertTrue(props.toString().contains("allowMutatingTools=true"));
        assertFalse(props.toString().contains("agent-secret"));
    }
}
