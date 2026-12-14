package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The CORS policy in effect (contract {@code get_cors_config}, docs/design/m8-rules.md). Read from the host's
 * {@code CorsConfigurationSource} beans, then from {@code spring.webmvc.cors.*}, then from the agent's own
 * {@code debug-agent.cors-origin}; nothing is registered, the answer says so and how to register something.
 * Host types are reached by name: the agent must load in a host without Spring MVC or Security.
 */
public class CorsInspector implements ApplicationContextAware {

    private static final String CORS_CONFIGURATION_SOURCE = "org.springframework.web.cors.CorsConfigurationSource";
    private static final String CORS_FILTER = "org.springframework.web.filter.CorsFilter";
    private static final String CORS_WEB_FILTER = "org.springframework.web.cors.reactive.CorsWebFilter";
    private static final String SECURITY_FILTER_CHAIN = "org.springframework.security.web.SecurityFilterChain";

    private ApplicationContext ctx;
    /** The agent's own CORS origin when it was configured; null means the default, which is not a policy to report. */
    private String agentCorsOrigin;
    private boolean agentApiKeySet;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    /** The agent's own {@code debug-agent.cors-origin} as configured (null: not configured). */
    public void setAgentCorsOrigin(String agentCorsOrigin) {
        this.agentCorsOrigin = agentCorsOrigin == null || agentCorsOrigin.isBlank() ? null : agentCorsOrigin;
    }

    /** Whether the agent's own API key is set: with {@code *} that means same-origin only. */
    public void setAgentApiKeySet(boolean agentApiKeySet) {
        this.agentApiKeySet = agentApiKeySet;
    }

    @DebugTool(description = "The CORS policy in effect: allowed origins, methods, headers, credentials and preflight max age, "
            + "and where it was read from (a CorsConfigurationSource bean, spring.webmvc.cors.*, or the agent's own policy).")
    public Map<String, Object> getCorsConfig() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> spring = new LinkedHashMap<>();

        List<Map<String, Object>> sources = corsConfigurationSources();
        spring.put("cors_configuration_source", sources.isEmpty() ? null : Map.of("beans", sources));
        spring.put("filter_chain", corsFilterBean());
        spring.put("security_config", securityConfig(sources));
        spring.put("agent_cors_origin", agentCorsOrigin);
        spring.put("agent_cors_same_origin_only_when_api_key",
                agentCorsOrigin != null && "*".equals(agentCorsOrigin) && agentApiKeySet);

        Policy policy = sources.isEmpty() ? fromWebMvcProperties() : policyOf(sources.get(0));
        if (policy == null && agentCorsOrigin != null) {
            policy = new Policy("debug-agent", List.of(agentCorsOrigin), "*".equals(agentCorsOrigin),
                    null, null, null, null, null);
        }

