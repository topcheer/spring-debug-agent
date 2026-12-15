package com.debugagent.engine;

import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.llm.model.*;
import com.debugagent.tool.SecretRedactor;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolMethodInfo;
import com.debugagent.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * The core agent reasoning engine.
 *
 * Implements the tool-calling loop:
 * 1. Send user message + tools to LLM
 * 2. If LLM returns tool calls → execute them → feed results back → repeat
 * 3. If LLM returns content → stream to caller → done
 *
 * Features:
 * - Dynamic system prompt generated from registered tools
 * - Real token usage tracking from LLM API responses
 * - Automatic context compression when token count exceeds threshold
 *
 * All responses are streamed via {@link ChatCallback} for real-time UX.
 */
public class DebugAgentEngine {

    private static final Logger log = LoggerFactory.getLogger(DebugAgentEngine.class);

    /** Maximum number of read-only tool calls executed concurrently within one turn. */
    public static final int MAX_CONCURRENT_TOOL_CALLS = 4;

    /** Result appended for tool calls the model issued but the engine skipped after cancellation (C1.7). */
    static final String CANCELLED_TOOL_RESULT = "{\"error\": \"cancelled by user\"}";

    private static final ExecutorService BATCH_DISPATCH_POOL = createBatchPool();

    private static ExecutorService createBatchPool() {
        AtomicInteger n = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "debug-agent-batch-" + n.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                4, 16, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                factory,
                new ThreadPoolExecutor.CallerRunsPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private final OpenAiClient llmClient;
    private final ToolRegistry toolRegistry;
    private final ToolExecutor toolExecutor;
    private final DebugAgentProperties properties;

    private final Map<String, ChatSession> sessions = new ConcurrentHashMap<>();

    /** Builds system prompt dynamically from registered tools. */
    private final SystemPromptBuilder promptBuilder;

    /** Compresses context when token count exceeds the limit. */
    private final ContextCompressor contextCompressor;

    public DebugAgentEngine(OpenAiClient llmClient,
                            ToolRegistry toolRegistry,
                            ToolExecutor toolExecutor,
                            DebugAgentProperties properties) {
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.toolExecutor = toolExecutor;
        this.properties = properties;
        this.promptBuilder = new SystemPromptBuilder(toolRegistry);
        this.promptBuilder.build();
        this.contextCompressor = new ContextCompressor(
                llmClient, properties.getLlm().getModel(), properties.getLlm().getTemperature(),
                properties.getLlm().getContextWindowTokens(), 3);
        log.info("DebugAgentEngine initialized: {} tools, context window {} tokens",
                toolRegistry.toolCount(), properties.getLlm().getContextWindowTokens());
        ToolRegistry.logOffering();
    }

    /**
     * Process a user message with streaming output.
     */
    public void chat(String userMessage, String sessionId, ChatCallback callback) {
        chat(userMessage, sessionId, callback, () -> false);
    }

    /**
     * Process a user message with streaming output, stopping at engine checkpoints once
     * {@code cancelled} returns {@code true} (C1.4, C1.6, C1.7). A {@code null} supplier
     * behaves identically to {@link #chat(String, String, ChatCallback)}.
     */
    public void chat(String userMessage, String sessionId, ChatCallback callback, BooleanSupplier cancelled) {
        BooleanSupplier cancelFlag = cancelled != null ? cancelled : () -> false;
        try {
            ChatSession session = getOrCreateSession(sessionId);
            session.addMessage(ChatMessage.user(userMessage));

            runToolLoop(session, callback, cancelFlag);
        } catch (Exception e) {
            log.error("Error during agent chat", e);
            callback.onError("Internal error: " + e.getMessage());
        }
    }

    /**
     * Clear a session's conversation history.
     */
    public void clearSession(String sessionId) {
        ChatSession session = sessions.get(sessionId);
        if (session != null) {
            session.clear();
        }
    }

    /**
     * Get or create a session. A session idle beyond {@code session-ttl-seconds} starts
     * over with fresh history; creating a new one evicts the least-recently-active
     * session once the table exceeds {@code max-sessions} (0 = unlimited).
     */
    public ChatSession getOrCreateSession(String sessionId) {
        String id = (sessionId == null || sessionId.isBlank()) ? "default" : sessionId;
        boolean[] created = {false};
        ChatSession session = sessions.compute(id, (key, existing) -> {
            if (existing != null && !sessionExpired(existing)) {
                return existing;
            }
            // Idle beyond the TTL (or first use): drop the stale history and start over.
            created[0] = true;
            return newSession(key);
        });
        if (created[0]) {
            evictOverflowSessions(id);
        }
        return session;
    }

    /** Number of sessions currently held in memory (for tests/diagnostics). */
    int sessionCount() {
        return sessions.size();
    }

    boolean hasSession(String sessionId) {
        return sessions.containsKey(sessionId);
    }

    private ChatSession newSession(String sessionId) {
        ChatSession session = new ChatSession(sessionId);
        session.setMaxHistory(properties.getMaxHistoryMessages());
        return session;
    }

    private boolean sessionExpired(ChatSession session) {
        long ttlSeconds = properties.getSessionTtlSeconds();
        return ttlSeconds > 0
                && System.currentTimeMillis() - session.getLastActiveAt() > ttlSeconds * 1000L;
    }

    /**
     * Keeps the session table within {@code max-sessions} by dropping the
     * least-recently-active session. 0 disables the cap. The session that triggered the
     * check is never a candidate: it is by definition the most recently active one.
     */
    private void evictOverflowSessions(String justCreatedId) {
        int max = properties.getMaxSessions();
        if (max <= 0 || sessions.size() <= max) {
            return;
        }
        String oldestId = null;
        long oldest = Long.MAX_VALUE;
        for (Map.Entry<String, ChatSession> entry : sessions.entrySet()) {
            if (entry.getKey().equals(justCreatedId)) {
                continue;
            }
            long active = entry.getValue().getLastActiveAt();
            if (active < oldest) {
                oldestId = entry.getKey();
                oldest = active;
            }
        }
        if (oldestId != null) {
            sessions.remove(oldestId);
        }
    }

    // ==================== Core Tool-Calling Loop ====================

    private void runToolLoop(ChatSession session, ChatCallback callback, BooleanSupplier cancelled) {
        int maxRounds = properties.getLlm().getMaxToolRounds();
        DebugAgentProperties.Llm llmConfig = properties.getLlm();
        // Hoisted out of the tool-calling loop: both are cached in ToolRegistry/SystemPromptBuilder
        // and stay byte-identical across every round unless the registry itself changes.
        List<ToolDefinition> toolDefinitions = toolRegistry.getAllToolDefinitions();
        String systemPrompt = promptBuilder.build();

        for (int round = 0; round < maxRounds; round++) {
            // Checkpoint before each model call (C1.6).
            if (cancelled.getAsBoolean()) {
                log.info("Chat cancelled before round {} for session {}", round + 1, session.getSessionId());
                return;
            }

            log.info("Tool-calling round {} for session {}", round + 1, session.getSessionId());

            // ── Check if context compression is needed ──
            if (round > 0 && contextCompressor.needsCompression(session.getCurrentContextTokens())) {
                log.info("Context compression triggered: {} tokens > {} limit",
                        session.getCurrentContextTokens(), llmConfig.getContextWindowTokens());

                ContextCompressor.CompressionResult result = contextCompressor.compress(session);
                if (result != null) {
                    // Notify the user that compression happened
                    callback.onContent("\n\n> [Context auto-compressed: " +
                            result.originalTokens + " → ~" + result.compressedTokens + " tokens" +
                            " (" + result.strategy + ")]\n\n");
                    callback.onContextCompressed(
                            result.originalTokens, result.compressedTokens, result.removedRounds);

                    log.info("Context compressed: {} → ~{} tokens ({})",
                            result.originalTokens, result.compressedTokens, result.strategy);
                }

                if (cancelled.getAsBoolean()) {
                    log.info("Chat cancelled after context compression for session {}", session.getSessionId());
                    return;
                }
            }

            // ── Build the request ──
            ChatRequest request = new ChatRequest();
            request.setModel(llmConfig.getModel());
            request.setTemperature(llmConfig.getTemperature());
            request.setMaxTokens(llmConfig.getMaxTokens());
            request.setToolChoice("auto");
            request.setStreamOptions(Map.of("include_usage", true));

            // Messages: dynamic system prompt + conversation history
            List<ChatMessage> messages = new ArrayList<>();
            messages.add(ChatMessage.system(systemPrompt));
            messages.addAll(session.getMessages());
            request.setMessages(messages);

            // Tools (cached & sorted by name outside the loop)
            request.setTools(toolDefinitions);

            // ── Stream the response ──
            StringBuilder contentBuilder = new StringBuilder();
            @SuppressWarnings("unchecked")
            List<ToolCall>[] toolCallHolder = new List[]{Collections.emptyList()};
            boolean[] hadError = {false};
            TokenUsage[] usageHolder = {null};

            llmClient.chatCompletionStreamRaw(request, new OpenAiClient.StreamHandler() {
                @Override
                public void onContent(String content) {
                    contentBuilder.append(content);
                    callback.onContent(content);
                }

                @Override
                public void onComplete(List<ToolCall> toolCalls, String finishReason, TokenUsage usage) {
                    toolCallHolder[0] = toolCalls;
                    usageHolder[0] = usage;
                    log.info("Stream complete. Content: {} chars, Tool calls: {}, Usage: {}",
                            contentBuilder.length(), toolCalls.size(), usage);
                }

                @Override
                public void onError(Throwable error) {
                    hadError[0] = true;
                    log.error("Stream error", error);
                    callback.onError("LLM API error: " + error.getMessage());
                }
            });

            if (hadError[0]) {
                return; // Error already reported via callback
            }

            // ── Record token usage for compression decisions ──
            if (usageHolder[0] != null) {
                session.recordTokenUsage(usageHolder[0]);
                log.debug("Session {} token usage: {} (cumulative prompt: {})",
                        session.getSessionId(), usageHolder[0], session.getCurrentContextTokens());
            }

            List<ToolCall> toolCalls = toolCallHolder[0];

            if (toolCalls == null || toolCalls.isEmpty()) {
                // No tool calls → final answer is done (content was already streamed)
                session.addMessage(ChatMessage.assistant(contentBuilder.toString(), null));
                if (!cancelled.getAsBoolean()) {
                    callback.onComplete();
                }
                return;
            }

            // LLM wants to call tools → add the assistant message with tool calls
            session.addMessage(ChatMessage.assistant(contentBuilder.toString(), toolCalls));

            // Execute tool calls: consecutive read-only calls run concurrently (max 4) with
            // results emitted in original call order; mutating calls run strictly serially.
            // Cancelled calls receive {"error": "cancelled by user"} to keep history paired (C1.6, C1.7).
            executeToolCalls(toolCalls, callback, session, cancelled);

            if (cancelled.getAsBoolean()) {
                log.info("Chat cancelled after tool calls in round {} for session {}",
                        round + 1, session.getSessionId());
                return;
            }

            // Loop continues → LLM will analyze tool results in the next round
        }

        // Checkpoint before the final summary (C1.6, C1.7).
        if (cancelled.getAsBoolean()) {
            log.info("Chat cancelled before final summary for session {}", session.getSessionId());
            return;
        }

        // Reached max rounds — force a final summary instead of erroring out.
        // Send one more request with tool_choice="none" so the LLM MUST produce
        // a text answer based on everything it has gathered so far.
        log.info("Reached max rounds ({}) for session {}, forcing final summary",
                maxRounds, session.getSessionId());

        ChatRequest finalRequest = new ChatRequest();
        finalRequest.setModel(llmConfig.getModel());
        finalRequest.setTemperature(llmConfig.getTemperature());
        finalRequest.setMaxTokens(llmConfig.getMaxTokens());
        finalRequest.setToolChoice("none");
        finalRequest.setStreamOptions(Map.of("include_usage", true));

        List<ChatMessage> finalMessages = new ArrayList<>();
        finalMessages.add(ChatMessage.system(systemPrompt));
        finalMessages.addAll(session.getMessages());
        // Add a nudge for the LLM to summarize
        finalMessages.add(ChatMessage.system(
                "You have reached the maximum number of tool-calling rounds. "
                + "Based on all the diagnostic data you have gathered so far, "
                + "provide a comprehensive analysis and actionable recommendations NOW. "
                + "Do not attempt to call more tools."));
        finalRequest.setMessages(finalMessages);
        // No tools — forces text-only response
        finalRequest.setTools(Collections.emptyList());

        llmClient.chatCompletionStreamRaw(finalRequest, new OpenAiClient.StreamHandler() {
            @Override
            public void onContent(String content) {
                callback.onContent(content);
            }

            @Override
            public void onComplete(List<ToolCall> toolCalls, String finishReason, TokenUsage usage) {
                if (usage != null) {
                    session.recordTokenUsage(usage);
                }
                if (!cancelled.getAsBoolean()) {
                    callback.onComplete();
                }
            }

            @Override
            public void onError(Throwable error) {
                // If even the summary fails, at least give a graceful message
                log.error("Final summary also failed", error);
                if (!cancelled.getAsBoolean()) {
                    callback.onContent("\n\n*I've gathered diagnostic data from multiple tools "
                            + "but reached the analysis limit. Please ask a more specific question "
                            + "about a particular component for deeper analysis.*");
                    callback.onComplete();
                }
            }
        });
    }

    private void executeToolCalls(List<ToolCall> toolCalls, ChatCallback callback,
                                  ChatSession session, BooleanSupplier cancelled) {
        List<ToolCall> readOnlyBatch = new ArrayList<>();
        for (int i = 0; i < toolCalls.size(); i++) {
            if (cancelled.getAsBoolean()) {
                cancelRemainingToolCalls(readOnlyBatch, toolCalls, i, session);
                return;
            }
            ToolCall tc = toolCalls.get(i);
            if (isReadOnlyTool(tc)) {
                readOnlyBatch.add(tc);
            } else {
                flushReadOnlyBatch(readOnlyBatch, callback, session, cancelled);
                readOnlyBatch.clear();
                if (cancelled.getAsBoolean()) {
                    cancelRemainingToolCalls(Collections.emptyList(), toolCalls, i, session);
                    return;
                }
                executeSingleToolCall(tc, callback, session, cancelled);
            }
        }
        flushReadOnlyBatch(readOnlyBatch, callback, session, cancelled);
    }

    private void cancelRemainingToolCalls(List<ToolCall> pendingBatch, List<ToolCall> toolCalls,
                                          int fromIndex, ChatSession session) {
        for (ToolCall tc : pendingBatch) {
            session.addMessage(ChatMessage.tool(tc.getId(), CANCELLED_TOOL_RESULT));
        }
        for (int i = fromIndex; i < toolCalls.size(); i++) {
            session.addMessage(ChatMessage.tool(toolCalls.get(i).getId(), CANCELLED_TOOL_RESULT));
        }
    }

    private boolean isReadOnlyTool(ToolCall tc) {
        if (tc == null || tc.getFunction() == null) {
            return false;
        }
        ToolMethodInfo info = toolRegistry.getTool(tc.getFunction().getName());
        return info != null && !info.isMutating();
    }

    private void executeSingleToolCall(ToolCall tc, ChatCallback callback,
                                       ChatSession session, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            session.addMessage(ChatMessage.tool(tc.getId(), CANCELLED_TOOL_RESULT));
            return;
        }
        String toolName = tc.getFunction().getName();
        String arguments = tc.getFunction().getArguments();
        callback.onToolStart(toolName, arguments);
        if (cancelled.getAsBoolean()) {
            session.addMessage(ChatMessage.tool(tc.getId(), CANCELLED_TOOL_RESULT));
            return;
        }
        String result = invokeAndRedact(toolName, arguments);
        session.addMessage(ChatMessage.tool(tc.getId(), result));
        callback.onToolResult(toolName, result);
    }

