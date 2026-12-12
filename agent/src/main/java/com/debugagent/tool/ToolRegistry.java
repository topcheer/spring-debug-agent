package com.debugagent.tool;

import com.debugagent.llm.model.ToolDefinition;
import com.debugagent.tool.annotation.DebugTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Registry of all available diagnostic tools.
 *
 * Scans Spring beans for @DebugTool methods and registers them.
 * Provides lookup by name and exposes tool definitions for the LLM.
 *
 * <p>Tools annotated {@code @DebugTool(mutating = true)} are gated (same semantics as the Go
 * reference): while {@link #isAllowMutatingTools()} is false - the default - they are omitted
 * from {@link #getAllToolDefinitions()} (the schema list sent to the LLM) and refused by the
 * executor with a {@code disabled} error.
 */
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    /** Error text returned when a mutating tool is refused; always contains {@code disabled}. */
    public static final String MUTATING_DISABLED =
            "disabled: this tool changes state and mutating tools are off (set DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true)";

    /** Mirrors {@code debug-agent.allow-mutating-tools} / {@code DEBUG_AGENT_ALLOW_MUTATING_TOOLS} (default off). */
    private static volatile boolean allowMutatingTools = false;

    private final Map<String, ToolMethodInfo> tools = new ConcurrentHashMap<>();

    private record CachedDefinitions(long version, boolean allowMutating, List<ToolDefinition> definitions) {}

    private final AtomicLong version = new AtomicLong(0);
    private volatile CachedDefinitions cachedAllDefinitions;
    private volatile CachedDefinitions cachedHiddenDefinitions;

    /** Enables or disables the mutating tools for every registry in this class loader. */
    public static void setAllowMutatingTools(boolean allowed) {
        allowMutatingTools = allowed;
    }

    /** Whether mutating tools are currently enabled. */
    public static boolean isAllowMutatingTools() {
        return allowMutatingTools;
    }

    /** Reports whether an HTTP method is read-only ({@code GET}/{@code HEAD}/{@code OPTIONS}; empty = GET). */
    public static boolean isSafeHttpMethod(String method) {
        if (method == null) {
            return true;
        }
        switch (method.trim().toUpperCase(Locale.ROOT)) {
            case "", "GET", "HEAD", "OPTIONS":
                return true;
            default:
                return false;
        }
    }

    // ==================== Endpoint target allowlist (SSRF guard) ====================

    /** Error for a caller-supplied base URL that is neither loopback nor on the allowlist. */
    public static final String ENDPOINT_TARGET_REJECTED = "endpoint target rejected: only loopback hosts or hosts in "
            + "DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS are allowed";

    /** 127.0.0.0/8 */
    private static final Pattern IPV4_LOOPBACK = Pattern.compile("^127(?:\\.\\d{1,3}){3}$");

    /** Mirrors {@code debug-agent.endpoint-allowed-hosts} / {@code DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS}; empty = loopback only. */
    private static volatile Set<String> endpointAllowedHosts = Set.of();

    /**
     * Sets the extra hosts {@code compare_endpoints} may call, comma- or semicolon-separated
     * ({@code -javaagent} args are comma-tokenised, so {@code a;b} is accepted there), exact and
     * case-insensitive. Loopback needs no entry. Blank entries are ignored.
     */
    public static void setEndpointAllowedHosts(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            endpointAllowedHosts = Set.of();
            return;
        }
        Set<String> hosts = new HashSet<>();
        for (String host : commaSeparated.split("[,;]")) {
            String h = host.trim().toLowerCase(Locale.ROOT);
            if (!h.isEmpty()) {
                hosts.add(h);
            }
        }
        endpointAllowedHosts = Set.copyOf(hosts);
    }

    /** Allowlist as configured (lower-cased, unmodifiable). */
    public static Set<String> getEndpointAllowedHosts() {
        return endpointAllowedHosts;
    }

    /** Tests only: clears the allowlist. */
    public static void resetEndpointAllowedHosts() {
        endpointAllowedHosts = Set.of();
    }

    /**
     * Whether a caller-supplied base URL may be called: {@code http}/{@code https} only, and the
     * hostname must be loopback ({@code localhost}, {@code 127.0.0.0/8}, {@code ::1}) or listed in
     * {@code DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS}. Parsing only - no name resolution, so a host that
     * merely looks loopback (decimal IP forms, {@code localhost.something}) is rejected.
     */
    public static boolean isEndpointTargetAllowed(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        final URI uri;
        try {
            uri = new URI(baseUrl.trim());
        } catch (URISyntaxException e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            return false;
        }
        String host = uri.getHost(); // null for a registry-based or malformed authority
        if (host == null) {
            return false;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1); // IPv6 literal
        }
        String h = host.toLowerCase(Locale.ROOT);
        return "localhost".equals(h) || IPV4_LOOPBACK.matcher(h).matches()
                || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h)
                || endpointAllowedHosts.contains(h);
    }

    /**
     * Scan an object for @DebugTool methods and register them.
     */
    public void register(Object bean) {
        Class<?> clazz = bean.getClass();
        boolean registered = false;
        for (Method method : clazz.getDeclaredMethods()) {
            DebugTool annotation = method.getAnnotation(DebugTool.class);
            if (annotation != null) {
                method.setAccessible(true);
                ToolMethodInfo info = ToolMethodInfo.from(method, bean);
                tools.put(info.getName(), info);
                registered = true;
                log.info("Registered debug tool: {} ({})",
                        info.getName(), info.getDescription());
            }
        }
        if (registered) {
            version.incrementAndGet();
            cachedAllDefinitions = null;
            cachedHiddenDefinitions = null;
        }
    }

    /**
     * Get a registered tool by name.
     */
    public ToolMethodInfo getTool(String name) {
        return tools.get(name);
    }

    /**
     * Check if a tool exists.
     */
    public boolean hasTool(String name) {
        return tools.containsKey(name);
    }

    /**
     * Get all tool definitions for sending to the LLM, sorted deterministically by tool name
     * for stable prompt prefixes. Mutating tools are omitted while they are disabled, so the
     * model never sees a tool it may not call. The resulting immutable list is cached until
     * a tool is registered or {@link #setAllowMutatingTools(boolean)} changes.
     */
    public List<ToolDefinition> getAllToolDefinitions() {
        boolean allow = allowMutatingTools;
        long v = version.get();
        CachedDefinitions cached = this.cachedAllDefinitions;
        if (cached != null && cached.version == v && cached.allowMutating == allow) {
            return cached.definitions;
        }
        List<ToolDefinition> defs = tools.values().stream()
                .filter(info -> !info.isMutating() || allow)
                .sorted(Comparator.comparing(ToolMethodInfo::getName))
                .map(ToolMethodInfo::getToolDefinition)
                .toList();
        if (version.get() == v && allowMutatingTools == allow) {
            this.cachedAllDefinitions = new CachedDefinitions(v, allow, defs);
        }
        return defs;
    }

    /**
     * Tool definitions currently hidden from the LLM: the mutating ones while they are disabled,
     * sorted by tool name and cached until the registry or mutating-tool gate changes.
     */
    public List<ToolDefinition> getHiddenToolDefinitions() {
        boolean allow = allowMutatingTools;
        long v = version.get();
        CachedDefinitions cached = this.cachedHiddenDefinitions;
        if (cached != null && cached.version == v && cached.allowMutating == allow) {
            return cached.definitions;
        }
        List<ToolDefinition> defs = tools.values().stream()
                .filter(info -> info.isMutating() && !allow)
                .sorted(Comparator.comparing(ToolMethodInfo::getName))
                .map(ToolMethodInfo::getToolDefinition)
                .toList();
        if (version.get() == v && allowMutatingTools == allow) {
            this.cachedHiddenDefinitions = new CachedDefinitions(v, allow, defs);
        }
        return defs;
    }

    /** Names of the registered mutating tools, whether or not they are currently enabled. */
    public Set<String> getMutatingToolNames() {
        return tools.values().stream()
                .filter(ToolMethodInfo::isMutating)
                .map(ToolMethodInfo::getName)
                .collect(Collectors.toCollection(TreeSet::new));    }

    /**
     * Get all registered tool names (sorted alphabetically).
     */
    public Set<String> getAllToolNames() {
        return Collections.unmodifiableSet(new TreeSet<>(tools.keySet()));
    }

    /**
     * Number of registered tools.
     */
    public int size() {
        return tools.size();
    }

    /**
     * Alias for size() — number of registered tools.
     */
    public int toolCount() {
        return tools.size();
    }

    /** Number of tools currently offered to the LLM (registered minus hidden mutating ones). */
    public int visibleToolCount() {
        return getAllToolDefinitions().size();
    }
}
