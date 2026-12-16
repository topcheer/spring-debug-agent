package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;

import java.util.*;

/**
 * Environment and property inspection tools.
 * Shows which properties override defaults and from which source they originate.
 */
public class EnvironmentInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "Every configuration property of every property source in one table, secrets masked.")
    public Map<String, Object> get_config_snapshot(
            @ToolParam(description = "Only this property source (name); omitted: every source.") String source
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Map<String, Object>> configs = new LinkedHashMap<>();
        List<Map<String, Object>> sources = new ArrayList<>();
        int masked = 0;
        boolean truncated = false;
        out.put("config_count", 0);
        out.put("configs", configs);
        out.put("masked_count", 0);
        out.put("truncated", false);
        out.put("note", null);
        out.put("message", null);
        out.put("property_sources", sources);
        out.put("available", true);
        out.put("reason", null);
        org.springframework.core.env.Environment env = ctx == null ? null : ctx.getEnvironment();
        if (!(env instanceof org.springframework.core.env.ConfigurableEnvironment configurable)) {
            out.put("available", false);
            out.put("reason", ctx == null ? "No Environment: the Spring context is not available to this agent."
                    : "The Environment does not expose its property sources (" + env.getClass().getName() + ").");
            return out;
        }
        int total = 0;
        String asked = source == null || source.isBlank() ? null : source.trim();
        String matched = asked;
        List<String> several = List.of();
        if (asked != null && configurable.getPropertySources().get(asked) == null) {
            // not an exact name: a substring that fits exactly one source is accepted; several are named
            List<String> candidates = configurable.getPropertySources().stream()
                    .map(org.springframework.core.env.PropertySource::getName)
                    .filter(n -> n.contains(asked)).toList();
            matched = candidates.size() == 1 ? candidates.get(0) : null;
            several = candidates.size() > 1 ? candidates : List.of();
        }
        final String wanted = matched;
        final boolean askedButNotFound = asked != null && wanted == null;
        if (configurable.getPropertySources() != null) {
            for (org.springframework.core.env.PropertySource<?> propertySource : configurable.getPropertySources()) {
                String name = propertySource.getName();
                if (wanted != null && !name.equals(wanted)) {
                    continue;
                }
                if (askedButNotFound) {
                    continue;   // asked for a source that matches none (or several): the message below says so
                }
                // the JVM's own sources are listed but not read unless asked for: the model wants the application's
                // configuration, and these two are most of the size (a full snapshot did not fit the result budget)
                boolean jvmSource = name.equals("systemProperties") || name.equals("systemEnvironment");
                if (jvmSource && wanted == null) {
                    Map<String, Object> describedOnly = new LinkedHashMap<>();
                    describedOnly.put("name", name);
                    describedOnly.put("type", propertySource.getClass().getSimpleName());
                    describedOnly.put("entry_count", propertySource instanceof org.springframework.core.env.EnumerablePropertySource<?> e ? e.getPropertyNames().length : 0);
                    describedOnly.put("included", false);
                    sources.add(describedOnly);
                    continue;
                }
                Map<String, Object> values = new LinkedHashMap<>();
                int entries = 0;
                int kept = 0;
                if (propertySource instanceof org.springframework.core.env.EnumerablePropertySource<?> enumerable) {
                    List<String> keys = new ArrayList<>();
                    keys.addAll(Arrays.asList(enumerable.getPropertyNames()));
                    keys.sort(String::compareTo);
                    entries = keys.size();
                    for (String key : keys) {
                        if (kept >= 200) {
                            truncated = true;
                            break;
                        }
                        Object raw = propertySource.getProperty(key);
                        if (SensitiveDataMasker.isSensitiveKey(key)) {
                            values.put(key, SensitiveDataMasker.REDACTED);
                            masked++;
                        } else {
                            String value = SensitiveDataMasker.redactString(String.valueOf(raw));
                            // a snapshot, not the full text: long values (class paths, tokens of config) are cut here
                            values.put(key, value.length() > 200 ? value.substring(0, 200) + "..." : value);
                        }
                        kept++;
                    }
                }
                Map<String, Object> described = new LinkedHashMap<>();
                described.put("name", name);
                described.put("type", propertySource.getClass().getSimpleName());
                described.put("entry_count", entries);
                described.put("included", true);
                sources.add(described);
                if (!values.isEmpty()) {
                    configs.put(name, values);
                    total += values.size();
                }
            }
        }
        if (askedButNotFound) {
            out.put("message", several.isEmpty()
                    ? "No property source matching '" + asked + "'; the sources are: "
                            + configurable.getPropertySources().stream().map(org.springframework.core.env.PropertySource::getName).toList()
                    : "Several property sources match '" + asked + "': " + several + "; name one exactly.");
        }
        out.put("config_count", total);
        out.put("masked_count", masked);
        out.put("truncated", truncated);
        long chars = 0;
        for (Map<String, Object> values : configs.values()) {
            for (Map.Entry<String, Object> e : values.entrySet()) {
                chars += e.getKey().length() + String.valueOf(e.getValue()).length();
            }
        }
        if (chars > 10_000) {
            out.put("message", "This snapshot is large (" + chars / 1000 + "k characters); ask for one source to fit the result budget.");
        }
        out.put("note", "Values come from the Environment as resolved by Spring; systemProperties and systemEnvironment are"
                + " listed but read only when asked for by source (they are the JVM's, and most of the size); a source that cannot enumerate its"
                + " properties is counted with 0 entries. Earlier sources (first in property_sources) override later ones." + (truncated
                ? " A source with more than 200 entries was cut at 200 (truncated)." : ""));
        return out;
    }

    @DebugTool(description = "Active property sources and highlight overridden values.")
    public Map<String, Object> getEnvironmentDiff() {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            Environment env = ctx.getEnvironment();
            if (!(env instanceof ConfigurableEnvironment configEnv)) {
                result.put("error", "Environment is not ConfigurableEnvironment");
                return result;
            }

            MutablePropertySources sources = configEnv.getPropertySources();
            List<Map<String, Object>> sourceList = new ArrayList<>();
            Set<String> allPropertyNames = new LinkedHashSet<>();

            for (PropertySource<?> ps : sources) {
                Map<String, Object> sourceInfo = new LinkedHashMap<>();
                sourceInfo.put("name", ps.getName());
                sourceInfo.put("type", ps.getClass().getSimpleName());

                if (ps.getSource() instanceof Map<?, ?> map) {
                    int count = 0;
                    List<String> keys = new ArrayList<>();
                    for (Object key : map.keySet()) {
                        String keyStr = key.toString();
                        if (!keyStr.startsWith("java.") && !keyStr.startsWith("javax.")) {
                            keys.add(keyStr);
                            allPropertyNames.add(keyStr);
                            count++;
                        }
                    }
                    sourceInfo.put("propertyCount", count);
                    sourceInfo.put("properties", keys.size() > 50 ? keys.subList(0, 50) : keys);
                } else {
                    sourceInfo.put("sourceType", ps.getSource() != null ? ps.getSource().getClass().getName() : "null");
                }

                sourceList.add(sourceInfo);
            }

            result.put("activeProfiles", Arrays.asList(env.getActiveProfiles()));
            result.put("propertySources", sourceList);
            result.put("totalUniqueProperties", allPropertyNames.size());

        } catch (Exception e) {
            result.put("error", "Failed to get environment info: " + e.getMessage());
        }

        return result;
    }

    @DebugTool(description = "@ConfigurationProperties beans with their prefix and resolved values.")
    public List<Map<String, Object>> getConfigurationPropertiesReport() {
        List<Map<String, Object>> results = new ArrayList<>();

        try {
            // Find all beans annotated with @ConfigurationProperties
            Map<String, Object> configBeans = ctx.getBeansWithAnnotation(
                    org.springframework.boot.context.properties.ConfigurationProperties.class);
            if (configBeans.isEmpty()) {
                results.add(Map.of("info", "No @ConfigurationProperties beans found"));
                return results;
            }

            for (Map.Entry<String, Object> entry : configBeans.entrySet()) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("beanName", entry.getKey());
                info.put("className", entry.getValue().getClass().getName());

                ConfigurationProperties cp = entry.getValue().getClass().getAnnotation(ConfigurationProperties.class);
                if (cp != null) {
                    info.put("prefix", cp.prefix().isEmpty() ? cp.value() : cp.prefix());
                    info.put("ignoreUnknownFields", cp.ignoreUnknownFields());
                    info.put("ignoreInvalidFields", cp.ignoreInvalidFields());
                }

                // Try to serialize key fields (skip complex objects)
                try {
                    Map<String, Object> values = new LinkedHashMap<>();
                    for (java.lang.reflect.Field f : entry.getValue().getClass().getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                        f.setAccessible(true);
                        Object val = f.get(entry.getValue());
                        if (SensitiveDataMasker.isSensitiveKey(f.getName())) {
                            values.put(f.getName(), val == null ? null : SensitiveDataMasker.maskObject(val));
                        } else if (val instanceof Map<?, ?> map) {
                            values.put(f.getName(), SensitiveDataMasker.maskMap(map));
                        } else if (val instanceof String s) {
                            values.put(f.getName(), SensitiveDataMasker.redactString(s));
                        } else if (val == null || val instanceof Number
                                || val instanceof Boolean || val instanceof java.util.Collection) {
                            values.put(f.getName(), val);
                        } else {
                            values.put(f.getName(), SensitiveDataMasker.redactString(ReflectionHelper.safeToString(val)));
                        }
                    }
                    if (!values.isEmpty()) info.put("values", values);
                } catch (Exception ignored) {}

                results.add(info);
            }
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to get configuration properties: " + e.getMessage()));
        }

        return results;
    }
}
