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
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
    }

    /**
     * Process a user message with streaming output.
     */
    public void chat(String userMessage, String sessionId, ChatCallback callback) {
        try {
            ChatSession session = getOrCreateSession(sessionId);
            session.addMessage(ChatMessage.user(userMessage));

            runToolLoop(session, callback);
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

    private void runToolLoop(ChatSession session, ChatCallback callback) {
        int maxRounds = properties.getLlm().getMaxToolRounds();
        DebugAgentProperties.Llm llmConfig = properties.getLlm();
        // Hoisted out of the tool-calling loop: both are cached in ToolRegistry/SystemPromptBuilder
        // and stay byte-identical across every round unless the registry itself changes.
        List<ToolDefinition> toolDefinitions = toolRegistry.getAllToolDefinitions();
        String systemPrompt = promptBuilder.build();

        for (int round = 0; round < maxRounds; round++) {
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
                callback.onComplete();
                return;
            }

            // LLM wants to call tools → add the assistant message with tool calls
            session.addMessage(ChatMessage.assistant(contentBuilder.toString(), toolCalls));

            // Execute tool calls: consecutive read-only calls run concurrently (max 4) with
            // results emitted in original call order; mutating calls run strictly serially.
            executeToolCalls(toolCalls, callback, session);

            // Loop continues → LLM will analyze tool results in the next round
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
                callback.onComplete();
            }

            @Override
            public void onError(Throwable error) {
                // If even the summary fails, at least give a graceful message
                log.error("Final summary also failed", error);
                callback.onContent("\n\n*I've gathered diagnostic data from multiple tools "
                        + "but reached the analysis limit. Please ask a more specific question "
                        + "about a particular component for deeper analysis.*");
                callback.onComplete();
            }
        });
    }

    private void executeToolCalls(List<ToolCall> toolCalls, ChatCallback callback, ChatSession session) {
        List<ToolCall> readOnlyBatch = new ArrayList<>();
        for (ToolCall tc : toolCalls) {
            if (isReadOnlyTool(tc)) {
                readOnlyBatch.add(tc);
            } else {
                flushReadOnlyBatch(readOnlyBatch, callback, session);
                readOnlyBatch.clear();
                executeSingleToolCall(tc, callback, session);
            }
        }
        flushReadOnlyBatch(readOnlyBatch, callback, session);
    }

    private boolean isReadOnlyTool(ToolCall tc) {
        if (tc == null || tc.getFunction() == null) {
            return false;
        }
        ToolMethodInfo info = toolRegistry.getTool(tc.getFunction().getName());
        return info != null && !info.isMutating();
    }

    private void executeSingleToolCall(ToolCall tc, ChatCallback callback, ChatSession session) {
        String toolName = tc.getFunction().getName();
        String arguments = tc.getFunction().getArguments();
        callback.onToolStart(toolName, arguments);
        String result = invokeAndRedact(toolName, arguments);
        callback.onToolResult(toolName, result);
        session.addMessage(ChatMessage.tool(tc.getId(), result));
    }

    private void flushReadOnlyBatch(List<ToolCall> batch, ChatCallback callback, ChatSession session) {
        if (batch.isEmpty()) {
            return;
        }
        if (batch.size() == 1) {
            executeSingleToolCall(batch.get(0), callback, session);
            return;
        }
        for (ToolCall tc : batch) {
            callback.onToolStart(tc.getFunction().getName(), tc.getFunction().getArguments());
        }

        int n = batch.size();
        String[] results = new String[n];
        Semaphore concurrencyLimit = new Semaphore(MAX_CONCURRENT_TOOL_CALLS);
        List<CompletableFuture<Void>> futures = new ArrayList<>(n);

        for (int i = 0; i < n; i++) {
            final int idx = i;
            final ToolCall tc = batch.get(i);
            final String toolName = tc.getFunction().getName();
            final String arguments = tc.getFunction().getArguments();
            futures.add(CompletableFuture.runAsync(() -> {
                boolean acquired = false;
                try {
                    concurrencyLimit.acquire();
                    acquired = true;
                    results[idx] = invokeAndRedact(toolName, arguments);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results[idx] = SecretRedactor.errorJson("tool '" + toolName + "' was interrupted");
                } finally {
                    if (acquired) {
                        concurrencyLimit.release();
                    }
                }
            }, BATCH_DISPATCH_POOL));
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

        for (int i = 0; i < n; i++) {
            ToolCall tc = batch.get(i);
            String result = results[i] != null
                    ? results[i]
                    : SecretRedactor.errorJson("tool '" + tc.getFunction().getName() + "' produced no result");
            callback.onToolResult(tc.getFunction().getName(), result);
            session.addMessage(ChatMessage.tool(tc.getId(), result));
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
