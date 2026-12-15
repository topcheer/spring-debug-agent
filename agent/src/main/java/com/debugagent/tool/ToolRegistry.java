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

    /**
     * Mirrors {@code debug-agent.llm.max-tools-per-request} / {@code LLM_MAX_TOOLS_PER_REQUEST}: how many tool
     * definitions at most are offered to the model per request, the first ones in the alphabetical order of
     * {@link #getAllToolDefinitions()}; 0 (the default) means every visible tool. Read-only and mutating tools
     * share the one order; the limit is a context budget, not a permission (M10).
     */
    private static volatile int maxToolsPerRequest = 0;

    private final Map<String, ToolMethodInfo> tools = new ConcurrentHashMap<>();

    private record CachedDefinitions(long version, boolean allowMutating, int limit, List<ToolDefinition> definitions) {}

    /** What the last {@link #getAllToolDefinitions()} saw: for the start-up log, the health check and get_runtime_info. */
    public record Offering(int registered, int offered, int notOffered, int maxToolsPerRequest) {}

    private static volatile Offering lastOffering = new Offering(0, 0, 0, 0);

    private final AtomicLong version = new AtomicLong(0);
    private volatile CachedDefinitions cachedAllDefinitions;
    private volatile CachedDefinitions cachedHiddenDefinitions;

    /** Enables or disables the mutating tools for every registry in this class loader. */
    public static void setAllowMutatingTools(boolean allowed) {
        allowMutatingTools = allowed;
    }

    /** Sets the maximum number of tool definitions offered per request; 0 or less means no limit. */
    public static void setMaxToolsPerRequest(int max) {
        maxToolsPerRequest = Math.max(0, max);
    }

    /** The maximum number of tool definitions offered per request; 0 means no limit. */
    public static int getMaxToolsPerRequest() {
        return maxToolsPerRequest;
    }

    /** The counts of the last {@link #getAllToolDefinitions()}: registered, offered, not offered, and the limit. */
    public static Offering lastOffering() {
        return lastOffering;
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
     * model never sees a tool it may not call. With {@link #setMaxToolsPerRequest(int)} above zero
     * only the first definitions of that order are offered (M10: a context budget, not a permission -
     * the executor still runs a tool that is not offered, with a note in its answer). The resulting
     * immutable list is cached until a tool is registered, the mutating-tool gate or the limit changes.
     */
    public List<ToolDefinition> getAllToolDefinitions() {
        boolean allow = allowMutatingTools;
        int limit = maxToolsPerRequest;
        long v = version.get();
        CachedDefinitions cached = this.cachedAllDefinitions;
        if (cached != null && cached.version == v && cached.allowMutating == allow && cached.limit == limit) {
            return cached.definitions;
        }
        List<ToolDefinition> visible = tools.values().stream()
                .filter(info -> info.getMergedInto() == null)
                .filter(info -> !info.isMutating() || allow)
                .sorted(Comparator.comparing(ToolMethodInfo::getName))
                .map(ToolMethodInfo::getToolDefinition)
                .toList();
        List<ToolDefinition> defs = limit > 0 && limit < visible.size()
                ? List.copyOf(visible.subList(0, limit))
                : visible;
        if (version.get() == v && allowMutatingTools == allow && maxToolsPerRequest == limit) {
            this.cachedAllDefinitions = new CachedDefinitions(v, allow, limit, defs);
        }
        lastOffering = new Offering(toolCount(), defs.size(), visible.size() - defs.size(), limit);
        return defs;
    }

    /** Whether the tool is in the definitions offered to the model now (registered, visible, within the limit). */
    public boolean isOffered(String name) {
        for (ToolDefinition definition : getAllToolDefinitions()) {
            if (definition.getFunction().getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * One line at start-up when {@link #getMaxToolsPerRequest()} is above zero: how many definitions are
     * offered and how many are not, and by what order (M10). Nothing is logged without a limit.
     */
    public static void logOffering() {
        Offering offering = lastOffering;
        if (offering.maxToolsPerRequest() > 0) {
            int visible = offering.offered() + offering.notOffered();
            int hiddenByGate = offering.registered() - visible;
            log.info("Tool definitions per request: {} of {} visible (debug-agent.llm.max-tools-per-request={}, "
                            + "alphabetical prefix of the tool names); {} not offered by the limit"
                            + (hiddenByGate > 0 ? "; {} hidden by the mutating-tool gate" : ""),
                    offering.offered(), visible, offering.maxToolsPerRequest(), offering.notOffered(),
                    hiddenByGate > 0 ? hiddenByGate : null);
        }
    }

    /** The note a tool's answer carries when it ran although it is not offered to the model. */
    public static String notOfferedNote() {
        return "not offered to the model in this configuration (debug-agent.llm.max-tools-per-request="
                + maxToolsPerRequest + ")";
    }

    /**
     * Tool definitions currently hidden from the LLM: the mutating ones while they are disabled,
     * sorted by tool name and cached until the registry or mutating-tool gate changes.
     */
    public List<ToolDefinition> getHiddenToolDefinitions() {
        boolean allow = allowMutatingTools;
        long v = version.get();
        CachedDefinitions cached = this.cachedHiddenDefinitions;
        if (cached != null && cached.version == v && cached.allowMutating == allow && cached.limit == 0) {
            return cached.definitions;
        }
        List<ToolDefinition> defs = tools.values().stream()
                .filter(info -> info.isMutating() && !allow)
                .sorted(Comparator.comparing(ToolMethodInfo::getName))
                .map(ToolMethodInfo::getToolDefinition)
                .toList();
        if (version.get() == v && allowMutatingTools == allow) {
            this.cachedHiddenDefinitions = new CachedDefinitions(v, allow, 0, defs);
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
     * Names of the registered tools a caller can name (sorted alphabetically): a slice tool that a merged
     * tool replaced is a dispatch target, not a tool, and answers with where it went.
     */
    public Set<String> getAllToolNames() {
        Set<String> names = new TreeSet<>();
        for (ToolMethodInfo info : tools.values()) {
            if (info.getMergedInto() == null) {
                names.add(info.getName());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** The slice tools a merged tool replaced, old name to "merged tool with view=x". */
    public Map<String, String> getMergedMemberTargets() {
        Map<String, String> targets = new TreeMap<>();
        for (ToolMethodInfo info : tools.values()) {
            if (info.getMergedInto() != null) {
                targets.put(info.getName(), info.getMergedInto() + " with view=" + info.getMergedIntoView());
            }
        }
        return Collections.unmodifiableMap(targets);
    }

    /**
     * Number of registered tools: merged tools count once, the slice tools they replaced do not count.
     */
    public int size() {
        return toolCount();
    }

    /**
     * Number of registered tools (merged tools count once, their slice tools do not count).
     */
    public int toolCount() {
        int count = 0;
        for (ToolMethodInfo info : tools.values()) {
            if (info.getMergedInto() == null) {
                count++;
            }
        }
        return count;
    }

    /**
     * M10: registers one merged tool per group whose slices are registered here. Every registered member
     * stops being offered and answers "now <merged> with view=<v>" when called by name; its code, parameters
     * and keys are untouched. A member that is not registered on this host (its inspector needs a class the
     * host lacks) is left out of the view enum; a group with no registered member is skipped.
     *
     * @throws IllegalStateException when two members name a parameter differently (same name, different type
     *         or meaning): such a group must not be merged
     */
    public void applyMerges(List<MergedTools.Group> groups) {
        for (MergedTools.Group group : groups) {
            LinkedHashMap<String, ToolMethodInfo> members = new LinkedHashMap<>();
            for (Map.Entry<String, String> view : group.views().entrySet()) {
                ToolMethodInfo member = tools.get(view.getValue());
                if (member != null && member.getMergedInto() == null && !member.isMerged()) {
                    members.put(view.getKey(), member);
                }
            }
            if (members.isEmpty()) {
                continue;
            }
            registerMergedTool(group, members);
        }
    }

    private void registerMergedTool(MergedTools.Group group, LinkedHashMap<String, ToolMethodInfo> members) {
        Map<String, Map<String, Object>> properties = new LinkedHashMap<>();
        Map<String, Integer> requiredBy = new LinkedHashMap<>();
        int timeoutSeconds = 0;
        properties.put("view", Map.of("type", "string", "description",
                "Which slice; omitted: " + members.keySet().iterator().next() + ".", "enum", new ArrayList<>(members.keySet())));
        // which views use each parameter: a parameter of some views only says so first
        Map<String, List<String>> viewsOf = new LinkedHashMap<>();
        Map<String, Map<String, Object>> definitions = new LinkedHashMap<>();
        Map<String, List<String>> describedBy = new LinkedHashMap<>();   // param -> the slice descriptions seen
        List<?> noRequired = List.of();
        for (Map.Entry<String, ToolMethodInfo> entry : members.entrySet()) {
            ToolMethodInfo member = entry.getValue();
            timeoutSeconds = Math.max(timeoutSeconds, member.getTimeoutSeconds());
            if (!(member.getToolDefinition().getFunction().getParameters() instanceof Map<?, ?> schema)
                    || !(schema.get("properties") instanceof Map<?, ?> memberProps)) {
                continue;
            }
            List<?> memberRequired = schema.get("required") instanceof List<?> list ? list : noRequired;
            for (Map.Entry<?, ?> p : memberProps.entrySet()) {
                String paramName = String.valueOf(p.getKey());
                @SuppressWarnings("unchecked")
                Map<String, Object> property = new LinkedHashMap<>((Map<String, Object>) p.getValue());
                if (property.get("enum") instanceof List<?> en) {
                    property.put("enum", new ArrayList<>(en));
                }
                if (!definitions.containsKey(paramName)) {
                    definitions.put(paramName, property);
                    requiredBy.put(paramName, 0);
                } else {
                    // same name in two members: the same type or the group is wrong
                    Map<String, Object> first = definitions.get(paramName);
                    if (!String.valueOf(first.get("type")).equals(String.valueOf(property.get("type")))) {
                        throw new IllegalStateException(group.name() + ": parameter '" + paramName + "' is "
                                + first.get("type") + " in one member and " + property.get("type") + " in another");
                    }
                }
                viewsOf.computeIfAbsent(paramName, k -> new ArrayList<>()).add(entry.getKey());
                describedBy.computeIfAbsent(paramName, k -> new ArrayList<>())
                        .add(String.valueOf(property.getOrDefault("description", "")));
                if (memberRequired.contains(paramName)) {
                    requiredBy.put(paramName, requiredBy.get(paramName) + 1);
                }
            }
        }
        for (Map.Entry<String, Map<String, Object>> def : definitions.entrySet()) {
            List<String> usedBy = viewsOf.get(def.getKey());
            String description = group.paramDescriptions().get(def.getKey());
            if (description != null) {
                // the merged text names the views itself; no "view=a, b only." prefix on top of it
            } else {
                List<String> seen = describedBy.get(def.getKey());
                String first = String.valueOf(def.getValue().getOrDefault("description", ""));
                if (seen.stream().distinct().count() > 1) {
                    // the slices state another default or meaning for the same parameter: one text for all
                    // of them would be wrong for some views, and cutting is not an option
                    throw new IllegalStateException(group.name() + ": parameter '" + def.getKey()
                            + "' is described differently by its views (" + String.join(" | ", seen)
                            + ") and has no merged description");
                }
                description = first;
                if (usedBy.size() < members.size()) {
                    description = withViews(usedBy, description);
                }
            }
            def.getValue().put("description", description);
            properties.put(def.getKey(), def.getValue());
        }
        List<String> required = new ArrayList<>();
        requiredBy.forEach((name, count) -> {
            if (count == members.size() && !name.equals("view")) {
                required.add(name);
            }
        });
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        parameters.put("required", required);
        Map<String, ToolMethodInfo> views = new LinkedHashMap<>();
        members.forEach((view, member) -> {
            views.put(view, member);
            member.markMergedInto(group.name(), view);
        });
        ToolDefinition definition = new ToolDefinition(group.name(), group.description(), parameters);
        ToolMethodInfo merged = new ToolMethodInfo(group.name(), group.description(), definition, timeoutSeconds, views);
        // A merged tool may carry the name of one of its slices (get_thread_pools): the slice stays reachable
        // through the merged tool's views, its entry here is the merged tool's.
        tools.put(group.name(), merged);
        version.incrementAndGet();
        cachedAllDefinitions = null;
        cachedHiddenDefinitions = null;
    }

    /**
     * A parameter used by some views only says so first ("view=a, b only. ..."). The text must fit the
     * parameter cap with the prefix; it is never cut, because a cut description loses the very information
     * the description carries (M10: a precondition the answer does not repeat).
     */
    private static String withViews(List<String> views, String description) {
        String text = "view=" + String.join(", ", views) + " only. " + description;
        if (text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 80) {
            return text;
        }
        throw new IllegalStateException("parameter description with its view prefix is over 80 bytes ("
                + text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + "): " + text);
    }

    /** Number of tools currently offered to the LLM (registered, minus hidden mutating ones, within the limit). */
    public int visibleToolCount() {
        return getAllToolDefinitions().size();
    }
}
