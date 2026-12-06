package com.debugagent.engine;

import com.debugagent.llm.model.ChatMessage;
import com.debugagent.llm.model.TokenUsage;

import java.util.ArrayList;
import java.util.List;

/**
 * Manages conversation sessions in memory.
 * Tracks cumulative token usage for context compression decisions.
 */
public class ChatSession {

    /** Default cap on stored messages unless configured otherwise (0 = unlimited). */
    public static final int DEFAULT_MAX_HISTORY = 100;

    private final String sessionId;
    private final long createdAt;
    private final List<ChatMessage> messages = new ArrayList<>();
    private volatile long lastActiveAt;

    /** Caps the stored messages; oldest whole rounds are dropped beyond it. 0 = unlimited. */
    private volatile int maxHistory = DEFAULT_MAX_HISTORY;

    /** Token usage from the most recent LLM API response. */
    private volatile TokenUsage lastTokenUsage;

    /** Cumulative prompt tokens across all rounds in this session. */
    private volatile int cumulativePromptTokens = 0;

    /** Total completion tokens across all rounds. */
    private volatile int cumulativeCompletionTokens = 0;

    public ChatSession(String sessionId) {
        this.sessionId = sessionId;
        this.createdAt = System.currentTimeMillis();
        this.lastActiveAt = this.createdAt;
    }

    public String getSessionId() { return sessionId; }
    public long getCreatedAt() { return createdAt; }
    public long getLastActiveAt() { return lastActiveAt; }

    public int getMaxHistory() { return maxHistory; }
    public void setMaxHistory(int maxHistory) { this.maxHistory = maxHistory; }

    /** Sets the last-activity timestamp (used by the engine's TTL bookkeeping and tests). */
    void touch(long epochMillis) { this.lastActiveAt = epochMillis; }

    public List<ChatMessage> getMessages() {
        synchronized (this) {
            return new ArrayList<>(messages);
        }
    }

    public void addMessage(ChatMessage message) {
        synchronized (this) {
            messages.add(message);
            trimHistory();
            lastActiveAt = System.currentTimeMillis();
        }
    }

    /**
     * Replace the entire message list (used by context compression).
     */
    public void replaceMessages(List<ChatMessage> newMessages) {
        synchronized (this) {
            messages.clear();
            messages.addAll(newMessages);
            lastActiveAt = System.currentTimeMillis();
        }
    }

    /**
     * Drops the oldest whole rounds until {@code messages.size() <= maxHistory}.
     * Cuts only happen at a {@code user} message boundary so the remaining history never
     * starts with an assistant tool_call or an orphaned tool result (which the LLM API
     * rejects). If no safe cut point exists the history is left untouched.
     */
    private void trimHistory() {
        if (maxHistory <= 0 || messages.size() <= maxHistory) {
            return;
        }
        while (messages.size() > maxHistory) {
            int cut = -1;
            for (int i = 1; i < messages.size(); i++) {
                if ("user".equals(messages.get(i).getRole())) {
                    cut = i;
                    break;
                }
            }
            if (cut < 0) {
                return;
            }
            messages.subList(0, cut).clear();
        }
    }

    /**
     * Record token usage from an LLM API response.
     */
    public void recordTokenUsage(TokenUsage usage) {
        if (usage == null) return;
        this.lastTokenUsage = usage;
        this.cumulativePromptTokens = usage.getPromptTokens();
        this.cumulativeCompletionTokens += usage.getCompletionTokens();
    }

    public TokenUsage getLastTokenUsage() { return lastTokenUsage; }
    public int getCumulativePromptTokens() { return cumulativePromptTokens; }
    public int getCumulativeCompletionTokens() { return cumulativeCompletionTokens; }

    /**
     * The prompt_tokens from the last API call represents the current
     * context window size (all messages sent to the LLM).
     */
    public int getCurrentContextTokens() {
        return cumulativePromptTokens;
    }

    public void clear() {
        synchronized (this) {
            this.messages.clear();
            this.lastTokenUsage = null;
            this.cumulativePromptTokens = 0;
            this.cumulativeCompletionTokens = 0;
            this.lastActiveAt = System.currentTimeMillis();
        }
    }
}
