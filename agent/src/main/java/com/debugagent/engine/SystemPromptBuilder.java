package com.debugagent.engine;

import com.debugagent.llm.model.ToolDefinition;
import com.debugagent.tool.ToolRegistry;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the system prompt for the debugging assistant.
 * <p>
 * Tool names, descriptions, and parameter schemas are sent once via the LLM
 * request's {@code tools} array; this prompt keeps a stable static prefix plus
 * an alphabetically sorted list of available diagnostic categories without
 * repeating individual tool definitions.
 */
public class SystemPromptBuilder {

    private static final Pattern CATEGORY_PATTERN = Pattern.compile("^([a-z]+)_");

    private final ToolRegistry toolRegistry;

    private volatile List<ToolDefinition> cachedForDefinitions;
    private volatile String cachedPrompt;

    public SystemPromptBuilder(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    /**
     * Build a stable system prompt summarizing available diagnostic categories
     * without enumerating individual tool names or descriptions. Cached while
     * {@link ToolRegistry#getAllToolDefinitions()} is unchanged.
     */
    public String build() {
        List<ToolDefinition> defs = toolRegistry.getAllToolDefinitions();
        String cached = this.cachedPrompt;
        if (cached != null && this.cachedForDefinitions == defs) {
            return cached;
        }

        StringBuilder sb = new StringBuilder();

        sb.append("""
                You are an expert JVM and Spring Boot debugging assistant.
                You are running INSIDE the developer's Spring Boot application and have direct access
                to its runtime state through diagnostic tools.

                ## Your Capabilities
                Diagnostic tools are provided in the request's tool definitions; consult those schemas for exact tool names, descriptions, and parameters.
                """);

        Set<String> categories = collectCategories(defs);
        if (!categories.isEmpty()) {
            sb.append("Available diagnostic categories: ")
              .append(String.join(", ", categories))
              .append(".\n");
        }

        sb.append("""

                ## Workflow
                1. Understand the developer's problem description
                2. Proactively call the most relevant tools to gather diagnostic data — DO NOT just ask questions
                3. Analyze the collected data to identify root causes
                4. Provide clear, actionable solutions with data evidence

                ## Guidelines
                - Be proactive: gather data with tools before answering
                - Always present data in a readable format (tables, bullet points)
                - Respond in the same language the developer uses (Chinese/English/etc.)
                - When you find a problem, explain the root cause and give concrete fix suggestions
                - You can call multiple tools in parallel if they are independent
                """);

        String built = sb.toString();
        this.cachedForDefinitions = defs;
        this.cachedPrompt = built;
        return built;
    }

    private Set<String> collectCategories(List<ToolDefinition> defs) {
        Set<String> categories = new TreeSet<>();
        for (ToolDefinition def : defs) {
            categories.add(extractCategory(def.getFunction().getName()));
        }
        return categories;
    }

    private String extractCategory(String toolName) {
        Matcher m = CATEGORY_PATTERN.matcher(toolName);
        if (m.find()) {
            String prefix = m.group(1);
            return switch (prefix) {
                case "jvm", "get", "trigger", "detect" -> {
                    if (toolName.contains("thread") || toolName.contains("deadlock") || toolName.contains("cpu"))
                        yield "Thread & CPU";
                    if (toolName.contains("memory") || toolName.contains("heap") || toolName.contains("gc"))
                        yield "Memory & GC";
                    if (toolName.contains("runtime") || toolName.contains("compilation") || toolName.contains("class"))
                        yield "JVM Runtime";
                    yield "JVM Diagnostics";
                }
                case "bean", "context", "property", "profile", "search", "circular", "lazy" -> "Spring Core";
                case "watch", "add", "remove", "list" -> "WatchPoint (Virtual Breakpoints)";
                case "mbean" -> "JMX MBean";
                case "http", "request", "filter", "endpoint" -> "Web & HTTP";
                case "metric", "meter", "event" -> "Metrics & Events";
                case "datasource", "data", "jpa", "sql", "transaction", "migration" -> "Database & SQL";
                case "redis" -> "Redis";
                case "kafka" -> "Kafka";
                case "mongo" -> "MongoDB";
                case "es" -> "Elasticsearch";
                case "batch" -> "Spring Batch";
                case "quartz" -> "Quartz Scheduler";
                case "graphql" -> "GraphQL";
                case "openapi" -> "OpenAPI";
                case "websocket" -> "WebSocket";
                case "threadpool", "thread_pool", "rejected" -> "Thread Pool";
                case "cache" -> "Cache";
                case "security" -> "Security";
                case "scheduled" -> "Scheduled Tasks";
                case "resilience", "circuit", "rate" -> "Resilience";
                case "log" -> "Logs";
                case "environment", "feature" -> "Environment & Config";
                case "session" -> "HTTP Session";
                case "profiling", "alloc", "cpu" -> "Profiling";
                default -> "Other Tools";
            };
        }
        return "Other Tools";
    }
}