    private void flushReadOnlyBatch(List<ToolCall> batch, ChatCallback callback,
                                    ChatSession session, BooleanSupplier cancelled) {
        if (batch.isEmpty()) {
            return;
        }
        if (cancelled.getAsBoolean()) {
            for (ToolCall tc : batch) {
                session.addMessage(ChatMessage.tool(tc.getId(), CANCELLED_TOOL_RESULT));
            }
            return;
        }
        if (batch.size() == 1) {
            executeSingleToolCall(batch.get(0), callback, session, cancelled);
            return;
        }

        int n = batch.size();
        int workerCount = Math.min(n, MAX_CONCURRENT_TOOL_CALLS);
        String[] results = new String[n];
        AtomicInteger nextIndex = new AtomicInteger(0);
        List<CompletableFuture<Void>> workers = new ArrayList<>(workerCount);

        for (int w = 0; w < workerCount; w++) {
            workers.add(CompletableFuture.runAsync(() -> {
                while (!cancelled.getAsBoolean()) {
                    int idx = nextIndex.getAndIncrement();
                    if (idx >= n || cancelled.getAsBoolean()) {
                        return;
                    }
                    ToolCall tc = batch.get(idx);
                    String toolName = tc.getFunction().getName();
                    String arguments = tc.getFunction().getArguments();
                    callback.onToolStart(toolName, arguments);
                    if (cancelled.getAsBoolean()) {
                        return;
                    }
                    String result = invokeAndRedact(toolName, arguments);
                    results[idx] = result != null
                            ? result
                            : SecretRedactor.errorJson("tool '" + toolName + "' produced no result");
                }
            }, BATCH_DISPATCH_POOL));
        }

        CompletableFuture.allOf(workers.toArray(new CompletableFuture[0])).join();

        for (int i = 0; i < n; i++) {
            ToolCall tc = batch.get(i);
            if (results[i] != null) {
                session.addMessage(ChatMessage.tool(tc.getId(), results[i]));
                callback.onToolResult(tc.getFunction().getName(), results[i]);
            } else {
                session.addMessage(ChatMessage.tool(tc.getId(), CANCELLED_TOOL_RESULT));
            }
        }
    }

    private String invokeAndRedact(String toolName, String arguments) {
        try {
            return SecretRedactor.redactToolOutput(toolExecutor.execute(toolName, arguments));
        } catch (Exception e) {
            return SecretRedactor.errorJson(e.getMessage());
        }
    }
}
