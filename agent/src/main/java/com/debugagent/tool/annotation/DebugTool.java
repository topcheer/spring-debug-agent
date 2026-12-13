package com.debugagent.tool.annotation;

import java.lang.annotation.*;

/**
 * Marks a method as a diagnostic tool callable by the LLM.
 *
 * The method's return value will be serialized to JSON and sent back to the LLM.
 *
 * Example:
 *   @DebugTool(description = "Get JVM thread dump, including stack traces and thread states")
 *   public String getThreadDump(@ToolParam(description = "Include full stack traces") boolean includeStack) {
 *       ...
 *   }
 *
 * A tool that changes runtime state or business data opts into the mutating gate:
 *   @DebugTool(description = "Trigger a garbage collection", mutating = true)
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface DebugTool {
    /**
     * Human-readable description of what the tool does.
     * This is sent to the LLM so it knows when to call this tool.
     */
    String description();

    /**
     * Tool name. Defaults to the method name with underscores.
     */
    String name() default "";

    /**
     * True for tools that change runtime state, affect business data, or issue non-safe
     * requests to the host app (watch points, GC, cache eviction, bean/MBean invocation).
     * They are hidden from the LLM and refused by the executor until the user opts in with
     * {@code debug-agent.allow-mutating-tools=true} / {@code DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true}.
     */
    boolean mutating() default false;

    /**
     * Optional per-tool execution timeout in seconds. {@code 0} (default) uses the
     * registry/executor default ({@code debug-agent.tool-timeout-seconds} /
     * {@code DEBUG_AGENT_TOOL_TIMEOUT_SECONDS}, default 30 s). Heavy tools such as
     * {@code dump_heap} declare a higher bound (e.g. 120 s).
     */
    int timeoutSeconds() default 0;
}
