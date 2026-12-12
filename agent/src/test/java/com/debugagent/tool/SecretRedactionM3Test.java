package com.debugagent.tool;

import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.engine.ChatCallback;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.inspector.EnvironmentInspector;
import com.debugagent.inspector.HttpSessionInspector;
import com.debugagent.inspector.JvmInspector;
import com.debugagent.inspector.SecurityInspector;
import com.debugagent.inspector.SpringInspector;
import com.debugagent.inspector.TlsInspector;
import com.debugagent.inspector.WatchPointManager;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.llm.model.ToolDefinition;
import com.debugagent.tool.annotation.DebugTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecretRedactionM3Test {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REDACTED = "[REDACTED]";

    private HttpServer mockLlm;

    @AfterEach
    void tearDown() {
        if (mockLlm != null) {
            mockLlm.stop(0);
            mockLlm = null;
        }
        System.clearProperty("test.m3.db.password");
        System.clearProperty("javax.net.ssl.keyStorePassword");
    }

    static class SentinelTools {
        static final String FAKE_JWT = "eyJhbGciOiJIUzI1NiJ9." + "eyJzdWIiOiJ1c2VyMSJ9." + "sig9876543210abc";
        static final String FAKE_PEM = "-----BEGIN RSA " + "PRIVATE KEY-----\nMIIEowIBAAKCAQEAtest\n-----END RSA " + "PRIVATE KEY-----";
        static final String FAKE_OPENAI = "sk-" + "sentinelKey1234567890";
        static final String FAKE_GHP = "ghp_" + "sentinelGitHubPat1234";
        static final String FAKE_GHP_FINE = "github_pat_" + "sentinelFineGrained123";
        static final String FAKE_AWS = "AKIA" + "IOSFODNN7EXAMPLE";
        static final String FAKE_GOOGLE = "AIza" + "SySentinelGoogleKey123456";
        static final String FAKE_SLACK = "xoxb-" + "1234567890-sentinelSlack";
        static final String FAKE_GITLAB = "glpat-" + "sentinelGitLab12345";
        static final String FAKE_VAULT = "hvs." + "sentinelVaultToken12345";

        @DebugTool(description = "Returns nested structures, JSON strings, metadata keys, and value-feature secrets.")
        public Map<String, Object> inspectMixedPayload() {
            Map<String, Object> root = new LinkedHashMap<>();

            // Sensitive key variations (camelCase, snake, kebab, space, compound)
            Map<String, Object> keys = new LinkedHashMap<>();
            keys.put("apiKey", "sent-api-key-1");
            keys.put("api-key", "sent-api-key-2");
            keys.put("db_password", "sent-db-pass");
            keys.put("client secret", "sent-client-secret");
            keys.put("access_token", "sent-access-token");
            keys.put("privateKey", "sent-priv-key");
            keys.put("signing_key", "sent-signing-key");
            keys.put("encryptionKey", "sent-enc-key");
            keys.put("account_key", "sent-acct-key");
            keys.put("sharedAccessKey", "sent-sas-key");
            keys.put("authorization", "sent-auth-val");
            keys.put("set-cookie", "sid=sent-set-cookie");
            keys.put("cookie", "sid=sent-cookie");
            keys.put("dsn", "https://sent-dsn@sentry.local/1");
            keys.put("connectionString", "Server=db;Pwd=sent-conn;");
            keys.put("dbPwd", "sent-pwd");
            keys.put("passwd", "sent-passwd");
            keys.put("credential", "sent-cred");
            keys.put("jwt", "sent-jwt-val");
            keys.put("bearer", "sent-bearer-val");
            keys.put("sessionId", "RAW-SESSION-SECRET-1234");
            keys.put("numeric_secret", 556677);
            // Sensitive key holding object or array -> whole value replaced with [REDACTED]
            keys.put("credentials_bag", Map.of("user", "u1", "pass", "sent-bag-pass"));
            keys.put("api_keys", List.of("sent-arr-key-1", "sent-arr-key-2"));
            root.put("sensitiveKeys", keys);

            // Metadata keys -> must remain readable!
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("password_policy", "min-12-chars");
            meta.put("token_count", 42);
            meta.put("has_secret", true);
            meta.put("is_token_configured", true);
            meta.put("secret_length", 32);
            meta.put("token_ttl", 3600);
            meta.put("cookie_name", "JSESSIONID");
            meta.put("jwt_algorithm", "RS256");
            meta.put("password_rotation", "90d");
            meta.put("session_timeout", "30m");
            root.put("metadata", meta);

            // Nested JSON string -> parsed, redacted recursively, re-serialized
            root.put("jsonPayload",
                    "{\"nested\":{\"db_password\":\"sent-inside-json\",\"token_count\":7,\"note\":\""
                            + FAKE_OPENAI + "\"}}");

            // Non-sensitive keys whose values match value features
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("signedNote", "got " + FAKE_JWT);
            values.put("pemNote", FAKE_PEM);
            values.put("prefixOpenAi", FAKE_OPENAI);
            values.put("prefixGhp", FAKE_GHP);
            values.put("prefixGhpFine", FAKE_GHP_FINE);
            values.put("prefixAws", FAKE_AWS);
            values.put("prefixGoogle", FAKE_GOOGLE);
            values.put("prefixSlack", FAKE_SLACK);
            values.put("prefixGitlab", FAKE_GITLAB);
            values.put("prefixVault", FAKE_VAULT);
            values.put("urlCreds", "redis://admin:sentUrlPass@redis.local:6379/0");
            values.put("connStr", "Server=db;Password=sentConnPass;Pwd=sentConnPwd;AccountKey=sentAcctK==;SharedAccessKey=sentSasK");
            values.put("queryUrl", "https://api.local/v1?api_key=sentQueryApiKey&token=sentQueryTok&page=2");
            values.put("schemeLine", "Bearer sentBearerVal999");
            values.put("basicText", "Basic dXNlcjpzZW50QmFzaWM=");
            values.put("headersText", "Authorization: Bearer sentHdrAuth\nCookie: sid=sentHdrCookie\nSet-Cookie: sid=sentHdrSetCookie\nX-API-Key: sentHdrXApiKey");
            values.put("safeProse", "Basic authentication is enabled for disk-12345678 and task-98765432 by alice@example.com");
            root.put("valueFeatures", values);

            return root;
        }

        @DebugTool(description = "Returns a result with sentinel secrets.")
        public Map<String, Object> leakyResultTool() {
            return Map.of(
                    "db_password", "SENTINEL_RES_PASS_9911",
                    "detail", "upstream key " + FAKE_OPENAI);
        }

        @DebugTool(description = "Throws an exception containing sentinel secrets.")
        public Map<String, Object> leakyErrorTool() {
            throw new RuntimeException("dial failed: Bearer SENTINEL_ERR_BEARER_8822 on postgres://u:SENTINEL_ERR_PASS@db.local/app");
        }
    }

    @Test
    void egressRedactsNestedObjectsArraysJsonStringsAndValueFeaturesWhilePreservingMetadata() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new SentinelTools());
        ToolExecutor executor = new ToolExecutor(registry);

        String raw = executor.execute("inspect_mixed_payload", "{}");

        // No sentinel secret may survive anywhere in the output.
        for (String sentinel : List.of(
                "sent-api-key-1", "sent-api-key-2", "sent-db-pass", "sent-client-secret",
                "sent-access-token", "sent-priv-key", "sent-signing-key", "sent-enc-key",
                "sent-acct-key", "sent-sas-key", "sent-auth-val", "sent-set-cookie",
                "sent-cookie", "sent-dsn", "sent-conn", "sent-pwd", "sent-passwd",
                "sent-cred", "sent-jwt-val", "sent-bearer-val", "RAW-SESSION-SECRET-1234",
                "556677", "sent-bag-pass", "sent-arr-key-1", "sent-arr-key-2",
                "sent-inside-json",
                SentinelTools.FAKE_JWT, "MIIEowIBAAKCAQEAtest",
                SentinelTools.FAKE_OPENAI, SentinelTools.FAKE_GHP, SentinelTools.FAKE_GHP_FINE,
                SentinelTools.FAKE_AWS, SentinelTools.FAKE_GOOGLE, SentinelTools.FAKE_SLACK,
                SentinelTools.FAKE_GITLAB, SentinelTools.FAKE_VAULT,
                "sentUrlPass", "sentConnPass", "sentConnPwd", "sentAcctK", "sentSasK",
                "sentQueryApiKey", "sentQueryTok", "sentBearerVal999", "dXNlcjpzZW50QmFzaWM=",
                "sentHdrAuth", "sentHdrCookie", "sentHdrSetCookie", "sentHdrXApiKey")) {
            assertFalse(raw.contains(sentinel), "sentinel leaked in output: " + sentinel + "\noutput: " + raw);
        }

        JsonNode root = JSON.readTree(raw);

        // Sensitive keys (including object & array values) become "[REDACTED]"
        JsonNode sensitiveKeys = root.get("sensitiveKeys");
        assertEquals(REDACTED, sensitiveKeys.get("apiKey").asText());
        assertEquals(REDACTED, sensitiveKeys.get("db_password").asText());
        assertEquals(REDACTED, sensitiveKeys.get("numeric_secret").asText());
        assertEquals(REDACTED, sensitiveKeys.get("credentials_bag").asText(), "sensitive object must be redacted as a whole");
        assertEquals(REDACTED, sensitiveKeys.get("api_keys").asText(), "sensitive array must be redacted as a whole");

        // Metadata keys stay readable
        JsonNode meta = root.get("metadata");
        assertEquals("min-12-chars", meta.get("password_policy").asText());
        assertEquals(42, meta.get("token_count").asInt());
        assertTrue(meta.get("has_secret").asBoolean());
        assertTrue(meta.get("is_token_configured").asBoolean());
        assertEquals(32, meta.get("secret_length").asInt());
        assertEquals(3600, meta.get("token_ttl").asInt());
        assertEquals("JSESSIONID", meta.get("cookie_name").asText());
        assertEquals("RS256", meta.get("jwt_algorithm").asText());
        assertEquals("90d", meta.get("password_rotation").asText());
        assertEquals("30m", meta.get("session_timeout").asText());

        // JSON string parsed, redacted recursively, re-serialized
        JsonNode nestedJson = JSON.readTree(root.get("jsonPayload").asText());
        assertEquals(REDACTED, nestedJson.get("nested").get("db_password").asText());
        assertEquals(7, nestedJson.get("nested").get("token_count").asInt());
        assertEquals(REDACTED, nestedJson.get("nested").get("note").asText());

        // Value features redacted under non-sensitive keys; normal prose preserved
        JsonNode vals = root.get("valueFeatures");
        assertEquals("got " + REDACTED, vals.get("signedNote").asText());
        assertEquals("Bearer " + REDACTED, vals.get("schemeLine").asText());
        assertEquals("Basic " + REDACTED, vals.get("basicText").asText());
        assertTrue(vals.get("urlCreds").asText().contains(REDACTED));
        assertTrue(vals.get("queryUrl").asText().contains("page=2"));
        assertEquals("Basic authentication is enabled for disk-12345678 and task-98765432 by alice@example.com",
                vals.get("safeProse").asText());
    }

    @Test
    void engineEgressRedactsToolResultAndToolErrorBeforeSendingToLlm() throws Exception {
        List<String> capturedBodies = new CopyOnWriteArrayList<>();
        AtomicInteger callCount = new AtomicInteger();

        mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBodies.add(body);
            int n = callCount.incrementAndGet();
            String sse;
            if (n == 1) {
                sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call_res\",\"type\":\"function\",\"function\":{\"name\":\"leaky_result_tool\",\"arguments\":\"{}\"}},"
                        + "{\"index\":1,\"id\":\"call_err\",\"type\":\"function\",\"function\":{\"name\":\"leaky_error_tool\",\"arguments\":\"{}\"}}"
                        + "]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            }
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockLlm.start();
        int port = mockLlm.getAddress().getPort();

        ToolRegistry registry = new ToolRegistry();
        registry.register(new SentinelTools());
        DebugAgentProperties props = new DebugAgentProperties();
        props.getLlm().setBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.getLlm().setApiKey("test-key");
        props.getLlm().setModel("test-model");

        OpenAiClient client = new OpenAiClient(props.getLlm().getBaseUrl(), "test-key", 5, 0, 10, 10);
        // Wrap executor to also verify DebugAgentEngine's own catch branch redacts thrown errors.
        ToolExecutor executor = new ToolExecutor(registry);
        DebugAgentEngine engine = new DebugAgentEngine(client, registry, executor, props);

        CountDownLatch done = new CountDownLatch(1);
        engine.chat("run leaky tools", "m3-session", new ChatCallback() {
            @Override public void onContent(String chunk) {}
            @Override public void onToolStart(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName, String result) {}
            @Override public void onComplete() { done.countDown(); }
            @Override public void onError(String error) { done.countDown(); }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(2, capturedBodies.size());

        String round2Payload = capturedBodies.get(1);
        assertFalse(round2Payload.contains("SENTINEL_RES_PASS_9911"), "tool result secret sent to LLM: " + round2Payload);
        assertFalse(round2Payload.contains(SentinelTools.FAKE_OPENAI), "tool result key prefix sent to LLM: " + round2Payload);
        assertFalse(round2Payload.contains("SENTINEL_ERR_BEARER_8822"), "tool error bearer sent to LLM: " + round2Payload);
        assertFalse(round2Payload.contains("SENTINEL_ERR_PASS"), "tool error URL password sent to LLM: " + round2Payload);
        assertTrue(round2Payload.contains(REDACTED), "expected [REDACTED] in tool messages sent to LLM: " + round2Payload);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sessionToolsHashSessionIdAndRemoveModelControllableSwitches() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();

            HttpSessionInspector httpSessionInspector = new HttpSessionInspector();
            httpSessionInspector.setApplicationContext(ctx);
            SecurityInspector securityInspector = new SecurityInspector();
            securityInspector.setApplicationContext(ctx);

            // Seed a tracked session with a raw session ID and sensitive attribute.
            Field regField = HttpSessionInspector.class.getDeclaredField("sessionRegistry");
            regField.setAccessible(true);
            Map<String, Map<String, Object>> sessions = (Map<String, Map<String, Object>>) regField.get(httpSessionInspector);
            Map<String, Object> sessData = new LinkedHashMap<>();
            sessData.put("sessionId", "RAW-JSESSIONID-SECRET-9999");
            sessData.put("createdTime", "2026-12-13T00:00:00Z");
            sessData.put("attributes", Map.of("user", "alice", "apiKey", "sent-session-api-key"));
            sessions.put("RAW-JSESSIONID-SECRET-9999", sessData);

            ToolRegistry registry = new ToolRegistry();
            registry.register(httpSessionInspector);
            registry.register(securityInspector);
            ToolExecutor executor = new ToolExecutor(registry);

            // 1. Model-controllable switches must be gone from tool schemas.
            ToolDefinition httpSessionsDef = registry.getTool("get_http_sessions").getToolDefinition();
            Map<?, ?> httpParams = (Map<?, ?>) ((Map<?, ?>) httpSessionsDef.getFunction().getParameters()).get("properties");
            assertFalse(httpParams.containsKey("include_details"),
                    "get_http_sessions must not expose include_details switch: " + httpParams);

            ToolDefinition secSessionDef = registry.getTool("get_session_info").getToolDefinition();
            Map<?, ?> secParams = (Map<?, ?>) ((Map<?, ?>) secSessionDef.getFunction().getParameters()).get("properties");
            assertFalse(secParams.containsKey("include_attributes"),
                    "get_session_info must not expose include_attributes switch: " + secParams);

            // 2. get_http_sessions must hash sessionId and never expose raw ID or attributes.
            String httpOut = executor.execute("get_http_sessions", "{}");
            assertFalse(httpOut.contains("RAW-JSESSIONID-SECRET-9999"), "raw sessionId leaked: " + httpOut);
            assertFalse(httpOut.contains("sent-session-api-key"), "session attribute leaked: " + httpOut);
            JsonNode httpJson = JSON.readTree(httpOut);
            String hashedId = httpJson.get("sessions").get(0).get("sessionId").asText();
            assertTrue(hashedId.matches("^sha256:[0-9a-f]{8}$"),
                    "expected sha256:<8hex> hashed sessionId, got: " + hashedId);

            // 3. get_session_attributes lists hashed IDs and allows lookup by hashed ID with redacted attributes.
            String listOut = executor.execute("get_session_attributes", "{}");
            assertFalse(listOut.contains("RAW-JSESSIONID-SECRET-9999"), "raw sessionId leaked in list: " + listOut);
            assertEquals(hashedId, JSON.readTree(listOut).get("sessions").get(0).get("sessionId").asText());

            String detailOut = executor.execute("get_session_attributes",
                    JSON.writeValueAsString(Map.of("session_id", hashedId)));
            assertFalse(detailOut.contains("RAW-JSESSIONID-SECRET-9999"), "raw sessionId leaked in detail: " + detailOut);
            assertFalse(detailOut.contains("sent-session-api-key"), "sensitive attribute leaked: " + detailOut);
            JsonNode detailJson = JSON.readTree(detailOut);
            assertEquals(hashedId, detailJson.get("sessionId").asText());
            assertEquals("alice", detailJson.get("attributes").get("user").asText());
            assertEquals(REDACTED, detailJson.get("attributes").get("apiKey").asText());
        }
    }

    @ConfigurationProperties(prefix = "m3.test")
    static class SamplePropsBean {
        private String apiKey = "prefixAB-secret-middle-suffixYZ";
        private String dbPassword = "dbPass-123456-end";
        private String host = "app.local";
    }

    @Test
    void unifiedRedactedFormatReplacesAllLegacyMaskStylesAndCoversSystemPropsAndBeanField() throws Exception {
        System.setProperty("test.m3.db.password", "sent-sysprop-pass-444");
        System.setProperty("javax.net.ssl.keyStorePassword", "sent-keystore-pass-555");

        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("m3Props", Map.of(
                    "app.api_key", "prefixAB-env-secret-suffixYZ",
                    "app.redis.url", "redis://user:sentRedisUrlPass@cache.local:6379")));
            ctx.registerBean("samplePropsBean", SamplePropsBean.class, SamplePropsBean::new);
            ctx.refresh();

            SpringInspector springInspector = new SpringInspector();
            springInspector.setApplicationContext(ctx);
            EnvironmentInspector envInspector = new EnvironmentInspector();
            envInspector.setApplicationContext(ctx);
            JvmInspector jvmInspector = new JvmInspector();
            TlsInspector tlsInspector = new TlsInspector();
            tlsInspector.setApplicationContext(ctx);
            WatchPointManager wpManager = new WatchPointManager();
            wpManager.setApplicationContext(ctx);

            ToolRegistry registry = new ToolRegistry();
            registry.register(springInspector);
            registry.register(envInspector);
            registry.register(jvmInspector);
            registry.register(tlsInspector);
            registry.register(wpManager);
            ToolExecutor executor = new ToolExecutor(registry);

            // SpringInspector get_property: must be exact [REDACTED] (no prefix/suffix chars, no ****)
            String propOut = executor.execute("get_property", "{\"key\":\"app.api_key\"}");
            JsonNode propJson = JSON.readTree(propOut);
            assertEquals(REDACTED, propJson.get("value").asText());
            assertFalse(propOut.contains("prefixAB"), "prefix leaked: " + propOut);
            assertFalse(propOut.contains("suffixYZ"), "suffix leaked: " + propOut);
            assertFalse(propOut.contains("****"), "legacy **** mask used: " + propOut);

            // Non-sensitive key holding URL credentials must be redacted
            String urlOut = executor.execute("get_property", "{\"key\":\"app.redis.url\"}");
            assertFalse(urlOut.contains("sentRedisUrlPass"), "URL credential leaked: " + urlOut);
            assertTrue(urlOut.contains(REDACTED));

            // EnvironmentInspector: must use exact [REDACTED]
            String envOut = executor.execute("get_configuration_properties_report", "{}");
            JsonNode envValues = JSON.readTree(envOut).get(0).get("values");
            assertEquals(REDACTED, envValues.get("apiKey").asText());
            assertEquals(REDACTED, envValues.get("dbPassword").asText());
            assertEquals("app.local", envValues.get("host").asText());

            // JvmInspector.get_system_properties: sensitive sysprop masked as [REDACTED]
            String sysOut = executor.execute("get_system_properties", "{\"prefix\":\"test.m3.\"}");
            assertFalse(sysOut.contains("sent-sysprop-pass-444"), "system property leaked: " + sysOut);
            assertEquals(REDACTED, JSON.readTree(sysOut).get("properties").get("test.m3.db.password").asText());

            // TlsInspector.get_ssl_context_info: must use [REDACTED], never ***masked***
            String tlsOut = executor.execute("get_ssl_context_info", "{}");
            assertFalse(tlsOut.contains("sent-keystore-pass-555"));
            assertFalse(tlsOut.contains("***masked***"), "legacy ***masked*** found: " + tlsOut);
            assertEquals(REDACTED, JSON.readTree(tlsOut).get("jvmSslSystemProperties").get("javax.net.ssl.keyStorePassword").asText());

            // WatchPointManager.get_bean_field_value: sensitive field masked as [REDACTED]
            String fieldOut = executor.execute("get_bean_field_value",
                    "{\"bean_name\":\"samplePropsBean\",\"field_name\":\"apiKey\"}");
            assertFalse(fieldOut.contains("prefixAB"), "bean field leaked: " + fieldOut);
            assertEquals(REDACTED, JSON.readTree(fieldOut).get("value").asText());
        }
    }

    @Test
    void noDisableRedactionConfigurationOrEnvToggleExists() {
        for (Field f : DebugAgentProperties.class.getDeclaredFields()) {
            String n = f.getName().toLowerCase();
            assertFalse(n.contains("redact") || n.contains("mask") || n.contains("showsensitive"),
                    "unexpected redaction toggle field in DebugAgentProperties: " + f.getName());
        }
        for (Field f : ToolRegistry.class.getDeclaredFields()) {
            String n = f.getName().toLowerCase();
            assertFalse(n.contains("redact") || n.contains("mask") || n.contains("showsensitive"),
                    "unexpected redaction toggle field in ToolRegistry: " + f.getName());
        }
        // Confirm DebugAgentProperties.toString() uses [REDACTED] rather than ***
        DebugAgentProperties props = new DebugAgentProperties();
        props.setApiKey("secret-agent-key");
        props.getLlm().setApiKey("secret-llm-key");
        String str = props.toString();
        assertFalse(str.contains("secret-agent-key"));
        assertFalse(str.contains("secret-llm-key"));
        assertFalse(str.contains("***"), "DebugAgentProperties.toString() should not use legacy ***: " + str);
        assertNotNull(str);
    }

    @Test
    void configTextAndRedisCommandRedactionMaskYamlPropertiesJsonAndAuth() {
        String yaml = "spring:\n  datasource:\n    url: jdbc:postgresql://u:sentYamlPass@db.local:5432/app\n    password: sentYamlDbPassword\n    password_policy: strong\n";
        String safeYaml = SecretRedactor.redactConfigText(yaml);
        assertFalse(safeYaml.contains("sentYamlPass"), safeYaml);
        assertFalse(safeYaml.contains("sentYamlDbPassword"), safeYaml);
        assertTrue(safeYaml.contains("password: [REDACTED]"), safeYaml);
        assertTrue(safeYaml.contains("password_policy: strong"), safeYaml);

        String props = "app.api_key=sentPropApiKey\napp.token_count=9\n";
        String safeProps = SecretRedactor.redactConfigText(props);
        assertFalse(safeProps.contains("sentPropApiKey"), safeProps);
        assertTrue(safeProps.contains("app.api_key=[REDACTED]"), safeProps);
        assertTrue(safeProps.contains("app.token_count=9"), safeProps);

        String authCmd = SecretRedactor.redactRedisCommand("AUTH myRedisSecretPass");
        assertEquals("AUTH [REDACTED]", authCmd);
        String cfgCmd = SecretRedactor.redactRedisCommand("CONFIG SET requirepass anotherSecret");
        assertEquals("CONFIG SET requirepass [REDACTED]", cfgCmd);
    }

    @Test
    void redactionIsIdentityForSecretFreeJsonAndPreservesKeyOrderAndNumberText() throws Exception {
        // Non-alphabetical keys, varied numeric formatting (1.00, 1e5, large long, negative float),
        // metadata keys, nested array/object, and an embedded clean JSON string.
        String cleanJson = "{\"z_field\": 1.00, \"a_count\": 1e5, \"big_id\": 9007199254740993, "
                + "\"neg\": -42.5, \"password_policy\": \"min-12\", \"token_count\": 7, "
                + "\"nested\": {\"b\": [1, 2, 3], \"a\": true}, "
                + "\"embeddedJson\": \"{\\\"second\\\":2,\\\"first\\\":1.50}\"}";

        // 1. SecretRedactor.redactToolOutput must return the exact original string reference unchanged.
        String out = SecretRedactor.redactToolOutput(cleanJson);
        assertSame(cleanJson, out, "secret-free JSON string must be returned verbatim without re-serialization");
        assertEquals(cleanJson, out);

        // 2. SecretRedactor.redactJsonNode must return the exact same JsonNode reference for an unchanged tree.
        JsonNode tree = JSON.readTree(cleanJson);
        JsonNode redactedTree = SecretRedactor.redactJsonNode(tree, JSON);
        assertSame(tree, redactedTree, "unchanged JsonNode tree must keep its exact reference");
        assertSame(tree.get("nested"), redactedTree.get("nested"));
        assertSame(tree.get("nested").get("b"), redactedTree.get("nested").get("b"));

        // 3. Key order and numeric text remain identical.
        List<String> keys = new java.util.ArrayList<>();
        redactedTree.fieldNames().forEachRemaining(keys::add);
        assertEquals(List.of("z_field", "a_count", "big_id", "neg", "password_policy", "token_count", "nested", "embeddedJson"),
                keys);
        assertEquals(9007199254740993L, redactedTree.get("big_id").longValue());
        assertEquals("{\"second\":2,\"first\":1.50}", redactedTree.get("embeddedJson").asText());
    }
}
