package com.debugagent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.debugagent.tool.annotation.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Executes a tool by name, converting JSON arguments to Java method parameters
 * and serializing the result back to a JSON string for the LLM.
 */
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    private final ToolRegistry registry;
    private final ObjectMapper objectMapper;

    public ToolExecutor(ToolRegistry registry) {
        this.registry = registry;
        this.objectMapper = new ObjectMapper();
    }

    /**
     * Execute a tool call.
     *
     * @param toolName   the tool name (snake_case)
     * @param arguments  JSON string of arguments from the LLM
     * @return JSON string result to feed back to the LLM
     */
    public String execute(String toolName, String arguments) {
        ToolMethodInfo toolInfo = registry.getTool(toolName);
        if (toolInfo == null) {
            return errorJson("Unknown tool: " + toolName);
        }

        // Refused before the arguments are even parsed: a mutating tool must never run while
        // the gate is off, whatever the caller sends.
        if (toolInfo.isMutating() && !ToolRegistry.isAllowMutatingTools()) {
            return errorJson(toolName + " is " + ToolRegistry.MUTATING_DISABLED);
        }

        try {
            Method method = toolInfo.getMethod();
            Parameter[] params = method.getParameters();
            Object[] args = new Object[params.length];

            // Parse arguments JSON
            JsonNode argsNode = (arguments == null || arguments.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(arguments);

            for (int i = 0; i < params.length; i++) {
                Parameter param = params[i];
                String paramName = camelToSnake(param.getName());
                JsonNode valueNode = argsNode.get(paramName);

                // A required parameter the model omitted (or sent empty) is a validation answer, never a
                // null the tool body has to survive ("Bean not found: null", NullPointerException on
                // keyword.toLowerCase(), ...). Same contract as the other ports.
                ToolParam meta = param.getAnnotation(ToolParam.class);
                boolean blank = valueNode != null && valueNode.isTextual() && valueNode.asText().isBlank();
                if (meta != null && meta.required() && (valueNode == null || valueNode.isNull() || blank)) {
                    return errorJson(paramName + " is required");
                }

                if (valueNode != null && !valueNode.isNull()) {
                    args[i] = convertValue(valueNode, param.getType());
                } else {
                    args[i] = getDefaultValue(param.getType());
                }
            }

            log.info("Executing tool: {} with args: {}", toolName, arguments);
            Object result = method.invoke(toolInfo.getBean(), args);

            String jsonResult = objectMapper.writeValueAsString(result);
            // Truncate very long results to avoid blowing up the context
            if (jsonResult.length() > 8000) {
                jsonResult = jsonResult.substring(0, 8000) + "\n... (truncated, total "
                        + jsonResult.length() + " chars)";
            }
            log.info("Tool {} returned {} chars", toolName, jsonResult.length());
            return jsonResult;

        } catch (Throwable t) {
            // Deliberately Throwable, not Exception: a diagnostic tool runs arbitrary code
            // against a live application (reflection, JDBC, JMX, ...). An Error such as
            // StackOverflowError, NoClassDefFoundError or a tool's own AssertionError must
            // be reported back to the LLM as a result - a diagnostic tool has to report
            // failures, not kill the request (or the host process's request thread).
            Throwable cause = (t instanceof InvocationTargetException ite && ite.getCause() != null)
                    ? ite.getCause() : t;
            log.error("Error executing tool: " + toolName, cause);
            String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
            return errorJson("Error executing tool " + toolName + ": " + message);
        }
    }

    private Object convertValue(JsonNode node, Class<?> targetType) {
        if (targetType == String.class) {
            return node.isValueNode() ? node.asText() : node.toString();
        }
        if (targetType == int.class || targetType == Integer.class) {
            return node.asInt();
        }
        if (targetType == long.class || targetType == Long.class) {
            return node.asLong();
        }
        if (targetType == boolean.class || targetType == Boolean.class) {
            return node.asBoolean();
        }
        if (targetType == double.class || targetType == Double.class) {
            return node.asDouble();
        }
        if (targetType == float.class || targetType == Float.class) {
            return (float) node.asDouble();
        }
        // Complex types → try Jackson conversion
        try {
            return objectMapper.treeToValue(node, targetType);
        } catch (Exception e) {
            return node.toString();
        }
    }

    private Object getDefaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        if (type == float.class) return 0.0f;
        return null;
    }

    private String errorJson(String message) {
        // Serialised through Jackson so quotes/newlines/control characters cannot break the JSON.
        try {
            return objectMapper.writeValueAsString(Map.of("error", message));
        } catch (Exception e) {
            return "{\"error\":\"Error executing tool\"}";
        }
    }

    private static String camelToSnake(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
    }
}
