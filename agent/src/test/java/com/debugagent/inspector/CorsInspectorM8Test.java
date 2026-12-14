package com.debugagent.inspector;

import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contract {@code get_cors_config} (docs/design/m8-rules.md), the tool Spring adds in step 2. */
class CorsInspectorM8Test {

    private static final List<String> COMMON = List.of("detected", "source", "origins", "allow_all_origins", "methods",
            "headers", "expose_headers", "allow_credentials", "max_age", "message");

    private static GenericApplicationContext context(Map<String, Object> properties) {
        GenericApplicationContext ctx = new GenericApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("m8-test", properties));
        return ctx;
    }

    private static UrlBasedCorsConfigurationSource source() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(List.of("https://a.example"));
        configuration.setAllowedMethods(List.of("GET", "POST"));
        configuration.setAllowedHeaders(List.of("X-Auth"));
        configuration.setExposedHeaders(List.of("X-Total"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Test
    void withNothingRegisteredEveryCommonKeyIsThereAndItSaysHowToRegisterSomething() throws Exception {
        JsonNode r = M8ToolCalls.call(new CorsInspector(), "get_cors_config");
        for (String key : COMMON) {
            assertTrue(r.has(key), "common key " + key + " missing: " + r);
        }
        assertEquals(false, r.get("detected").asBoolean(), r.toString());
        assertTrue(r.get("source").isNull(), r.toString());
        for (String key : List.of("origins", "allow_all_origins", "methods", "headers", "expose_headers",
                "allow_credentials", "max_age")) {
            assertTrue(r.get(key).isNull(), key + " must be null: " + r);
        }
        String message = r.get("message").asText();
        assertTrue(message.contains("CorsConfigurationSource") && message.contains("spring.webmvc.cors"), message);
        assertTrue(r.get("spring").get("cors_configuration_source").isNull(), r.toString());
        assertTrue(r.get("spring").get("agent_cors_origin").isNull(), "not configured: " + r);
    }

    @Test
    void aCorsConfigurationSourceBeanIsThePolicyAndWinsOverTheProperties() throws Exception {
        try (GenericApplicationContext ctx = context(Map.of(
                "spring.webmvc.cors.allowed-origins", "https://ignored.example"))) {
            ctx.getBeanFactory().registerSingleton("corsConfigurationSource", source());
            ctx.refresh();
            CorsInspector inspector = new CorsInspector();
            inspector.setApplicationContext(ctx);

            JsonNode r = M8ToolCalls.call(inspector, "get_cors_config");
            for (String key : COMMON) {
                assertTrue(r.has(key), "common key " + key + " missing: " + r);
            }
            assertEquals(true, r.get("detected").asBoolean(), r.toString());
            assertTrue(r.get("source").asText().contains("corsConfigurationSource"), r.toString());
            assertEquals(List.of("https://a.example"), strings(r.get("origins")), r.toString());
            assertEquals(false, r.get("allow_all_origins").asBoolean(), r.toString());
            assertEquals(List.of("GET", "POST"), strings(r.get("methods")), r.toString());
            assertEquals(List.of("X-Auth"), strings(r.get("headers")), r.toString());
            assertEquals(List.of("X-Total"), strings(r.get("expose_headers")), r.toString());
            assertEquals(true, r.get("allow_credentials").asBoolean(), r.toString());
            assertEquals(3600, r.get("max_age").asLong(), r.toString());
            assertTrue(r.get("message").isNull(), r.toString());

            JsonNode sources = r.get("spring").get("cors_configuration_source").get("beans");
            assertEquals(1, sources.size(), r.toString());
            assertEquals("corsConfigurationSource", sources.get(0).get("bean").asText(), r.toString());
            assertTrue(sources.get(0).get("policies").has("/**"), r.toString());
            assertEquals(false, r.get("spring").get("filter_chain").get("cors_filter").asBoolean(), r.toString());
            assertTrue(r.get("spring").get("security_config").has("security_filter_chain"), r.toString());
        }
    }

    @Test
    void theWebMvcPropertiesAreThePolicyWhenThereIsNoSourceBean() throws Exception {
        try (GenericApplicationContext ctx = context(Map.of(
                "spring.webmvc.cors.allowed-origins", "*",
                "spring.webmvc.cors.allowed-methods", "GET,POST",
                "spring.webmvc.cors.allowed-headers", "*",
                "spring.webmvc.cors.allow-credentials", "true",
                "spring.webmvc.cors.max-age", "1800"))) {
            ctx.refresh();
            CorsInspector inspector = new CorsInspector();
            inspector.setApplicationContext(ctx);

            JsonNode r = M8ToolCalls.call(inspector, "get_cors_config");
            for (String key : COMMON) {
                assertTrue(r.has(key), "common key " + key + " missing: " + r);
            }
            assertEquals(true, r.get("detected").asBoolean(), r.toString());
            assertEquals("spring.webmvc.cors", r.get("source").asText(), r.toString());
            assertEquals(List.of("*"), strings(r.get("origins")), r.toString());
            assertEquals(true, r.get("allow_all_origins").asBoolean(), r.toString());
            assertEquals(List.of("GET", "POST"), strings(r.get("methods")), r.toString());
            assertEquals(List.of("*"), strings(r.get("headers")), r.toString());
            assertEquals(true, r.get("allow_credentials").asBoolean(), r.toString());
            assertEquals(1800, r.get("max_age").asLong(), r.toString());
            assertTrue(r.get("expose_headers").isNull(), "not set: " + r);
        }
    }

    @Test
    void theAgentsOwnPolicyIsReportedWhenConfiguredAndNothingElseIs() throws Exception {
        CorsInspector inspector = new CorsInspector();
        inspector.setAgentCorsOrigin("https://agent.example");
        inspector.setAgentApiKeySet(true);

        JsonNode r = M8ToolCalls.call(inspector, "get_cors_config");
        for (String key : COMMON) {
            assertTrue(r.has(key), "common key " + key + " missing: " + r);
        }
        assertEquals(true, r.get("detected").asBoolean(), r.toString());
        assertEquals("debug-agent", r.get("source").asText(), r.toString());
        assertEquals(List.of("https://agent.example"), strings(r.get("origins")), r.toString());
        assertEquals(false, r.get("allow_all_origins").asBoolean(), r.toString());
        assertEquals("https://agent.example", r.get("spring").get("agent_cors_origin").asText(), r.toString());
        assertEquals(false, r.get("spring").get("agent_cors_same_origin_only_when_api_key").asBoolean(), r.toString());

        inspector.setAgentCorsOrigin("*");
        JsonNode wildcard = M8ToolCalls.call(inspector, "get_cors_config");
        assertEquals(true, wildcard.get("allow_all_origins").asBoolean(), wildcard.toString());
        assertEquals(true, wildcard.get("spring").get("agent_cors_same_origin_only_when_api_key").asBoolean(),
                "with an API key set, * means same-origin only (AgentRequestGuard): " + wildcard);
    }

    @Test
    void theToolIsRegisteredReadOnlyWithAShortDefinition() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new CorsInspector());
        assertTrue(registry.hasTool("get_cors_config"));
        assertFalse(registry.getTool("get_cors_config").isMutating(), "a read-only tool (K6)");
        List<String> parameters = M8ToolCalls.parameterNames(new CorsInspector(), "get_cors_config");
        assertTrue(parameters.isEmpty(), "no parameters: " + parameters);
        assertTrue(M8ToolCalls.definitionJson(new CorsInspector(), "get_cors_config").length() < 1_400,
                "K7: the definition is part of every turn: " + M8ToolCalls.definitionJson(new CorsInspector(), "get_cors_config"));
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new java.util.ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }
}
