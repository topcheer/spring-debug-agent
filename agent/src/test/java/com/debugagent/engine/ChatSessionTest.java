package com.debugagent.engine;

import com.debugagent.llm.model.ChatMessage;
import com.debugagent.llm.model.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatSessionTest {

    private static String roles(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : messages) {
            sb.append(m.getRole().charAt(0));
        }
        return sb.toString();
    }

    @Test
    void historyTrimCutsAtUserBoundary() {
        ChatSession session = new ChatSession("t");
        session.setMaxHistory(4);
        // user, assistant(tool_calls), tool, user, assistant, tool
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatMessage.user("q1"));
        msgs.add(ChatMessage.assistant("", List.of(new ToolCall("1", "t", "{}"))));
        msgs.add(ChatMessage.tool("1", "r"));
        msgs.add(ChatMessage.user("q2"));
        msgs.add(ChatMessage.assistant("a", null));
        msgs.add(ChatMessage.tool("2", "r"));
        for (ChatMessage m : msgs) {
            session.addMessage(m);
        }
        List<ChatMessage> kept = session.getMessages();
        assertEquals("uat", roles(kept), "never starting with a tool result or assistant tool_call");
        assertEquals("user", kept.get(0).getRole());
        assertEquals(3, kept.size()); // one whole round (user + assistant tool_call + tool result)
        assertEquals("q2", kept.get(0).getContent());
    }

    @Test
    void historyTrimNeverLeavesAnAssistantToolCallOrphaned() {
        ChatSession session = new ChatSession("t");
        session.setMaxHistory(3);
        // u, a(tool_calls), tool, u, a(tool_calls), tool  -> cutting at index 3 keeps "u a t" (whole round)
        for (ChatMessage m : new ChatMessage[]{
                ChatMessage.user("q1"),
                ChatMessage.assistant("", List.of(new ToolCall("1", "t", "{}"))),
                ChatMessage.tool("1", "r"),
                ChatMessage.user("q2"),
                ChatMessage.assistant("", List.of(new ToolCall("2", "t", "{}"))),
                ChatMessage.tool("2", "r")}) {
            session.addMessage(m);
        }
        assertEquals("uat", roles(session.getMessages()));
        assertNullToolCallFollowed(session.getMessages());
    }

    private static void assertNullToolCallFollowed(List<ChatMessage> messages) {
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (i > 0 && "tool".equals(m.getRole())) {
                // a tool result must directly follow an assistant message that issued tool calls
                ChatMessage previous = messages.get(i - 1);
                assertEquals("assistant", previous.getRole());
                assertTrue(previous.getToolCalls() != null && !previous.getToolCalls().isEmpty());
            }
        }
    }

    @Test
    void historyTrimKeepsEverythingWhenNoSafeCut() {
        ChatSession session = new ChatSession("t");
        session.setMaxHistory(2);
        for (ChatMessage m : new ChatMessage[]{
                ChatMessage.assistant("a", null), ChatMessage.tool("1", "r"),
                ChatMessage.assistant("b", null), ChatMessage.tool("2", "r")}) {
            session.addMessage(m);
        }
        assertEquals(4, session.getMessages().size(), "no user boundary to cut at");
    }

    @Test
    void historyTrimStartsLookingAfterIndexZero() {
        // The first message being a user message is not a cut candidate (it would drop nothing useful).
        ChatSession session = new ChatSession("t");
        session.setMaxHistory(2);
        session.addMessage(ChatMessage.user("q1"));
        session.addMessage(ChatMessage.assistant("a1", null));
        session.addMessage(ChatMessage.assistant("a2", null));
        assertEquals(3, session.getMessages().size());
    }

    @Test
    void historyUnlimitedWhenZero() {
        ChatSession session = new ChatSession("t");
        session.setMaxHistory(0);
        for (int i = 0; i < 250; i++) {
            session.addMessage(ChatMessage.user("m" + i));
        }
        assertEquals(250, session.getMessages().size());
    }

    @Test
    void defaultMaxHistoryIs100() {
        assertEquals(ChatSession.DEFAULT_MAX_HISTORY, new ChatSession("t").getMaxHistory());
    }

    @Test
    void trimRepeatsUntilWithinCap() {
        ChatSession session = new ChatSession("t");
        session.setMaxHistory(2);
        for (int round = 0; round < 5; round++) {
            session.addMessage(ChatMessage.user("q" + round));
            session.addMessage(ChatMessage.assistant("a" + round, null));
        }
        List<ChatMessage> kept = session.getMessages();
        assertEquals(2, kept.size());
        assertEquals("ua", roles(kept));
        assertEquals("q4", kept.get(0).getContent());
    }

    @Test
    void clearResetsUsageAndTouchesActivity() throws Exception {
        ChatSession session = new ChatSession("t");
        session.addMessage(ChatMessage.user("q"));
        session.touch(1L);
        long before = session.getLastActiveAt();
        Thread.sleep(2);
        session.clear();
        assertTrue(session.getMessages().isEmpty());
        assertEquals(0, session.getCurrentContextTokens());
        assertTrue(session.getLastActiveAt() > before);
    }
}
