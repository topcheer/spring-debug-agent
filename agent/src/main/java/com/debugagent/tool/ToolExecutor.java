package com.debugagent.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.debugagent.tool.annotation.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Executes a tool by name, converting JSON arguments to Java method parameters,
 * enforcing a per-call timeout backstop on a bounded daemon thread pool, redacting
 * secrets, and serializing the result back to a JSON string for the LLM.
 */
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    /** Default per-tool timeout backstop (seconds), overridable via DEBUG_AGENT_TOOL_TIMEOUT_SECONDS. */
    public static final int DEFAULT_TIMEOUT_SECONDS = 30;

    /** Default budget for one serialized tool result (characters), overridable via DEBUG_AGENT_TOOL_RESULT_MAX_CHARS. */
    public static final int DEFAULT_MAX_RESULT_CHARS = ToolResultFormatter.DEFAULT_MAX_CHARS;

    /** Hard cap on concurrent tool worker threads across the process so stuck tools cannot leak threads. */
    static final int MAX_WORKERS = 16;

    private static final ExecutorService SHARED_POOL =
            ToolTimeouts.createBoundedPool("debug-agent-tool-", MAX_WORKERS);

    private final ToolRegistry registry;
    private final ObjectMapper objectMapper;
    private final long defaultTimeoutMillis;
    private final int maxResultChars;
    private final ExecutorService executor;

    public ToolExecutor(ToolRegistry registry) {
        this(registry, DEFAULT_TIMEOUT_SECONDS, DEFAULT_MAX_RESULT_CHARS);
    }

    public ToolExecutor(ToolRegistry registry, int defaultTimeoutSeconds) {
        this(registry, defaultTimeoutSeconds, DEFAULT_MAX_RESULT_CHARS);
    }

    /**
     * @param maxResultChars budget in characters for one serialized tool result (see
     *                       {@link ToolResultFormatter}); unset or invalid values fall back to the
     *                       default, integers are clamped to 1000..100000
     */
    public ToolExecutor(ToolRegistry registry, int defaultTimeoutSeconds, int maxResultChars) {
        this(registry,
                (defaultTimeoutSeconds > 0 ? defaultTimeoutSeconds : DEFAULT_TIMEOUT_SECONDS) * 1000L,
                ToolResultFormatter.clampBudget(maxResultChars),
                SHARED_POOL);
    }

    /** Package-private constructor for deterministic millisecond timeout and bounded-pool tests. */
    ToolExecutor(ToolRegistry registry, long defaultTimeoutMillis, ExecutorService executor) {
        this(registry, defaultTimeoutMillis, DEFAULT_MAX_RESULT_CHARS, executor);
    }

    /** Package-private constructor for deterministic timeout, result budget and bounded-pool tests. */
    ToolExecutor(ToolRegistry registry, long defaultTimeoutMillis, int maxResultChars, ExecutorService executor) {
        this.registry = registry;
        this.objectMapper = new ObjectMapper();
        this.defaultTimeoutMillis = defaultTimeoutMillis > 0
                ? defaultTimeoutMillis
                : DEFAULT_TIMEOUT_SECONDS * 1000L;
        this.maxResultChars = maxResultChars;
        this.executor = executor != null ? executor : SHARED_POOL;
    }

    /**
     * Configured budget in characters for one serialized tool result; an integer passed to the
     * public constructor is clamped to 1000..100000, text settings are parsed by
     * {@link ToolResultFormatter#parseBudget} before they get here.
     */
    public int getMaxResultChars() {
        return maxResultChars;
    }

    /** Configured default per-tool timeout in seconds. */
    public int getDefaultTimeoutSeconds() {
        return (int) Math.max(1L, (defaultTimeoutMillis + 999L) / 1000L);
    }

    /** Effective timeout in milliseconds for a specific tool (tool-declared limit beats default). */
    public long effectiveTimeoutMillis(ToolMethodInfo toolInfo) {
        if (toolInfo != null && toolInfo.getTimeoutSeconds() > 0) {
            return toolInfo.getTimeoutSeconds() * 1000L;
        }
        return defaultTimeoutMillis;
    }

    /**
     * Execute a tool call with the registry-wide timeout backstop and secret redaction.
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
        // M10: a slice tool that a merged tool replaced tells where it went instead of running twice under
        // two names; the table of old names is not part of anything the model sees.
        if (toolInfo.getMergedInto() != null) {
            return errorJson(toolName + " is now " + toolInfo.getMergedInto()
                    + " with view=" + toolInfo.getMergedIntoView());
        }
        if (toolInfo.isMerged()) {
            return executeMerged(toolInfo, arguments);
        }
        return execute(toolInfo, arguments, null);
    }

    /**
     * One tool, looked up already. {@code mergedName}: the merged tool a slice is run for, else null. The
     * "not offered" note belongs to the tool the model named, so for a slice it is the merged tool's
     * standing that counts.
     */
    private String execute(ToolMethodInfo toolInfo, String arguments, String mergedName) {
        final String toolName = toolInfo.getName();

        // Refused before the arguments are even parsed: a mutating tool must never run while
        // the gate is off, whatever the caller sends.
        if (toolInfo.isMutating() && !ToolRegistry.isAllowMutatingTools()) {
            return errorJson(toolName + " is " + ToolRegistry.MUTATING_DISABLED);
        }

        final Object[] args;
        final Method method = toolInfo.getMethod();
        try {
            Parameter[] params = method.getParameters();
            args = new Object[params.length];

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
                    return errorJson(toolInfo, mergedName, paramName + " is required");
                }

                if (valueNode != null && !valueNode.isNull()) {
                    args[i] = convertValue(valueNode, param.getType());
                } else {
                    args[i] = getDefaultValue(param.getType());
                }
            }
        } catch (Throwable t) {
            log.error("Error executing tool: " + toolName, t);
            String message = t.getMessage() != null ? t.getMessage() : t.toString();
            return errorJson(toolInfo, mergedName, "Error executing tool " + toolName + ": " + SecretRedactor.redactString(message));
        }

        long timeoutMillis = effectiveTimeoutMillis(toolInfo);
        log.info("Executing tool: {} with args: {}", toolName, arguments);

        Future<Object> future;
        try {
            future = executor.submit(() -> method.invoke(toolInfo.getBean(), args));
        } catch (RejectedExecutionException e) {
            log.warn("Tool executor saturated; rejecting tool {}", toolName);
            return errorJson(toolInfo, mergedName, "tool '" + toolName + "' rejected: tool executor is busy");
        }

        try {
            Object result = future.get(timeoutMillis, TimeUnit.MILLISECONDS);

            // M10: a tool outside max-tools-per-request still runs; its answer says that the model was
            // not shown it, so nobody mistakes this for a permission check - whatever the answer's shape:
            // an object gets a "note" key, an array or a scalar is wrapped as {"note": ..., "result": ...}.
            // This happens before the result is sized, so the note survives the trimming like any key.
            boolean offered = mergedName != null ? registry.isOffered(mergedName) : registry.isOffered(toolName);
            if (!offered) {
                if (result instanceof Map<?, ?> map) {
                    // A note of the tool's own stays first; the not-offered sentence follows it.
                    Object own = map.get("note");
                    String note = own instanceof String text && !text.isBlank()
                            ? text + " " + ToolRegistry.notOfferedNote()
                            : ToolRegistry.notOfferedNote();
                    if (!note.equals(own)) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> copy = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> entry : map.entrySet()) {
                            copy.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                        copy.put("note", note);
                        result = copy;
                    }
                } else {
                    Map<String, Object> wrapped = new LinkedHashMap<>();
                    wrapped.put("note", ToolRegistry.notOfferedNote());
                    wrapped.put("result", result);
                    result = wrapped;
                }
            }

            JsonNode tree = objectMapper.valueToTree(result);
            JsonNode redactedTree = SecretRedactor.redactJsonNode(tree, objectMapper);
            String jsonResult = ToolResultFormatter.format(
                    objectMapper.writeValueAsString(redactedTree), redactedTree, maxResultChars, objectMapper);
            log.info("Tool {} returned {} chars", toolName, jsonResult.length());
            return jsonResult;

        } catch (TimeoutException e) {
            future.cancel(true);
            long displaySeconds = Math.max(1L, (timeoutMillis + 999L) / 1000L);
            log.warn("Tool {} timed out after {} seconds", toolName, displaySeconds);
            return errorJson(toolInfo, mergedName, "tool '" + toolName + "' timed out after " + displaySeconds + " seconds");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return errorJson(toolInfo, mergedName, "tool '" + toolName + "' was interrupted");
        } catch (Throwable t) {
            // Deliberately Throwable, not Exception: a diagnostic tool runs arbitrary code
            // against a live application (reflection, JDBC, JMX, ...). An Error such as
            // StackOverflowError, NoClassDefFoundError or a tool's own AssertionError must
            // be reported back to the LLM as a result - a diagnostic tool has to report
            // failures, not kill the request (or the host process's request thread).
            Throwable unwrapped = (t instanceof ExecutionException ee && ee.getCause() != null)
                    ? ee.getCause() : t;
            Throwable cause = (unwrapped instanceof InvocationTargetException ite && ite.getCause() != null)
                    ? ite.getCause() : unwrapped;
            log.error("Error executing tool: " + toolName, cause);
            String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
            return errorJson(toolInfo, mergedName, "Error executing tool " + toolName + ": " + SecretRedactor.redactString(message));
        }
    }

    /**
     * M10: runs the slice tool the {@code view} argument names (the merged tool's default when omitted),
     * without the {@code view} argument, and puts {@code view} first in the answer. The slice tool's
     * formatting, budget and redaction are the ones it always had.
     */
    private String executeMerged(ToolMethodInfo merged, String arguments) {
        String view = merged.getDefaultView();
        com.fasterxml.jackson.databind.node.ObjectNode args;
        try {
            com.fasterxml.jackson.databind.JsonNode parsed = (arguments == null || arguments.isBlank())
                    ? objectMapper.createObjectNode() : objectMapper.readTree(arguments);
            args = parsed instanceof com.fasterxml.jackson.databind.node.ObjectNode object ? object
                    : objectMapper.createObjectNode();
            if (args.has("view") && !args.get("view").isNull()) {
                view = args.get("view").asText();
            }
            args.remove("view");
        } catch (Exception e) {
            return errorJson(merged, merged.getName(), "Error executing tool " + merged.getName() + ": arguments are not a JSON object");
        }
        ToolMethodInfo member = merged.memberFor(view);
        if (member == null) {
            return errorJson(merged, merged.getName(), "unknown view '" + view + "' for " + merged.getName()
                    + "; views: " + String.join(", ", merged.getViewTargets().keySet()));
        }
        String result = execute(member, args.toString(), merged.getName());
        try {
            com.fasterxml.jackson.databind.JsonNode tree = objectMapper.readTree(result);
            if (tree instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
                com.fasterxml.jackson.databind.node.ObjectNode withView = objectMapper.createObjectNode();
                withView.put("view", view);
                object.fields().forEachRemaining(entry -> withView.set(entry.getKey(), entry.getValue()));
                return objectMapper.writeValueAsString(withView);
            }
            return result;
        } catch (Exception e) {
            return result;
        }
    }

    /**
     * The string the result budget is measured against: the tool result redacted and serialized
     * exactly as {@link #execute} does it, without any budget trimming. Package-visible for tests.
     */
    String unformattedJson(Object result) throws JsonProcessingException {
        JsonNode tree = objectMapper.valueToTree(result);
        return objectMapper.writeValueAsString(SecretRedactor.redactJsonNode(tree, objectMapper));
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
        // Complex types -> try Jackson conversion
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

    /**
     * An error answer of a tool outside the limit carries the same note as its results (M10): the model
     * reads "bean_name is required" and "this tool was not offered to you" together.
     */
    private String errorJson(ToolMethodInfo toolInfo, String mergedName, String message) {
        String json = errorJson(message);
        if (toolInfo == null) {
            return json;
        }
        boolean offered = mergedName != null ? registry.isOffered(mergedName) : registry.isOffered(toolInfo.getName());
        if (offered) {
            return json;
        }
        try {
            com.fasterxml.jackson.databind.node.ObjectNode node = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(json);
            node.put("note", ToolRegistry.notOfferedNote());
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            return json;
        }
    }

    private String errorJson(String message) {
        // Executor errors are short, so this is a plain length check in practice; a pathologically
        // long message is still trimmed by the formatter instead of being cut mid-JSON.
        String json = SecretRedactor.errorJson(message);
        if (json.length() <= maxResultChars) {
            return json;
        }
        try {
            JsonNode tree = objectMapper.readTree(json);
            return ToolResultFormatter.format(json, tree, maxResultChars, objectMapper);
        } catch (Exception e) {
            return json;
        }
    }

    private static String camelToSnake(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
    }
}
