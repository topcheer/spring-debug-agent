package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two network-config tools through the registry/executor path (the way the LLM calls them):
 * the HTTP client report is read from the JDK system-property defaults with the documented
 * values when nothing is set, the DNS tool resolves for real (localhost only) and parses an
 * injected resolv.conf, and neither ever leaks exception text.
 */
class NetworkConfigInspectorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Every key of the cross-port contract for get_http_client_config. */
    private static final List<String> HTTP_CLIENT_KEYS = List.of(
            "platform", "client", "connect_timeout_ms", "tls_handshake_timeout_ms", "response_header_timeout_ms",
            "read_timeout_ms", "write_timeout_ms", "overall_request_timeout_ms", "keep_alive", "keep_alive_timeout_ms",
            "max_idle_connections", "max_idle_connections_per_host", "max_connections_per_host", "proxy",
            "follows_redirects", "max_redirects", "tls", "notes", "warnings");

    /** Every key of the cross-port contract for get_dns_info. */
    private static final List<String> DNS_KEYS = List.of(
            "hostname", "resolved_ips", "resolution_time_ms", "resolution_time", "nameservers", "search_domains",
            "resolver_options", "resolver_config_path", "error", "warnings");

    private static final String[] PROPERTIES = {
            "sun.net.client.defaultConnectTimeout", "sun.net.client.defaultReadTimeout", "http.keepAlive",
            "http.maxConnections", "http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort",
            "http.nonProxyHosts", "java.net.useSystemProxies", "jdk.tls.client.protocols", "https.protocols",
            "networkaddress.cache.ttl", "networkaddress.cache.negative.ttl"};

    private final Map<String, String> saved = new java.util.HashMap<>();

    @TempDir
    Path tempDir;

    @BeforeEach
    void clearProperties() {
        for (String key : PROPERTIES) {
            saved.put(key, System.getProperty(key));
            System.clearProperty(key);
        }
    }

    @AfterEach
    void restoreProperties() {
        for (Map.Entry<String, String> entry : saved.entrySet()) {
            if (entry.getValue() == null) {
                System.clearProperty(entry.getKey());
            } else {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }

    private static ToolExecutor executor(String resolvConf) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new NetworkConfigInspector(resolvConf));
        return new ToolExecutor(registry);
    }

    // ==================== Registration ====================

    @Test
    void toolNamesDeriveFromTheMethodNamesAndAreReadOnly() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new NetworkConfigInspector());
        assertTrue(registry.hasTool("get_http_client_config"), registry.getAllToolNames().toString());
        assertTrue(registry.hasTool("get_dns_info"), registry.getAllToolNames().toString());
        assertEquals(2, registry.toolCount());
        assertFalse(registry.getTool("get_http_client_config").isMutating());
        assertFalse(registry.getTool("get_dns_info").isMutating());
        Map<?, ?> schema = (Map<?, ?>) registry.getTool("get_dns_info").getToolDefinition()
                .getFunction().getParameters();
        assertEquals(Set.of("hostname"), ((Map<?, ?>) schema.get("properties")).keySet(),
                "hostname is the only parameter (default localhost)");
    }

    // ==================== get_http_client_config ====================

    @Test
    void documentedJdkDefaultsAreReportedWhenNothingIsConfigured() throws Exception {
        JsonNode result = JSON.readTree(executor("/nonexistent/resolv.conf").execute("get_http_client_config", "{}"));

        for (String key : HTTP_CLIENT_KEYS) {
            assertTrue(result.has(key), "missing key " + key + " in " + result);
        }
        assertEquals("java", result.get("platform").asText());
        assertTrue(result.get("client").asText().contains("HttpURLConnection"), result.get("client").asText());
        assertTrue(result.get("connect_timeout_ms").isNull(), "0 = infinite is reported as null");
        assertTrue(result.get("read_timeout_ms").isNull());
        assertTrue(result.get("overall_request_timeout_ms").isNull());
        assertTrue(result.get("tls_handshake_timeout_ms").isNull());
        assertTrue(result.get("write_timeout_ms").isNull());
        assertTrue(result.get("keep_alive").asBoolean(), "http.keepAlive defaults to true");
        assertTrue(result.get("max_idle_connections_per_host").asInt() == 5, "http.maxConnections defaults to 5");
        assertTrue(result.get("max_connections_per_host").isNull(), "unbounded pool");
        assertEquals("none", result.get("proxy").get("mode").asText());
        assertTrue(result.get("proxy").get("http").isNull());
        assertTrue(result.get("proxy").get("https").isNull());
        assertTrue(result.get("follows_redirects").asBoolean());
        assertEquals(20, result.get("max_redirects").asInt());
        assertTrue(result.get("tls").get("min_version").isNull(), "no protocol property set");
        assertTrue(result.get("tls").get("insecure_skip_verify").isNull());

        List<String> warnings = strings(result.get("warnings"));
        assertTrue(warnings.contains("No connect timeout"), warnings.toString());
        assertTrue(warnings.contains("No response timeout: a server that accepts the connection and never answers "
                + "hangs the call"), warnings.toString());
        assertTrue(warnings.contains("No overall request timeout: a hung downstream blocks the caller until the OS "
                + "gives up"), warnings.toString());
        assertEquals(3, warnings.size(), warnings.toString());

        List<String> notes = strings(result.get("notes"));
        assertTrue(notes.stream().anyMatch(n -> n.contains("RestTemplate/WebClient/RestClient")), notes.toString());
        assertTrue(notes.stream().anyMatch(n -> n.contains("unbounded")), notes.toString());
    }

    @Test
    void configuredSystemPropertiesAndProxyAreReportedWithoutTimeoutWarnings() throws Exception {
        System.setProperty("sun.net.client.defaultConnectTimeout", "2000");
        System.setProperty("sun.net.client.defaultReadTimeout", "5000");
        System.setProperty("http.keepAlive", "false");
        System.setProperty("http.maxConnections", "12");
        System.setProperty("http.proxyHost", "proxy.internal");
        System.setProperty("http.proxyPort", "3128");
        System.setProperty("https.proxyHost", "tls-proxy.internal");
        System.setProperty("http.nonProxyHosts", "localhost|127.*");
        System.setProperty("jdk.tls.client.protocols", "TLSv1.3,TLSv1.2");
        System.setProperty("java.net.useSystemProxies", "true"); // a fixed proxy wins over the OS resolver

        JsonNode result = JSON.readTree(executor("/nonexistent/resolv.conf").execute("get_http_client_config", "{}"));

        assertEquals(2000, result.get("connect_timeout_ms").asInt());
        assertEquals(5000, result.get("read_timeout_ms").asInt());
        assertFalse(result.get("keep_alive").asBoolean());
        assertEquals(0, result.get("max_idle_connections_per_host").asInt(), "no keep-alive = no idle connections");
        assertEquals("fixed", result.get("proxy").get("mode").asText());
        assertEquals("proxy.internal:3128", result.get("proxy").get("http").asText());
        assertEquals("tls-proxy.internal:443", result.get("proxy").get("https").asText(), "default https proxy port");
        assertEquals("localhost|127.*", result.get("proxy").get("no_proxy").asText());
        assertEquals("TLSv1.2", result.get("tls").get("min_version").asText(), "the lowest protocol of the list");
        assertEquals(List.of("No overall request timeout: a hung downstream blocks the caller until the OS gives up"),
                strings(result.get("warnings")));
    }

    @Test
    void osProxyResolutionIsReportedAsUnknown() throws Exception {
        System.setProperty("java.net.useSystemProxies", "true");
        JsonNode result = JSON.readTree(executor("/nonexistent/resolv.conf").execute("get_http_client_config", "{}"));
        assertEquals("unknown", result.get("proxy").get("mode").asText());
    }

    // ==================== get_dns_info ====================

    @Test
    void localhostLookupAndResolvConfParsing() throws Exception {
        Path resolvConf = tempDir.resolve("resolv.conf");
        Files.writeString(resolvConf, String.join("\n",
                "# generated by test",
                "nameserver 10.96.0.10",
                "nameserver 10.96.0.11",
                "search ns1.svc.cluster.local svc.cluster.local",
                "options ndots:5 timeout:2 attempts:2 rotate",
                "lookup bind"), StandardCharsets.UTF_8);

        JsonNode result = JSON.readTree(executor(resolvConf.toString())
                .execute("get_dns_info", "{\"hostname\": \"localhost\"}"));

        for (String key : DNS_KEYS) {
            assertTrue(result.has(key), "missing key " + key + " in " + result);
        }
        assertEquals("localhost", result.get("hostname").asText());
        assertTrue(result.get("error").isNull(), result.toString());
        List<String> ips = strings(result.get("resolved_ips"));
        assertFalse(ips.isEmpty(), result.toString());
        assertTrue(ips.contains("127.0.0.1") || ips.contains("::1"), ips.toString());
        assertTrue(result.get("resolution_time_ms").asDouble() >= 0);
        assertTrue(result.get("resolution_time").asText().endsWith("ms")
                || result.get("resolution_time").asText().endsWith("s"), result.get("resolution_time").asText());
        assertEquals(List.of("10.96.0.10", "10.96.0.11"), strings(result.get("nameservers")));
        assertEquals(List.of("ns1.svc.cluster.local", "svc.cluster.local"), strings(result.get("search_domains")));
        assertEquals(5, result.get("resolver_options").get("ndots").asInt());
        assertEquals(2, result.get("resolver_options").get("timeout").asInt());
        assertEquals(2, result.get("resolver_options").get("attempts").asInt());
        assertTrue(result.get("resolver_options").get("rotate").asBoolean(), "flag without a value");
        assertEquals(resolvConf.toString(), result.get("resolver_config_path").asText());

        List<String> warnings = strings(result.get("warnings"));
        assertTrue(warnings.contains("ndots=5 with 2 search domains: every external name may cost several lookups "
                + "(typical in Kubernetes); consider FQDNs or a smaller ndots"), warnings.toString());
        assertTrue(warnings.stream().noneMatch(w -> w.startsWith("DNS resolution took")), warnings.toString());
    }

    @Test
    void hostnameDefaultsToLocalhostAndMissingResolvConfIsPlainNulls() throws Exception {
        JsonNode result = JSON.readTree(executor("/nonexistent/resolv.conf").execute("get_dns_info", "{}"));
        assertEquals("localhost", result.get("hostname").asText());
        assertTrue(result.get("nameservers").isNull());
        assertTrue(result.get("search_domains").isNull());
        assertTrue(result.get("resolver_options").isNull());
        assertTrue(result.get("resolver_config_path").isNull());
        assertTrue(result.get("error").isNull());
        assertFalse(result.get("resolved_ips").isNull());
        assertTrue(strings(result.get("notes")).stream().anyMatch(n -> n.contains("not readable")), result.toString());
    }

    @Test
    void unknownHostIsAnErrorValueNotAnException() throws Exception {
        JsonNode result = JSON.readTree(executor("/nonexistent/resolv.conf")
                .execute("get_dns_info", "{\"hostname\": \"no-such-host.invalid\"}"));

        assertTrue(result.get("error").isTextual(), result.toString());
        assertTrue(result.get("error").asText().startsWith("Could not resolve 'no-such-host.invalid'")
                        || result.get("error").asText().contains("did not finish within"),
                result.get("error").asText());
        assertTrue(result.get("resolved_ips").isNull());
    }

    // ==================== Unit checks of the helpers ====================

    @Test
    void ipv6AddressesAreCompressedLikeOtherRuntimes() throws Exception {
        assertEquals("::1", NetworkConfigInspector.formatAddress(InetAddress.getByName("0:0:0:0:0:0:0:1")));
        assertEquals("2001:db8::2:1", NetworkConfigInspector.formatAddress(InetAddress.getByName("2001:db8:0:0:0:0:2:1")));
        assertEquals("::", NetworkConfigInspector.formatAddress(InetAddress.getByName("0:0:0:0:0:0:0:0")));
        assertEquals("1::2:0:0:3:4", NetworkConfigInspector.formatAddress(InetAddress.getByName("1:0:0:2:0:0:3:4")),
                "the longest zero run is compressed (the leftmost on ties)");
        assertEquals("2001:db8:1:2:3:4:5:6", NetworkConfigInspector.formatAddress(InetAddress.getByName("2001:db8:1:2:3:4:5:6")));
        assertEquals("127.0.0.1", NetworkConfigInspector.formatAddress(InetAddress.getByName("127.0.0.1")));
    }

    @Test
    void lowestTlsProtocolOfAConfiguredList() {
        assertEquals("TLSv1.2", NetworkConfigInspector.lowestProtocol("TLSv1.3,TLSv1.2"));
        assertEquals("TLSv1", NetworkConfigInspector.lowestProtocol("TLSv1,TLSv1.1,TLSv1.2"));
        assertEquals("TLSv1.3", NetworkConfigInspector.lowestProtocol(" tlsv1.3 "));
        assertNull(NetworkConfigInspector.lowestProtocol(null));
        assertNull(NetworkConfigInspector.lowestProtocol(""));
        assertNull(NetworkConfigInspector.lowestProtocol("bogus"));
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                out.add(item.asText());
            }
        }
        return out;
    }
}