        if (policy == null) {
            result.put("detected", false);
            result.put("source", null);
            result.put("origins", null);
            result.put("allow_all_origins", null);
            result.put("methods", null);
            result.put("headers", null);
            result.put("expose_headers", null);
            result.put("allow_credentials", null);
            result.put("max_age", null);
            result.put("message", "No CORS configuration found: no CorsConfigurationSource bean, no spring.webmvc.cors.*"
                    + " property, and debug-agent.cors-origin is not set. Register a CorsConfigurationSource bean"
                    + " (Spring MVC or Spring Security) or set spring.webmvc.cors.* and the policy is reported here.");
        } else {
            result.put("detected", true);
            result.put("source", policy.source);
            result.put("origins", policy.origins);
            result.put("allow_all_origins", policy.allowAllOrigins);
            result.put("methods", policy.methods);
            result.put("headers", policy.headers);
            result.put("expose_headers", policy.exposeHeaders);
            result.put("allow_credentials", policy.allowCredentials);
            result.put("max_age", policy.maxAge);
            result.put("message", null);
        }
        result.put("spring", spring);
        return result;
    }

    /** What one source allows; null where the source says nothing. */
    private record Policy(String source, List<String> origins, Boolean allowAllOrigins, List<String> methods,
                          List<String> headers, List<String> exposeHeaders, Boolean allowCredentials, Long maxAge) {
    }

    /** Every CorsConfigurationSource bean with the policy of its default path, named bean first. */
    private List<Map<String, Object>> corsConfigurationSources() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (ctx == null) {
            return out;
        }
        Class<?> type = ReflectionHelper.resolveClass(CORS_CONFIGURATION_SOURCE, ctx);
        if (type == null) {
            return out;
        }
        try {
            Map<String, Object> beans = new LinkedHashMap<>(ctx.getBeansOfType((Class) type));
            // Boot's convention: the bean named corsConfigurationSource is the default one.
            Object named = beans.remove("corsConfigurationSource");
            if (named != null) {
                out.add(describeSource("corsConfigurationSource", named));
            }
            for (Map.Entry<String, Object> entry : beans.entrySet()) {
                out.add(describeSource(entry.getKey(), entry.getValue()));
            }
        } catch (Exception e) {
            // fall through: no readable source
        }
        return out;
    }

    private Map<String, Object> describeSource(String name, Object source) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bean", name);
        out.put("type", source.getClass().getName());
        Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
        // UrlBasedCorsConfigurationSource: every path pattern it holds; the others: the one policy they give.
        Map<?, ?> configurations = invokeMap(source, "getCorsConfigurations");
        if (configurations != null) {
            for (Map.Entry<?, ?> entry : configurations.entrySet()) {
                policies.put(String.valueOf(entry.getKey()), describeConfiguration(entry.getValue()));
            }
        } else {
            Object configuration;
            try {
                java.lang.reflect.Method method = source.getClass().getMethod("getCorsConfiguration",
                        Class.forName("jakarta.servlet.http.HttpServletRequest", false, source.getClass().getClassLoader()));
                configuration = method.invoke(source, (Object) null);
            } catch (Exception e) {
                configuration = null;
            }
            if (configuration != null) {
                policies.put("/*", describeConfiguration(configuration));
            }
        }
        out.put("policies", policies);
        Object defaultPolicy = policies.isEmpty() ? null : policies.values().iterator().next();
        out.put("default", defaultPolicy);
        return out;
    }

    private Map<String, Object> describeConfiguration(Object configuration) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> origins = strings(invoke(configuration, "getAllowedOrigins"));
        List<String> patterns = strings(invoke(configuration, "getAllowedOriginPatterns"));
        out.put("origins", origins == null && patterns == null ? null
                : concat(origins, patterns));
        out.put("allowed_origin_patterns", patterns);
        out.put("methods", upper(strings(invoke(configuration, "getAllowedMethods"))));
        out.put("headers", strings(invoke(configuration, "getAllowedHeaders")));
        out.put("expose_headers", strings(invoke(configuration, "getExposedHeaders")));
        out.put("allow_credentials", (Boolean) invoke(configuration, "getAllowCredentials"));
        out.put("max_age", (Long) invoke(configuration, "getMaxAge"));
        return out;
    }

    private Policy policyOf(Map<String, Object> source) {
        Object policy = source.get("default");
        if (!(policy instanceof Map<?, ?> p)) {
            return null;
        }
        List<String> origins = copy(p.get("origins"));
        Boolean all = origins == null ? null : origins.contains("*");
        return new Policy("CorsConfigurationSource bean '" + source.get("bean") + "' (" + source.get("type") + ")",
                origins, all, copy(p.get("methods")), copy(p.get("headers")), copy(p.get("expose_headers")),
                (Boolean) p.get("allow_credentials"), (Long) p.get("max_age"));
    }

    /** spring.webmvc.cors.* from the environment, as Boot binds WebMvcProperties.Cors. */
    private Policy fromWebMvcProperties() {
        if (ctx == null) {
            return null;
        }
        List<String> origins = csv(ctx.getEnvironment().getProperty("spring.webmvc.cors.allowed-origins"));
        List<String> patterns = csv(ctx.getEnvironment().getProperty("spring.webmvc.cors.allowed-origin-patterns"));
        List<String> methods = upper(csv(ctx.getEnvironment().getProperty("spring.webmvc.cors.allowed-methods")));
        List<String> headers = csv(ctx.getEnvironment().getProperty("spring.webmvc.cors.allowed-headers"));
        List<String> exposeHeaders = csv(ctx.getEnvironment().getProperty("spring.webmvc.cors.exposed-headers"));
        Boolean credentials = bool(ctx.getEnvironment().getProperty("spring.webmvc.cors.allow-credentials"));
        Long maxAge = longOrNull(ctx.getEnvironment().getProperty("spring.webmvc.cors.max-age"));
        if (origins == null && patterns == null && methods == null && headers == null && exposeHeaders == null
                && credentials == null && maxAge == null) {
            return null;
        }
        List<String> all = concat(origins, patterns);
        return new Policy("spring.webmvc.cors", all, all == null ? null : all.contains("*"), methods, headers,
                exposeHeaders, credentials, maxAge);
    }

    private Map<String, Object> corsFilterBean() {
        if (ctx == null) {
            return null;
        }
        for (String type : List.of(CORS_FILTER, CORS_WEB_FILTER)) {
            for (Object bean : ReflectionHelper.getBeansOfType(ctx, type)) {
                return Map.of("cors_filter", true, "type", bean.getClass().getName());
            }
        }
        return Map.of("cors_filter", false);
    }

    /** Spring Security's side: whether a SecurityFilterChain exists and which CorsConfigurationSource bean it would use. */
    private Map<String, Object> securityConfig(List<Map<String, Object>> sources) {
        if (ctx == null) {
            return null;
        }
        boolean securityPresent = !ReflectionHelper.getBeansOfType(ctx, SECURITY_FILTER_CHAIN).isEmpty();
        boolean securityOnClasspath = ReflectionHelper.resolveClass(SECURITY_FILTER_CHAIN, ctx) != null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("spring_security_present", securityOnClasspath);
        out.put("security_filter_chain", securityPresent);
        String named = sources.stream().filter(s -> "corsConfigurationSource".equals(s.get("bean")))
                .map(s -> "corsConfigurationSource").findFirst().orElse(null);
        out.put("cors_configuration_source_bean", named);
        return out;
    }

    // ==================== Helpers ====================

    private static Object invoke(Object target, String method) {
        if (target == null) {
            return null;
        }
        return ReflectionHelper.invokeMethod(target, method);
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> invokeMap(Object target, String method) {
        Object value = invoke(target, method);
        return value instanceof Map<?, ?> map ? map : null;
    }

    private static List<String> strings(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Iterable<?> iterable)) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Object item : iterable) {
            out.add(String.valueOf(item));
        }
        return out;
    }

    private static List<String> upper(List<String> values) {
        return values == null ? null : values.stream().map(String::toUpperCase).toList();
    }

    private static List<String> concat(List<String> a, List<String> b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> copy(Object values) {
        return values instanceof List<?> list ? (List<String>) list : null;
    }

    private static List<String> csv(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String part : value.split(",")) {
            if (!part.isBlank()) {
                out.add(part.trim());
            }
        }
        return out;
    }

    private static Boolean bool(String value) {
        return value == null || value.isBlank() ? null : Boolean.parseBoolean(value.trim());
    }

    private static Long longOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
