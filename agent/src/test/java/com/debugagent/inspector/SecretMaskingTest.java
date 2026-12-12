package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretMaskingTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @ConfigurationProperties(prefix = "sample.service")
    static class SampleSecretProperties {
        private String host = "db.internal.local";
        private String apiKey = "example-api-value-9999";
        private String password = "example-db-pass-42";
        private String secretToken = "example-token-123456";
        private Map<String, String> extra = new LinkedHashMap<>(Map.of(
                "clientSecret", "example-client-val-77",
                "region", "us-east-1"));
    }

    @Test
    void configurationPropertiesReportMasksSensitiveFields() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("sampleSecretProperties", SampleSecretProperties.class, SampleSecretProperties::new);
            ctx.refresh();

            EnvironmentInspector envInspector = new EnvironmentInspector();
            envInspector.setApplicationContext(ctx);

            ToolRegistry registry = new ToolRegistry();
            registry.register(envInspector);
            ToolExecutor executor = new ToolExecutor(registry);

            String raw = executor.execute("get_configuration_properties_report", "{}");

            assertFalse(raw.contains("example-api-value-9999"), "apiKey leaked in plaintext: " + raw);
            assertFalse(raw.contains("example-db-pass-42"), "password leaked in plaintext: " + raw);
            assertFalse(raw.contains("example-token-123456"), "secretToken leaked in plaintext: " + raw);
            assertFalse(raw.contains("example-client-val-77"), "nested map secret leaked in plaintext: " + raw);

            JsonNode report = JSON.readTree(raw);
            assertEquals(1, report.size());
            JsonNode values = report.get(0).get("values");
            assertEquals("db.internal.local", values.get("host").asText());
            assertEquals("[REDACTED]", values.get("apiKey").asText(), "apiKey must be [REDACTED]: " + values);
            assertEquals("[REDACTED]", values.get("password").asText(), "password must be [REDACTED]: " + values);
            assertEquals("[REDACTED]", values.get("secretToken").asText(), "secretToken must be [REDACTED]: " + values);
            assertEquals("[REDACTED]", values.get("extra").get("clientSecret").asText(),
                    "map clientSecret must be [REDACTED]: " + values);
            assertEquals("us-east-1", values.get("extra").get("region").asText());
        }
    }

    @Test
    void getBeanDetailsMasksSensitiveFields() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("sampleSecretProperties", SampleSecretProperties.class, SampleSecretProperties::new);
            ctx.refresh();

            SpringInspector springInspector = new SpringInspector();
            springInspector.setApplicationContext(ctx);

            ToolRegistry registry = new ToolRegistry();
            registry.register(springInspector);
            ToolExecutor executor = new ToolExecutor(registry);

            String raw = executor.execute("get_bean_details", "{\"bean_name\":\"sampleSecretProperties\"}");

            assertFalse(raw.contains("example-api-value-9999"), "apiKey leaked in get_bean_details: " + raw);
            assertFalse(raw.contains("example-db-pass-42"), "password leaked in get_bean_details: " + raw);
            assertFalse(raw.contains("example-token-123456"), "secretToken leaked in get_bean_details: " + raw);
            assertFalse(raw.contains("example-client-val-77"), "nested map secret leaked in get_bean_details: " + raw);

            JsonNode details = JSON.readTree(raw);
            Map<String, JsonNode> fieldsByName = new LinkedHashMap<>();
            for (JsonNode field : details.get("fields")) {
                fieldsByName.put(field.get("name").asText(), field);
            }
            assertEquals("db.internal.local", fieldsByName.get("host").get("value").asText());
            assertEquals("[REDACTED]", fieldsByName.get("apiKey").get("value").asText());
            assertEquals("[REDACTED]", fieldsByName.get("password").get("value").asText());
            assertEquals("[REDACTED]", fieldsByName.get("secretToken").get("value").asText());
        }
    }

    @Test
    void springPropertyToolsMaskSensitiveKeysAndPreserveNonSensitiveKeyword() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("sample.apiKey", "example-env-key-1234");
            props.put("sample.password", "example-env-pass-5678");
            props.put("sample.keyword", "visible-keyword");
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testProps", props));
            ctx.refresh();

            SpringInspector springInspector = new SpringInspector();
            springInspector.setApplicationContext(ctx);

            ToolRegistry registry = new ToolRegistry();
            registry.register(springInspector);
            ToolExecutor executor = new ToolExecutor(registry);

            String propRaw = executor.execute("get_property", "{\"key\":\"sample.apiKey\"}");
            assertFalse(propRaw.contains("example-env-key-1234"));
            JsonNode propJson = JSON.readTree(propRaw);
            assertEquals("[REDACTED]", propJson.get("value").asText());
            assertTrue(propJson.get("masked").asBoolean());

            String kwRaw = executor.execute("get_property", "{\"key\":\"sample.keyword\"}");
            assertEquals("visible-keyword", JSON.readTree(kwRaw).get("value").asText());

            String searchRaw = executor.execute("search_properties", "{\"keyword\":\"sample.\"}");
            assertFalse(searchRaw.contains("example-env-key-1234"));
            assertFalse(searchRaw.contains("example-env-pass-5678"));
            assertTrue(searchRaw.contains("visible-keyword"));

            String envRaw = executor.execute("get_environment_properties", "{\"source_filter\":\"testProps\"}");
            assertFalse(envRaw.contains("example-env-key-1234"));
            assertFalse(envRaw.contains("example-env-pass-5678"));
            assertTrue(envRaw.contains("visible-keyword"));
        }
    }
}
