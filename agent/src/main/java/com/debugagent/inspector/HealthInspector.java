package com.debugagent.inspector;

import com.debugagent.tool.ToolTimeouts;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.time.Instant;
import java.util.*;

/**
 * Spring Boot Actuator health inspection tool.
 * Uses reflection on HealthEndpoint — no hard actuator dependency.
 */
public class HealthInspector implements ApplicationContextAware {

    private ApplicationContext ctx;
    /** Timeout for host Actuator health callbacks (default 10s; package-visible override for tests). */
    long healthTimeoutMillis = ToolTimeouts.DEFAULT_READ_TIMEOUT_MS;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "Get application health status from Spring Boot Actuator (database, disk, ping, custom health indicators). Returns component health and overall status.")
    public Map<String, Object> getHealthStatus() {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            Object healthEndpoint = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.boot.actuate.health.HealthEndpoint");
            if (healthEndpoint == null) {
                result.put("error", "Spring Boot Actuator HealthEndpoint not found. Add spring-boot-starter-actuator dependency.");
                return result;
            }

            // Call health() via reflection with a bounded timeout so hung indicators cannot stall the turn
            Object healthResult = ToolTimeouts.callWithTimeoutMillis(
                    healthTimeoutMillis, "Health check",
                    () -> ReflectionHelper.invokeMethod(healthEndpoint, "health"));
            if (healthResult == null) {
                result.put("error", "HealthEndpoint.health() returned null");
                return result;
            }

            // Extract status
            Object status = ReflectionHelper.invokeMethod(healthResult, "getStatus");
            result.put("status", status != null ? status.toString() : "UNKNOWN");

            // Extract details map
            Object details = ReflectionHelper.invokeMethod(healthResult, "getDetails");
            if (details instanceof Map<?, ?> detailMap) {
                List<Map<String, Object>> components = new ArrayList<>();
                for (Map.Entry<?, ?> entry : detailMap.entrySet()) {
                    Map<String, Object> component = new LinkedHashMap<>();
                    component.put("component", entry.getKey().toString());

                    Object compHealth = entry.getValue();
                    Object compStatus = ReflectionHelper.invokeMethod(compHealth, "getStatus");
                    component.put("status", compStatus != null ? compStatus.toString() : "UNKNOWN");

                    Object compDetails = ReflectionHelper.invokeMethod(compHealth, "getDetails");
                    if (compDetails instanceof Map<?, ?> cd) {
                        Map<String, Object> d = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> e : cd.entrySet()) {
                            d.put(e.getKey().toString(), ReflectionHelper.safeToString(e.getValue()));
                        }
                        if (!d.isEmpty()) component.put("details", d);
                    }
                    components.add(component);
                }
                result.put("components", components);
            }

        } catch (Exception e) {
            result.put("error", "Failed to get health: " + ReflectionHelper.describe(e));
        }

        return result;
    }

    @DebugTool(description = "Run one registered health check by name (e.g. 'db', 'redis', 'ping') and return "
            + "its status, how long it took and what it produced; unknown names list the registered checks.")
    public Map<String, Object> getHealthComponentDetail(
            @ToolParam(description = "Registered health check to run (e.g. 'db', 'redis', 'ping')", required = true) String componentName
    ) {
        // Contract get_health_detail (docs/design/m8-rules.md): the common keys name every answer, also
        // when nothing is registered; the camelCase keys of the tool stay.
        Map<String, Object> result = new LinkedHashMap<>();
        long start = System.nanoTime();
        result.put("name", componentName);

        try {
            Object healthEndpoint = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.boot.actuate.health.HealthEndpoint");
            if (healthEndpoint == null) {
                result.put("status", null);
                result.put("latency_ms", elapsedMs(start));
                result.put("details", null);
                result.put("available", List.of());
                result.put("error", "Spring Boot Actuator HealthEndpoint not found. Add spring-boot-starter-actuator;"
                        + " its health indicators are then listed here by name.");
                result.put("timestamp", Instant.now().toString());
                return result;
            }

            // The registered checks: Boot's HealthContributorRegistry names them; without it, the details of health().
            List<String> registered = registeredHealthChecks(healthEndpoint);
            String root = componentName == null ? "" : componentName.split("/", 2)[0];
            if (registered != null && !registered.isEmpty() && !registered.contains(root)) {
                result.put("status", null);
                result.put("latency_ms", elapsedMs(start));
                result.put("details", null);
                result.put("available", registered);
                result.put("availableComponents", registered);
                result.put("error", "Component not found: " + componentName);
                result.put("message", "Registered health checks: " + String.join(", ", registered)
                        + ". Ask for one of them, or register an indicator (a HealthIndicator bean).");
                result.put("timestamp", Instant.now().toString());
                return result;
            }

            // Call healthForPath(componentName) with a bounded timeout
            Object healthResult = ToolTimeouts.callWithTimeoutMillis(
                    healthTimeoutMillis, "Health component check", () -> {
                        try {
                            java.lang.reflect.Method healthForPath = healthEndpoint.getClass()
                                    .getMethod("healthForPath", String[].class);
                            return healthForPath.invoke(healthEndpoint, new Object[]{new String[]{componentName}});
                        } catch (NoSuchMethodException e) {
                            return null;
                        }
                    });
            if (healthResult == null) {
                // Fall back to health() and extract component
                healthResult = ToolTimeouts.callWithTimeoutMillis(
                        healthTimeoutMillis, "Health check",
                        () -> ReflectionHelper.invokeMethod(healthEndpoint, "health"));
                if (healthResult != null) {
                    Object details = ReflectionHelper.invokeMethod(healthResult, "getDetails");
                    if (details instanceof Map<?, ?> detailMap) {
                        Object comp = detailMap.get(componentName);
                        if (comp != null) {
                            healthResult = comp;
                        } else {
                            result.put("status", null);
                            result.put("latency_ms", elapsedMs(start));
                            result.put("details", null);
                            List<String> names = detailMap.keySet().stream().map(Object::toString).toList();
                            result.put("available", names);
                            result.put("availableComponents", detailMap.keySet());
                            result.put("error", "Component not found: " + componentName);
                            result.put("message", "Registered health checks: " + String.join(", ", names)
                                    + ". Ask for one of them.");
                            result.put("timestamp", Instant.now().toString());
                            return result;
                        }
                    }
                }
            }

            result.put("latency_ms", elapsedMs(start));
            if (healthResult == null) {
                result.put("status", null);
                result.put("details", null);
                result.put("available", null);
                result.put("error", "No health result for component: " + componentName);
                result.put("timestamp", Instant.now().toString());
                return result;
            }

            Object status = ReflectionHelper.invokeMethod(healthResult, "getStatus");
            String statusText = status != null ? status.toString() : null;
            result.put("component", componentName);
            // The common status is UP, DOWN or DEGRADED; any other text the check returned stays in rawStatus.
            result.put("status", statusText != null && COMMON_STATUSES.contains(statusText) ? statusText : null);
            if (statusText != null) {
                result.put("rawStatus", statusText);
            }

            Map<String, Object> detailMapOut = new LinkedHashMap<>();
            Object details = ReflectionHelper.invokeMethod(healthResult, "getDetails");
            if (details instanceof Map<?, ?> detailMap) {
                for (Map.Entry<?, ?> entry : detailMap.entrySet()) {
                    detailMapOut.put(entry.getKey().toString(), ReflectionHelper.safeToString(entry.getValue()));
                }
            }
            result.put("details", detailMapOut);
            result.put("available", null);
            result.put("error", null);
            result.put("timestamp", Instant.now().toString());
        } catch (Exception e) {
            result.put("status", null);
            result.put("latency_ms", elapsedMs(start));
            result.put("details", null);
            result.put("available", null);
            result.put("error", "Failed to get health component: " + ReflectionHelper.describe(e));
            result.put("timestamp", Instant.now().toString());
        }

        return result;
    }

    private static final Set<String> COMMON_STATUSES = Set.of("UP", "DOWN", "DEGRADED");

    private static long elapsedMs(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    /**
     * The names of the registered health checks from Boot's HealthContributorRegistry, or from the details of
     * {@code health()}; null when neither is available (an older Boot without the registry).
     */
    private List<String> registeredHealthChecks(Object healthEndpoint) {
        try {
            for (Object registry : ReflectionHelper.getBeansOfType(ctx,
                    "org.springframework.boot.actuate.health.HealthContributorRegistry")) {
                Object names = ReflectionHelper.invokeMethod(registry, "getNames");
                List<String> out = new ArrayList<>();
                if (names instanceof java.util.stream.Stream<?> stream) {
                    stream.map(Object::toString).forEach(out::add);
                } else if (names instanceof Iterable<?> iterable) {
                    for (Object name : iterable) {
                        out.add(name.toString());
                    }
                }
                return out;
            }
            Object health = ReflectionHelper.invokeMethod(healthEndpoint, "health");
            Object details = health != null ? ReflectionHelper.invokeMethod(health, "getDetails") : null;
            if (details instanceof Map<?, ?> detailMap) {
                return detailMap.keySet().stream().map(Object::toString).toList();
            }
        } catch (Exception e) {
            // fall through: the names are unknown
        }
        return null;
    }
}
