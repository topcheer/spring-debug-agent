package com.debugagent.javaagent;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The javaagent registry exposes the incident-triage tools without any Spring context:
 * the resource limits inspector has no classpath requirements, so it is registered in every
 * host (the in-flight request tool rides on RequestInspector, which needs the servlet API).
 */
class StandaloneInspectorFactoryResourceToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void resourceToolsAreRegisteredWithoutSpringAndAreReadOnly() throws Exception {
        ToolRegistry registry = new StandaloneInspectorFactory(null, null).buildRegistry(AgentConfig.parse(""));

        assertTrue(registry.hasTool("get_resource_limits"), registry.getAllToolNames().toString());
        assertTrue(registry.hasTool("get_tcp_connection_states"), registry.getAllToolNames().toString());
        assertFalse(registry.getTool("get_resource_limits").isMutating());
        assertFalse(registry.getTool("get_tcp_connection_states").isMutating());
        assertTrue(registry.getAllToolDefinitions().stream()
                .anyMatch(d -> "get_tcp_connection_states".equals(d.getFunction().getName())));

        ToolExecutor executor = new ToolExecutor(registry);
        JsonNode limits = JSON.readTree(executor.execute("get_resource_limits", "{}"));
        assertTrue(limits.has("cgroup_version") && limits.has("cpu") && limits.has("memory")
                && limits.has("pids") && limits.has("pressure") && limits.has("rlimits"), limits.toString());
        assertEquals(!limits.get("available").asBoolean(), limits.has("reason"),
                "reason is present exactly when unavailable: " + limits);

        JsonNode tcp = JSON.readTree(executor.execute("get_tcp_connection_states", "{\"limit\": 2}"));
        assertTrue(tcp.has("by_state") && tcp.has("top_remote_endpoints") && tcp.has("total"), tcp.toString());
        assertTrue(tcp.get("top_remote_endpoints").size() <= 2, tcp.toString());
    }
}
