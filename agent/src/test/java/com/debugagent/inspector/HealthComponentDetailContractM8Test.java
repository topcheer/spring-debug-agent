package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract {@code get_health_detail}, tool name {@code get_health_component_detail} in Spring
 * (docs/design/m8-rules.md): run one registered health check by name; the common keys describe the run.
 */
class HealthComponentDetailContractM8Test {

    private static final List<String> COMMON =
            List.of("name", "status", "latency_ms", "details", "available", "error", "timestamp");

    private static HealthInspector inspectorOver(GenericApplicationContext ctx) {
        HealthInspector inspector = new HealthInspector();
        inspector.setApplicationContext(ctx);
        return inspector;
    }

    private static List<String> names(JsonNode array) {
        List<String> out = new java.util.ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    void withoutActuatorEveryCommonKeyIsThereAndItSaysHowToRegisterSomething() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            JsonNode r = M8ToolCalls.call(inspectorOver(ctx), "get_health_component_detail", "{\"component_name\":\"db\"}");
            for (String key : COMMON) {
                assertTrue(r.has(key), "common key " + key + " missing: " + r);
            }
            assertEquals("db", r.get("name").asText(), r.toString());
            assertTrue(r.get("status").isNull(), r.toString());
            assertTrue(r.get("details").isNull(), r.toString());
            assertEquals(0, r.get("available").size(), "nothing is registered: " + r);
            assertTrue(r.get("latency_ms").isNumber(), r.toString());
            assertTrue(r.get("error").isTextual() && r.get("error").asText().contains("Actuator"), r.toString());
            Instant.parse(r.get("timestamp").asText());
        }
    }

    @Test
    void componentNameIsARequiredParameter() {
        assertEquals(List.of("component_name"),
                M8ToolCalls.parameterNames(new HealthInspector(), "get_health_component_detail"));
    }

    @Test
    void anUnknownComponentListsTheRegisteredOnesAndAKnownOneRuns() throws Exception {
        // The actuator types by name (the agent has no actuator dependency: the test tree holds stand-ins with
        // the real names): an endpoint with one indicator and the registry Boot registers next to it.
        org.springframework.boot.actuate.health.HealthEndpoint endpoint = new org.springframework.boot.actuate.health.HealthEndpoint(
                java.util.Map.of("db", org.springframework.boot.actuate.health.Health.up().withDetail("database", "H2").build()));
        org.springframework.boot.actuate.health.HealthContributorRegistry registry =
                org.springframework.boot.actuate.health.HealthContributorRegistry.of(
                        java.util.Map.of("db", org.springframework.boot.actuate.health.Health.up().build()));
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("healthEndpoint", endpoint);
            ctx.getBeanFactory().registerSingleton("healthContributorRegistry", registry);
            ctx.refresh();
            HealthInspector inspector = inspectorOver(ctx);

            JsonNode r = M8ToolCalls.call(inspector, "get_health_component_detail", "{\"component_name\":\"m8-no-such-check\"}");
            for (String key : COMMON) {
                assertTrue(r.has(key), "common key " + key + " missing: " + r);
            }
            assertEquals("m8-no-such-check", r.get("name").asText(), r.toString());
            assertTrue(r.get("status").isNull(), r.toString());
            assertEquals(List.of("db"), names(r.get("available")), r.toString());
            assertTrue(r.get("error").isTextual() && r.get("error").asText().contains("not found"), r.toString());
            assertTrue(r.get("latency_ms").isNumber(), r.toString());
            Instant.parse(r.get("timestamp").asText());

            JsonNode found = M8ToolCalls.call(inspector, "get_health_component_detail", "{\"component_name\":\"db\"}");
            for (String key : COMMON) {
                assertTrue(found.has(key), "common key " + key + " missing: " + found);
            }
            assertEquals("UP", found.get("status").asText(), found.toString());
            assertEquals("db", found.get("name").asText(), found.toString());
            assertEquals("H2", found.get("details").get("database").asText(), found.toString());
            assertTrue(found.get("available").isNull(), "the component exists: " + found);
            assertTrue(found.get("error").isNull(), found.toString());
            assertTrue(found.get("latency_ms").asDouble() >= 0, found.toString());
            Instant.parse(found.get("timestamp").asText());
            // The camelCase keys stay.
            assertEquals("db", found.get("component").asText(), found.toString());
        }
    }
}
