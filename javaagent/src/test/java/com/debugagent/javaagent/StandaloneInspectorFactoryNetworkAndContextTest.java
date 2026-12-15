package com.debugagent.javaagent;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The javaagent registry (the way {@link StandaloneInspectorFactory} builds it, outside any
 * Spring Boot auto-configuration) wires the context into every context-backed inspector and
 * offers the network-config tools in every host.
 */
class StandaloneInspectorFactoryNetworkAndContextTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** One context-backed tool per always-available inspector that reads the ApplicationContext. */
    private static final List<String> CONTEXT_BACKED_TOOLS = List.of(
            "get_thread_pools", "get_bean_creation_order", "get_circular_references", "get_lazy_beans",
            "get_event_listeners", "get_tls_keystore_info", "get_tls_protocols_and_ciphers",
            "get_openapi_spec", "get_api_changelog", "validate_openapi");

    @AfterEach
    void resetToggles() {
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    @Test
    void contextBackedInspectorsReceiveTheSpringContextInsideASpringHost() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            ToolRegistry registry = new StandaloneInspectorFactory(ctx, null).buildRegistry(AgentConfig.parse(""));
            ToolExecutor executor = new ToolExecutor(registry);

            // Before the fix these inspectors never got the context in javaagent mode and every
            // ctx-backed tool died with "Cannot invoke ApplicationContext.get...() because this.ctx is null".
            for (String tool : CONTEXT_BACKED_TOOLS) {
                assertTrue(registry.hasTool(tool), registry.getAllToolNames().toString());
                String result = executor.execute(tool, "{}");
                assertFalse(result.startsWith("{\"error\":\"Error executing tool"), tool + " -> " + result);
            }
            JsonNode tls = JSON.readTree(executor.execute("get_tls_keystore_info", "{}"));
            assertTrue(tls.has("truststore"), "the Spring Boot TLS config was read through the context: " + tls);
        }
    }

    @Test
    void networkConfigToolsAreOfferedInJvmOnlyMode() throws Exception {
        ToolRegistry registry = new StandaloneInspectorFactory(null, null).buildRegistry(AgentConfig.parse(""));
        ToolExecutor executor = new ToolExecutor(registry);

        // M10: the two network tools are views of get_network_config, offered in JVM-only mode like before.
        assertTrue(registry.hasTool("get_network_config"), registry.getAllToolNames().toString());
        assertFalse(registry.getTool("get_network_config").isMutating());
        assertTrue(registry.getAllToolDefinitions().stream()
                .anyMatch(d -> "get_network_config".equals(d.getFunction().getName())),
                "get_network_config must be offered to the LLM");

        JsonNode client = JSON.readTree(executor.execute("get_network_config", "{\"view\":\"http_client\"}"));
        assertEquals("http_client", client.get("view").asText());
        assertEquals("java", client.get("platform").asText());
        assertTrue(client.has("warnings") && client.has("notes") && client.has("proxy") && client.has("tls"),
                client.toString());
        assertFalse(client.has("error"), client.toString());

        JsonNode dns = JSON.readTree(executor.execute("get_network_config", "{\"view\":\"dns\"}"));
        assertEquals("dns", dns.get("view").asText());
        assertEquals("localhost", dns.get("hostname").asText());
        assertTrue(dns.get("error").isNull(), dns.toString());
        assertFalse(dns.get("resolved_ips").isNull(), dns.toString());
    }
}
