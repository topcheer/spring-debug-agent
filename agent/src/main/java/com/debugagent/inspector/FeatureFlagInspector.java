package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.lang.reflect.Method;
import java.util.*;

/**
 * Spring Boot auto-configuration condition evaluation inspector.
 * Shows which @Conditional features were enabled or disabled and why.
 */
public class FeatureFlagInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "Evaluate one feature flag with the application's flag library: enabled or not, and why.")
    public Map<String, Object> evaluateFlag(
            @ToolParam(description = "Flag name as the library knows it.", required = true) String flagName,
            @ToolParam(description = "Context for the evaluation, e.g. user_id or tenant (optional).") java.util.Map<String, Object> userContext
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("flag_name", flagName);
        out.put("enabled", null);
        out.put("variant", null);
        out.put("source", "none");
        out.put("reason", null);
        out.put("evaluated_at", java.time.Instant.now().toString());
        out.put("message", null);
        out.put("error", null);
        out.put("available", true);
        out.put("provider", "none");
        try {
            // ff4j: an FF4j bean answers check(name)
            List<Object> ff4j = ReflectionHelper.getBeansOfType(ctx, "org.ff4j.FF4j");
            if (!ff4j.isEmpty()) {
                Object ff4jBean = ff4j.get(0);
                out.put("source", "ff4j");
                out.put("provider", "ff4j");
                // check(name) answers false for a flag that does not exist: exist() tells the two apart
                Object exists = ff4jBean.getClass().getMethod("exist", String.class).invoke(ff4jBean, flagName);
                if (!Boolean.TRUE.equals(exists)) {
                    out.put("error", "No flag named '" + flagName + "' in ff4j");
                    out.put("reason", "FF4j.exist(" + flagName + ") is false");
                    return out;
                }
                Object check = ff4jBean.getClass().getMethod("check", String.class).invoke(ff4jBean, flagName);
                out.put("enabled", Boolean.TRUE.equals(check));
                out.put("reason", "FF4j.check(" + flagName + ")");
                return out;
            }
            // Togglz: a FeatureManager bean, with a SimpleFeatureUser when the context has an id
            List<Object> managers = ReflectionHelper.getBeansOfType(ctx, "org.togglz.core.manager.FeatureManager");
            if (!managers.isEmpty()) {
                Object manager = managers.get(0);
                Object feature = manager.getClass().getMethod("getFeature", String.class).invoke(manager, flagName);
                Object user = null;
                Object userId = userContext == null ? null : userContext.get("user_id");
                if (userId != null) {
                    Class<?> userClass = Class.forName("org.togglz.core.user.SimpleFeatureUser", false, ctx.getClassLoader());
                    user = userClass.getConstructor(String.class).newInstance(String.valueOf(userId));
                }
                Object active = manager.getClass().getMethod("isActive", Class.forName("org.togglz.core.Feature", false, ctx.getClassLoader()),
                        Class.forName("org.togglz.core.user.FeatureUser", false, ctx.getClassLoader())).invoke(manager, feature, user);
                out.put("enabled", Boolean.TRUE.equals(active));
                out.put("source", "togglz");
                out.put("provider", "togglz");
                out.put("reason", "FeatureManager.isActive(" + flagName + (userId == null ? ")" : ", user " + userId + ")"));
                return out;
            }
            // OpenFeature: the API's client, a boolean value without a context (the SDK's context types are not reflected here)
            Class<?> api = ReflectionHelper.resolveClass("dev.openfeature.sdk.OpenFeatureAPI", ctx);
            if (api != null) {
                Object instance = api.getMethod("getInstance").invoke(null);
                Object client = instance.getClass().getMethod("getClient").invoke(instance);
                out.put("source", "openfeature");
                out.put("provider", "openfeature");
                // getBooleanDetails says why: FLAG_NOT_FOUND is an error, not "off"
                Object details = client.getClass().getMethod("getBooleanDetails", String.class, boolean.class)
                        .invoke(client, flagName, false);
                Object errorCode = ReflectionHelper.invokeMethod(details, "getErrorCode");
                if (errorCode != null && String.valueOf(errorCode).contains("FLAG_NOT_FOUND")) {
                    out.put("error", "No flag named '" + flagName + "' (OpenFeature: " + errorCode + ")");
                    out.put("reason", "OpenFeature getBooleanDetails(" + flagName + ", false): " + errorCode);
                    return out;
                }
                Object value = ReflectionHelper.invokeMethod(details, "getValue");
                out.put("enabled", Boolean.TRUE.equals(value));
                out.put("reason", "OpenFeature getBooleanDetails(" + flagName + ", false): " + ReflectionHelper.invokeMethod(details, "getReason")
                        + (userContext == null ? "" : "; user_context was not passed (not mapped)"));
                return out;
            }
            out.put("available", false);
            out.put("reason", "No feature-flag library in this application: ff4j (an FF4j bean), Togglz (a FeatureManager bean) or OpenFeature (dev.openfeature.sdk.OpenFeatureAPI) would be evaluated; none is present.");
        } catch (Exception e) {
            out.put("error", ReflectionHelper.describe(e));
        }
        return out;
    }

    @DebugTool(description = "Spring Boot auto-configuration outcomes: which @Conditional features passed or failed and why.")
    public Map<String, Object> getFeatureFlags() {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            // ConditionEvaluationReport is stored in the bean factory
            Object report = getConditionEvaluationReport();
            if (report == null) {
                result.put("info", "ConditionEvaluationReport not available");
                return result;
            }

            // Get positive matches (conditions that matched)
            Object positiveMatches = ReflectionHelper.invokeMethod(report, "getPositiveMatches");
            Object negativeMatches = ReflectionHelper.invokeMethod(report, "getUnconditionalClasses");
            Object exclusions = ReflectionHelper.invokeMethod(report, "getExclusions");

            // Count positive matches
            if (positiveMatches instanceof Map<?, ?> pm) {
                List<String> matched = new ArrayList<>();
                for (Object key : pm.keySet()) {
                    matched.add(key.toString());
                }
                matched.sort(Comparator.naturalOrder());
                result.put("matchedConfigurations", matched);
                result.put("matchedCount", matched.size());
            }

            // Negative matches
            if (negativeMatches instanceof Collection<?> nm) {
                List<String> unconditional = new ArrayList<>();
                for (Object item : nm) {
                    unconditional.add(item.toString());
                }
                result.put("unconditionalClasses", unconditional.size() > 30
                        ? unconditional.subList(0, 30)
                        : unconditional);
            }

            // Exclusions
            if (exclusions instanceof Collection<?> ex) {
                List<String> excluded = new ArrayList<>();
                for (Object item : ex) {
                    excluded.add(item.toString());
                }
                if (!excluded.isEmpty()) {
                    result.put("exclusions", excluded);
                }
            }

            // Try to get condition outcomes detail
            try {
                Object conditionOutcomes = ReflectionHelper.invokeMethod(report, "getConditionAndOutcomesBySource");
                if (conditionOutcomes instanceof Map<?, ?> coMap) {
                    List<Map<String, Object>> failed = new ArrayList<>();
                    for (Map.Entry<?, ?> entry : coMap.entrySet()) {
                        Object outcomes = entry.getValue();
                        // Check if all conditions in this source matched
                        if (outcomes != null) {
                            Object isEmpty = ReflectionHelper.invokeMethod(outcomes, "isEmpty");
                            if (Boolean.FALSE.equals(isEmpty)) {
                                Object isFullMatch = ReflectionHelper.invokeMethod(outcomes, "isFullMatch");
                                if (Boolean.FALSE.equals(isFullMatch)) {
                                    Map<String, Object> fail = new LinkedHashMap<>();
                                    fail.put("source", entry.getKey().toString());
                                    Object fullOutcomes = ReflectionHelper.invokeMethod(outcomes, "getConditionAndOutcomes");
                                    if (fullOutcomes instanceof List<?> list) {
                                        List<String> reasons = new ArrayList<>();
                                        for (Object o : list) {
                                            Object outcome = ReflectionHelper.invokeMethod(o, "getOutcome");
                                            Object condition = ReflectionHelper.invokeMethod(o, "getCondition");
                                            if (outcome != null) {
                                                reasons.add(condition + ": " + outcome);
                                            }
                                        }
                                        if (!reasons.isEmpty()) fail.put("reasons", reasons);
                                    }
                                    failed.add(fail);
                                }
                            }
                        }
                    }
                    if (!failed.isEmpty()) {
                        result.put("failedConfigurations", failed.size() > 20 ? failed.subList(0, 20) : failed);
                        result.put("failedCount", failed.size());
                    }
                }
            } catch (Exception ignored) {}

        } catch (Exception e) {
            result.put("error", "Failed to get feature flags: " + e.getMessage());
        }

        return result;
    }

    private Object getConditionEvaluationReport() {
        try {
            // ConditionEvaluationReport is accessible via a static method on AutoConfigurationImportListener
            // or via ConfigurableListableBeanFactory attribute
            Class<?> reportClass = Class.forName("org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport", false, ctx.getClassLoader());
            // Try to get from bean factory
            Object beanFactory = ctx.getAutowireCapableBeanFactory();
            if (beanFactory instanceof org.springframework.beans.factory.config.ConfigurableListableBeanFactory clf) {
                // The report is stored as a singleton
                try {
                    Object singleton = clf.getSingleton("autoConfigurationReport");
                    if (singleton != null) return singleton;
                } catch (Exception ignored) {}
            }
            // Try static get()
            Method getMethod = reportClass.getMethod("get",
                    org.springframework.beans.factory.config.ConfigurableListableBeanFactory.class);
            if (beanFactory instanceof org.springframework.beans.factory.config.ConfigurableListableBeanFactory clf) {
                return getMethod.invoke(null, clf);
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    @DebugTool(description = "Search auto-configuration classes by keyword.")
    public Map<String, Object> searchAutoConfigurations(
            @ToolParam(description = "Keyword to search (e.g. 'Redis', 'Kafka', 'Security').", required = true) String keyword
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            Object report = getConditionEvaluationReport();
            if (report == null) {
                result.put("info", "ConditionEvaluationReport not available");
                return result;
            }

            String lowerKeyword = keyword.toLowerCase();
            List<Map<String, Object>> matched = new ArrayList<>();

            // Search positive matches
            Object positiveMatches = ReflectionHelper.invokeMethod(report, "getPositiveMatches");
            if (positiveMatches instanceof Map<?, ?> pm) {
                for (Map.Entry<?, ?> entry : pm.entrySet()) {
                    String className = entry.getKey().toString();
                    if (className.toLowerCase().contains(lowerKeyword)) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("className", className);
                        m.put("status", "MATCHED");
                        Object outcomes = entry.getValue();
                        if (outcomes instanceof List<?> list) {
                            List<String> reasons = new ArrayList<>();
                            for (Object o : list) {
                                Object outcome = ReflectionHelper.invokeMethod(o, "getOutcome");
                                Object condition = ReflectionHelper.invokeMethod(o, "getCondition");
                                reasons.add((condition != null ? condition.toString() : "?")
                                        + ": " + (outcome != null ? outcome.toString() : "matched"));
                            }
                            m.put("conditions", reasons);
                        }
                        matched.add(m);
                    }
                }
            }

            // Search condition outcomes for unmatched
            try {
                Object conditionOutcomes = ReflectionHelper.invokeMethod(report, "getConditionAndOutcomesBySource");
                if (conditionOutcomes instanceof Map<?, ?> coMap) {
                    for (Map.Entry<?, ?> entry : coMap.entrySet()) {
                        String source = entry.getKey().toString();
                        if (source.toLowerCase().contains(lowerKeyword)) {
                            Object outcomes = entry.getValue();
                            if (outcomes != null) {
                                Object isFullMatch = ReflectionHelper.invokeMethod(outcomes, "isFullMatch");
                                if (Boolean.FALSE.equals(isFullMatch)) {
                                    Map<String, Object> m = new LinkedHashMap<>();
                                    m.put("className", source);
                                    m.put("status", "NOT_MATCHED");
                                    Object fullOutcomes = ReflectionHelper.invokeMethod(outcomes, "getConditionAndOutcomes");
                                    if (fullOutcomes instanceof List<?> list) {
                                        List<String> reasons = new ArrayList<>();
                                        for (Object o : list) {
                                            Object outcome = ReflectionHelper.invokeMethod(o, "getOutcome");
                                            Object condition = ReflectionHelper.invokeMethod(o, "getCondition");
                                            if (outcome != null) {
                                                reasons.add(condition + ": " + outcome);
                                            }
                                        }
                                        if (!reasons.isEmpty()) m.put("reasons", reasons);
                                    }
                                    matched.add(m);
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

            result.put("keyword", keyword);
            result.put("matchCount", matched.size());
            result.put("matches", matched);

        } catch (Exception e) {
            result.put("error", "Failed to search: " + e.getMessage());
        }

        return result;
    }
}
