package com.debugagent.tool;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.debugagent.llm.model.ToolDefinition;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;

/**
 * Metadata for a single tool method, including the reflective method handle
 * and the JSON Schema definition for the LLM.
 */
public class ToolMethodInfo {

    private final String name;
    private final String description;
    private final Method method;
    private final Object bean;
    private final ToolDefinition toolDefinition;
    private final boolean mutating;
    private final int timeoutSeconds;

    /**
     * M10: a merged tool has no method of its own. {@code views} maps each {@code view} argument to the
     * registered slice tool that answers it; the executor calls that tool and adds {@code view} to its
     * answer. The map is by object, not by name: a merged tool may carry the name of one of its slices.
     */
    private Map<String, ToolMethodInfo> views;
    private String defaultView;

    /** M10: for a slice tool that a merged tool replaced, the merged tool's name (and its view). */
    private volatile String mergedInto;
    private volatile String mergedIntoView;

    public ToolMethodInfo(String name, String description, Method method, Object bean,
                          ToolDefinition toolDefinition) {
        this(name, description, method, bean, toolDefinition, false, 0);
    }

    public ToolMethodInfo(String name, String description, Method method, Object bean,
                          ToolDefinition toolDefinition, boolean mutating) {
        this(name, description, method, bean, toolDefinition, mutating, 0);
    }

    public ToolMethodInfo(String name, String description, Method method, Object bean,
                          ToolDefinition toolDefinition, boolean mutating, int timeoutSeconds) {
        this.name = name;
        this.description = description;
        this.method = method;
        this.bean = bean;
        this.toolDefinition = toolDefinition;
        this.mutating = mutating;
        this.timeoutSeconds = Math.max(0, timeoutSeconds);
        this.views = null;
        this.defaultView = null;
    }

    /** A merged tool: {@code views} is ordered, the default view first. */
    public ToolMethodInfo(String name, String description, ToolDefinition toolDefinition, int timeoutSeconds,
                          Map<String, ToolMethodInfo> views) {
        this(name, description, null, null, toolDefinition, false, timeoutSeconds);
        // insertion order, not Map.copyOf (which does not keep it): the first view is the default
        this.defaultView = views.keySet().iterator().next();
        this.views = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(views));
    }

    public boolean isMerged() { return views != null; }
    /** The slice tool that answers a view, or null for an unknown view. */
    public ToolMethodInfo memberFor(String view) { return views == null ? null : views.get(view); }
    /** view -> the slice tool's name, in order; for logs, tests and the README. */
    public Map<String, String> getViewTargets() {
        Map<String, String> targets = new LinkedHashMap<>();
        if (views != null) {
            views.forEach((view, member) -> targets.put(view, member.getName()));
        }
        return targets;
    }
    public String getDefaultView() { return defaultView; }
    public String getMergedInto() { return mergedInto; }
    public String getMergedIntoView() { return mergedIntoView; }
    void markMergedInto(String mergedTool, String view) {
        this.mergedInto = mergedTool;
        this.mergedIntoView = view;
    }

    public String getName() { return name; }
    public String getDescription() { return description; }
    public Method getMethod() { return method; }
    public Object getBean() { return bean; }
    public ToolDefinition getToolDefinition() { return toolDefinition; }

    /** See {@link DebugTool#mutating()}. */
    public boolean isMutating() { return mutating; }

    /** See {@link DebugTool#timeoutSeconds()}. {@code 0} means use the executor default. */
    public int getTimeoutSeconds() { return timeoutSeconds; }

    /**
     * Build a ToolMethodInfo from an annotated method.
     */
    public static ToolMethodInfo from(Method method, Object bean) {
        DebugTool annotation = method.getAnnotation(DebugTool.class);
        if (annotation == null) {
            throw new IllegalArgumentException("Method " + method + " is not annotated with @DebugTool");
        }

        String name = annotation.name().isEmpty()
                ? camelToSnake(method.getName())
                : annotation.name();
        String description = annotation.description();

        // Build JSON Schema for parameters
        Map<String, Object> schema = buildParameterSchema(method);

        ToolDefinition toolDef = new ToolDefinition(name, description, schema);
        return new ToolMethodInfo(name, description, method, bean, toolDef,
                annotation.mutating(), annotation.timeoutSeconds());
    }

    /**
     * Build a JSON Schema "parameters" object for the method's parameters.
     */
    private static Map<String, Object> buildParameterSchema(Method method) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");

        Parameter[] params = method.getParameters();
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();

        for (Parameter param : params) {
            ToolParam paramAnnotation = param.getAnnotation(ToolParam.class);
            String paramName = camelToSnake(param.getName());
            String paramDesc = paramAnnotation != null ? paramAnnotation.description() : "";
            boolean isRequired = paramAnnotation != null && paramAnnotation.required();

            Map<String, Object> propSchema = new LinkedHashMap<>();
            propSchema.put("type", jsonType(param.getType()));
            propSchema.put("description", paramDesc);
            if (param.getType() == boolean.class || param.getType() == Boolean.class) {
                propSchema.put("type", "boolean");
            }
            if (paramAnnotation != null && paramAnnotation.enumValues().length > 0) {
                propSchema.put("enum", new ArrayList<>(List.of(paramAnnotation.enumValues())));
            }
            properties.put(paramName, propSchema);

            if (isRequired) {
                required.add(paramName);
            }
        }

        schema.put("properties", properties);
        schema.put("required", required);
        return schema;
    }

    private static String jsonType(Class<?> javaType) {
        if (javaType == int.class || javaType == Integer.class
                || javaType == long.class || javaType == Long.class
                || javaType == short.class || javaType == Short.class) {
            return "integer";
        }
        if (javaType == float.class || javaType == Float.class
                || javaType == double.class || javaType == Double.class) {
            return "number";
        }
        if (javaType == boolean.class || javaType == Boolean.class) {
            return "boolean";
        }
        // Everything else (String, List, Map, etc.) → string
        return "string";
    }

    private static String camelToSnake(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
    }
}
