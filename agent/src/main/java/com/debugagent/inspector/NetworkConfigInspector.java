package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Network configuration tools (read-only): the effective defaults of the JDK's default outbound
 * HTTP client and the DNS resolver configuration with a real lookup.
 *
 * <p>Inspect the DEFAULT client only (JDK system properties), never the application's custom
 * RestTemplate/WebClient/RestClient beans - those pools are configured per bean. No network I/O
 * is performed by {@link #getHttpClientConfig()}; {@link #getDnsInfo(String)} performs a DNS
 * lookup only (no connection is made).
 *
 * <p>No external dependencies, no Spring context needed: available in both the embedded and the
 * javaagent (JVM-only) mode.
 */
public class NetworkConfigInspector {

    /** Documented default of http.maxConnections (idle connections kept alive per destination). */
    static final int DEFAULT_HTTP_MAX_CONNECTIONS = 5;

    /** HttpURLConnection follows at most this many redirects (hardcoded in the JDK, not configurable). */
    static final int HTTP_URL_CONNECTION_MAX_REDIRECTS = 20;

    /** Upper bound for one DNS lookup. */
    static final long DNS_TIMEOUT_SECONDS = 5;

    private final String resolvConfPath;

    /** Default constructor (Spring bean / StandaloneInspectorFactory): reads /etc/resolv.conf. */
    public NetworkConfigInspector() {
        this("/etc/resolv.conf");
    }

    /** Test hook: parse the resolver configuration from the given file instead of /etc/resolv.conf. */
    public NetworkConfigInspector(String resolvConfPath) {
        this.resolvConfPath = resolvConfPath;
    }

    // ================================================================
    //  Default outbound HTTP client
    // ================================================================

    @DebugTool(description = "Effective defaults of the JDK's default outbound HTTP client (HttpURLConnection, read from "
            + "system properties): connect/read timeouts, keep-alive and idle connection limits, proxy, redirects and TLS "
            + "minimum version. Warns when no timeout protects the caller from a hung downstream. "
            + "RestTemplate/WebClient/RestClient pools are configured per bean and are not covered.")
    public Map<String, Object> getHttpClientConfig() {
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        result.put("platform", "java");
        result.put("client", "JDK HttpURLConnection (java.net.http default client) - system-property defaults");

        // Timeouts: 0 = infinite (the documented default) -> null
        Integer connectTimeout = positiveIntProperty("sun.net.client.defaultConnectTimeout");
        Integer readTimeout = positiveIntProperty("sun.net.client.defaultReadTimeout");
        result.put("connect_timeout_ms", connectTimeout);
        result.put("tls_handshake_timeout_ms", null);
        result.put("response_header_timeout_ms", null);
        result.put("read_timeout_ms", readTimeout);
        result.put("write_timeout_ms", null);
        result.put("overall_request_timeout_ms", null);
        notes.add("HttpURLConnection has no separate TLS handshake, response header or write timeout: "
                + "sun.net.client.defaultReadTimeout also bounds the wait for the response status line");
        notes.add("No overall request timeout exists in the JDK client");

        // Keep-alive / pool
        boolean keepAlive = boolProperty("http.keepAlive", true);
        Integer maxConnections = positiveIntProperty("http.maxConnections");
        if (maxConnections == null) {
            maxConnections = DEFAULT_HTTP_MAX_CONNECTIONS;
        }
        result.put("keep_alive", keepAlive);
        result.put("keep_alive_timeout_ms", null);
        result.put("max_idle_connections", null);
        result.put("max_idle_connections_per_host", keepAlive ? maxConnections : 0);
        result.put("max_connections_per_host", null);
        notes.add("Keep-alive idle time is decided by the server's Keep-Alive header; the JDK client has no client-side keep-alive timeout");
        notes.add("http.maxConnections=" + maxConnections + " limits idle connections per destination (host:port); there is no global idle cap");
        notes.add("max_connections_per_host is unbounded: the connection pool is not limited, only idle connections are capped");

        // Proxy
        Map<String, Object> proxy = new LinkedHashMap<>();
        String httpProxyHost = System.getProperty("http.proxyHost");
        String httpsProxyHost = System.getProperty("https.proxyHost");
        String nonProxyHosts = System.getProperty("http.nonProxyHosts");
        String proxyMode;
        if (httpProxyHost != null || httpsProxyHost != null) {
            proxyMode = "fixed";
        } else if (Boolean.parseBoolean(System.getProperty("java.net.useSystemProxies"))) {
            proxyMode = "unknown";
            notes.add("java.net.useSystemProxies=true: the JVM resolves the proxy from the OS settings, which cannot be read here");
        } else {
            proxyMode = "none";
            notes.add("The JDK does not read HTTP_PROXY/HTTPS_PROXY environment variables; proxies come from "
                    + "http.proxyHost/https.proxyHost system properties (or java.net.useSystemProxies)");
        }
        proxy.put("mode", proxyMode);
        proxy.put("http", proxyEndpoint(httpProxyHost, System.getProperty("http.proxyPort"), 80));
        proxy.put("https", proxyEndpoint(httpsProxyHost, System.getProperty("https.proxyPort"), 443));
        proxy.put("no_proxy", nonProxyHosts);
        result.put("proxy", proxy);

        // Redirects
        boolean followRedirects = java.net.HttpURLConnection.getFollowRedirects();
        result.put("follows_redirects", followRedirects);
        result.put("max_redirects", followRedirects ? HTTP_URL_CONNECTION_MAX_REDIRECTS : null);
        notes.add("HttpURLConnection follows redirects to the same protocol only (http -> https is not followed); "
                + "the limit of " + HTTP_URL_CONNECTION_MAX_REDIRECTS + " is hardcoded in the JDK");

        // TLS
        Map<String, Object> tls = new LinkedHashMap<>();
        String minVersion = lowestProtocol(System.getProperty("jdk.tls.client.protocols"));
        if (minVersion == null) {
            minVersion = lowestProtocol(System.getProperty("https.protocols"));
        }
        tls.put("min_version", minVersion);
        tls.put("insecure_skip_verify", null);
        result.put("tls", tls);
        notes.add("TLS certificate verification depends on the default truststore and any per-connection "
                + "SSLSocketFactory/HostnameVerifier; it cannot be read from properties (null = unknown)");
        List<String> defaultProtocols = defaultClientProtocols();
        if (!defaultProtocols.isEmpty()) {
            notes.add("Default SSLContext client protocols: " + String.join(", ", defaultProtocols)
                    + " (lowest " + defaultProtocols.get(defaultProtocols.size() - 1) + "); jdk.tls.client.protocols / "
                    + "https.protocols override them when set");
        } else {
            notes.add("Default SSLContext client protocols could not be read");
        }
        notes.add("RestTemplate/WebClient/RestClient connection pools are configured per bean and are not the default client");

        // Warnings (exact triggers of the cross-port contract)
        if (connectTimeout == null) {
            warnings.add("No connect timeout");
        }
        if (readTimeout == null) {
            warnings.add("No response timeout: a server that accepts the connection and never answers hangs the call");
        }
        warnings.add("No overall request timeout: a hung downstream blocks the caller until the OS gives up");

        result.put("notes", notes);
        result.put("warnings", warnings);
        return result;
    }

    // ================================================================
    //  DNS resolver configuration + lookup
    // ================================================================

    @DebugTool(description = "DNS resolver information and a real lookup of a hostname (no connection is made): resolved IPs, "
            + "resolution time, nameservers, search domains, resolver options and resolver config path from /etc/resolv.conf. "
            + "Warns about slow resolution and Kubernetes-style ndots/search-domain configurations.")
    public Map<String, Object> getDnsInfo(
            @ToolParam(description = "Hostname to resolve (default: localhost). Lookup only - no connection is made.")
            String hostname
    ) {
        String host = hostname == null || hostname.isBlank() ? "localhost" : hostname.trim();
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        result.put("hostname", host);

        // Resolver configuration (no network)
        ResolverConfig config = readResolverConfig(resolvConfPath);
        result.put("nameservers", config.nameservers);
        result.put("search_domains", config.searchDomains);
        result.put("resolver_options", config.options);
        result.put("resolver_config_path", config.path);
        notes.addAll(config.notes);

        // The lookup itself, bounded so a dead resolver cannot hang the caller
        long start = System.nanoTime();
        String error = null;
        List<String> resolved = null;
        FutureTask<List<String>> lookup = new FutureTask<>(() -> {
            List<String> ips = new ArrayList<>();
            for (InetAddress address : InetAddress.getAllByName(host)) {
                ips.add(formatAddress(address));
            }
            return ips;
        });
        Thread thread = new Thread(lookup, "debug-agent-dns-" + host);
        thread.setDaemon(true);
        thread.start();
        try {
            resolved = lookup.get(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            lookup.cancel(true);
            error = e instanceof TimeoutException
                    ? "DNS resolution of '" + host + "' did not finish within " + DNS_TIMEOUT_SECONDS + " s"
                    : "Could not resolve '" + host + "': " + ReflectionHelper.describe(e);
        }
        double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;

        result.put("resolved_ips", error == null ? resolved : null);
        result.put("resolution_time_ms", Math.round(elapsedMs * 100.0) / 100.0);
        result.put("resolution_time", humanReadable(elapsedMs));
        result.put("error", error);
        result.put("notes", notes);

        // Warnings (exact triggers of the cross-port contract)
        if (elapsedMs > 500) {
            warnings.add("DNS resolution took " + Math.round(elapsedMs) + " ms - slow name resolution adds latency "
                    + "to every new connection");
        }
        Object ndots = config.options != null ? config.options.get("ndots") : null;
        if (ndots instanceof Number n && n.intValue() >= 3
                && config.searchDomains != null && config.searchDomains.size() >= 2) {
            warnings.add("ndots=" + n + " with " + config.searchDomains.size() + " search domains: every external name "
                    + "may cost several lookups (typical in Kubernetes); consider FQDNs or a smaller ndots");
        }
        result.put("warnings", warnings);
        return result;
    }

    // ================================================================
    //  Helpers
    // ================================================================

    /** Parsed /etc/resolv.conf: nameserver, search/domain and options lines (null = file not read). */
    static final class ResolverConfig {
        List<String> nameservers;
        List<String> searchDomains;
        Map<String, Object> options;
        String path;
        final List<String> notes = new ArrayList<>();
    }

    static ResolverConfig readResolverConfig(String resolvConfPath) {
        ResolverConfig config = new ResolverConfig();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            config.notes.add("Windows has no resolv.conf: the resolver is configured through the OS network settings");
            return config;
        }
        if (os.contains("mac")) {
            config.notes.add("macOS resolves through mDNSResponder (scutil --dns); /etc/resolv.conf mirrors only part of that configuration");
        }
        if (resolvConfPath == null || resolvConfPath.isBlank()) {
            return config;
        }
        Path path = Path.of(resolvConfPath);
        if (!Files.isReadable(path)) {
            config.notes.add(resolvConfPath + " not readable; nameservers and resolver options are unknown");
            return config;
        }
        config.path = resolvConfPath;
        config.nameservers = new ArrayList<>();
        config.searchDomains = new ArrayList<>();
        config.options = new LinkedHashMap<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            config.notes.add(resolvConfPath + " could not be read: " + ReflectionHelper.describe(e));
            return config;
        }
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                continue;
            }
            int hash = trimmed.indexOf('#');
            if (hash >= 0) {
                trimmed = trimmed.substring(0, hash).trim();
            }
            String[] parts = trimmed.split("\\s+");
            switch (parts[0]) {
                case "nameserver" -> {
                    if (parts.length > 1) {
                        config.nameservers.add(parts[1]);
                    }
                }
                case "search" -> {
                    for (int i = 1; i < parts.length; i++) {
                        if (!config.searchDomains.contains(parts[i])) {
                            config.searchDomains.add(parts[i]);
                        }
                    }
                }
                case "domain" -> {
                    if (parts.length > 1 && !config.searchDomains.contains(parts[1])) {
                        config.searchDomains.add(parts[1]);
                    }
                }
                case "options" -> {
                    for (int i = 1; i < parts.length; i++) {
                        String option = parts[i];
                        int colon = option.indexOf(':');
                        String key = colon >= 0 ? option.substring(0, colon) : option;
                        String value = colon >= 0 ? option.substring(colon + 1) : "";
                        config.options.put(key, parseOptionValue(value));
                    }
                }
                default -> {
                    // lookup, sortlist, ... are not needed for the diagnostics
                }
            }
        }
        if (!config.options.isEmpty()) {
            config.notes.add("Resolver options are applied by the OS resolver (getaddrinfo); the JVM only "
                    + "calls it and does not interpret ndots/timeout/attempts itself");
        }
        String cacheTtl = System.getProperty("networkaddress.cache.ttl");
        String negativeTtl = System.getProperty("networkaddress.cache.negative.ttl");
        config.notes.add("The JVM caches successful lookups for " + (cacheTtl != null ? cacheTtl + " s" : "30 s")
                + " (networkaddress.cache.ttl) and failures for "
                + (negativeTtl != null ? negativeTtl + " s" : "10 s") + " (networkaddress.cache.negative.ttl); "
                + "a repeated call may return cached results without a real lookup");
        return config;
    }

    private static Object parseOptionValue(String value) {
        if (value.isEmpty()) {
            return true;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return value;
        }
    }

    private static Integer positiveIntProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean boolProperty(String name, boolean defaultValue) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(value.trim());
    }

    private static String proxyEndpoint(String host, String port, int defaultPort) {
        if (host == null || host.isBlank()) {
            return null;
        }
        return host + ":" + (port == null || port.isBlank() ? defaultPort : port.trim());
    }

    /** Lowest protocol of a comma-separated list such as "TLSv1.3,TLSv1.2", or null when unset/invalid. */
    static String lowestProtocol(String csv) {
        if (csv == null || csv.isBlank()) {
            return null;
        }
        String lowest = null;
        int lowestRank = Integer.MAX_VALUE;
        for (String token : csv.split(",")) {
            int rank = protocolRank(token.trim().toUpperCase(Locale.ROOT));
            if (rank >= 0 && rank < lowestRank) {
                lowestRank = rank;
                lowest = PROTOCOL_NAMES[rank];
            }
        }
        return lowest;
    }

    /** Canonical JDK spelling per rank (SSLv3 < TLSv1 < TLSv1.1 < TLSv1.2 < TLSv1.3). */
    private static final String[] PROTOCOL_NAMES = {"SSLv3", "TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"};

    private static int protocolRank(String protocol) {
        switch (protocol) {
            case "SSLV3": return 0;
            case "TLSV1":
            case "TLSV1.0": return 1;
            case "TLSV1.1": return 2;
            case "TLSV1.2": return 3;
            case "TLSV1.3": return 4;
            default: return -1;
        }
    }

    /** Protocols enabled on a socket from the default SSLContext, highest first (what the JDK client uses by default). */
    private static List<String> defaultClientProtocols() {
        try {
            SSLContext context = SSLContext.getDefault();
            try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
                String[] enabled = socket.getEnabledProtocols();
                List<String> protocols = new ArrayList<>(Arrays.asList(enabled));
                protocols.sort((a, b) -> Integer.compare(protocolRank(b.toUpperCase(Locale.ROOT)),
                        protocolRank(a.toUpperCase(Locale.ROOT))));
                return protocols;
            }
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String humanReadable(double elapsedMs) {
        if (elapsedMs >= 1000) {
            return String.format(Locale.ROOT, "%.2f s", elapsedMs / 1000.0);
        }
        return String.format(Locale.ROOT, "%.1f ms", elapsedMs);
    }

    /** IPv4 as-is, IPv6 compressed per RFC 5952 (::1 instead of 0:0:0:0:0:0:0:1). */
    static String formatAddress(InetAddress address) {
        String text = address.getHostAddress();
        if (address instanceof java.net.Inet6Address) {
            String compressed = compressIpv6(text);
            if (compressed != null) {
                return compressed;
            }
        }
        return text;
    }

    private static String compressIpv6(String text) {
        String body = text;
        int zone = text.indexOf('%');
        String suffix = "";
        if (zone >= 0) {
            suffix = text.substring(zone);
            body = text.substring(0, zone);
        }
        String[] groups = body.split(":", -1);
        if (groups.length != 8) {
            return null;
        }
        long[] values = new long[8];
        for (int i = 0; i < 8; i++) {
            try {
                values[i] = Long.parseLong(groups[i], 16);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        int bestStart = -1;
        int bestLength = 0;
        for (int i = 0; i < 8; ) {
            if (values[i] != 0) {
                i++;
                continue;
            }
            int end = i;
            while (end < 8 && values[end] == 0) {
                end++;
            }
            if (end - i > bestLength) {
                bestStart = i;
                bestLength = end - i;
            }
            i = end;
        }
        if (bestLength < 2) {
            bestStart = -1;
        }
        String prefix = hexRange(values, 0, bestStart < 0 ? 8 : bestStart);
        String suffixGroups = bestStart < 0 ? "" : hexRange(values, bestStart + bestLength, 8);
        String compressed = bestStart < 0
                ? prefix
                : prefix + "::" + suffixGroups;
        return compressed + suffix;
    }

    private static String hexRange(long[] values, int from, int to) {
        StringBuilder out = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (i > from) {
                out.append(':');
            }
            out.append(Long.toString(values[i], 16));
        }
        return out.toString();
    }
}
